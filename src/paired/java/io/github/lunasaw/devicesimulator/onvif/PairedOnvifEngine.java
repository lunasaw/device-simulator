package io.github.lunasaw.devicesimulator.onvif;

import com.sun.management.UnixOperatingSystemMXBean;
import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Opt-in, paired with the pinned upstream shared-transport candidate only. */
public final class PairedOnvifEngine implements ProtocolEngine {
    public static final int MAX_PAIRED_CAMERAS = 1000;
    private static final int MAX_WORKERS = 32;
    private static final int MAX_QUEUED_PROBES = 256;
    private static final int FD_RESERVE = 96;
    private static final String LOOPBACK = "127.0.0.1";
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofMillis(250);
    private static final int DISCOVERY_ATTEMPTS = 2;
    public record Endpoint(URI soap, InetSocketAddress discovery) {}

    /** A fixed read-only Profile G subset; this does not start an RTSP source or record anything. */
    public record ArchiveFixture(URI replay, Instant startUtc, Instant endUtc) {
        public ArchiveFixture {
            replay = validateSource(replay);
            if (startUtc == null || endUtc == null || !startUtc.isBefore(endUtc))
                throw new IllegalArgumentException("ONVIF archive fixture requires an increasing UTC coverage range");
        }
    }
    private static final class Camera {
        final OnvifServer server;
        final Endpoint endpoint;
        final OnvifServer.Identity identity;
        final CompletableFuture<Boolean> ready = new CompletableFuture<>();
        boolean verified;
        Camera(OnvifServer server, OnvifServer.Identity identity) {
            this.server = server;
            this.identity = identity;
            endpoint = new Endpoint(server.endpoint(), new InetSocketAddress(LOOPBACK, server.discoveryPort()));
        }
    }
    private final Object state = new Object();
    private final Map<String, Camera> cameras = new HashMap<>();
    private final OnvifClient client = new OnvifClient(Duration.ofSeconds(2));
    private final ThreadPoolExecutor probes;
    private final OnvifServerGroup group;
    private final URI main;
    private final URI sub;
    private final String namespace;
    private final int capacity;
    private final OnvifClient.Credentials credentials;
    private final ArchiveFixture archive;
    private boolean closed;

    public PairedOnvifEngine(URI main, URI sub, String namespace, int capacity) throws IOException {
        this(main, sub, namespace, capacity, null, null);
    }

