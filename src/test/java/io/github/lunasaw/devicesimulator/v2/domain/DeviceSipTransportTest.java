package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.CapabilityCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

/** Phase 3 SIP transport isolation: UDP and TCP must strictly match without silent downgrade, while TCP pairs connect and register over real SIP TCP. */
class DeviceSipTransportTest {
    private static final String SCENE = "S1";
    private V2Application app;
    private DeviceService devices;
    private String upper;

    @BeforeEach
    void start(@TempDir Path dir) {
        app = new V2Application(dir, "sip-transport", "test", "page", false, new Properties());
        devices = app.devices();
        upper = app.peers().createPeerDirectly(SCENE,
                obj().put("name", "Upper").put("source", "LOCAL").put("role", "GB_UPPER"), true);
    }

    @AfterEach
    void close() {
        app.close();
    }

    private ObjectNode create(String transport) {
        var body = obj().put("templateId", "ptz").put("startNow", true);
        body.putObject("overrides").putArray("uppers").addObject().put("peerId", upper).put("transport", transport);
        var validator = new OpenApiSchemaValidator(app.catalog());
        assertThat(validator.validate(app.catalog().operation("createDevice").requestBodySchema(), body)).isEmpty();
        return body;
    }

    @Test
    void gbTcpRequestedOnDeviceBindingCannotCreateARegisteredUdpDevice() {
        var body = create("TCP");
        var plan = devices.previewCreate(SCENE, body, "create-tcp");
        assertThat(plan.path("executable").asBoolean()).isFalse();
        assertThat(plan.at("/issues/0/code").asText()).isEqualTo("UNSUPPORTED");
        assertThatThrownBy(() -> devices.createDeviceDirectly(SCENE, body, null)).isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
        assertThat(devices.countDevices(SCENE)).isZero();
    }

