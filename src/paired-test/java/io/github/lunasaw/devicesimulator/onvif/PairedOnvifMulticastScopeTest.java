package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.onvif.client.OnvifClient;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.UUID;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class PairedOnvifMulticastScopeTest {
    private static final URI MAIN = URI.create("rtsp://172.28.197.2:8854/not-published-main");
    private static final URI SUB = URI.create("rtsp://172.28.197.2:8854/not-published-sub");
    private static final OnvifClient.Credentials AUTH = new OnvifClient.Credentials("fixture", UUID.randomUUID().toString());

    @Test void rejectsDefaultAndSpecificOutboundRoutes() {
        String connected = "eth0 00C51CAC 00000000 0001 0 0 0 F0FFFFFF 0 0 0";
        String defaultRoute = "eth0 00000000 01C51CAC 0003 0 0 0 00000000 0 0 0";
        String externalSpecific = "eth0 0000A8C0 01C51CAC 0003 0 0 0 00FFFFFF 0 0 0";
        assertTrue(PairedMulticastOnvifEngine.permitsOnlyConnectedRoute(List.of(connected), "eth0"));
        assertFalse(PairedMulticastOnvifEngine.permitsOnlyConnectedRoute(List.of(connected, defaultRoute), "eth0"));
        assertFalse(PairedMulticastOnvifEngine.permitsOnlyConnectedRoute(List.of(connected, externalSpecific), "eth0"));
        assertFalse(PairedMulticastOnvifEngine.permitsOnlyConnectedRoute(List.of(connected), "eth1"));
    }

    @Test void rejectsAnythingOutsideTheFixedOneCameraFixtureBeforeOpeningSockets() {
        assertThrows(IllegalArgumentException.class,
            () -> new PairedMulticastOnvifEngine(MAIN, SUB, "internal-multicast-fixture", 2, AUTH));
        assertThrows(IllegalArgumentException.class,
            () -> new PairedMulticastOnvifEngine(MAIN, SUB, "different-lab", 1, AUTH));
        assertThrows(IllegalArgumentException.class,
            () -> new PairedMulticastOnvifEngine(MAIN, SUB, "internal-multicast-fixture", 1, null));
        assertThrows(IllegalArgumentException.class,
            () -> new PairedMulticastOnvifEngine(URI.create("rtsp://192.168.1.2:8854/main"), SUB,
                "internal-multicast-fixture", 1, AUTH));
        assertThrows(IllegalArgumentException.class, () -> PairedMulticastOnvifEngine.requireIsolatedInterface("127.0.0.1"));
    }
}
