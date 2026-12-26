package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SceneActivationRegressionTest extends PeerConfigFixture {
    private String device(int port, boolean start) {
        var body = obj().put("templateId", "ptz").put("startNow", start);
        var overrides = body.putObject("overrides");
        overrides.putArray("protocols").add("GB28181");
        overrides.set("network", network("127.0.0.1", port));
        return app.devices().createDeviceDirectly(SCENE, body, null);
    }

    private ObjectNode preview() throws Exception {
        return checkSchema("DS2Plan", request("runScene", null, obj().put("action", "START"), 1L, null, false));
    }

    private ObjectNode execute(ObjectNode plan) throws Exception {
        return request("runScene", null, obj().put("action", "START"), 1L, plan.required("planId").asText(), false);
    }

    private void claim(int port) {
        app.ports().reserve("127.0.0.1", port, "UDP", "SIP", false, null,
                obj().put("kind", "DEVICE").put("id", "D999").put("sceneId", SCENE));
    }

    @Test
    void planRejectsPortCollisionsBetweenPeersAndDevicesWithoutActivation() throws Exception {
        open();
        String id = create(upper().set("network", network("127.0.0.1", 16500)));
        String device = device(16500, false);
        var plan = preview();
        assertThat(plan.path("executable").asBoolean(true)).isFalse();
        assertThat(plan.at("/issues/0/code").asText()).isEqualTo("RESOURCE_CONFLICT");
        assertThatThrownBy(() -> execute(plan)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("STALE_PLAN");
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("STOPPED");
        assertThat(app.devices().getDevice(SCENE, device).at("/status/power").asText()).isEqualTo("OFF");
        assertThat(gateway.launches).isEmpty();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @Test
    void portClaimedAfterPreviewIsRejectedBeforeAnyListenerStarts() throws Exception {
        open();
        String id = create(upper());
        device(16501, false);
        var plan = preview();
        assertThat(plan.path("executable").asBoolean()).isTrue();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        claim(16501);
        assertThatThrownBy(() -> execute(plan)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(gateway.launches).isEmpty();
        assertThat(service.generation(SCENE, id)).isZero();
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
    }

    @Test
    void failureDuringDeviceStartupReleasesNewListenersAndKeepsExistingOnes() throws Exception {
        open();
        String runningPeer = create(upper().set("network", network("127.0.0.1", 16502)));
        power(runningPeer, "START");
        String startingPeer = create(upper().put("gbId", "31011500002000000042")
                .set("network", network("127.0.0.1", 16503)));
        String running = device(16504, true);
        String starting = device(16505, false);
        String last = device(16506, false);
        var initial = app.ports().listPorts(null, null, null);
        var plan = preview();
        assertThat(plan.path("executable").asBoolean()).isTrue();
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(initial);
        gateway.whileStarting = () -> claim(16506);
        var op = execute(plan);
        assertThat(op.path("state").asText()).isEqualTo("FAILED");
        assertThat(op.at("/issue/code").asText()).isEqualTo("RESOURCE_CONFLICT");
        assertThat(peer(startingPeer).at("/status/state").asText()).isEqualTo("STOPPED");
        assertThat(peer(runningPeer).at("/status/state").asText()).isEqualTo("READY");
        assertThat(service.generation(SCENE, runningPeer)).isOne();
        assertThat(app.devices().getDevice(SCENE, running).at("/status/power").asText()).isEqualTo("ON");
        assertThat(app.devices().getDevice(SCENE, starting).at("/status/power").asText()).isEqualTo("OFF");
        assertThat(app.devices().getDevice(SCENE, last).at("/status/power").asText()).isEqualTo("OFF");
        assertThat(app.scenes().getScene(SCENE).path("state").asText()).isEqualTo("STOPPED");
        assertThat(app.ports().listPorts(null, 16506, null)).hasSize(1);
        gateway.whileStarting = null;
        app.ports().releaseOwner("D999");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(initial);
        success(execute(preview()));
        assertThat(app.ports().listPorts(null, null, null)).hasSize(5);
        assertThat(peer(startingPeer).at("/status/state").asText()).isEqualTo("READY");
        assertThat(app.devices().getDevice(SCENE, last).at("/status/power").asText()).isEqualTo("ON");
    }

    @Test
    void failedSceneStartReturnsNewlyClaimedIdentitiesToPreserveImports() throws Exception {
        open();
        create(upper());
        String original = device(16510, false);
        var gb = app.devices().getDevice(SCENE, original).at("/saved/identity/gbId").asText();
        var config = obj().put("templateId", "ptz").put("startNow", false);
        config.putObject("overrides").putArray("protocols").add("GB28181");
        var identity = obj().put("gbId", gb);
        app.devices().createDeviceForPreserveImport(SCENE, config, identity);
        app.devices().deleteDeviceDirectly(SCENE, original);
        device(16511, false);
        gateway.whileStarting = () -> claim(16511);
        var failed = execute(preview());
        assertThat(failed.at("/issue/code").asText()).isEqualTo("RESOURCE_CONFLICT");
        assertThat(app.devices().createDeviceDirectly(SCENE, config, identity)).isNotBlank();
    }

    @Test
    void rollbackPreservesIndependentlyPoweredProtocolWhileRevertingDevicePower() throws Exception {
        open();
        create(upper().set("network", network("127.0.0.1", 16507)));
        String partial = device(16508, false);
        String op = app.devices().protocolPower(app.operations(), "protocol-on", "preexisting", SCENE,
                partial, "GB28181", "START").required("operationId").asText();
        success(app.operations().awaitTerminal(op, 3000));
        device(16509, false);
        var initial = app.ports().listPorts(null, null, null);
        gateway.whileStarting = () -> claim(16509);
        var result = execute(preview());
        assertThat(result.at("/issue/code").asText()).isEqualTo("RESOURCE_CONFLICT");
        var state = app.devices().getDevice(SCENE, partial).path("status");
        assertThat(state.path("power").asText()).isEqualTo("OFF");
        assertThat(state.path("gb").asText()).isEqualTo("READY");
        app.ports().releaseOwner("D999");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(initial);
    }
}
