package io.github.lunasaw.devicesimulator.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

public final class Coordinator implements AutoCloseable {
    enum State { IDLE, INITIALIZING, READY, RAMPING, STEADY, DRAINING, DESTROYING, DESTROYED, FAILED }
    private static final int WINDOW = 128;
    /** Opt-in env switch. Only the exact value "1" enables the streaming window; default keeps the batched drain. */
    static final String STREAMING_WINDOW_ENV = "DS_COORDINATOR_STREAMING_WINDOW";
    private final boolean streamingWindow;
    private static final long TICK_PERIOD_NS = TimeUnit.SECONDS.toNanos(5);
    private final int maxDevices;
    private final ProtocolEngine gbEngine, onvifEngine;
    private final Path fence, directory;
    private final ExecutorService flow = Executors.newSingleThreadExecutor();
    private final ExecutorService pulse = Executors.newSingleThreadExecutor();
    private State state = State.IDLE;
    private Run run;
    private String globalError = "";
    private boolean closed;

    public record Dependency(String kind, String state, String code) {}
    public record Snapshot(String state, String runId, int gb, int onvif, int initialized,
                           int registered, int observed, int failed, int released, int allocated,
                           int inFlight, int remoteUnconfirmed, long elapsedMs, String error,
                           String localCleanup, String remoteCleanup, String verdict,
                           List<Dependency> dependencies) {}

    static final class Device {
        final String id;
        final ProtocolEngine engine;
        volatile boolean attempted, online;
        volatile long lastSeenNs;
        Device(String id, ProtocolEngine engine) { this.id=id; this.engine=engine; }
    }

    static final class Run {
        final String id = UUID.randomUUID().toString();
        final int gb, onvif, rate, seconds;
        final long created = System.nanoTime();
        final AtomicInteger initialized=new AtomicInteger(), registered=new AtomicInteger(), failed=new AtomicInteger(),
            released=new AtomicInteger(), uncertain=new AtomicInteger(), inFlight=new AtomicInteger();
        final AtomicReference<String> error=new AtomicReference<>("");
        volatile boolean stop, fenced, steadyComplete, localClean;
        volatile boolean streamingWindow;
        volatile List<Device> devices = List.of();
        Run(int gb, int onvif, int rate, int seconds) { this.gb=gb; this.onvif=onvif; this.rate=rate; this.seconds=seconds; }
    }