    @Test
    void deviceSipListenerCannotSilentlyDowngradeTcpToUdp() {
        var body = create("UDP");
        ((ObjectNode) body.path("overrides")).putObject("network").put("mode", "SHARED_IP").put("transport", "TCP");
        var plan = devices.previewCreate(SCENE, body, "listener-tcp");
        assertThat(plan.path("executable").asBoolean()).isFalse();
        assertThat(plan.at("/issues/0/code").asText()).isEqualTo("UNSUPPORTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOW", "LATER"})
    void cannotReplaceUdpBindingWithUnsupportedTcp(String apply) {
        String id = devices.createDeviceDirectly(SCENE, create("UDP"), null);
        ObjectNode patch = (ObjectNode) create("TCP").path("overrides");
        var request = obj().put("apply", apply);
        request.set("patch", patch);
        long revision = devices.deviceRevision(SCENE, id);
        assertThatThrownBy(() -> devices.previewConfigure(SCENE, id, revision, request, "edit-tcp"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        assertThatThrownBy(() -> devices.patchDeviceDirectly(SCENE, id, patch, apply))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        var view = devices.getDevice(SCENE, id);
        assertThat(view.path("revision").asLong()).isEqualTo(revision);
        assertThat(view.at("/saved/uppers/0/transport").asText()).isEqualTo("UDP");
        assertThat(view.at("/active/uppers/0/transport").asText()).isEqualTo("UDP");
        assertThat(view.at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
    }

    @Test
    void previouslySavedTcpBindingCannotBeAppliedButCanBeDiscarded() {
        String id = devices.createDeviceDirectly(SCENE, create("UDP"), null);
        devices.patchDeviceDirectly(SCENE, id, obj().put("name", "pending"), "LATER");
        var record = devices.requireRecord(SCENE, id);
        ((ObjectNode) record.saved.at("/uppers/0")).put("transport", "TCP");
        var body = obj().put("revision", record.revision).put("action", "APPLY");
        assertThatThrownBy(() -> devices.previewApply(SCENE, id, record.revision, body, "apply-tcp"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        var discard = devices.previewApply(SCENE, id, record.revision, body.put("action", "DISCARD"), "discard-tcp");
        assertThat(discard.path("executable").asBoolean()).isTrue();
        assertThat(devices.getDevice(SCENE, id).at("/active/uppers/0/transport").asText()).isEqualTo("UDP");
    }

    @Test
    void staleRegisteredStateDoesNotMakeAnUnsupportedBindingPlayable() {
        String id = devices.createDeviceDirectly(SCENE, create("UDP"), null);
        var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
        var filters = Map.of("sceneId", SCENE, "deviceId", id, "peerId", upper,
                "channelId", "C1", "sipTransport", "UDP", "action", "play");
        assertThat(caps.query(filters).get(0).path("available").asBoolean()).isTrue();
        var pair = obj().put("protocol", "GB28181").put("channelId", "C1");
        pair.putObject("initiator").put("kind", "DEVICE").put("id", id).put("sceneId", SCENE);
        pair.putObject("responder").put("kind", "PEER").put("id", upper).put("sceneId", SCENE);
        String lab = app.labs().openLabDirectly(SCENE, "v", pair);
        // Legacy records could contain TCP together with a REGISTERED state obtained on UDP.
        ((ObjectNode) devices.requireRecord(SCENE, id).active.at("/uppers/0")).put("transport", "TCP");
        var cap = caps.query(filters).get(0);
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("code").asText()).isEqualTo("UNSUPPORTED");
        var body = obj().put("transport", "UDP");
        body.putObject("media").put("type", "LIVE");
        assertThatThrownBy(() -> app.labs().play(app.operations(), "play-tcp", "play-tcp", SCENE, lab, body))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        assertThat(app.labs().listSessions(SCENE, null, lab, null)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REGISTER", "RENEW"})
    void manualRegistrationCannotReuseAUdpBindingAfterATransportChange(String action) {
        String id = devices.createDeviceDirectly(SCENE, create("UDP"), null);
        var record = devices.requireRecord(SCENE, id);
        String bindingId = record.bindingsByPeer.get(upper).path("bindingId").asText();
        ((ObjectNode) record.active.at("/uppers/0")).put("transport", "TCP");
        var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
        var filters = Map.of("sceneId", SCENE, "deviceId", id, "peerId", upper, "action", "registration");
        assertThat(caps.query(filters).get(0).path("code").asText()).isEqualTo("UNSUPPORTED");
        assertThatThrownBy(() -> devices.registration(app.operations(), "reg-tcp", "reg-tcp", SCENE,
                id, bindingId, obj().put("action", action))).isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");
    }

    @Test
    void existingTcpConfigurationCannotStartAUdpListener() {
        String id = devices.createDeviceDirectly(SCENE, create("UDP").put("startNow", false), null);
        ((ObjectNode) devices.requireRecord(SCENE, id).active.at("/uppers/0")).put("transport", "TCP");
        assertThatThrownBy(() -> devices.setPowerDirectly(SCENE, id, "START"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        var state = devices.getDevice(SCENE, id).path("status");
        assertThat(state.path("power").asText()).isEqualTo("OFF");
        assertThat(state.path("gb").asText()).isEqualTo("STOPPED");
    }

    @Test
    void matchedSipTcpUpperAndDeviceRegisterOverRealTcpWithoutUdpDowngrade(@TempDir Path tcpDir) {
        try (V2Application tcpApp = V2Application.withLoopbackAdapters(
                tcpDir, "sip-tcp-real", "test", "page", false, new Properties())) {
            ObjectNode tcpUpperCfg = obj().put("name", "TCP-Upper").put("source", "LOCAL").put("role", "GB_UPPER");
            tcpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "TCP");
            String tcpUpper = tcpApp.peers().createPeerDirectly(SCENE, tcpUpperCfg, true);
            assertThat(tcpApp.peers().getPeer(SCENE, tcpUpper).at("/status/transport").asText()).isEqualTo("TCP");

            // Mismatched UDP device binding to TCP upper MUST be rejected without silent downgrade/upgrade
            ObjectNode udpBody = obj().put("templateId", "ptz").put("startNow", true);
            udpBody.putObject("overrides").putArray("uppers").addObject().put("peerId", tcpUpper).put("transport", "UDP");
            assertThatThrownBy(() -> tcpApp.devices().createDeviceDirectly(SCENE, udpBody, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            // Matched TCP device registers over real SIP TCP without creating any UDP SIP listener
            ObjectNode tcpBody = obj().put("templateId", "ptz").put("startNow", true);
            ObjectNode ov = tcpBody.putObject("overrides");
            ov.putArray("protocols").add("GB28181");
            ov.putArray("uppers").addObject().put("peerId", tcpUpper).put("transport", "TCP");
            ov.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "TCP");
            String devId = tcpApp.devices().createDeviceDirectly(SCENE, tcpBody, null);

            var devView = tcpApp.devices().getDevice(SCENE, devId);
            assertThat(devView.at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
            assertThat(devView.at("/status/bindings/0/transport").asText()).isEqualTo("TCP");
            assertThat(tcpApp.ports().listPorts("127.0.0.1", null, "UDP")).isEmpty();
            assertThat(tcpApp.peers().registrations(SCENE, tcpUpper)).singleElement().satisfies(row -> {
                assertThat(row.path("transport").asText()).isEqualTo("TCP");
                assertThat(row.at("/state/state").asText()).isEqualTo("REGISTERED");
                assertThat(row.path("authenticated").asBoolean()).isTrue();
            });

            var caps = new CapabilityCatalog(tcpApp.catalog(), tcpApp.labs()::checkCapability);
            assertThat(caps.query(Map.of("sceneId", SCENE, "deviceId", devId, "peerId", tcpUpper,
                    "channelId", "C1", "sipTransport", "TCP", "action", "play")).get(0).path("available").asBoolean()).isTrue();
            assertThat(caps.query(Map.of("sceneId", SCENE, "deviceId", devId, "peerId", tcpUpper,
                    "channelId", "C1", "sipTransport", "UDP", "action", "play")).get(0).path("code").asText()).isEqualTo("UNSUPPORTED");
        }
    }
}
