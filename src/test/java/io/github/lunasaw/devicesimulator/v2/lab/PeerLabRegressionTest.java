package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

/** Design 4.3–4.4, 6.6 and 8.3. These tests verify service decisions, not live protocol interoperability. */
class PeerLabRegressionTest extends PeerLabFixture {

    @ParameterizedTest
    @CsvSource({"IPC,LOWER", "UPPER,IPC", "EXT_DEVICE,EXT_UPPER", "IPC,CLIENT", "IPC,SPARE"})
    void invalidPairIsRejectedBeforeOpening(End initiator, End responder) throws Exception {
        rejected("openLab", null, pairing("GB28181", initiator, responder), 422, "ROLE_MISMATCH");
    }

    // quickPair names a target and a LOCAL role, so it cannot name two external parties or force a reversed pair.
    @ParameterizedTest
    @CsvSource({"IPC,GB_LOWER", "IPC,GB_DEVICE", "IPC,ONVIF_CLIENT", "UPPER,GB_UPPER", "EXT_DEVICE,GB_LOWER"})
    void invalidQuickPairNeverCreatesACounterpart(End end, String role) throws Exception {
        ObjectNode quick = obj().put("viewId", VIEW).put("protocol", "GB28181").put("role", role);
        quick.set("target", target(end));
        rejected("quickPair", null, quick, 422, "ROLE_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"openLab", "quickPair"})
    void bothEntrypointsCheckTheEnabledProtocol(String action) throws Exception {
        ObjectNode request = obj().put("templateId", "ptz").put("startNow", true);
        request.putObject("overrides").putArray("protocols").add("ONVIF");
        String onvifOnly = app.devices().createDeviceDirectly(SCENE, valid("createDevice", request), null);
        ObjectNode body = pairing("GB28181", IPC, UPPER);
        ObjectNode device = (ObjectNode) body.at("/pair/initiator");
        device.put("id", onvifOnly);
        if ("quickPair".equals(action)) {
            body = obj().put("viewId", VIEW).put("protocol", "GB28181").put("role", "GB_UPPER");
            body.set("target", device);
        }
        rejected(action, null, body, 422, "ROLE_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"initiator", "responder"})
    void pairCannotClaimAnEndpointFromAnotherScene(String side) throws Exception {
        ObjectNode body = pairing("GB28181", IPC, UPPER);
        ((ObjectNode) body.at("/pair/" + side)).put("sceneId", "S2");
        rejected("openLab", null, body, 403, "TARGET_DENIED");
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void legalObservationCanBeReusedAndClosedWithoutStartingMedia(Route route) throws Exception {
        String lab = open(route, false);
        assertThat(open(route, false)).isEqualTo(lab);
        assertThat(labs.listLabs(SCENE, VIEW, null)).hasSize(1);
        assertThat(labs.listAllSessions(null)).isEmpty();
        assertThat(outbound).isEmpty();
        success(write("closeLab", lab, obj().put("viewId", VIEW)));
        assertThat(labs.getLab(SCENE, lab).hasNonNull("closedAt")).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void ptzCannotDefaultToAChannel(Route route) throws Exception {
        rejected("remotePtz", open(route, false), obj().put("action", "STOP"), 422,
                route.externalController() ? "ROLE_MISMATCH" : "PRECONDITION");
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void playCannotDefaultToAChannel(Route route) throws Exception {
        rejected("play", open(route, false), route.live(false), 422,
                route.externalController() ? "ROLE_MISMATCH" : "PRECONDITION");
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C3", "C4", "C5", "C6", "C7b"})
    void absentBusinessReplyIsNotACompleteEmptyDirectory(Route route) throws Exception {
        String lab = open(route, false);
        if (route == C5) {
            rejected("query", lab, route.query(), 422, "ROLE_MISMATCH");
            return;
        }
        queryTimeout = true;
        ObjectNode op = write("query", lab, route.query());
        ObjectNode result = queryResult(lab, op);
        assertAll(route.name(),
                () -> assertThat(result.path("complete").booleanValue()).as("queryResult %s", result).isFalse(),
                () -> assertThat(op.path("state").asText()).isEqualTo("FAILED"),
                () -> assertThat(result.at("/issue/code").asText()).isEqualTo("TIMEOUT"),
                () -> assertThat(outbound).containsExactly("query"));
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C3", "C4", "C6"})
    void gbQueryIsOwnedByTheUpperAndAddressedToTheManagedPeer(Route route) throws Exception {
        String lab = open(route, false);
        queryTimeout = true;
        ObjectNode op = write("query", lab, route.query());
        JsonNode events = read("timeline", Map.of("labId", lab, "operationId", op.path("operationId").asText())).path("items");
        JsonNode steps = extract(lab).path("steps");
        assertThat(events).isNotEmpty();
        assertThat(steps).hasSize(1);
        assertAll(route.name(),
                () -> assertThat(events.get(0).at("/actor/id").asText()).isEqualTo(ids.get(route.controller)),
                () -> assertThat(events.get(0).at("/recipient/id").asText()).isEqualTo(ids.get(route.managed)),
                () -> assertThat(steps.get(0).at("/actor/id").asText()).isEqualTo(ids.get(route.controller)),
                () -> assertThat(steps.get(0).at("/target/id").asText()).isEqualTo(ids.get(route.managed)),
                () -> assertThat(steps.get(0).path("owner").asText()).isEqualTo("SIMULATOR"));
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C1", "C3", "C4", "C6", "C7a", "C7b"})
    void liveSessionAndExtractIdentifyTheManagedChannel(Route route) throws Exception {
        String lab = open(route, true);
        ObjectNode session = playAndRelease(route, lab);
        JsonNode steps = extract(lab).path("steps");
        assertThat(steps).isNotEmpty();
        JsonNode step = steps.get(0);
        String parent = route.managed.device() ? "deviceId" : "peerId";
        assertAll(route.name(),
                () -> assertThat(session.path("peerId").asText()).isEqualTo(ids.get(route.controller)),
                () -> assertThat(session.at("/target/kind").asText()).isEqualTo("CHANNEL"),
                () -> assertThat(session.at("/target/id").asText()).isEqualTo(route.channel),
                () -> assertThat(session.at("/target/" + parent).asText()).isEqualTo(ids.get(route.managed)),
                () -> assertThat(step.at("/actor/id").asText()).isEqualTo(ids.get(route.controller)),
                () -> assertThat(step.path("target")).isEqualTo(session.path("target")));
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C3", "C6", "C7b"})
    void localReceiverIsObservableEvenWithAnExternalSender(Route route) throws Exception {
        ObjectNode session = playAndRelease(route, open(route, true));
        assertAll(route.name(),
                () -> assertThat(receiverFlags).containsExactly(true),
                () -> assertThat(session.path("receiverObservation").asText()).isEqualTo("OBSERVED"),
                () -> assertThat(session.hasNonNull("receiver")).isTrue());
    }

    @ParameterizedTest
    @CsvSource({
            "C2,query", "C2,remotePtz", "C2,play", "C2,remoteDevice", "C2,subscribe",
            "C5,query", "C5,remotePtz", "C5,play", "C5,remoteDevice", "C5,subscribe",
            "C8,query", "C8,remotePtz", "C8,play", "C8,remoteDevice", "C8,subscribe"
    })
    void externalControllerCannotBeImpersonatedEvenWithAnExplicitChannel(Route route, String action) throws Exception {
        String lab = open(route, true);
        rejected(action, lab, command(route, action), 422, "ROLE_MISMATCH");
        assertThat(extract(lab).path("steps")).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C2", "C5", "C8"})
    void manualPlayNoteKeepsTheExternalControllerAndCannotConfirmPlayback(Route route) throws Exception {
        String lab = open(route, true);
        success(write("noteManualStep", lab, obj().put("viewId", VIEW).put("intent", "START_PLAY")
                .put("note", "请在外部客户端核对当前通道")));
        JsonNode steps = extract(lab).path("steps");
        assertThat(steps).hasSize(1);
        JsonNode note = steps.get(0);
        assertAll(route.name(),
                () -> assertThat(note.path("owner").asText()).isEqualTo("MANUAL"),
                () -> assertThat(note.at("/observed/0/state").asText()).isEqualTo("UNCONFIRMED"),
                () -> assertThat(note.at("/actor/id").asText()).isEqualTo(ids.get(route.controller)),
                () -> assertThat(note.at("/target/id").asText()).isEqualTo(ids.get(route.managed)),
                () -> assertThat(labs.listAllSessions(null)).isEmpty(),
                () -> assertThat(outbound).isEmpty());
    }

    @Test
    void queryResultCannotBeReadFromAnUnrelatedLab() throws Exception {
        String gbLab = open(C1, false);
        String onvifLab = open(C7a, false);
        queryTimeout = true;
        ObjectNode op = write("query", gbLab, C1.query());
        assertThat(queryResult(gbLab, op).at("/issue/code").asText()).isEqualTo("TIMEOUT");
        assertThatThrownBy(() -> queryResult(onvifLab, op)).isInstanceOfSatisfying(V2Exception.class,
                ex -> assertThat(ex.httpStatus).isIn(403, 404));
    }

    @ParameterizedTest
    @ValueSource(strings = {"query", "remotePtz", "play"})
    void channelExistenceDoesNotGrantAnUnboundGbUpperAccess(String action) throws Exception {
        String spare = ids.get(SPARE);
        assertThat(app.devices().getDevice(SCENE, spare).at("/status/bindings")).isEmpty();
        assertThat(app.devices().getChannel(SCENE, spare, "C1").has("ptz")).isTrue();
        ObjectNode request = pairing("GB28181", SPARE, UPPER);
        ((ObjectNode) request.path("pair")).put("channelId", "C1");
        rejected(action, open(request), command(C1, action), 422, "PRECONDITION");
    }

    @Test
    void unboundUpperCannotEnumerateOrUseAChannel() {
        String spare = ids.get(SPARE);
        String upper = ids.get(UPPER);
        assertAll(
                () -> assertThat(app.devices().isChannelGrantedToPeer(SCENE, spare, upper, "C1")).isFalse(),
                () -> assertThat(app.devices().grantedChannelsForPeer(SCENE, spare, upper)).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"C2,play", "C2,query", "C5,remotePtz", "C8,play", "C7a,registration"})
    void capabilitiesExplainWhyAnActionIsUnavailableForThisTarget(Route route, String action) throws Exception {
        String lab = open(route, true);
        JsonNode generic = read("capabilities", Map.of("action", action)).path("items");
        assertThat(generic).hasSize(1);
        var filters = new HashMap<>(Map.of("sceneId", SCENE, "labId", lab, "peerId", ids.get(route.controller),
                "protocol", route.protocol(), "channelId", route.channel, "action", action));
        if (route.managed.device()) filters.put("deviceId", ids.get(route.managed));
        JsonNode items = read("capabilities", filters).path("items");
        assertThat(items).hasSize(1);
        ObjectNode capability = schema("DS2Capability", (ObjectNode) items.get(0));
        assertAll(route.name(),
                () -> assertThat(capability.path("action").asText()).isEqualTo(action),
                () -> assertThat(capability.path("available").asBoolean(true)).isFalse(),
                () -> assertThat(capability.path("reason").asText()).isNotBlank());
    }

    @Test
    void capabilitiesRequireAnExplicitChannelAndAllowABoundLocalPair() throws Exception {
        String unselected = open(C1, false);
        String selected = open(C1, true);
        JsonNode first = read("capabilities", Map.of("sceneId", SCENE, "labId", unselected, "action", "play"));
        JsonNode second = read("capabilities", Map.of("sceneId", SCENE, "labId", selected, "action", "play"));
        assertAll(
                () -> assertThat(first.at("/items/0/available").asBoolean(true)).isFalse(),
                () -> assertThat(first.at("/items/0/reason").asText()).isNotBlank(),
                () -> assertThat(second.at("/items/0/available").asBoolean()).isTrue());
    }

    @Test
    void capabilitiesCheckTheSelectedDeviceAndPeerWithoutAnOpenLab() throws Exception {
        Map<String, String> selection = Map.of("sceneId", SCENE, "deviceId", ids.get(IPC),
                "peerId", ids.get(EXT_UPPER), "action", "play");
        JsonNode generic = read("capabilities", Map.of("action", "play")).path("items");
        JsonNode targeted = read("capabilities", selection).path("items");
        assertThat(targeted).hasSize(1);
        assertAll(
                () -> assertThat(targeted).isNotEqualTo(generic),
                () -> assertThat(targeted.at("/0/available").asBoolean(true)).isFalse(),
                () -> assertThat(targeted.at("/0/reason").asText()).isNotBlank());
    }

    @Test
    void onvifProfileMIsUnverifiedEvenForALocalClient() throws Exception {
        JsonNode caps = read("capabilities", Map.of("sceneId", SCENE, "deviceId", ids.get(IPC), "peerId", ids.get(CLIENT),
                "protocol", "ONVIF", "role", "ONVIF_CLIENT", "profile", "M", "action", "query"));
        assertAll(
                () -> assertThat(caps.at("/items/0/support").asText()).isEqualTo("UNVERIFIED"),
                () -> assertThat(caps.at("/items/0/available").asBoolean(true)).isFalse(),
                () -> assertThat(caps.at("/items/0/reason").asText()).isNotBlank());
    }

    @Test
    void onvifDirectAddressUsesTheSchemaIpAndRoundTrips() {
        ObjectNode body = valid("createPeer", onvif("127.0.0.1"));
        assertThatCode(() -> {
            String created = success(write("createPeer", null, body)).path("peerId").asText();
            verifyAddress(created, body);
        }).doesNotThrowAnyException();
    }

    @Test
    void onvifEditCanReplaceAnAliasWithAnApprovedAddress() {
        String id = ids.get(EXT_ONVIF);
        ObjectNode config = onvif("127.0.0.2");
        ObjectNode edit = obj().put("apply", "NOW");
        edit.set("config", config);
        valid("configurePeer", edit);
        String fingerprint = StrictJson.sha256Hex(StrictJson.canonical(edit));
        long revision = app.peers().getPeer(SCENE, id).path("revision").asLong();
        assertThatCode(() -> {
            String planId = app.peers().previewConfigure(SCENE, id, revision, edit, fingerprint).path("planId").asText();
            ObjectNode receipt = app.peers().executeConfigure(app.operations(), "req-edit", fingerprint,
                    SCENE, id, revision, planId, edit);
            success(app.operations().awaitTerminal(receipt.path("operationId").asText(), 3000));
            verifyAddress(id, config);
        }).doesNotThrowAnyException();
    }

    @Test
    void onvifIpOutsideDeploymentPolicyIsDeniedBeforeCreation() throws Exception {
        rejected("createPeer", null, onvif("192.0.2.7"), 403, "TARGET_DENIED");
    }

    @Test
    void invalidOnvifIpPointsAtTheSchemaProperty() {
        // Isolate the service-side field pointer. A malformed address is also rejected at HTTP schema validation.
        assertThatThrownBy(() -> app.peers().createPeer(app.operations(), "bad-ip", "bad-ip", SCENE, onvif("invalid")))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code", "field")
                .containsExactly(400, "INVALID_INPUT", "/address/ip");
    }

    private static ObjectNode onvif(String ip) {
        ObjectNode config = config("EXTERNAL", "ONVIF_DEVICE").put("name", "onvif-direct");
        config.putObject("address").put("ip", ip).put("port", 18081).put("scheme", "HTTP");
        return config;
    }

    private void verifyAddress(String id, ObjectNode expected) {
        ObjectNode peer = schema("DS2Peer", app.peers().getPeer(SCENE, id));
        for (String version : List.of("saved", "active")) {
            assertThat(peer.path(version).path("address")).isEqualTo(expected.path("address"));
            assertThat(peer.path(version).has("targetRef")).isFalse();
        }
    }

    private static ObjectNode command(Route route, String action) {
        return switch (action) {
            case "query" -> route.query();
            case "remotePtz" -> obj().put("action", "SAVE_PRESET").put("presetId", "guard").put("name", "拒绝时不得写入");
            case "play" -> route.live(true);
            case "remoteDevice" -> obj().put("action", "RESTART");
            case "subscribe" -> obj().put("type", route.onvif() ? "EVENTS" : "ALARM").put("leaseSeconds", 120);
            default -> throw new IllegalArgumentException(action);
        };
    }

    private ObjectNode playAndRelease(Route route, String lab) throws Exception {
        ObjectNode op = success(write("play", lab, route.live(true)));
        String sessionId = op.path("sessionId").asText();
        ObjectNode session = schema("DS2Session", labs.getSession(SCENE, sessionId));
        assertThat(session.path("labId").asText()).isEqualTo(lab);
        assertThat(session.path("state").asText()).isEqualTo("ACTIVE");
        success(request("stopSession", Map.of("sceneId", SCENE, "sessionId", sessionId), Map.of(), obj().put("action", "STOP")));
        assertThat(labs.getSession(SCENE, sessionId).path("state").asText()).isEqualTo("RELEASED");
        return session;
    }

    private ObjectNode queryResult(String lab, ObjectNode op) {
        return schema("DS2QueryResult", labs.getQueryResult(SCENE, lab, op.path("operationId").asText(),
                new CursorCodec(), "query", 50, null));
    }

    private ObjectNode extract(String lab) {
        return schema("DS2Extract", labs.extract(SCENE, lab, valid("extract", obj().put("scope", "LAB"))));
    }

    private record Effects(int operations, int peers, int labs, int sessions, int subscriptions,
                           long lastEvent, JsonNode ipcPtz, JsonNode sparePtz, List<String> sends) {}

    private Effects effects() throws Exception {
        return new Effects(read("operations", Map.of()).path("total").asInt(), app.peers().countPeers(SCENE),
                labs.listLabs(SCENE, null, null).size(), labs.listAllSessions(null).size(),
                labs.listSubscriptions(SCENE, null, null).size(), read("timeline", Map.of()).path("lastSeq").asLong(),
                app.devices().getChannel(SCENE, ids.get(IPC), "C1").path("ptz").deepCopy(),
                app.devices().getChannel(SCENE, ids.get(SPARE), "C1").path("ptz").deepCopy(), List.copyOf(outbound));
    }

    private void rejected(String action, String lab, ObjectNode body, int status, String code) throws Exception {
        Effects before = effects();
        ObjectNode accepted;
        try {
            accepted = write(action, lab, body);
        } catch (V2Exception ex) {
            String requestId = lastRequestId();
            assertAll(action, () -> assertThat(ex.httpStatus).isEqualTo(status),
                    () -> assertThat(ex.code).isEqualTo(code),
                    () -> assertThat(ex.effect).isEqualTo("NONE"),
                    () -> assertThatThrownBy(() -> app.operations().getByRequest(requestId))
                            .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND"),
                    () -> assertThat(effects()).isEqualTo(before));
            return;
        }
        String detail = "";
        if ("query".equals(action)) {
            JsonNode result = queryResult(lab, accepted);
            JsonNode step = extract(lab).path("steps").path(0);
            detail = " entries=" + result.path("total") + " complete=" + result.path("complete")
                    + " actor=" + step.at("/actor/id") + " target=" + step.at("/target/id") + " owner=" + step.path("owner");
        } else if ("play".equals(action)) {
            JsonNode session = labs.getSession(SCENE, accepted.path("sessionId").asText());
            detail = " target=" + session.path("target") + " receiver=" + session.path("receiverObservation");
        } else if ("remotePtz".equals(action)) {
            Effects after = effects();
            detail = " changedPtz=" + (!before.ipcPtz().equals(after.ipcPtz()) || !before.sparePtz().equals(after.sparePtz()));
        }
        fail("%s expected preflight %d %s, got %s%s, outbound=%s", action, status, code,
                accepted.path("state").asText("plan " + accepted.path("planId")), detail, outbound);
    }
}
