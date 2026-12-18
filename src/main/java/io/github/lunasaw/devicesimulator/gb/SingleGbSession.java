package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.gb.media.LabLiveDispatcher;
import io.github.lunasaw.devicesimulator.gb.media.LocalPsFixtureProvider;
import java.io.IOException;
import java.time.Clock;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * One operator-controlled registration. Serialize all SIP operations, including shutdown,
 * so an in-flight Keepalive cannot cause the device's exclusive unregister to be skipped.
 * The engine bounds each transaction and handles replies on separate threads.
 */
final class SingleGbSession implements AutoCloseable {
    private static final long HEARTBEAT_NS = TimeUnit.SECONDS.toNanos(10);
    private final GbEngine engine;
    private final LocalPsFixtureProvider fixture;
    final String device;
    final SingleGbMonitor monitor = new SingleGbMonitor();
    final GbEngine.Upstream upstream;
    private volatile long onlineSince, reconnects;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task, "gb-single-maintenance");
        thread.setDaemon(true);
        return thread;
    });
    private ScheduledFuture<?> scheduled;
    private long generation, heartbeatAt;
    private int retrySeconds = 1;
    private volatile String state = "unregistered";
    private boolean closed;

    static SingleGbSession open(SingleGbMain.Options options, ManagedSipBundle config) throws IOException {
        var receiver = options.receiver();
        if (config != null) {
            receiver.excluding(config.commandPort());
            if (config.commandPort() == options.sourcePort())
                throw new IllegalArgumentException("SIP command and RTP sender ports must be distinct");
        }
        // A private routed lab can only use SIP. Media is restricted to literal loopback.
        LocalPsFixtureProvider fixture = null;
        try {
            if (config == null || "127.0.0.1".equals(config.host())) {
                fixture = LocalPsFixtureProvider.prepare(receiver, options.sourcePort());
            }
            var media = fixture == null ? null : new LabLiveDispatcher.Configuration(receiver, options.sourcePort(), fixture);
            var engine = config == null ? new GbEngine("127.0.0.1", options.sipPort(), media)
                    : new GbEngine(config.host(), config.port(), config.serverId(),
                        id -> id.equals(config.deviceId()) ? config.password() : null, true, media, config.commandPort());
            return new SingleGbSession(options.deviceId(), engine, fixture);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted preparing synthetic media", e);
        } catch (RuntimeException e) {
            if (fixture != null) fixture.close();
            throw e;
        }
    }

    private SingleGbSession(String device, GbEngine engine, LocalPsFixtureProvider fixture) {
        this.device = device;
        this.engine = engine;
        upstream = engine.observe(device,monitor);
        this.fixture = fixture;
        timer.setRemoveOnCancelPolicy(true);
    }

    String registration() {
        if (engine.registered(device)) return "registered";
        String current = state;
        return "registered".equals(current) ? "reconnecting" : current;
    }

    int sipPort() { return engine.sipPort(); }

    String media() {
        if (fixture == null) return "disabled";
        if (!engine.registered(device)) return "offline";
        return engine.playing() ? "playing" : "ready";
    }

    long onlineMs() {
        long since = onlineSince;
        return since != 0 && engine.registered(device) ? SingleGbMonitor.elapsed(since) : 0;
    }

    long reconnects() { return reconnects; }

    LocalPsFixtureProvider.StreamStats stream() {
        return fixture != null && engine.playing() ? fixture.stats() : new LocalPsFixtureProvider.StreamStats(0,0,0);
    }

    byte[] preview() {
        return "playing".equals(media()) ? fixture.previewMp4() : new byte[0];
    }

    synchronized GbEngine.Outcome register(boolean automatic) {
        if (closed) return new GbEngine.Outcome("local_error", null);
        boolean wasOnline = engine.registered(device);
        if (automatic && !wasOnline && "reconnecting".equals(registration())) reconnects++;
        boolean retry = automatic || wasOnline || "reconnecting".equals(registration());
        cancelTimer();
        if (!wasOnline) state = retry ? "reconnecting" : "unconfirmed";
        var result = engine.manualRegister(device).join();
        if (result.accepted()) {
            if (!wasOnline) {
                onlineSince = System.nanoTime();
                heartbeatAt = onlineSince + HEARTBEAT_NS;
                System.out.println("Registered " + device);
            }
            state = "registered";
            retrySeconds = 1;
            scheduleMaintenance();
        } else if (result.authenticationRejected()) {
            // Digest challenges were handled inside GbEngine. Do not retry rejected credentials.
            engine.disconnect(device);
            state = "rejected";
            System.err.println("Registration rejected for " + device + " (SIP " + result.sipStatus() + ")");
        } else if (retry) {
            reconnect();
        }
        return result;
    }

    private void reconnect() {
        engine.disconnect(device);
        state = "reconnecting";
        System.err.println("Waiting to reconnect " + device + " in " + retrySeconds + "s");
        schedule(TimeUnit.SECONDS.toNanos(retrySeconds));
        retrySeconds = Math.min(30, retrySeconds * 2);
    }

    private void scheduleMaintenance() {
        schedule(Math.min(heartbeatAt - System.nanoTime(), engine.untilRenewalNanos(device)));
    }

    private void schedule(long delayNanos) {
        long expected = ++generation;
        scheduled = timer.schedule(() -> maintain(expected), delayNanos, TimeUnit.NANOSECONDS);
    }

    private synchronized void maintain(long expected) {
        if (closed || expected != generation) return;
        if (!engine.registered(device) || engine.untilRenewalNanos(device) <= 0) {
            register(true);
        } else if (engine.tick(device, false).join()) {
            heartbeatAt = System.nanoTime() + HEARTBEAT_NS;
            scheduleMaintenance();
        } else {
            reconnect();
        }
    }

    synchronized GbEngine.Outcome position(Clock clock) {
        return engine.reportSyntheticPosition(device, clock).join();
    }

    private void cancelTimer() {
        // A task already waiting on this session's monitor cannot be cancelled by its future.
        generation++;
        if (scheduled != null) scheduled.cancel(false);
    }

    synchronized GbEngine.Outcome unregister() {
        cancelTimer();
        retrySeconds = 1;
        state = "unconfirmed";
        var result = engine.manualUnregister(device).join();
        if (result.accepted() || "not_registered".equals(result.result())) state = "unregistered";
        return result;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        try {
            if (!"unregistered".equals(state)) {
                if (unregister().accepted()) System.out.println("Unregistered " + device);
                else System.err.println("Lab peer did not confirm unregistration");
            }
        } finally {
            engine.close();
            if (fixture != null) fixture.close();
        }
    }
}
