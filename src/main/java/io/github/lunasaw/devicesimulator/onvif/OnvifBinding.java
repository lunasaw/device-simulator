package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.Binding;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One boot's real SDK listener, XAddr and startup observations. Never a second SOAP dispatcher. */
public final class OnvifBinding implements Binding {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OnvifClient CLIENT = new OnvifClient(Duration.ofSeconds(2));
    private static final Semaphore SLOTS = new Semaphore(32);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ObjectNode view = JSON.createObjectNode();
    private final ObjectNode operations = view.putObject("operations");
    private static final Semaphore BOOTSTRAP = new Semaphore(4, true);
    private ExtendedFactory extended;
    private boolean ready;
    private long successes, failures;
    private Listener listener;
    private FileChannel archiveLease;

    /** Loaded only from the pinned paired build and only with an explicit namespace. */
    public interface PairedFactory {
        Listener start(OnvifServer.Config config, String namespace, String deviceId, String serial,
                       boolean shared, int httpPort, Consumer<String> events) throws IOException;
    }

    public interface ExtendedFactory {
        Listener start(OnvifServer.Config config, OnvifOptions options, DevicePort device, String first,
                       Consumer<String> events) throws IOException;
        OnvifClient.DeviceInfo identity(OnvifServer server, OnvifOptions options) throws IOException, InterruptedException;
        void changed(String kind, String channelId);
        void contribute(OnvifServer server, ObjectNode result);
    }

