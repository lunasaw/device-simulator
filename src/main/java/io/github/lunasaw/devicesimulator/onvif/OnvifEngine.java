package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.OnvifServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Explicit unicast-only ONVIF lab, backed by the Onvif-Proxy device server. */
public final class OnvifEngine implements ProtocolEngine {
    private static final String BIND = "127.0.0.1";
    private static final int MAX_DEVICE_LIMIT = 32;
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofMillis(500);

    public record Endpoint(URI soap, InetSocketAddress discovery) {}
    private static final class Camera {
        private final OnvifServer server;
        private final Endpoint endpoint;
        private final CompletableFuture<Boolean> ready = new CompletableFuture<>();
        private boolean verified;

        private Camera(OnvifServer server) {
            this.server = server;
            endpoint = new Endpoint(server.endpoint(), new InetSocketAddress(BIND, server.discoveryPort()));
        }
    }
    private final URI mainRtsp;
    private final URI subRtsp;
    private final int capacity;
    private final int firstListener;
    private final OnvifClient client = new OnvifClient(Duration.ofSeconds(2));
    private final Map<String, Camera> cameras = new HashMap<>();
    private final Object state = new Object();
    private final ThreadPoolExecutor probes;
    private boolean closed;

    public OnvifEngine(URI mainRtsp, URI subRtsp) {
        this(mainRtsp, subRtsp, 16);
    }

    public OnvifEngine(URI mainRtsp, URI subRtsp, int maxDevices) {
        this(mainRtsp, subRtsp, maxDevices, 0);
    }

    /** Optional consecutive SOAP/discovery pairs for the port-bounded local baseline. */
    public OnvifEngine(URI mainRtsp, URI subRtsp, int maxDevices, int firstListener) {
        this.mainRtsp = loopbackSource(mainRtsp);
        this.subRtsp = loopbackSource(subRtsp);
        if (maxDevices < 1 || maxDevices > MAX_DEVICE_LIMIT) {
            throw new IllegalArgumentException("ONVIF lab capacity must be 1–" + MAX_DEVICE_LIMIT);
        }
        if (firstListener != 0 && (firstListener < 1024 || firstListener > 65536 - maxDevices * 2)) {
            throw new IllegalArgumentException("Invalid ONVIF baseline listener range");
        }
        this.firstListener = firstListener;
        capacity = maxDevices;
        int concurrentPolls = Math.min(capacity, 4);
        probes = new ThreadPoolExecutor(concurrentPolls, concurrentPolls, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(capacity * 2), task -> {
                Thread thread = new Thread(task, "device-simulator-onvif-probe");
                thread.setDaemon(true);
                return thread;
            });
    }

    @Override public CompletableFuture<Boolean> start(String deviceId) {
        if (deviceId == null || !deviceId.matches("[A-Za-z0-9_.-]{1,80}")) {
            return CompletableFuture.completedFuture(false);
        }
        final Camera pending;
        synchronized (state) {
            if (closed) return CompletableFuture.completedFuture(false);
            Camera existing = cameras.get(deviceId);
            if (existing != null) return existing.ready.copy();
            if (cameras.size() >= capacity) return CompletableFuture.completedFuture(false);
            try {
                int soap = firstListener;
                if (soap != 0) {
                    var used = cameras.values().stream().map(c -> c.endpoint.soap().getPort()).toList();
                    while (used.contains(soap)) soap += 2;
                }
                var config = new OnvifServer.Config(BIND, soap, soap == 0 ? 0 : soap + 1, mainRtsp, subRtsp, deviceId, null, null, false);
                pending = new Camera(OnvifServer.start(config, ignored -> {}));
                cameras.put(deviceId, pending);
                probes.execute(() -> {
                    boolean accepted = false;
                    try {
                        accepted = proveStart(deviceId, pending);
                    } finally {
                        synchronized (state) {
                            if (!accepted || closed || cameras.get(deviceId) != pending) {
                                if (cameras.remove(deviceId, pending)) pending.server.close();
                                accepted = false;
                            } else {
                                pending.verified = true;
                            }
                        }
                        pending.ready.complete(accepted);
                    }
                });
            } catch (IOException ex) {
                return CompletableFuture.completedFuture(false);
            } catch (RejectedExecutionException ex) {
                Camera rejected = cameras.remove(deviceId);
                if (rejected != null) rejected.server.close();
                return CompletableFuture.completedFuture(false);
            }
        }
        return pending.ready.copy();
    }

    private boolean proveStart(String id, Camera pending) {
        synchronized (state) {
            if (closed || cameras.get(id) != pending) return false;
        }
        try {
            var replies = new Discovery().unicast(pending.endpoint.discovery(), DISCOVERY_TIMEOUT);
            if (replies.size() != 1 || !pending.endpoint.soap().equals(replies.get(0).deviceService())
                    || !replies.get(0).endpointId().startsWith("urn:uuid:")) return false;
            var info = client.deviceInformation(pending.endpoint.soap(), null);
            return id.equals(info.model()) && !info.serial().isBlank();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException ex) {
            return false;
        }
    }

    /** ONVIF does not register or send a SIP-style heartbeat; this polls its SOAP clock. */
    @Override public CompletableFuture<Boolean> tick(String deviceId) {
        return submit(() -> {
            Camera camera;
            synchronized (state) {
                camera = cameras.get(deviceId);
                if (closed || camera == null || !camera.verified) return false;
            }
            try {
                if (client.deviceUtcTime(camera.endpoint.soap()).isBlank()) return false;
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
        synchronized (state) {
            Camera camera = cameras.remove(deviceId);
            if (camera != null) camera.server.close();
            return CompletableFuture.completedFuture(!closed);
        }
    }

    public Optional<Endpoint> endpoint(String deviceId) {
        synchronized (state) {
            Camera camera = cameras.get(deviceId);
            return camera == null || !camera.verified ? Optional.empty() : Optional.of(camera.endpoint);
        }
    }

    @Override public void close() {
        synchronized (state) {
            if (closed) return;
            closed = true;
            cameras.values().forEach(camera -> camera.server.close());
            cameras.clear();
            // Queued jobs observe closed and resolve false rather than abandoning their futures.
            probes.shutdown();
        }
    }

    private CompletableFuture<Boolean> submit(Supplier<Boolean> operation) {
        try {
            return CompletableFuture.supplyAsync(operation, probes);
        } catch (RejectedExecutionException ex) {
            return CompletableFuture.completedFuture(false);
        }
    }

    private static URI loopbackSource(URI uri) {
        if (uri == null || !"rtsp".equals(uri.getScheme()) || !BIND.equals(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getRawPath() == null
                || uri.getRawPath().length() < 2 || uri.toASCIIString().length() > 1024) {
            throw new IllegalArgumentException("Use an explicit loopback RTSP source and port");
        }
        return uri;
    }
}
