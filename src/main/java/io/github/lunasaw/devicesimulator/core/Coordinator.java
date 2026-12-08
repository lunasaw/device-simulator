package io.github.lunasaw.devicesimulator.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

public final class Coordinator implements AutoCloseable {
    enum State { IDLE, INITIALIZING, READY, RAMPING, STEADY, DRAINING, DESTROYING, DESTROYED, FAILED }
    enum PerturbStage { DISABLED, PENDING_BASELINE, AWAITING, REQUESTED, UNREGISTERING, OFFLINE_HOLD, REJOINING,
        COMPLETE, INCOMPLETE, ABORTED, NOT_RUN }
    private static final int WINDOW = 128;
    private static final int MAX_PERTURB_COUNT = 100;
    private static final long TICK_PERIOD_NS = TimeUnit.SECONDS.toNanos(5);
    private final int maxDevices;
    private final ProtocolEngine gbEngine, onvifEngine;
    private final Path fence, directory;
    private final Duration perturbHold;
    private final Object pulseBoundary = new Object();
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
                           List<Dependency> dependencies, boolean cleanSteadyComplete, Perturbation perturbation) {}
    public record Perturbation(String stage, int requested, List<String> ids, int unregistered,
                               int rejoined, int failed, long offlineAtElapsedMs, long rejoinedAtElapsedMs) {}

    static final class Device {
        final String id;
        final ProtocolEngine engine;
        volatile boolean attempted, online, pulseHeld;
        volatile long lastSeenNs;
        Device(String id, ProtocolEngine engine) { this.id=id; this.engine=engine; }
    }

    static final class Run {
        final String id = UUID.randomUUID().toString();
        final int gb, onvif, rate, seconds, disturbWindow;
        final long created = System.nanoTime();
        final AtomicInteger initialized=new AtomicInteger(), registered=new AtomicInteger(), failed=new AtomicInteger(),
            released=new AtomicInteger(), uncertain=new AtomicInteger(), inFlight=new AtomicInteger();
        final AtomicReference<String> error=new AtomicReference<>("");
        volatile boolean stop, fenced, steadyComplete, localClean;
        volatile List<Device> devices = List.of();
        volatile PerturbStage perturbStage;
        volatile List<String> perturbIds = List.of();
        final AtomicInteger perturbRemoved = new AtomicInteger(), perturbRejoined = new AtomicInteger(),
            perturbFailed = new AtomicInteger();
        volatile long offlineAtMs, rejoinedAtMs, perturbWindowEnd;
        Run(int gb, int onvif, int rate, int seconds, int disturbWindow) {
            this.gb=gb; this.onvif=onvif; this.rate=rate; this.seconds=seconds; this.disturbWindow=disturbWindow;
            perturbStage=disturbWindow==0?PerturbStage.DISABLED:PerturbStage.PENDING_BASELINE;
        }
        Perturbation disturbance() {
            var ids=perturbIds;
            return new Perturbation(perturbStage.name(),ids.size(),ids,perturbRemoved.get(),perturbRejoined.get(),
                perturbFailed.get(),offlineAtMs,rejoinedAtMs);
        }
    }

    public Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif) { this(max, gb, onvif, null); }
    public Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif, Path fence) {
        this(max,gb,onvif,fence,Duration.ofSeconds(10));
    }
    Coordinator(int max, ProtocolEngine gb, ProtocolEngine onvif, Path fence, Duration perturbHold) {
        if (perturbHold.isNegative() || perturbHold.isZero()) throw new IllegalArgumentException("invalid offline hold");
        this.perturbHold=perturbHold;
        if (max < 1 || max > 1_000_000) throw new IllegalArgumentException("invalid fleet cap");
        this.maxDevices=max; gbEngine=gb; onvifEngine=onvif; this.fence=fence;
        this.directory=fence==null?null:fence.toAbsolutePath().getParent();
        if (fence!=null && (Files.exists(fence) || !Files.isDirectory(directory))) {
            globalError="PERSISTED_RUN_RECONCILIATION_REQUIRED";
            state=State.FAILED;
        }
    }

    public boolean initialize(int gb, int onvif, int rate, int seconds) {
        return initialize(gb,onvif,rate,seconds,0);
    }
    public synchronized boolean initialize(int gb, int onvif, int rate, int seconds, int perturbWindow) {
        long total=(long)gb+onvif;
        if (gb<0 || onvif<0 || total<=0 || total>maxDevices || rate<1 || rate>1000 || seconds<1 || seconds>7200
                || (perturbWindow!=0 && (gb==0 || perturbWindow<20 || perturbWindow>300)))
            throw new IllegalArgumentException("CAPACITY_OR_SCENARIO_INVALID");
        if (gbEngine!=null && gb>gbEngine.capacity() || onvifEngine!=null && onvif>onvifEngine.capacity())
            throw new IllegalArgumentException("PROTOCOL_CAPACITY_EXCEEDED");
        if (closed || !(state==State.IDLE || state==State.DESTROYED) || (run!=null && run.uncertain.get()!=0)) return false;
        var r=new Run(gb,onvif,rate,seconds,perturbWindow);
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

    public synchronized boolean perturb(int count) {
        if(count<1 || count>MAX_PERTURB_COUNT) throw new IllegalArgumentException("PERTURB_COUNT_INVALID");
        var r=run;
        if(closed || state!=State.STEADY || r==null || r.stop || r.perturbStage!=PerturbStage.AWAITING
                || System.nanoTime()>=r.perturbWindowEnd || count>r.gb)
            return false;
        r.perturbIds=r.devices.subList(0,count).stream().map(d->d.id).toList();
        r.perturbStage=PerturbStage.REQUESTED;
        return true;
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
            synchronized(this) {
                r.steadyComplete=!r.stop && r.failed.get()==0;
                if(r.steadyComplete && r.disturbWindow!=0) {
                    r.perturbWindowEnd=System.nanoTime()+TimeUnit.SECONDS.toNanos(r.disturbWindow);
                    r.perturbStage=PerturbStage.AWAITING;
                }
            }
            if(r.steadyComplete && r.disturbWindow!=0) perturbAfterBaseline(r);
        } catch (RuntimeException failure) {
            if(r.perturbStage==PerturbStage.UNREGISTERING || r.perturbStage==PerturbStage.REJOINING)
                r.perturbStage=PerturbStage.INCOMPLETE;
            r.error.compareAndSet("","INTERNAL_RUN_FAILURE");
        } finally {
            r.stop=true;
            try { pulses.join(); }
            catch(RuntimeException error) { r.error.compareAndSet("","PULSE_WORKER_FAILED"); }
            finally { finish(r); }
        }
    }

    private void perturbAfterBaseline(Run r) {
        long windowEnd=r.perturbWindowEnd;
        while(!r.stop && r.perturbStage==PerturbStage.AWAITING && System.nanoTime()<windowEnd)
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        synchronized(this) {
            if(r.perturbStage==PerturbStage.AWAITING) r.perturbStage=PerturbStage.NOT_RUN;
            if(r.perturbStage!=PerturbStage.REQUESTED) return;
        }

        var selected=r.devices.subList(0,r.perturbIds.size());
        // The previous maintenance batch fully drains here before this group is suspended.
        synchronized(pulseBoundary) { for(var d:selected) d.pulseHeld=true; }
        if(!setPerturbStage(r,PerturbStage.UNREGISTERING)) return;
        int rate=Math.min(r.rate,100);
        operations(r,selected,rate,false,d->beginPerturbOperation(r,()->d.engine.stop(d.id)),(d,ok)->{
            if(ok) {
                d.online=false;
                d.attempted=false;
                r.perturbRemoved.incrementAndGet();
            } else if(!r.stop) r.perturbFailed.incrementAndGet();
        });
        if(r.stop) { setPerturbStage(r,PerturbStage.ABORTED); return; }

        var confirmedRemoved=selected.stream().filter(d->!d.attempted).toList();
        if(!confirmedRemoved.isEmpty()) {
            r.offlineAtMs=elapsed(r);
            if(!setPerturbStage(r,PerturbStage.OFFLINE_HOLD)) return;
            waitUntil(r,System.nanoTime()+perturbHold.toNanos(),false);
        }
        if(!setPerturbStage(r,PerturbStage.REJOINING)) return;
        operations(r,confirmedRemoved,rate,false,d->beginPerturbOperation(r,()->{
            d.attempted=true;
            return d.engine.start(d.id).thenCompose(ok->Boolean.TRUE.equals(ok)
                ?beginPerturbOperation(r,()->d.engine.tick(d.id)):CompletableFuture.completedFuture(false));
        }),(d,ok)->{
            if(ok) {
                d.lastSeenNs=System.nanoTime();
                d.online=true;
                d.pulseHeld=false;
                r.perturbRejoined.incrementAndGet();
            } else if(!r.stop) r.perturbFailed.incrementAndGet();
        });
        if(r.perturbRejoined.get()>0) r.rejoinedAtMs=elapsed(r);
        if(r.stop) { setPerturbStage(r,PerturbStage.ABORTED); return; }
        boolean complete=r.perturbRejoined.get()==selected.size() && r.perturbFailed.get()==0;
        if(!setPerturbStage(r,complete?PerturbStage.COMPLETE:PerturbStage.INCOMPLETE)) return;
        if(!complete) {
            r.error.compareAndSet("","PERTURBATION_UNCONFIRMED");
            return;
        }
        // Keep the recovered fleet up long enough for an independent verifier to sample it.
        waitUntil(r,Math.max(windowEnd,System.nanoTime()+perturbHold.toNanos()),false);
    }

    private synchronized boolean setPerturbStage(Run r,PerturbStage stage) {
        r.perturbStage=r.stop?PerturbStage.ABORTED:stage;
        return !r.stop;
    }

    private synchronized CompletableFuture<Boolean> beginPerturbOperation(Run r,
            java.util.function.Supplier<CompletableFuture<Boolean>> dispatch) {
        if(r.stop) return CompletableFuture.completedFuture(false);
        return dispatch.get();
    }

    private static long elapsed(Run r) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-r.created);
    }

    private void maintain(Run r) {
        try {
            while(!r.stop) {
                long now=System.nanoTime();
                synchronized(pulseBoundary) {
                    var due=new ArrayList<Device>();
                    for(var d:r.devices) {
                        if(d.online && !d.pulseHeld && now-d.lastSeenNs>=TICK_PERIOD_NS) {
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
                }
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
        long at=System.nanoTime();
        var slots=new Semaphore(WINDOW);
        int i=0;
        try {
            for (var d:batch) {
                if (!cleanup && r.stop) break;
                waitUntil(r,at+TimeUnit.SECONDS.toNanos(i++)/rate,cleanup);
                if (!cleanup && r.stop) break;
                slots.acquireUninterruptibly();
                if (!cleanup && r.stop) {
                    slots.release();
                    break;
                }
                r.inFlight.incrementAndGet();
                CompletableFuture<Boolean> f;
                try { f=action.apply(d); }
                catch(LinkageError ex) {
                    r.error.compareAndSet("","PROTOCOL_DEPENDENCY_UNAVAILABLE");
                    f=CompletableFuture.completedFuture(false);
                }
                catch(RuntimeException ex) { f=CompletableFuture.completedFuture(false); }
                f.orTimeout(3,TimeUnit.SECONDS).whenComplete((ok,failure) -> {
                    try { result.accept(d, failure==null && Boolean.TRUE.equals(ok)); }
                    finally {
                        r.inFlight.decrementAndGet();
                        slots.release();
                    }
                });
            }
        } finally {
            // Wait for remaining callbacks only at a phase boundary, not every 128 sends.
            slots.acquireUninterruptibly(WINDOW);
        }
    }

    private static void waitUntil(Run r,long until,boolean cleanup) {
        long remaining;
        while ((cleanup || !r.stop) && (remaining=until-System.nanoTime())>0)
            LockSupport.parkNanos(Math.min(remaining,TimeUnit.MILLISECONDS.toNanos(20)));
    }

    private void finish(Run r) {
        synchronized(this) {
            if(r.perturbStage==PerturbStage.PENDING_BASELINE) r.perturbStage=PerturbStage.NOT_RUN;
            state=State.DESTROYING;
        }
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
            globalError.isEmpty()?"NOT_STARTED":"UNKNOWN","UNVERIFIED",List.of(),false,
            new Perturbation("DISABLED",0,List.of(),0,0,0,0,0));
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
            !error.isEmpty()?"FAILED":r.steadyComplete&&r.localClean?"UNVERIFIED":"INCOMPLETE",List.copyOf(deps),
            r.steadyComplete,r.disturbance());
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
