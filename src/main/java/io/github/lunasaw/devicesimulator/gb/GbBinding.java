package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.Binding;
import io.github.lunasaw.devicesimulator.core.DevicePort;

import java.util.Properties;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One physical camera's GB binding. Registration, renewal and logout have a single writer. */
public final class GbBinding implements Binding {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DevicePort device;
    private final String id;
    private final GbSettings policy;
    private final GbPlan plan;
    private final SingleGbMonitor monitor = new SingleGbMonitor();
    private final java.util.function.Function<GbSettings,GbEngine> engines;
    private final ScheduledThreadPoolExecutor loop;

    private static ScheduledThreadPoolExecutor newLoop() {
        return new ScheduledThreadPoolExecutor(1,r -> {
            Thread t = new Thread(r,"gb-maintenance");
            t.setDaemon(true);
            return t;
        });
    }
    private final AtomicBoolean closing = new AtomicBoolean();
    private volatile GbEngine engine;
    private volatile GbService service;
    private volatile String state = "registering";
    private volatile long onlineSince, heartbeatAt, nextHeartbeat, reconnects, failures;
    private volatile int expiration, interval, threshold;
    private volatile Long rtt;
    private volatile boolean paused, wanted = true, unconfirmed;
    private int missed, retry = 1;
    private long nextAttempt;
    private volatile boolean attempted;

    /** Only non-secret routing fields are imported. The existing credential stays in the mounted file. */
    public static void importManaged(Properties config,String alias) {
        String prefix="gb."+alias+".";
        ManagedSipBundle bundle=ManagedSipBundle.read(java.nio.file.Path.of(config.getProperty(prefix+"managedFile")));
        for (var pair:java.util.Map.of("host",bundle.host(),"port",Integer.toString(bundle.port()),
                "commandPort",Integer.toString(bundle.commandPort()),"serverId",bundle.serverId(),
                "managedDeviceId",bundle.deviceId()).entrySet()) {
            String previous=(String)config.putIfAbsent(prefix+pair.getKey(),pair.getValue());
            if(previous!=null && !previous.equals(pair.getValue())) throw new IllegalArgumentException("managed binding conflict");
        }
    }

    public static void validate(Properties config,String target) { new GbSettings(config,target); }

    GbBinding(DevicePort device,Properties config,String target,GbPlan shared) {
        this(device,config,target,shared,newLoop(),GbEngine::new);
    }

    GbBinding(DevicePort device,Properties config,String target,GbPlan shared,ScheduledThreadPoolExecutor loop,
              java.util.function.Function<GbSettings,GbEngine> engines) {
        this.loop = loop;
        this.engines = engines;
        this.device = device;
        policy = new GbSettings(config,target);
        plan = shared==null?new GbPlan(device,policy.zone):shared;
        ObjectNode snapshot = device.snapshot();
        id = snapshot.path("gbId").asText();
        if (!id.matches("[0-9]{20}") || id.equals(policy.serverId))
            throw new IllegalArgumentException("Invalid GB device identity");
        parameters(snapshot);
        if(shared==null) {
            plan.restore(snapshot);
            loop.scheduleWithFixedDelay(plan::advance,500,500,TimeUnit.MILLISECONDS);
        }
        loop.setRemoveOnCancelPolicy(true);
        loop.scheduleWithFixedDelay(this::maintain,0,200,TimeUnit.MILLISECONDS);
    }

    GbPlan plan() { return plan; }

    private void parameters(ObjectNode snapshot) {
        expiration = snapshot.path("expiration").asInt(3600);
        interval = snapshot.path("heartbeatInterval").asInt(10);
        threshold = snapshot.path("heartbeatCount").asInt(3);
    }

    @Override public synchronized void register() {
        if (closing.get()) throw new IllegalStateException("GB closed");
        if (!wanted || "rejected".equals(state)) {
            wanted = true;
            state = "registering";
            loop.execute(() -> { nextAttempt = 0; retry = 1; });
        }
    }

    @Override public synchronized void unregister() {
        if (!wanted || closing.get()) return;
        wanted = false;
        GbService current=service;
        if (current!=null) current.retire();
        state = "unregistering";
        loop.execute(() -> logout(false));
    }

    @Override public void pauseHeartbeat(boolean paused) {
        this.paused = paused;
        if (!paused) nextHeartbeat = System.nanoTime();
    }

    @Override public void changed(String kind,String channelId) {
        if (closing.get()) return;
        if ("basic".equals(kind)) {
            parameters(device.snapshot());
            nextHeartbeat = System.nanoTime() + TimeUnit.SECONDS.toNanos(interval);
        }
        if (policy.history != null && kind.startsWith("alarm:"))
            policy.history.append(device.snapshot(),channelId,kind);
        GbService current = service;
        if (current != null) current.changed(kind,channelId);
    }

