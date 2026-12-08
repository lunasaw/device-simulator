package io.github.lunasaw.devicesimulator.core;

import io.github.lunasaw.devicesimulator.web.ConsoleServer;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

final class PerturbationTest {
    private static final String FIRST_GB = "34020000001320000001";
    private static final String SECOND_GB = "34020000001320000002";
    private static final String THIRD_GB = "34020000001320000003";

    @Test void optInHttpActionWaitsForCleanBaselineAndCyclesOnlyOriginalSelectedIds() throws Exception {
        var gb = new RecordingEngine();
        try (var coordinator = new Coordinator(8, gb, null, null, Duration.ofMillis(700));
             var http = new ConsoleServer(0, coordinator)) {
            http.start();
            assertEquals(400, post(http,"/api/perturb?count=101"));
            assertEquals(202, post(http,"/api/init?gb=3&onvif=0&rate=1000&steady=1&perturbWindow=20"));
            await(() -> coordinator.snapshot().state().equals("READY"));
            assertEquals(202, post(http,"/api/start"));
            await(() -> coordinator.snapshot().state().equals("STEADY"));
            assertEquals(409, post(http,"/api/perturb?count=2"));
            await(() -> coordinator.snapshot().perturbation().stage().equals("AWAITING"));
            assertTrue(coordinator.snapshot().cleanSteadyComplete());
            assertEquals(202, post(http,"/api/perturb?count=2"));
            assertEquals(409, post(http,"/api/perturb?count=2"));
            await(() -> coordinator.snapshot().perturbation().stage().equals("OFFLINE_HOLD"));
            assertEquals(Set.of(THIRD_GB), gb.online);
            await(() -> coordinator.snapshot().perturbation().stage().equals("COMPLETE"));
            assertEquals(Set.of(FIRST_GB,SECOND_GB,THIRD_GB), gb.online);
            assertEquals(List.of(FIRST_GB,SECOND_GB), coordinator.snapshot().perturbation().ids());
            assertEquals(2, coordinator.snapshot().perturbation().unregistered());
            assertEquals(2, coordinator.snapshot().perturbation().rejoined());
            assertTrue(coordinator.stop());
            await(() -> coordinator.snapshot().state().equals("DESTROYED"));
            assertTrue(gb.online.isEmpty());
            assertEquals("COMPLETE", coordinator.snapshot().perturbation().stage());
            assertEquals(2, coordinator.snapshot().perturbation().rejoined());
        }
    }

    @Test void stopDuringOfflineHoldDoesNotRejoinOrRetryAlreadyConfirmedUnregisteredId() throws Exception {
        var gb = new RecordingEngine();
        try (var coordinator = new Coordinator(8, gb, null, null, Duration.ofSeconds(5))) {
            assertTrue(coordinator.initialize(2, 0, 1000, 1, 20));
            await(() -> coordinator.snapshot().state().equals("READY"));
            assertTrue(coordinator.start());
            await(() -> coordinator.snapshot().perturbation().stage().equals("AWAITING"));
            assertTrue(coordinator.perturb(1));
            await(() -> coordinator.snapshot().perturbation().stage().equals("OFFLINE_HOLD"));
            assertTrue(coordinator.stop());
            await(() -> coordinator.snapshot().state().equals("DESTROYED"));
            assertEquals("ABORTED", coordinator.snapshot().perturbation().stage());
            assertEquals(1, coordinator.snapshot().perturbation().unregistered());
            assertEquals(0, coordinator.snapshot().perturbation().rejoined());
            assertEquals(1, gb.startCalls.stream().filter(FIRST_GB::equals).count());
            assertEquals(1, gb.stopCalls.stream().filter(FIRST_GB::equals).count());
            assertTrue(gb.online.isEmpty());
        }
    }

    @Test void failedUnregisterIsNotCountedOrRejoinedAndCleanupStillRetriesIt() throws Exception {
        var gb = new RecordingEngine();
        gb.rejectOnce.add(FIRST_GB);
        try (var coordinator = new Coordinator(8, gb, null, null, Duration.ofMillis(100))) {
            assertTrue(coordinator.initialize(2, 0, 1000, 1, 20));
            await(() -> coordinator.snapshot().state().equals("READY"));
            assertTrue(coordinator.start());
            await(() -> coordinator.snapshot().perturbation().stage().equals("AWAITING"));
            assertTrue(coordinator.perturb(2));
            await(() -> coordinator.snapshot().state().equals("DESTROYED"));
            var outcome=coordinator.snapshot().perturbation();
            assertEquals("INCOMPLETE", outcome.stage());
            assertEquals(1, outcome.unregistered());
            assertEquals(1, outcome.rejoined());
            assertEquals(1, outcome.failed());
            assertEquals(1, gb.startCalls.stream().filter(FIRST_GB::equals).count());
            assertEquals(2, gb.stopCalls.stream().filter(FIRST_GB::equals).count());
            assertTrue(gb.online.isEmpty());
            assertTrue(coordinator.snapshot().cleanSteadyComplete());
        }
    }

    @Test void defaultRunDoesNotOpenDisturbanceWindow() throws Exception {
        var gb = new RecordingEngine();
        try (var coordinator = new Coordinator(8, gb, null)) {
            assertTrue(coordinator.initialize(1, 0, 1000, 1));
            await(() -> coordinator.snapshot().state().equals("READY"));
            assertTrue(coordinator.start());
            await(() -> coordinator.snapshot().state().equals("STEADY"));
            assertFalse(coordinator.perturb(1));
            await(() -> coordinator.snapshot().state().equals("DESTROYED"));
            assertTrue(coordinator.snapshot().cleanSteadyComplete());
            assertEquals("DISABLED", coordinator.snapshot().perturbation().stage());
        }
    }

    private static int post(ConsoleServer http, String path) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + http.port() + path);
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri)
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static void await(BooleanSupplier expected) throws Exception {
        long end = System.nanoTime()+Duration.ofSeconds(6).toNanos();
        while(!expected.getAsBoolean() && System.nanoTime()<end) Thread.sleep(10);
        assertTrue(expected.getAsBoolean(), "expected state did not arrive");
    }

    private static final class RecordingEngine implements ProtocolEngine {
        final Set<String> online = ConcurrentHashMap.newKeySet(), rejectOnce=ConcurrentHashMap.newKeySet();
        final List<String> startCalls = new CopyOnWriteArrayList<>(), stopCalls = new CopyOnWriteArrayList<>();
        public CompletableFuture<Boolean> start(String id) {
            startCalls.add(id); return CompletableFuture.completedFuture(online.add(id));
        }
        public CompletableFuture<Boolean> tick(String id) { return CompletableFuture.completedFuture(online.contains(id)); }
        public CompletableFuture<Boolean> stop(String id) {
            stopCalls.add(id); return CompletableFuture.completedFuture(!rejectOnce.remove(id) && online.remove(id));
        }
        public void close() {}
    }
}
