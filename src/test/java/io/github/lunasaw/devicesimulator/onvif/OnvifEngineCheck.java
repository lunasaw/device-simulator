package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class OnvifEngineCheck {
    private static final URI MAIN = URI.create("rtsp://127.0.0.1:8554/main");
    private static final URI SUB = URI.create("rtsp://127.0.0.1:8554/sub");
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofMillis(500);

    public static void main(String[] args) throws Exception {
        var client = new OnvifClient(Duration.ofSeconds(2));
        var discovery = new Discovery();
        var identities = new HashSet<String>();
        var serials = new HashSet<String>();
        OnvifEngine.Endpoint stopped;
        String firstWireId;
        try (var engine = new OnvifEngine(MAIN, SUB, 2)) {
            for (String id : Set.of("camera-a", "camera-b")) {
                check(engine.start(id).get(8, TimeUnit.SECONDS), "start " + id);
                var ep = engine.endpoint(id).orElseThrow();
                var camera = discovery.unicast(ep.discovery(), DISCOVERY_TIMEOUT).get(0);
                check(ep.soap().equals(camera.deviceService()), "WS-Discovery advertises this device");
                check(camera.endpointId().startsWith("urn:uuid:") && identities.add(camera.endpointId()), "unique EPR");
                var info = client.deviceInformation(camera.deviceService(), null);
                check(id.equals(info.model()) && !info.serial().isBlank() && serials.add(info.serial()), "unique SOAP device");
                var media = client.open(camera.deviceService(), null);
                check(media.profiles().size() == 2, "two media profiles");
                check(MAIN.equals(media.resolve("main", null)), "main RTSP URI");
                check(SUB.equals(media.resolve("sub", null)), "sub RTSP URI");
                check(engine.tick(id).get(8, TimeUnit.SECONDS), "device clock poll");
            }
            check(!engine.start("camera-c").join(), "configured per-engine capacity enforced");
            stopped = engine.endpoint("camera-a").orElseThrow();
            firstWireId = discovery.unicast(stopped.discovery(), DISCOVERY_TIMEOUT).get(0).endpointId();
            check(engine.start("camera-a").join(), "duplicate start is idempotent");
            check(stopped.equals(engine.endpoint("camera-a").orElseThrow()), "same endpoint on duplicate start");
            check(engine.stop("camera-a").join(), "stop camera-a");
            check(!engine.tick("camera-a").join(), "stopped is not healthy");
            check(discovery.unicast(stopped.discovery(), DISCOVERY_TIMEOUT).isEmpty(), "stopped UDP does not respond");
            try {
                client.deviceInformation(stopped.soap(), null);
                throw new AssertionError("stopped HTTP must not respond");
            } catch (java.io.IOException expected) {
                // Closed loopback socket.
            }
            check(engine.tick("camera-b").get(8, TimeUnit.SECONDS), "other camera remains healthy");
            check(engine.start("camera-a").get(8, TimeUnit.SECONDS), "restart simulator ID");
            var replacement = engine.endpoint("camera-a").orElseThrow();
            var newId = discovery.unicast(replacement.discovery(), DISCOVERY_TIMEOUT).get(0).endpointId();
            check(!firstWireId.equals(newId), "standalone mode regenerates wire identity after stop/start");
            stopped = replacement;
        }
        check(discovery.unicast(stopped.discovery(), DISCOVERY_TIMEOUT).isEmpty(), "close stops camera sockets");
        System.out.println("PASS ONVIF: 2 WS-Discovery peers, SOAP device/media, polling, stop/isolation/restart/close; RTSP URI only");
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
