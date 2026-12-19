package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;

public final class PairedOnvifEngineCheck {
    private static final URI MAIN = URI.create("rtsp://127.0.0.1:8554/main");
    private static final URI SUB = URI.create("rtsp://127.0.0.1:8554/sub");
    private static final Duration SMALL_WAIT = Duration.ofMillis(300);
    private static final String PREFIX = "3402000000131";
    private static final String[] IDS = {PREFIX + "0000001", PREFIX + "0000002"};

    public static void main(String[] args) throws Exception {
        var client = new OnvifClient(Duration.ofSeconds(2));
        var probe = new Discovery();
        var identities = new HashMap<String, String>();
        try (var pair = new PairedOnvifEngine(MAIN, SUB, "pair-lab", 2);
             var coordinator = new Coordinator(2, null, pair)) {
            for (int run = 0; run < 2; run++) {
                check(coordinator.initialize(0, 2, 20, 6), "initialize");
                await(coordinator, "READY");
                check(coordinator.start(), "start");
                var steady = await(coordinator, "STEADY");
                check(steady.registered() == 2 && steady.observed() == 2 && steady.failed() == 0, "both observed");
                var endpoints = new HashSet<PairedOnvifEngine.Endpoint>();
                for (String id : IDS) {
                    var endpoint = pair.endpoint(id).orElseThrow();
                    check(endpoints.add(endpoint), "distinct targets");
                    var cameras = probe.unicast(endpoint.discovery(), SMALL_WAIT);
                    check(cameras.size() == 1 && endpoint.soap().equals(cameras.get(0).deviceService()), "discovered SOAP XAddr");
                    String identity = cameras.get(0).endpointId();
                    var info = client.deviceInformation(endpoint.soap(), null);
                    check(id.equals(info.model()), "exact logical model");
                    String wire = identity + "/" + info.serial();
                    if (run == 0) identities.put(id, wire);
                    else check(wire.equals(identities.get(id)), "stable EPR and serial across runs");
                    check(client.open(endpoint.soap(), null).resolve("main", null).equals(MAIN), "routed Media1 URI");
                }
                check(new HashSet<>(identities.values()).size() == 2, "unique wire identities");
                check(endpoints.stream().map(e -> e.soap().getPort()).distinct().count() == 1, "one shared HTTP port");
                var destroyed = await(coordinator, "DESTROYED");
                check(destroyed.released() == 2 && destroyed.failed() == 0 && destroyed.remoteUnconfirmed() == 0, "released both");
                check(pair.endpoint(IDS[0]).isEmpty() && pair.endpoint(IDS[1]).isEmpty(), "no stale entries");
                for (var endpoint : endpoints) {
                    check(probe.unicast(endpoint.discovery(), SMALL_WAIT).isEmpty(), "UDP released");
                    try {
                        client.deviceInformation(endpoint.soap(), null);
                        throw new AssertionError("stopped camera HTTP still answered");
                    } catch (java.io.IOException expected) {}
                }
            }
        }
        // New adapter instance with the same namespace reconstructs the same wire identity.
        try (var restarted = new PairedOnvifEngine(MAIN, SUB, "pair-lab", 2);
             var other = new PairedOnvifEngine(MAIN, SUB, "pair-other-lab", 2)) {
            check(restarted.start(IDS[0]).get(), "engine restart start");
            check(other.start(IDS[0]).get(), "separate namespace start");
            var endpoint = restarted.endpoint(IDS[0]).orElseThrow();
            var alt = other.endpoint(IDS[0]).orElseThrow();
            String wire = probe.unicast(endpoint.discovery(), SMALL_WAIT).get(0).endpointId() + "/"
                + client.deviceInformation(endpoint.soap(), null).serial();
            String otherWire = probe.unicast(alt.discovery(), SMALL_WAIT).get(0).endpointId() + "/"
                + client.deviceInformation(alt.soap(), null).serial();
            check(wire.equals(identities.get(IDS[0])) && !wire.equals(otherWire), "namespace identity across engine restart");
        }
        System.out.println("PASS paired coordinator: two real cameras, stable EPR/serial, SOAP/media, second run, full shutdown");
    }

    private static Coordinator.Snapshot await(Coordinator coordinator, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        Coordinator.Snapshot snapshot;
        do {
            snapshot = coordinator.snapshot();
            if (snapshot.state().equals(expected)) return snapshot;
            if (snapshot.state().equals("FAILED")) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("wanted " + expected + "; got " + snapshot);
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
