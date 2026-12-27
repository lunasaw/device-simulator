package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Capabilities and execution must agree before any operation or protocol session is created. */
class CapabilityPreflightTest extends PeerLabFixture {
    private ObjectNode capability(Map<String, String> filters) throws Exception {
        var rows = read("capabilities", filters).path("items");
        assertThat(rows).hasSize(1);
        return schema("DS2Capability", (ObjectNode) rows.get(0));
    }

    private ObjectNode quick(String protocol, String role, ObjectNode target) {
        return obj().put("viewId", VIEW).put("protocol", protocol).put("role", role).set("target", target);
    }

    private void rejected(String action, String lab, ObjectNode request, int status, String code) {
        assertThatThrownBy(() -> write(action, lab, request)).isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code", "effect").containsExactly(status, code, "NONE");
        assertThatThrownBy(() -> app.operations().getByRequest(lastRequestId()))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND");
        assertThat(outbound).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"IPC", "LOWER"})
    void quickChannelTargetMustKeepGeneration(End owner) {
        ObjectNode channel = obj().put("kind", "CHANNEL").put("sceneId", SCENE).put("generation", 999)
                .put("id", owner.device() ? "C1" : "L7").put(owner.device() ? "deviceId" : "peerId", ids.get(owner));
        rejected("quickPair", null, quick("GB28181", "GB_UPPER", channel), 410, "EXPIRED");
        assertThat(labs.listLabs(SCENE, VIEW, null)).isEmpty();
    }

    @Test
    void currentChannelGenerationRemainsOnTheManagedTarget() throws Exception {
        String device = ids.get(IPC);
        long generation = app.devices().getDevice(SCENE, device).at("/status/generation").asLong();
        ObjectNode channel = obj().put("kind", "CHANNEL").put("id", "C1").put("deviceId", device)
                .put("sceneId", SCENE).put("generation", generation);
        var operation = success(write("quickPair", null, quick("GB28181", "GB_UPPER", channel)));
        var pair = labs.getLab(SCENE, operation.path("labId").asText()).path("pair");
        assertThat(pair.at("/initiator/generation").asLong()).isEqualTo(generation);
        assertThat(pair.path("channelId").asText()).isEqualTo("C1");
    }

    @Test
    void quickCapabilityChecksAmbiguityEvenWithAnExplicitPeerFilter() throws Exception {
        app.peers().createPeerDirectly(SCENE, config("LOCAL", "GB_UPPER").put("gbId", "34020000002000000799"), true);
        outbound.clear();
        var cap = capability(Map.of("sceneId", SCENE, "deviceId", ids.get(IPC),
                "peerId", ids.get(UPPER), "action", "quickPair"));
        rejected("quickPair", null, quick("GB28181", "GB_UPPER", target(IPC)), 409, "AMBIGUOUS");
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("code").asText()).isEqualTo("AMBIGUOUS");
        assertThat(outbound).isEmpty();
        assertThat(labs.listLabs(SCENE, VIEW, null)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"GB28181,GB_UPPER,UPPER", "ONVIF,ONVIF_CLIENT,CLIENT"})
    void bareQuickPairDoesNotRequireAnExplicitController(String protocol, String role, End expected) throws Exception {
        var cap = capability(Map.of("sceneId", SCENE, "deviceId", ids.get(IPC),
                "protocol", protocol, "role", role, "action", "quickPair"));
        assertThat(labs.listLabs(SCENE, VIEW, null)).isEmpty();
        assertThat(outbound).isEmpty();
        var result = success(write("quickPair", null, quick(protocol, role, target(IPC))));
        assertThat(result.path("peerId").asText()).isEqualTo(ids.get(expected));
        assertThat(cap.path("available").asBoolean()).as(cap.toString()).isTrue();
        assertThat(cap.path("target")).isEqualTo(target(IPC));
        assertThat(cap.path("source").asText()).isEqualTo("LOCAL");
        assertThat(cap.path("role").asText()).isEqualTo(role);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TALK", "BROADCAST"})
    void unsupportedAudioRejectedBeforeCreatingSession(String type) throws Exception {
        String lab = open(C1, true);
        var body = obj().put("transport", "UDP");
        body.putObject("media").put("type", type).put("audio", "BUILTIN");
        rejected("play", lab, body, 422, "UNSUPPORTED");
        assertThat(labs.listSessions(SCENE, null, lab, null)).isEmpty();
        assertThat(labs.extract(SCENE, lab, obj().put("scope", "ALL")).path("steps")).isEmpty();
    }

    @Test
    void declaredSOnlyDeviceCannotClaimProfileG() throws Exception {
        var patch = obj();
        patch.putArray("profiles").add("S");
        app.devices().patchDeviceDirectly(SCENE, ids.get(IPC), patch, "NOW");
        String lab = open(C7a, true);
        var cap = capability(Map.of("sceneId", SCENE, "labId", lab, "action", "query", "profile", "G"));
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("code").asText()).isEqualTo("UNSUPPORTED");
        assertThat(cap.path("profiles")).noneMatch(p -> "G".equals(p.asText()));
        var allowed = capability(Map.of("sceneId", SCENE, "labId", lab, "action", "query", "profile", "S"));
        assertThat(allowed.path("available").asBoolean()).isTrue();
        assertThat(allowed.at("/profiles/0").asText()).isEqualTo("S");
        assertThat(outbound).isEmpty();
    }

    @Test
    void requestedProfileMustAlsoBeEnabledOnTheClient() throws Exception {
        var cfg = config("LOCAL", "ONVIF_CLIENT");
        cfg.putArray("profiles").add("T");
        String peer = app.peers().createPeerDirectly(SCENE, valid("createPeer", cfg), true);
        var patch = obj();
        patch.putArray("profiles").add("T").add("G").add("M");
        app.devices().patchDeviceDirectly(SCENE, ids.get(IPC), patch, "NOW");
        var denied = capability(Map.of("sceneId", SCENE, "peerId", peer,
                "deviceId", ids.get(IPC), "action", "query", "profile", "G"));
        assertThat(denied.path("available").asBoolean()).isFalse();
        assertThat(denied.path("code").asText()).isEqualTo("UNSUPPORTED");
        var allowed = capability(Map.of("sceneId", SCENE, "peerId", peer,
                "deviceId", ids.get(IPC), "action", "query", "profile", "T"));
        assertThat(allowed.path("available").asBoolean()).isTrue();
        assertThat(allowed.at("/profiles/0").asText()).isEqualTo("T");
    }
}
