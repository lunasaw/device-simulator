package io.github.lunasaw.devicesimulator.core;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public final class CoordinatorCheck {
    static void require(boolean test, String reason) { if (!test) throw new AssertionError(reason); }
    static Coordinator.Snapshot await(Coordinator c, Predicate<Coordinator.Snapshot> predicate) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < until) {
            var s = c.snapshot();
            if (predicate.test(s)) return s;
            Thread.sleep(25);
        }
        throw new AssertionError(c.snapshot());
    }
    static final class Engine implements ProtocolEngine {
        final Set<String> live = ConcurrentHashMap.newKeySet();
        final boolean refuseStop;
        Engine(boolean refuseStop) { this.refuseStop = refuseStop; }
        public CompletableFuture<Boolean> start(String id) { return CompletableFuture.completedFuture(live.add(id)); }
        public CompletableFuture<Boolean> tick(String id) { return CompletableFuture.completedFuture(live.contains(id)); }
        public CompletableFuture<Boolean> stop(String id) { return CompletableFuture.completedFuture(!refuseStop && live.remove(id)); }
        public void close() {}
    }
    public static void main(String[] args) throws Exception {
        var gb = new Engine(false);
        var onvif = new Engine(false);
        try (var c = new Coordinator(50_000, gb, onvif)) {
            require(!c.start(), "cannot start before init");
            for (int i=0; i<3; i++) {
                require(c.initialize(20_000, 0, 1000, 1), "init");
                require(await(c, s -> s.state().equals("READY")).initialized()==20_000, "all devices initialized");
                require(gb.live.isEmpty(), "init must not register");
                require(c.stop(), "a READY run can be destroyed");
                var s=await(c, st -> st.state().equals("DESTROYED"));
                require(s.released()==20_000 && s.allocated()==0 && s.remoteUnconfirmed()==0, "local READY cleanup");
            }
            require(c.initialize(19, 11, 1000, 1), "mixed init");
            await(c, s -> s.state().equals("READY"));
            require(c.start(), "start");
            await(c, s -> s.state().equals("STEADY"));
            require(c.stop(), "stop");
            var s=await(c, st -> st.state().equals("DESTROYED"));
            require(s.allocated()==0 && s.released()==30 && gb.live.isEmpty() && onvif.live.isEmpty(), "mixed cleanup");
        }
        try (var c = new Coordinator(100, new Engine(true), null)) {
            require(c.initialize(4, 0, 1000, 1), "init");
            await(c, s -> s.state().equals("READY"));
            require(c.start(), "start");
            await(c, s -> s.state().equals("STEADY"));
            require(c.stop(), "stop");
            var s=await(c, st -> st.state().equals("DESTROYED"));
            require(s.remoteUnconfirmed()==4 && s.allocated()==0 && !s.verdict().equals("PASS"), "distinguish local and remote");
            require(!c.initialize(4, 0, 1000, 1), "unresolved remote range cannot be reused");
        }
        System.out.println("PASS: 3×20,000 local initialization/release, mixed lifecycle, and unresolved remote simulated faults");
    }
}
