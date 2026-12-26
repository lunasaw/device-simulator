package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.runtime.CapabilityCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.SCENE;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.config;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CapabilityIsolationTest {
    private final DeviceProtocolGateway gateway = spy(DeviceProtocolGateway.defaultLocalGateway());

    private V2Application isolated(Path dir) {
        return new V2Application(dir, "capability-run", "test", "page", false, new Properties(), gateway,
                PeerProtocolGateway.defaultLocalGateway(), PreviewStreamGateway.defaultSyntheticGateway(),
                MediaSessionGateway.defaultLocalGateway(), Clock.systemUTC());
    }

    private String linkedNvr(V2Application app, String ipc, String upper) {
        var create = obj().put("templateId", "nvr-4");
        create.putObject("overrides").putArray("uppers").addObject().put("peerId", upper);
        String nvr = app.devices().createDeviceDirectly(SCENE, create, null);
        app.devices().linkNvrChannelDirectly(SCENE, nvr, "C1", ipc, "ONVIF_RTSP");
        return nvr;
    }

    @Test
    void quickPairCanPrepareAMissingControllerButTheLookupCannot(@TempDir Path dir) {
        try (var app = isolated(dir)) {
            String ipc = app.devices().createDeviceDirectly(SCENE, obj().put("templateId", "ptz"), null);
            var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            var rows = caps.query(Map.of("sceneId", SCENE, "deviceId", ipc, "protocol", "GB28181",
                    "role", "GB_UPPER", "action", "quickPair"));
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).path("available").asBoolean()).isTrue();
            assertThat(app.peers().countPeers(SCENE)).isZero();
            assertThat(app.labs().listLabs(SCENE, null, null)).isEmpty();
        }
    }

    @Test
    void unrelatedNvrMustNotBeProbedByCapabilityLookup(@TempDir Path dir) {
        try (var app = isolated(dir)) {
            var devices = app.devices();
            String ipc = devices.createDeviceDirectly(SCENE, obj().put("templateId", "ptz"), null);
            String nvr = devices.createDeviceDirectly(SCENE, obj().put("templateId", "nvr-4"), null);
            devices.linkNvrChannelDirectly(SCENE, nvr, "C1", ipc, "ONVIF_RTSP");
            String client = app.peers().createPeerDirectly(SCENE, config("LOCAL", "ONVIF_CLIENT"), true);
            clearInvocations(gateway);
            var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            var selected = caps.query(Map.of("sceneId", SCENE, "peerId", client, "action", "peerPower"));
            assertThat(selected).hasSize(1);
            assertThat(selected.get(0).path("available").asBoolean()).isTrue();
            verify(gateway, never()).probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong());
        }
    }

    @Test
    void linkingAnIpcDoesNotCountAsAnObservationAndStoppedSourcesStayOffline(@TempDir Path dir) {
        try (var app = isolated(dir)) {
            var devices = app.devices();
            String upper = app.peers().createPeerDirectly(SCENE, config("LOCAL", "GB_UPPER"), true);
            String ipc = devices.createDeviceDirectly(SCENE, obj().put("templateId", "ptz"), null);
            String nvr = linkedNvr(app, ipc, upper);
            var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            var filters = Map.of("sceneId", SCENE, "deviceId", nvr, "peerId", upper, "channelId", "C1", "action", "play");
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isFalse();
            verify(gateway, never()).probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong());

            var observed = List.of("SETUP", "FIRST_PACKET", "DECODE").stream()
                    .map(phase -> obj().put("phase", phase).put("state", "SUCCEEDED")).toList();
            doReturn(observed).when(gateway).probeOnvifRtspSource(eq(nvr), eq("C1"), eq(ipc), anyLong());
            assertThat(devices.getChannel(SCENE, nvr, "C1").path("online").asBoolean()).isTrue();
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isTrue();
            devices.setPowerDirectly(SCENE, ipc, "STOP");
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isFalse();
            verify(gateway).probeOnvifRtspSource(eq(nvr), eq("C1"), eq(ipc), anyLong());
        }
    }

    @Test
    void hybridChannelPreflightUsesTheLastObservationWithoutRefreshingIt(@TempDir Path dir) {
        try (var app = isolated(dir)) {
            var devices = app.devices();
            String upper = app.peers().createPeerDirectly(SCENE, config("LOCAL", "GB_UPPER"), true);
            String ipc = devices.createDeviceDirectly(SCENE, obj().put("templateId", "ptz"), null);
            String nvr = linkedNvr(app, ipc, upper);
            assertThat(devices.getChannel(SCENE, nvr, "C1").path("online").asBoolean()).isFalse();
            verify(gateway).probeOnvifRtspSource(eq(nvr), eq("C1"), eq(ipc), anyLong());
            clearInvocations(gateway);

            var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            var filters = Map.of("sceneId", SCENE, "deviceId", nvr, "peerId", upper, "channelId", "C1");
            var rows = caps.query(filters);
            assertThat(rows).filteredOn(r -> "play".equals(r.path("action").asText())).singleElement()
                    .satisfies(r -> assertThat(r.path("code").asText()).isEqualTo("PRECONDITION"));
            app.peers().relations(SCENE, nvr, "C1", upper, true);
            app.peers().registrations(SCENE, upper);
            app.peers().listPeers(SCENE, "LOCAL", "GB_UPPER", null, null);
            verify(gateway, never()).probeOnvifRtspSource(anyString(), anyString(), anyString(), anyLong());
        }
    }
}
