package io.github.lunasaw.devicesimulator.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** Pins the default batched-drain semantics and the opt-in streaming window of the legacy Coordinator. */
final class StreamingWindowTest {
    private static final int WINDOW = 128;

    /** First start() never answers until released; every other call is answered immediately. */
    private static final class OneStalledEngine implements ProtocolEngine {
        final AtomicInteger sends = new AtomicInteger();
        final CompletableFuture<Boolean> stalled = new CompletableFuture<>();
        public CompletableFuture<Boolean> start(String id) {
            return sends.incrementAndGet() == 1 ? stalled : CompletableFuture.completedFuture(true);
        }
        public CompletableFuture<Boolean> tick(String id) { return CompletableFuture.completedFuture(true); }
        public CompletableFuture<Boolean> stop(String id) { return CompletableFuture.completedFuture(true); }
        public void close() {}
    }

    private static void awaitState(Coordinator c, String state) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!c.snapshot().state().equals(state)) {
            assertTrue(System.nanoTime() < end, "timeout waiting for " + state + " now " + c.snapshot().state());
            Thread.sleep(10);
        }
    }

    @Test void onlyTheExactValueOneEnablesTheSwitch() {
        assertFalse(Coordinator.streamingWindowFlag(null));
        assertFalse(Coordinator.streamingWindowFlag(""));
        assertFalse(Coordinator.streamingWindowFlag("0"));
        assertFalse(Coordinator.streamingWindowFlag("true"));
        assertFalse(Coordinator.streamingWindowFlag(" 1"));
        assertTrue(Coordinator.streamingWindowFlag("1"));
    }

    @Test void defaultKeepsBatchedDrainSoOneStalledTransactionHoldsTheNextBatch() throws Exception {
        var engine = new OneStalledEngine();
        try (var c = new Coordinator(1000, engine, null, null, false)) {
            assertTrue(c.initialize(400, 0, 1000, 1));
            awaitState(c, "READY");
            assertTrue(c.start());
            Thread.sleep(800);
            assertTrue(engine.sends.get() <= WINDOW, "default must stall after one window, got " + engine.sends.get());
            engine.stalled.complete(true);
            awaitState(c, "STEADY");
            assertEquals(400, engine.sends.get());
            assertEquals(400, c.snapshot().registered());
            assertTrue(c.stop());
        }
    }

    @Test void streamingWindowLetsOthersProceedAndStillCompletesEveryDevice() throws Exception {
        var engine = new OneStalledEngine();
        try (var c = new Coordinator(1000, engine, null, null, true)) {
            assertTrue(c.initialize(400, 0, 1000, 1));
            awaitState(c, "READY");
            assertTrue(c.start());
            Thread.sleep(800);
            int during = engine.sends.get();
            assertTrue(during >= 390, "one stalled response must not starve dispatch, got " + during);
            assertEquals(399, c.snapshot().registered(), "only the 399 answered devices are registered");
            engine.stalled.complete(true);
            awaitState(c, "STEADY");
            assertEquals(400, c.snapshot().registered());
            assertEquals(0, c.snapshot().inFlight());
            assertTrue(c.stop());
        }
    }

    @Test void streamingWindowNeverExceedsTheBoundedInFlightLimit() throws Exception {
        var live = new AtomicInteger();
        var peak = new AtomicInteger();
        var delay = Executors.newScheduledThreadPool(2);
        var engine = new ProtocolEngine() {
            public CompletableFuture<Boolean> start(String id) {
                int n = live.incrementAndGet();
                peak.accumulateAndGet(n, Math::max);
                var f = new CompletableFuture<Boolean>();
                delay.schedule(() -> { live.decrementAndGet(); f.complete(true); }, 150, TimeUnit.MILLISECONDS);
                return f;
            }
            public CompletableFuture<Boolean> tick(String id) { return CompletableFuture.completedFuture(true); }
            public CompletableFuture<Boolean> stop(String id) { return CompletableFuture.completedFuture(true); }
            public void close() {}
        };
        try (var c = new Coordinator(2000, engine, null, null, true)) {
            assertTrue(c.initialize(600, 0, 1000, 1));
            awaitState(c, "READY");
            assertTrue(c.start());
            awaitState(c, "STEADY");
            assertEquals(600, c.snapshot().registered());
            assertTrue(peak.get() <= WINDOW, "peak in flight " + peak.get());
            assertTrue(peak.get() > 1, "window should actually overlap sends");
            assertTrue(c.stop());
        } finally {
            delay.shutdownNow();
        }
    }
}