    public PairedOnvifEngine(URI main, URI sub, String namespace, int capacity,
            OnvifClient.Credentials credentials, ArchiveFixture archive) throws IOException {
        this.main = validateSource(main);
        this.sub = validateSource(sub);
        if (archive != null && (archive.replay().equals(this.main) || archive.replay().equals(this.sub)))
            throw new IllegalArgumentException("ONVIF archive replay source must differ from advertised live sources");
        this.credentials = credentials;
        this.archive = archive;
        if (namespace == null || !namespace.matches("[A-Za-z0-9_.-]{1,80}"))
            throw new IllegalArgumentException("A unique stable ONVIF namespace is required");
        this.namespace = namespace;
        this.capacity = validateCapacity(capacity);
        int workers = workerCount(capacity);
        checkFileDescriptorBudget(capacity, workers);
        group = new OnvifServerGroup(0, capacity, workers);
        probes = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(Math.min(MAX_QUEUED_PROBES, 2 * capacity)), task -> {
                var thread = new Thread(task, "paired-onvif-client-probe");
                thread.setDaemon(true);
                return thread;
            });
    }

    public int capacity() { return capacity; }

    public static int validateCapacity(int value) {
        if (value < 1 || value > MAX_PAIRED_CAMERAS)
            throw new IllegalArgumentException("Paired simulator supports 1–" + MAX_PAIRED_CAMERAS + " ONVIF devices");
        return value;
    }

    static int workerCount(int capacity) {
        // Scale only the bounded shared lanes, not the number of device threads. Two
        // coordinator windows may overlap (startup and health), with a 3-second deadline.
        return Math.min(capacity, Math.min(MAX_WORKERS, Math.max(8, (capacity + 7) / 8)));
    }

    static long requiredFreeDescriptors(int capacity, int workers) {
        // One UDP bind/device, both sides of shared SOAP connections, and process headroom.
        return (long) capacity + 2L * workers + FD_RESERVE;
    }

    private static void checkFileDescriptorBudget(int capacity, int workers) {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof UnixOperatingSystemMXBean unix) {
            long max = unix.getMaxFileDescriptorCount();
            long used = unix.getOpenFileDescriptorCount();
            long needed = requiredFreeDescriptors(capacity, workers);
            if (max >= 0 && used >= 0 && max - used < needed)
                throw new IllegalArgumentException("Insufficient free file descriptors for paired ONVIF capacity "
                    + capacity + ": need " + needed + ", available " + (max - used));
        }
    }

    @Override public CompletableFuture<Boolean> start(String deviceId) {
        if (deviceId == null || !deviceId.matches("[A-Za-z0-9_.-]{1,80}"))
            return CompletableFuture.completedFuture(false);
        synchronized (state) {
            if (closed) return CompletableFuture.completedFuture(false);
            var existing = cameras.get(deviceId);
            if (existing != null) return existing.ready.copy();
            if (cameras.size() >= capacity) return CompletableFuture.completedFuture(false);
            var identity = identity(deviceId);
            try {
                var cfg = new OnvifServer.Config(LOOPBACK, 0, 0, main, sub, deviceId,
                    credentials == null ? null : credentials.username(), credentials == null ? null : credentials.password(),
                    false, archive == null ? null : archive.replay(), archive == null ? null : archive.startUtc(),
                    archive == null ? null : archive.endUtc());
                var pending = new Camera(group.start(cfg, identity, ignored -> {}), identity);
                cameras.put(deviceId, pending);
                try {
                    probes.execute(() -> prove(deviceId, pending));
                } catch (RejectedExecutionException ex) {
                    cameras.remove(deviceId).server.close();
                    pending.ready.complete(false);
                }
                return pending.ready.copy();
            } catch (IOException ex) {
                return CompletableFuture.completedFuture(false);
            }
        }
    }

    private OnvifServer.Identity identity(String device) {
        String seed = "voglander-device-simulator:onvif:v1:" + namespace + ":" + device;
        var uuid = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
        return new OnvifServer.Identity(uuid, "VDS-" + uuid.toString());
    }

    private void prove(String deviceId, Camera candidate) {
        boolean ok = false;
        try {
            synchronized (state) {
                if (closed || cameras.get(deviceId) != candidate) return;
            }
            var discovery = new Discovery();
            for (int attempt = 0; attempt < DISCOVERY_ATTEMPTS; attempt++) {
                var replies = discovery.unicast(candidate.endpoint.discovery(), DISCOVERY_TIMEOUT);
                // A cold listener/parser can miss the first bounded window. Retry
                // silence only; do not accept or retry competing/wrong identities.
                if (replies.isEmpty()) continue;
                if (replies.size() == 1 && candidate.endpoint.soap().equals(replies.get(0).deviceService())
                        && ("urn:uuid:" + candidate.identity.endpointId()).equals(replies.get(0).endpointId())) {
                    var info = client.deviceInformation(candidate.endpoint.soap(), credentials);
                    ok = deviceId.equals(info.model()) && candidate.identity.serialNumber().equals(info.serial());
                }
                break;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // No wire evidence, so this camera is not counted online.
        } finally {
            synchronized (state) {
                ok = ok && !closed && cameras.get(deviceId) == candidate;
                if (ok) candidate.verified = true;
                else if (cameras.remove(deviceId, candidate)) candidate.server.close();
            }
            candidate.ready.complete(ok);
        }
    }

    @Override public CompletableFuture<Boolean> tick(String deviceId) {
        return submit(() -> {
            final Camera camera;
            synchronized (state) {
                camera = cameras.get(deviceId);
                if (closed || camera == null || !camera.verified) return false;
            }
            try {
                if (credentials == null) {
                    if (client.deviceUtcTime(camera.endpoint.soap()).isBlank()) return false;
                } else {
                    var info = client.deviceInformation(camera.endpoint.soap(), credentials);
                    if (!deviceId.equals(info.model()) || !camera.identity.serialNumber().equals(info.serial())) return false;
                }
                synchronized (state) {
                    return !closed && cameras.get(deviceId) == camera;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (IOException ex) {
                return false;
            }
        });
    }

    @Override public CompletableFuture<Boolean> stop(String deviceId) {
        Camera removed;
        synchronized (state) {
            if (closed) return CompletableFuture.completedFuture(false);
            removed = cameras.remove(deviceId);
            if (removed != null) removed.server.close();
        }
        if (removed != null) removed.ready.complete(false);
        return CompletableFuture.completedFuture(true);
    }

    public Optional<Endpoint> endpoint(String id) {
        synchronized (state) {
            var camera = cameras.get(id);
            return camera == null || !camera.verified ? Optional.empty() : Optional.of(camera.endpoint);
        }
    }

    @Override public void close() {
        ArrayList<Camera> closing;
        synchronized (state) {
            if (closed) return;
            closed = true;
            closing = new ArrayList<>(cameras.values());
            cameras.clear();
            probes.shutdown();
        }
        group.close();
        closing.forEach(camera -> camera.ready.complete(false));
    }

    private CompletableFuture<Boolean> submit(Supplier<Boolean> task) {
        try {
            return CompletableFuture.supplyAsync(task, probes);
        } catch (RejectedExecutionException ex) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private static URI validateSource(URI uri) {
        if (uri == null || !"rtsp".equals(uri.getScheme()) || !LOOPBACK.equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawPath() == null || uri.getRawPath().length() < 2 || uri.toASCIIString().length() > 1024)
            throw new IllegalArgumentException("Use a literal IPv4 loopback RTSP source with explicit port and path");
        return uri;
    }
}