    private void maintain() {
        if (closing.get() || !wanted || "rejected".equals(state) || System.nanoTime()<nextAttempt) return;
        try {
            if (engine == null || engine.disconnected()) {
                release();
                var next = engines.apply(policy);
                if (closing.get() || !wanted) { next.close(); return; }
                engine = next;
                next.observe(id,monitor);
                if (policy.inRange(next.sipPort())) throw new IllegalStateException("GB port conflict");
                service = new GbService(device,policy,next,monitor,id,plan);
                next.route(service);
            }
            boolean online = engine.registered(id);
            if (!online || engine.untilRenewalNanos(id)<=0) {
                if (!online) {
                    service.withdraw();
                    if (attempted) reconnects++;
                }
                if (closing.get() || !wanted) return;
                attempted = true;
                var result = engine.manualRegister(id,expiration).join();
                if (!result.accepted()) {
                    failures++;
                    boolean terminal = result.authenticationRejected() || result.sipStatus()!=null
                            && result.sipStatus()>=400 && result.sipStatus()<500 && result.sipStatus()!=408;
                    if (terminal && !online) attempted = false;
                    lost(terminal);
                    return;
                }
                if (!wanted || closing.get()) return;
                if (!online) {
                    onlineSince = System.nanoTime();
                    missed = 0;
                    heartbeatAt = 0;
                    rtt = null;
                    nextHeartbeat = onlineSince + TimeUnit.SECONDS.toNanos(interval);
                }
                unconfirmed = false;
                state = "registered";
                retry = 1;
            }
            if (wanted && !paused && System.nanoTime()>=nextHeartbeat) {
                long start = System.nanoTime();
                boolean success = engine.tick(id,false).join();
                nextHeartbeat = System.nanoTime() + TimeUnit.SECONDS.toNanos(interval);
                if (success) {
                    missed = 0;
                    heartbeatAt = System.nanoTime();
                    rtt = SingleGbMonitor.elapsed(start);
                } else if (++missed >= threshold || !engine.registered(id)) lost(false);
            }
        } catch (RuntimeException failure) {
            failures++;
            lost(false);
            release();
        }
    }

    private void lost(boolean terminal) {
        if (engine != null) engine.disconnect(id);
        if (service != null) service.withdraw();
        if (!wanted || closing.get()) return;
        state = terminal ? "rejected" : "reconnecting";
        nextAttempt = System.nanoTime()+TimeUnit.SECONDS.toNanos(policy.version()==null ? retry : 60);
        retry = Math.min(30,retry*2);
    }

    private void logout(boolean loss) {
        if (service != null) service.withdraw();
        try {
            if (attempted) {
                unconfirmed=true;
                if (!loss && engine!=null && !engine.disconnected()) unconfirmed=!engine.manualUnregister(id).join().accepted();
            }
        } finally {
            attempted = false;
            release();
            state = wanted ? "registering" : unconfirmed ? "unconfirmed" : "unregistered";
        }
    }

    private void release() {
        GbService retired = service;
        service = null;
        if (retired != null) retired.close();
        GbEngine old = engine;
        engine = null;
        if (old != null) old.close();
    }

    @Override public ObjectNode snapshot() {
        var out = JSON.createObjectNode();
        var current = engine;
        var route = service;
        boolean online = wanted && current != null && current.registered(id);
        long recent = heartbeatAt;
        out.put("planFailures",plan.failures).put("state",state).put("registered",online).put("transport",policy.transport).put("profile",policy.profile)
            .put("heartbeatFresh",online && recent!=0 && SingleGbMonitor.elapsed(recent) <= interval * 1500L)
            .put("heartbeatPaused",paused).put("onlineMs",online && onlineSince!=0 ? SingleGbMonitor.elapsed(onlineSince) : 0)
            .put("heartbeatRttMs",rtt).put("reconnects",reconnects).put("registrationFailures",failures)
            .put("remoteUnconfirmed",unconfirmed ? 1 : 0).put("subscriptions",0).put("inFlight",0);
        if (current != null) {
            out.put("sipPort",current.sipPort()).put("challengeVersion",current.challengeVersion)
               .put("responseVersion",current.responseVersion).put("inFlight",current.pendingCount());
            out.set("diagnostics",JSON.valueToTree(current.diagnostics()));
        }
        out.put("alarmHistoryEnabled",policy.history!=null);
        if (policy.history!=null) policy.history.metrics(out);
        if (route != null) route.metrics(out);
        monitor.counters(out);
        out.set("signals",JSON.valueToTree(monitor.events()));
        out.set("heartbeats",JSON.valueToTree(monitor.heartbeats()));
        return out;
    }

    @Override public void powerLoss() { stop(true); }
    @Override public void close() { stop(false); }

    private synchronized void stop(boolean loss) {
        if (!closing.compareAndSet(false,true)) return;
        wanted = false;
        GbService route=service;
        if (route!=null) route.retire();
        GbEngine current=engine;
        if (loss && current!=null) current.close();
        loop.execute(() -> logout(loss));
        loop.shutdown();
        try {
            if (loop.awaitTermination(loss ? 2 : 11,TimeUnit.SECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        loop.shutdownNow();
        unconfirmed = attempted || unconfirmed;
        release();
    }
}
