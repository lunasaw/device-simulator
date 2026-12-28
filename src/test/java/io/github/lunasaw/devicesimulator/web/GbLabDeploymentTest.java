package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GbLabDeploymentTest {
    @Test void bothFixedAndAutomaticListenersRespectTheDeploymentRange() {
        var props = new Properties();
        props.setProperty("v2.listenPortRange", "20100-20102");
        var ports = new ResourceRegistry(null, new DeploymentPolicy(props));
        var owner = obj().put("id", "D1").put("kind", "DEVICE");
        assertThatThrownBy(() -> ports.reserve("127.0.0.1", 5060, "UDP", "SIP", false, null, owner))
                .isInstanceOf(V2Exception.class).hasMessageContaining("20100-20102");
        assertThatThrownBy(() -> ports.reserve("127.0.0.1", 20103, "UDP", "SIP", false, null, owner))
                .isInstanceOf(V2Exception.class);
        assertThat(ports.reserve("127.0.0.1", 20100, "UDP", "SIP", false, null, owner)).isEqualTo(20100);
        assertThat(ports.reserve("127.0.0.1", null, "UDP", "SIP", false, null, owner,
                new ResourceRegistry.AutoPort(20000, 20999, 20002))).isBetween(20101, 20102);
    }

    @ParameterizedTest @ValueSource(strings = {"0-20100", "20100-65536", "20400-20399", "abc", "20100-20100"})
    void rejectsInvalidDeploymentRanges(String value) {
        var props = new Properties();
        props.setProperty("v2.listenPortRange", value);
        assertThatThrownBy(() -> new DeploymentPolicy(props)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void existingDeploymentsKeepTheirFixedPortsAndLoopbackDefault(@TempDir Path dir) throws Exception {
        try (var mount = Main.openV2(dir)) {
            var ports = mount.app().ports();
            var owner = obj().put("id", "D1");
            assertThat(ports.reserve("127.0.0.1", 5060, "UDP", "SIP", false, null, owner)).isEqualTo(5060);
            assertThatThrownBy(() -> ports.reserve("0.0.0.0", 5061, "UDP", "SIP", false, null, owner))
                    .isInstanceOf(V2Exception.class);
        }
    }

    @Test void localOnvifObserverCanBeSelectedOnlyWhenEnabled(@TempDir Path dir) throws Exception {
        var observer = obj().put("name", "Client").put("role", "ONVIF_CLIENT").put("source", "EXTERNAL")
                .put("targetRef", "voglander-onvif");
        try (var mount = Main.openV2(dir.resolve("disabled"))) {
            assertThatThrownBy(() -> mount.app().peers().createPeerDirectly("S1", observer.deepCopy(), true))
                    .isInstanceOf(V2Exception.class);
        }
        try (var mount = Main.openV2(dir.resolve("lab"), null, null,
                Map.of("DS_V2_VOGLANDER_ONVIF_CLIENT", "1", "DS_V2_START_SCENES", "S1"))) {
            String peer = mount.app().peers().createPeerDirectly("S1", observer, true);
            assertThat(mount.app().peers().getPeer("S1", peer).at("/active/targetRef").asText())
                    .isEqualTo("voglander-onvif");
        }
    }

    @Test void explicitLabSettingsApplyToTheUnifiedConsole(@TempDir Path dir) throws Exception {
        var env = Map.of("DS_V2_LISTEN_PORT_RANGE", "20100-20109",
                "DS_V2_ALLOW_PRIVATE", "true", "DS_V2_START_SCENES", "S1");
        try (var mount = Main.openV2(dir, null, null, env)) {
            var ports = mount.app().ports();
            var owner = obj().put("id", "D1");
            assertThat(ports.reserve("0.0.0.0", null, "UDP", "SIP", false, null, owner)).isBetween(20100, 20109);
            assertThatThrownBy(() -> ports.reserve("127.0.0.1", 5060, "UDP", "SIP", false, null, owner))
                    .isInstanceOf(V2Exception.class);
            assertThat(mount.app().scenes().getScene("S1").path("state").asText()).isEqualTo("RUNNING");
        }
    }
}
