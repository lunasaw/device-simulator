package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import io.github.lunasaw.onvif.client.OnvifClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LanPolicyRegressionTest {
    private static DeploymentPolicy policy(boolean lan) {
        Properties properties = new Properties();
        if (lan) properties.setProperty("v2.allowPrivate", "true");
        return new DeploymentPolicy(properties);
    }

    @Test
    void outboundChecksAreNumericAndCannotBeBypassedByHostPrefixes() {
        for (boolean lan : new boolean[]{false, true}) {
            DeploymentPolicy deployment = policy(lan);
            assertThat(deployment.isHostAllowed("127.0.0.1")).isTrue();
            assertThat(deployment.isHostAllowed("192.168.1.10")).isEqualTo(lan);
            for (String address : new String[]{"127.example.test", "127.0.0.1.local", "127.1", "127.0.0.256",
                    "127.0.0.1/else", "0.0.0.0", "203.0.113.4", "192.168.001.1", "", null}) {
                assertThat(deployment.isHostAllowed(address)).as(address).isFalse();
            }
        }
    }

    @Test
    void advertisementsNeedIndependentPermission() {
        ObjectNode network = StrictJson.obj().put("mode", "SHARED_IP").put("advertisedIp", "192.168.1.11");
        assertThatThrownBy(() -> policy(false).resolveAdvertisedIp("127.0.0.1", network))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
        assertThat(policy(true).resolveAdvertisedIp("0.0.0.0", network)).isEqualTo("192.168.1.11");
        network.put("advertisedIp", "0.0.0.0");
        assertThatThrownBy(() -> policy(true).resolveAdvertisedIp("0.0.0.0", network))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("INVALID_INPUT");
        network.remove("advertisedIp");
        assertThat(policy(true).resolveAdvertisedIp("0.0.0.0", network)).isEqualTo("127.0.0.1");
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.1,0.0.0.0", "0.0.0.0,127.0.0.1"})
    void wildcardConflictsAreSymmetricAndRejectedReservationPreservesOwner(String before, String after) {
        ResourceRegistry registry = new ResourceRegistry(null, policy(true));
        ObjectNode a = owner("a"), b = owner("b");
        registry.reserve(before, 5060, "UDP", "SIP", false, null, a);
        assertThat(registry.findConflict(after, 5060, "UDP", false, null, "b")).isPresent();
        assertThat(registry.findConflict(after, 5060, "UDP", false, null, "a")).isEmpty();
        assertThatThrownBy(() -> registry.reserve(after, 5060, "UDP", "SIP", false, null, b))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(registry.listPorts(null, 5060, "UDP")).singleElement()
                .satisfies(row -> assertThat(row.at("/owners/0/id").asText()).isEqualTo("a"));
        assertThat(registry.reserve(after, 5060, "TCP", "SIP", false, null, b)).isEqualTo(5060);
        registry.releaseOwner("a");
        assertThat(registry.reserve(after, 5060, "UDP", "SIP", false, null, b)).isEqualTo(5060);
    }

    @Test
    void automaticAllocationSkipsWildcardAndDefaultStaysOnLoopback(@TempDir Path dir) {
        V2FileStore store = new V2FileStore(dir);
        SettingsService settings = new SettingsService(store, new InstanceRuntime(store, "run", new Properties()),
                new PlanEngine("run"), cfg -> {});
        ResourceRegistry ports = new ResourceRegistry(settings, policy(true));
        ports.reserve("0.0.0.0", 5060, "UDP", "SIP", false, null, owner("a"));
        int allocated = ports.reserve(null, null, "UDP", "SIP", false, null, owner("b"));
        assertThat(allocated).isNotEqualTo(5060);
        assertThat(ports.listPorts("127.0.0.1", allocated, "UDP")).hasSize(1);
    }

    @Test
    void portLedgerRejectsUnauthorizedWildcardEvenWithoutAForm() {
        ResourceRegistry ports = new ResourceRegistry(null, policy(false));
        assertThatThrownBy(() -> ports.reserve("0.0.0.0", 5060, "UDP", "SIP", false, null, owner("a")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("TARGET_DENIED");
        assertThat(ports.listPorts(null, null, null)).isEmpty();
    }

    @Test
    void wildcardOnvifUsesConcreteLocalEndpointAndReleasesLastRtspLease() {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(true), new Properties(), null);
        ObjectNode config = StrictJson.obj();
        config.putObject("network").put("mode", "SHARED_IP").put("bindIp", "0.0.0.0")
                .put("advertisedIp", "127.0.0.1");
        config.putArray("channels").addObject().put("channelId", "hall");
        var gateway = new LoopbackDeviceProtocolGateway(registry);
        try {
            for (int generation = 1; generation <= 2; generation++) {
                int current = generation;
                assertThatCode(() -> gateway.startProtocol("D1", "ONVIF", config, current))
                        .doesNotThrowAnyException();
                var endpoint = registry.onvifDevice("D1");
                assertThat(endpoint.soapUri().getHost()).isEqualTo("127.0.0.1");
                assertThat(endpoint.mainRtspByChannel()).containsOnlyKeys("hall");
                assertThat(endpoint.mainRtspByChannel().get("hall").getHost()).isEqualTo("127.0.0.1");
                gateway.stopProtocol("D1", "ONVIF", generation);
                assertThat(registry.onvifDevice("D1")).isNull();
                assertThat(registry.openSocketCount()).isZero();
            }
        } finally {
            gateway.close();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"soapPort", "onvifPort"})
    void failedOnvifBindDoesNotLeakAnRtspListenerOrReplaceOtherDevice(String portKey) throws Exception {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(false), new Properties(), null);
        var gateway = new LoopbackDeviceProtocolGateway(registry);
        try (var occupied = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            ObjectNode config = StrictJson.obj();
            config.putObject("network").put("mode", "SHARED_IP").put(portKey, occupied.getLocalPort());
            assertThatThrownBy(() -> gateway.startProtocol("D1", "ONVIF", config, 1))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(registry.onvifDevice("D1")).isNull();
            assertThat(registry.openSocketCount()).isZero();
            gateway.startProtocol("D2", "ONVIF", StrictJson.obj(), 1);
            var prior = registry.onvifDevice("D2");
            assertThatThrownBy(() -> gateway.startProtocol("D2", "ONVIF", config, 2))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(registry.onvifDevice("D2")).isEqualTo(prior);
            gateway.stopProtocol("D2", "ONVIF", 1);
            assertThat(registry.openSocketCount()).isZero();
        } finally {
            gateway.close();
        }
    }

    @Test
    void sipReconfigurationRefreshesAdvertisementAndRejectsOldStop() {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(true), new Properties(), null);
        ObjectNode config = StrictJson.obj();
        ObjectNode network = config.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1");
        var gateway = new LoopbackDeviceProtocolGateway(registry);
        try {
            gateway.startProtocol("D1", "GB28181", config, 1);
            var original = registry.gbDevice("D1");
            network.put("advertisedIp", "192.168.100.7");
            gateway.startProtocol("D1", "GB28181", config, 2);
            assertThat(registry.gbDevice("D1").bindIp()).isEqualTo("127.0.0.1");
            assertThat(registry.gbDevice("D1").advertisedIp()).isEqualTo("192.168.100.7");
            assertThat(registry.gbDevice("D1").generation()).isEqualTo(2);
            assertThat(registry.gbDevice("D1").sipPort()).isEqualTo(original.sipPort());
            gateway.stopProtocol("D1", "GB28181", 1);
            assertThat(registry.gbDevice("D1")).isNotNull();
            gateway.stopProtocol("D1", "GB28181", 2);
            assertThat(registry.openSocketCount()).isZero();
        } finally {
            gateway.close();
        }
    }

    @Test
    void rc3SoapDiscoveryAndRtspPortsAreActuallyUsed() throws Exception {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(false), new Properties(), null);
        ObjectNode cfg = StrictJson.obj();
        var host = java.net.InetAddress.getByName("127.0.0.1");
        try (var soap = new java.net.ServerSocket(0, 1, host);
             var rtsp = new java.net.ServerSocket(0, 1, host);
             var discovery = new java.net.DatagramSocket(0, host)) {
            cfg.putObject("network").put("mode", "SHARED_IP")
                    .put("soapPort", soap.getLocalPort()).put("rtspPort", rtsp.getLocalPort())
                    .put("discoveryPort", discovery.getLocalPort());
        }
        var gateway = new LoopbackDeviceProtocolGateway(registry);
        try {
            gateway.startProtocol("D1", "ONVIF", cfg, 1);
            var ep = registry.onvifDevice("D1");
            assertThat(ep.soapUri().getPort()).isEqualTo(cfg.at("/network/soapPort").asInt());
            assertThat(ep.discoveryAddress().getPort()).isEqualTo(cfg.at("/network/discoveryPort").asInt());
            assertThat(ep.mainRtspByChannel().get("C1").getPort()).isEqualTo(cfg.at("/network/rtspPort").asInt());
            gateway.stopProtocol("D1", "ONVIF", 1);
            assertThat(registry.openSocketCount()).isZero();
        } finally {
            gateway.close();
        }
    }

    @Test
    void sameOwnerCannotOccupyOnePortForTwoProtocols() {
        ResourceRegistry ports = new ResourceRegistry(null, policy(false));
        ports.reserve("127.0.0.1", 8100, "TCP", "ONVIF_SOAP", false, null, owner("A"));
        assertThatThrownBy(() -> ports.reserve("127.0.0.1", 8100, "TCP", "RTSP", false, null, owner("A")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RTSP_TCP", "RTSP_UDP"})
    void failedRtspNegotiationReleasesConnectedClientAndAccounting(String transport) {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(false), new Properties(), null);
        URI soap = URI.create("http://127.0.0.1:9080/onvif/device_service");
        URI stream = URI.create("rtsp://127.0.0.1:8554/lab");
        registry.registerOnvifDevice(new LoopbackProtocolRegistry.OnvifDeviceEndpoint(
                "D1", "IPC", "epr", soap, null, "test", "fixture", false, Map.of("C1", stream), Map.of(), 1));
        var gateway = new LoopbackMediaSessionGateway(registry);
        try (var soapDependency = mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(soap), any())).thenReturn(soap);
            when(client.profiles(eq(soap), any())).thenReturn(List.of(
                    new OnvifClient.Profile("C1-main", "Main", "H264", "640", "480", "25")));
            when(client.streamUri(eq(soap), eq("C1-main"), any())).thenReturn(stream);
        }); var rtspDependency = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (rtsp, ctx) ->
                doThrow(new IOException("RTSP rejected")).when(rtsp).setupAndPlay())) {
            var result = gateway.startSession(new MediaSessionGateway.SessionContext("S1", "L1", "M1", "ONVIF",
                    "D1", "C1", "P1", transport, StrictJson.obj().put("type", "LIVE"), 800, true));
            assertThat(result.issue().path("code").asText()).isEqualTo("UNREACHABLE");
            assertThat(registry.openSocketCount()).isZero();
            assertThat(registry.activeSessionBufferCount()).isZero();
            assertThat(rtspDependency.constructed()).hasSize(1);
            verify(rtspDependency.constructed().get(0)).teardown();
        } finally {
            gateway.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"GB28181,sipPort,UDP", "ONVIF,soapPort,TCP"})
    void liveReconfigurationChecksBothPreviewAndApplyAndTransfersOwnership(
            String protocol, String portName, String transport, @TempDir Path dir) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("v2.adapters", "mock");
        properties.setProperty("v2.allowPrivate", "true");
        try (var app = new V2Application(dir, "run", "control", "preview", false, properties)) {
            var devices = app.devices();
            ObjectNode create = StrictJson.obj().put("templateId", "fixed").put("startNow", true);
            ObjectNode overrides = create.putObject("overrides");
            overrides.putArray("protocols").add(protocol);
            ObjectNode network = overrides.putObject("network").put("mode", "SHARED_IP")
                    .put("bindIp", "127.0.0.1").put(portName, 5091);
            String a = devices.createDeviceDirectly("S1", create.put("name", "A"), null);
            network.put(portName, 5092);
            String b = devices.createDeviceDirectly("S1", create.put("name", "B"), null);
            assertThat(app.ports().listPorts(null, 5091, transport)).singleElement()
                    .satisfies(row -> assertThat(row.at("/owners/0/id").asText()).isEqualTo(a));
            ObjectNode change = StrictJson.obj().put("apply", "NOW");
            ObjectNode next = change.putObject("patch").putObject("network").put("mode", "SHARED_IP")
                    .put("bindIp", "0.0.0.0").put(portName, 5091);
            assertThatThrownBy(() -> devices.previewConfigure("S1", b, 1L, change, "bad"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
            assertThat(app.ports().listPorts(null, 5092, transport)).hasSize(1);
            next.put(portName, 5093);
            var plan = devices.previewConfigure("S1", b, 1L, change, "good");
            assertThat(app.ports().listPorts(null, 5093, transport)).isEmpty();
            var op = devices.executeConfigure(app.operations(), "cfg", "good", "S1", b, 1L,
                    plan.path("planId").asText(), change);
            var result = app.operations().awaitTerminal(op.path("operationId").asText(), 3000);
            assertThat(result.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.ports().listPorts("0.0.0.0", 5093, transport)).singleElement()
                    .satisfies(row -> assertThat(row.at("/owners/0/id").asText()).isEqualTo(b));
            assertThat(app.ports().listPorts(null, 5092, transport)).isEmpty();
            next.put(portName, 5091);
            devices.patchDeviceDirectly("S1", b, (ObjectNode) change.path("patch"), "LATER");
            var apply = StrictJson.obj().put("revision", 3L).put("action", "APPLY");
            assertThatThrownBy(() -> devices.previewApply("S1", b, 3L, apply, "apply"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
            assertThat(app.ports().listPorts(null, 5093, transport)).hasSize(1);
        }
    }

    @Test
    void pendingSwapProtectsRollbackAcrossOwnersAndReleasesPartialFailures() {
        ResourceRegistry ports = new ResourceRegistry(null, policy(true));
        ports.reserve("127.0.0.1", 5900, "UDP", "SIP", false, null, owner("a"));
        ports.reserve("127.0.0.1", 5901, "TCP", "RTSP", false, null, owner("b"));
        Runnable replacement = () -> ports.reserve("0.0.0.0", 5902, "UDP", "SIP", false, null, owner("a"));
        try (var pending = ports.replace("a", replacement)) {
            assertThat(ports.findConflict("0.0.0.0", 5900, "UDP", false, null, "c")).isPresent();
            assertThatThrownBy(() -> ports.reserve("127.0.0.1", 5900, "UDP", "SIP", false, null, owner("c")))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        }
        assertThat(ports.listPorts(null, 5902, null)).isEmpty();
        assertThatThrownBy(() -> ports.replace("a", () -> {
            replacement.run();
            ports.reserve("0.0.0.0", 5901, "TCP", "RTSP", false, null, owner("a"));
        })).isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(ports.listPorts(null, null, null)).extracting(row -> row.path("port").asInt())
                .containsExactly(5900, 5901);
        try (var pending = ports.replace("a", replacement)) {
            pending.commit();
        }
        assertThat(ports.findConflict("127.0.0.1", 5900, "UDP", false, null, "c")).isEmpty();
    }

    private static ObjectNode owner(String id) {
        return StrictJson.obj().put("kind", "PEER").put("id", id).put("sceneId", "S1");
    }
}