    static ExtendedFactory extension() {
        return ServiceLoader.load(ExtendedFactory.class).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("ONVIF extended requires the extended SDK build"));
    }

    @Override public void changed(String kind, String channelId) {
        if (extended != null && !closed.get()) extended.changed(kind,channelId);
    }

    /** Only fixed operational reasons or exception class names can cross the management boundary. */
    public static final class StartupFailure extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private StartupFailure(String reason) { super("ONVIF " + reason); }
    }

    public record Listener(OnvifServer server, String expectedEpr, String expectedSerial,
                           Runnable release) implements AutoCloseable {
        @Override public void close() { release.run(); }
    }

    static PairedFactory paired() {
        return ServiceLoader.load(PairedFactory.class).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("ONVIF namespace requires the paired SDK build"));
    }

    public static void validate(Properties config, String target) {
        OnvifOptions.read(config, target);
    }

    public OnvifBinding(DevicePort device, Properties config, String target) {
        var options = OnvifOptions.read(config, target);
        var snapshot = device.snapshot();
        String deviceId = snapshot.required("deviceId").asText();
        String model = snapshot.path("model").asText(deviceId);
        String channel = options.select(snapshot.required("channels"));
        if (!SLOTS.tryAcquire()) throw new StartupFailure("listener limit reached");
        String stage = "startup capacity";
        boolean acquired = false;
        long started = System.nanoTime();
        try {
            BOOTSTRAP.acquire();
            acquired = true;
            stage = "archive lease";
            if (options.directory != null) {
                archiveLease = FileChannel.open(options.directory.resolve(".onvif.lock"),
                    StandardOpenOption.WRITE, StandardOpenOption.CREATE, LinkOption.NOFOLLOW_LINKS);
                if (archiveLease.tryLock() == null) throw new StartupFailure("recording directory busy");
                if (java.nio.file.Files.exists(options.directory.resolve("onvif-device-archive.mp4"), LinkOption.NOFOLLOW_LINKS))
                    throw new StartupFailure("recording directory already contains an archive");
            }
            stage = "media";
            var sdk = options.resolve(device, channel, model);
            stage = "listen";
            if (options.extended) {
                extended = extension();
                listener = extended.start(sdk, options, device, channel, this::observe);
            } else if (options.namespace == null) {
                var server = OnvifServer.start(sdk, this::observe);
                listener = new Listener(server, null, null, server::close);
            } else {
                listener = paired().start(sdk, options.namespace, deviceId, snapshot.required("serial").asText(),
                    options.shared, options.httpPort, this::observe);
            }
            var server = listener.server();
            var endpoint = server.endpoint();
            view.put("soap", endpoint.toASCIIString()).put("channelId", channel)
                .put("model", model).put("authenticated", options.auth != null)
                .put("discoveryHost", server.discoveryHost()).put("discoveryPort", server.discoveryPort())
                .put("multicast", options.multicast).put("shared", options.shared)
                .put("stableIdentity", listener.expectedEpr() != null)
                .put("source", options.main == null ? "channel" : "external")
                .put("replay", sdk.replayRtsp() != null).put("search", options.directory != null || sdk.archiveStart() != null)
                .put("managedRecording", options.directory != null)
                .put("ptzProvider", "sdk").put("eventProvider", "sdk-fixture")
                .putNull("lastSoapAt").putNull("lastProbeAt").putNull("timeouts").putNull("subscriptions");
            if (extended != null) {
                view.put("extended", true).put("httpDigest",options.httpDigest)
                    .put("ptzProvider","shared").put("eventProvider","shared");
                if (options.recordings) view.put("replay",true).put("search",true).put("managedRecording",options.auth!=null);
            }
            if (options.clip != null) view.put("clip", options.clip);
            if (sdk.archiveStart() != null) {
                view.put("archiveStart", sdk.archiveStart().toString()).put("archiveEnd", sdk.archiveEnd().toString());
            }
            // Do not emit a multicast probe to unrelated hosts as part of service startup.
            stage = "discovery";
            String epr = options.multicast ? listener.expectedEpr() : proveDiscovery(server);
            view.put("epr", epr);
            stage = "SOAP identity";
            var info = extended == null ? CLIENT.deviceInformation(endpoint, options.auth) : extended.identity(server,options);
            if (!info.model().equals(model) || info.serial().isBlank()
                    || (listener.expectedSerial() != null && !listener.expectedSerial().equals(info.serial()))
                    || (listener.expectedSerial() == null && epr != null && !epr.endsWith(info.serial())))
                throw new StartupFailure("identity mismatch");
            synchronized (view) {
                view.put("wireSerial", info.serial()).put("selfCheckAt", Instant.now().toString())
                    .put("startupMs", elapsed(started));
                ready = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            throw new StartupFailure("startup interrupted");
        } catch (IOException | RuntimeException e) {
            close();
            if (e instanceof StartupFailure failure) throw failure;
            throw new StartupFailure(stage + " failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            if (acquired) BOOTSTRAP.release();
        }
    }

    private String proveDiscovery(OnvifServer server) throws IOException {
        // Historical 2841346: one retry on silence only. Never retry a wrong identity.
        var peer = new InetSocketAddress(server.discoveryHost(), server.discoveryPort());
        var discovery = new Discovery();
        for (int i = 1; i <= 2; i++) {
            long start = System.nanoTime();
            var replies = discovery.unicast(peer, Duration.ofMillis(250));
            view.put("discoveryAttempts", i).put("probeWindow" + i + "Ms", elapsed(start));
            if (replies.isEmpty()) continue;
            String epr = replies.get(0).endpointId();
            if (replies.size() != 1 || !server.endpoint().equals(replies.get(0).deviceService())
                    || !epr.startsWith("urn:uuid:") || (listener.expectedEpr() != null && !listener.expectedEpr().equals(epr)))
                throw new StartupFailure("discovery identity mismatch");
            UUID.fromString(epr.substring(9));
            return epr;
        }
        throw new StartupFailure("discovery silent twice");
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private void observe(String event) {
        synchronized (view) {
            if (!ready || closed.get()) return; // omit bootstrap traffic and late callbacks
            try {
                var notice = JSON.readTree(event);
                String now = Instant.now().toString();
                switch (notice.path("event").asText()) {
                    case "discovery" -> view.put("lastProbeAt", now);
                    case "error" -> view.put("discoveryErrorAt", now);
                    case "soap" -> {
                        String method = notice.path("operation").asText();
                        view.put("lastSoapAt", now).put("lastOperation", method)
                            .put("lastStatus", notice.path("status").asInt());
                        operations.put(method, operations.path(method).asLong() + 1);
                        if (notice.path("success").asBoolean()) successes++; else failures++;
                    }
                }
            } catch (IOException ignored) {
                view.put("observationError", true);
            }
        }
    }

    @Override public ObjectNode snapshot() {
        ObjectNode result;
        synchronized (view) {
            result = view.deepCopy().put("ready", ready && !closed.get())
                .put("requests", successes + failures).put("successes", successes).put("failures", failures);
        }
        if (closed.get()) result.put("subscriptions", 0);
        else if (extended != null) extended.contribute(listener.server(), result);
        return result;
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            if (listener != null) listener.close();
        } finally {
            SLOTS.release();
            if (archiveLease != null) {
                try {
                    archiveLease.close();
                } catch (IOException e) {
                    throw new IllegalStateException("ONVIF directory release unconfirmed");
                }
            }
        }
    }
}
