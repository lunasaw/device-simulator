package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

final class ShardedGbEngineTest {
    private static final String SUFFIX_ZERO = "34020000001320000000";
    private static final String SUFFIX_ONE = "34020000001320000001";
    private static final String SUFFIX_FOUR = "34020000001320000004";

    @Test void routesEveryOperationToTheSameOrderedModuloShardEvenOnFailure() {
        var first = new RecordingEngine(true);
        var second = new RecordingEngine(false);
        try (var engine = new ShardedGbEngine(List.of(15060, 15061), port -> port == 15060 ? first : second)) {
            assertTrue(engine.start(SUFFIX_ZERO).join());
            assertFalse(engine.start(SUFFIX_ONE).join());
            assertFalse(engine.tick(SUFFIX_ONE).join());
            assertFalse(engine.stop(SUFFIX_ONE).join());
            assertTrue(engine.tick(SUFFIX_FOUR).join());
            assertTrue(engine.stop(SUFFIX_FOUR).join());
            assertFalse(engine.start("3402000000132000000x").join());
            assertFalse(engine.tick(null).join());
            assertEquals(List.of("start:" + SUFFIX_ZERO, "tick:" + SUFFIX_FOUR, "stop:" + SUFFIX_FOUR), first.calls);
            assertEquals(List.of("start:" + SUFFIX_ONE, "tick:" + SUFFIX_ONE, "stop:" + SUFFIX_ONE), second.calls);
        }
        assertEquals(1, first.closes);
        assertEquals(1, second.closes);
    }

    @Test void validatesWholePortListBeforeStartingAndClosesPartiallyInitializedSet() {
        List<List<Integer>> invalid = List.of(List.of(), List.of(15060, 15060), List.of(1023), List.of(65536),
                List.of(15060, 15061, 15062, 15063, 15064, 15065, 15066, 15067, 15068));
        for (var ports : invalid) {
            assertThrows(IllegalArgumentException.class,
                    () -> new ShardedGbEngine(ports, port -> fail("must reject before calling factory")));
        }
        var first = new RecordingEngine(true);
        assertThrows(IllegalStateException.class, () -> new ShardedGbEngine(List.of(15060, 15061), port -> {
            if (port == 15060) return first;
            throw new IllegalStateException("failed startup");
        }));
        assertEquals(1, first.closes);
    }

    @Test void closeIsIdempotentAndPreventsFurtherDelegation() {
        var first = new RecordingEngine(true);
        var engine = new ShardedGbEngine(List.of(1024), port -> first);
        engine.close();
        engine.close();
        assertEquals(1, first.closes);
        assertFalse(engine.start(SUFFIX_ZERO).join());
        assertFalse(engine.tick(SUFFIX_ZERO).join());
        assertFalse(engine.stop(SUFFIX_ZERO).join());
        assertTrue(first.calls.isEmpty());
    }

    private static final class RecordingEngine implements ProtocolEngine {
        private final List<String> calls = new ArrayList<>();
        private final boolean outcome;
        private int closes;
        RecordingEngine(boolean outcome) { this.outcome = outcome; }
        @Override public CompletableFuture<Boolean> start(String id) { return record("start", id); }
        @Override public CompletableFuture<Boolean> tick(String id) { return record("tick", id); }
        @Override public CompletableFuture<Boolean> stop(String id) { return record("stop", id); }
        @Override public void close() { closes++; }
        private CompletableFuture<Boolean> record(String verb, String id) {
            calls.add(verb + ":" + id);
            return CompletableFuture.completedFuture(outcome);
        }
    }
}
