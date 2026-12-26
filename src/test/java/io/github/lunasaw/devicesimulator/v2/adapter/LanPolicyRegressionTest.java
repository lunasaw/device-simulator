package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.*;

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

    @Test
    void failedOnvifBindDoesNotLeakAnRtspListenerOrReplaceOtherDevice() throws Exception {
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(policy(false), new Properties(), null);
        var gateway = new LoopbackDeviceProtocolGateway(registry);
        try (var occupied = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            ObjectNode config = StrictJson.obj();
            config.putObject("network").put("mode", "SHARED_IP").put("onvifPort", occupied.getLocalPort());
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
            assertThat(registry.gbDevice("D1").bindIp()).isEqualTo("192.168.100.7");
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

    private static ObjectNode owner(String id) {
        return StrictJson.obj().put("kind", "PEER").put("id", id).put("sceneId", "S1");
    }
}