    public Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif) { this(max, gb, onvif, null); }
    public Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif, Path fence) {
        this(max, gb, onvif, fence, streamingWindowFlag(System.getenv(STREAMING_WINDOW_ENV)));
    }
    static boolean streamingWindowFlag(String value) { return "1".equals(value); }
    Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif, Path fence, boolean streamingWindow) {
        this.streamingWindow=streamingWindow;
        if (max < 1 || max > 1_000_000) throw new IllegalArgumentException("invalid fleet cap");
        this.maxDevices=max; gbEngine=gb; onvifEngine=onvif; this.fence=fence;
        this.directory=fence==null?null:fence.toAbsolutePath().getParent();
        if (fence!=null && (Files.exists(fence) || !Files.isDirectory(directory))) {
            globalError="PERSISTED_RUN_RECONCILIATION_REQUIRED";
            state=State.FAILED;
        }
    }

    public synchronized boolean permitsNativeRun() {
        return !closed && (state==State.IDLE || state==State.DESTROYED)
            && (run==null || run.uncertain.get()==0);
    }

    public synchronized boolean initialize(int gb, int onvif, int rate, int seconds) {
        long total=(long)gb+onvif;
        if (gb<0 || onvif<0 || total<=0 || total>maxDevices || rate<1 || rate>1000 || seconds<1 || seconds>7200)
            throw new IllegalArgumentException("CAPACITY_OR_SCENARIO_INVALID");
        if ((fence!=null && Files.exists(fence)) || closed || !(state==State.IDLE || state==State.DESTROYED) || (run!=null && run.uncertain.get()!=0)) return false;
        var r=new Run(gb,onvif,rate,seconds);
        r.streamingWindow=streamingWindow;
        run=r; state=State.INITIALIZING;
        flow.execute(() -> {
            var devices=new ArrayList<Device>(gb+onvif);
            for (int i=1; i<=gb && !r.stop; i++) devices.add(new Device(deviceId("3402000000132",i),gbEngine));
            for (int i=1; i<=onvif && !r.stop; i++) devices.add(new Device(deviceId("3402000000131",i),onvifEngine));
            r.devices=List.copyOf(devices); r.initialized.set(devices.size());
            boolean cancelled;
            synchronized (this) { cancelled=r.stop; if (!cancelled) state=State.READY; }
            if (cancelled) finish(r);
        });
        return true;
    }

    private static String deviceId(String prefix,int i) {
        var s=Integer.toString(i);
        return prefix+"0".repeat(7-s.length())+s;
    }

    public synchronized boolean start() {
        if (closed || state!=State.READY) return false;
        var r=run;
        if ((r.gb>0 && gbEngine==null) || (r.onvif>0 && onvifEngine==null)) {
            r.error.set("PROTOCOL_ADAPTER_UNAVAILABLE");
            return false;
        }
        try { reserve(r); }
        catch (IOException failure) { r.error.set("RUN_FENCE_WRITE_FAILED"); return false; }
        r.error.set(""); state=State.RAMPING;
        flow.execute(() -> execute(r));
        return true;
    }

    private void reserve(Run r) throws IOException {
        if (fence==null) return;
        boolean created=false;
        try (var handle=FileChannel.open(fence,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            created=true;
            var bytes=java.nio.charset.StandardCharsets.UTF_8.encode(r.id+" "+r.gb+" "+r.onvif+"\n");
            while (bytes.hasRemaining()) handle.write(bytes);
            handle.force(true);
        } catch (IOException failed) {
            // If creation itself is uncertain leave the store fenced; never start traffic.
            if (created) r.error.set("RUN_FENCE_WRITE_UNCERTAIN");
            throw failed;
        }
        r.fenced=true;
    }

    public synchronized boolean stop() {
        if (run==null) return false;
        var r=run;
        switch (state) {
            case INITIALIZING,RAMPING,STEADY -> { r.stop=true; state=State.DRAINING; return true; }
            case READY -> { r.stop=true; state=State.DRAINING; flow.execute(() -> finish(r)); return true; }
            case DRAINING, DESTROYING, DESTROYED -> { return true; }
            default -> { return false; }
        }
    }

    private void execute(Run r) {
        var pulses = CompletableFuture.runAsync(() -> maintain(r),pulse);
        try {
            operations(r,r.devices,r.rate,false,d -> {
                d.attempted=true;
                return d.engine.start(d.id).thenCompose(ok -> {
                    if (!Boolean.TRUE.equals(ok)) return CompletableFuture.completedFuture(false);
                    r.registered.incrementAndGet();
                    return r.stop ? CompletableFuture.completedFuture(false) : d.engine.tick(d.id);
                });
            },(d,ok) -> {
                if (ok) { d.lastSeenNs=System.nanoTime(); d.online=true; }
                else { r.failed.incrementAndGet(); r.error.compareAndSet("","REGISTRATION_FAILED"); }
            });
            if (r.stop || r.failed.get()!=0) return;
            synchronized(this) { if (!r.stop) state=State.STEADY; }
            var end=System.nanoTime()+TimeUnit.SECONDS.toNanos(r.seconds);
            waitUntil(r,end,false);
            r.steadyComplete=!r.stop && r.failed.get()==0;
        } catch (RuntimeException failure) {
            r.error.compareAndSet("","INTERNAL_RUN_FAILURE");
        } finally {
            r.stop=true;
            try { pulses.join(); }
            catch(RuntimeException error) { r.error.compareAndSet("","PULSE_WORKER_FAILED"); }
            finally { finish(r); }
        }
    }

    private void maintain(Run r) {
        try {
            while(!r.stop) {
                long now=System.nanoTime();
                var due=new ArrayList<Device>();
                for(var d:r.devices) {
                    if(d.online && now-d.lastSeenNs>=TICK_PERIOD_NS) {
                        due.add(d);
                        if(due.size()==4000) break;
                    }
                }
                operations(r,due,6000,false,d -> d.engine.tick(d.id),(d,ok) -> {
                    if (ok) d.lastSeenNs=System.nanoTime();
                    else {
                        d.online=false;
                        r.failed.incrementAndGet();
                        r.error.compareAndSet("","KEEPALIVE_FAILED");
                        r.stop=true;
                    }
                });
                waitUntil(r,now+TimeUnit.MILLISECONDS.toNanos(100),false);
            }
        } catch(RuntimeException e) {
            r.error.compareAndSet("","PULSE_WORKER_FAILED");
            r.stop=true;
            throw e;
        }
    }

    @FunctionalInterface private interface Result { void accept(Device d,boolean success); }
    private static void operations(Run r,List<Device> batch,int rate,boolean cleanup,
                                   Function<Device,CompletableFuture<Boolean>> action,Result result) {
        if (r.streamingWindow) { streamingOperations(r,batch,rate,cleanup,action,result); return; }
        long at=System.nanoTime();
        var pending=new ArrayList<CompletableFuture<?>>(WINDOW);
        int i=0;
        for (var d:batch) {
            if (!cleanup && r.stop) break;
            waitUntil(r,at+TimeUnit.SECONDS.toNanos(i++)/rate,cleanup);
            if (!cleanup && r.stop) break;
            r.inFlight.incrementAndGet();
            CompletableFuture<Boolean> f;
            try { f=action.apply(d); }
            catch(LinkageError ex) { r.error.compareAndSet("","PROTOCOL_DEPENDENCY_UNAVAILABLE"); f=CompletableFuture.completedFuture(false); }
            catch(RuntimeException ex) { f=CompletableFuture.completedFuture(false); }
            pending.add(f.orTimeout(3,TimeUnit.SECONDS).handle((ok,failure) -> {
                try { result.accept(d, failure==null && Boolean.TRUE.equals(ok)); }
                finally { r.inFlight.decrementAndGet(); }
                return null;
            }));
            if(pending.size()>=WINDOW) drain(pending);
        }
        drain(pending);
    }

    /**
     * Opt-in variant: at most WINDOW operations in flight, but a slow response only holds its own slot
     * instead of stalling the whole batch every WINDOW sends. Waits for all slots at the phase boundary.
     */
    private static void streamingOperations(Run r,List<Device> batch,int rate,boolean cleanup,
                                            Function<Device,CompletableFuture<Boolean>> action,Result result) {
        long at=System.nanoTime();
        var slots=new java.util.concurrent.Semaphore(WINDOW);
        int i=0;
        try {
            for (var d:batch) {
                if (!cleanup && r.stop) break;
                waitUntil(r,at+TimeUnit.SECONDS.toNanos(i++)/rate,cleanup);
                if (!cleanup && r.stop) break;
                slots.acquireUninterruptibly();
                if (!cleanup && r.stop) { slots.release(); break; }
                r.inFlight.incrementAndGet();
                CompletableFuture<Boolean> f;
                try { f=action.apply(d); }
                catch(LinkageError ex) { r.error.compareAndSet("","PROTOCOL_DEPENDENCY_UNAVAILABLE"); f=CompletableFuture.completedFuture(false); }
                catch(RuntimeException ex) { f=CompletableFuture.completedFuture(false); }
                f.orTimeout(3,TimeUnit.SECONDS).whenComplete((ok,failure) -> {
                    try { result.accept(d, failure==null && Boolean.TRUE.equals(ok)); }
                    finally { r.inFlight.decrementAndGet(); slots.release(); }
                });
            }
        } finally {
            slots.acquireUninterruptibly(WINDOW);
        }
    }

    private static void drain(List<CompletableFuture<?>> refs) {
        for(var f:refs) f.join();
        refs.clear();
    }
    private static void waitUntil(Run r,long until,boolean cleanup) {
        long remaining;
        while ((cleanup || !r.stop) && (remaining=until-System.nanoTime())>0)
            LockSupport.parkNanos(Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(20)));
    }

    private void finish(Run r) {
        synchronized(this) { state=State.DESTROYING; }
        try {
            operations(r,r.devices.stream().filter(d->d.attempted).toList(),r.rate,true,
                d -> d.engine.stop(d.id),(d,ok)->{
                    d.online=false;
                    if(!ok) r.uncertain.incrementAndGet();
                });
        } catch(RuntimeException cleanupFailure) {
            r.uncertain.set((int)r.devices.stream().filter(d->d.attempted).count());
        } finally {
            r.released.set(r.devices.size()); r.devices=List.of(); r.localClean=true;
            if(r.uncertain.get()!=0) r.error.compareAndSet("","REMOTE_CLEANUP_UNCONFIRMED");
            if(r.fenced && r.uncertain.get()==0) {
                try { Files.delete(fence); r.fenced=false; }
                catch(IOException e) { r.error.compareAndSet("","RUN_FENCE_DELETE_FAILED"); }
            }
            synchronized(this) { state=State.DESTROYED; }
        }
    }

    public synchronized Snapshot snapshot() {
        var r=run;
        if(r==null) return new Snapshot(state.name(),"",0,0,0,0,0,0,0,0,0,0,0,globalError,"NOT_STARTED",
            globalError.isEmpty()?"NOT_STARTED":"UNKNOWN","UNVERIFIED",List.of());
        long now=System.nanoTime();
        int observed=(int)r.devices.stream().filter(d->d.online && now-d.lastSeenNs<=TimeUnit.SECONDS.toNanos(15)).count();
        String error=r.error.get();
        var deps=new ArrayList<Dependency>();
        if(r.gb>0) deps.add(new Dependency("GB28181",gbEngine==null?"UNAVAILABLE":"CONFIGURED",gbEngine==null?"ADAPTER_UNAVAILABLE":""));
        if(r.onvif>0) deps.add(new Dependency("ONVIF",onvifEngine==null?"UNAVAILABLE":"CONFIGURED",onvifEngine==null?"ADAPTER_UNAVAILABLE":""));
        return new Snapshot(state.name(),r.id,r.gb,r.onvif,r.initialized.get(),r.registered.get(),observed,
            r.failed.get(),r.released.get(),r.devices.size(),r.inFlight.get(),r.uncertain.get(),
            TimeUnit.NANOSECONDS.toMillis(now-r.created),error,r.localClean?"COMPLETE":"PENDING",
            r.uncertain.get()>0?"UNKNOWN":r.localClean?"NO_PENDING_ACK":"PENDING",
            !error.isEmpty()?"FAILED":r.steadyComplete&&r.localClean?"UNVERIFIED":"INCOMPLETE",List.copyOf(deps));
    }

    @Override public void close() {
        synchronized(this) { if(closed)return; stop(); closed=true; }
        flow.shutdown();
        pulse.shutdown();
        try { if (!flow.awaitTermination(120,TimeUnit.SECONDS)) { flow.shutdownNow(); pulse.shutdownNow(); } }
        catch(InterruptedException e) { Thread.currentThread().interrupt(); flow.shutdownNow(); pulse.shutdownNow(); }
        if(gbEngine!=null) gbEngine.close();
        if(onvifEngine!=null) onvifEngine.close();
    }
}
