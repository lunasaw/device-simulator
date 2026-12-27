package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.*;

class AccessRevocationTest extends PeerLabFixture {
    private final List<String> stopped = new ArrayList<>();
    private final List<String> controlled = new ArrayList<>();

    @Override
    MediaSessionGateway mediaGateway() {
        return new MediaSessionGateway() {
            @Override public Observation observe(String id, String protocol, ObjectNode input, int window, boolean observable) {
                return Observation.decoded(7, 800, 6, 704, 2);
            }

            @Override public ObjectNode stopSession(String id, boolean external) {
                stopped.add(id);
                var cleanup = obj().put("local", "RELEASED").put("remote", "CONFIRMED").put("restored", "NOT_NEEDED");
                cleanup.putArray("remaining");
                return cleanup;
            }

            @Override public void controlSession(String id, String action, ObjectNode cmd) {
                controlled.add(id);
            }
        };
    }

    private Map<String, String> binding() {
        var bindings = app.devices().getDevice(SCENE, ids.get(IPC)).at("/status/bindings");
        for (var binding : bindings) {
            if (ids.get(UPPER).equals(binding.path("peerId").asText())) {
                return Map.of("sceneId", SCENE, "deviceId", ids.get(IPC), "bindingId", binding.path("bindingId").asText());
            }
        }
        throw new AssertionError("missing local upper binding");
    }

    private String play(String lab, Route route) throws Exception {
        return success(write("play", lab, route.live(true))).required("sessionId").asText();
    }

    private void revokeUpper() throws Exception {
        var patch = obj();
        var uppers = patch.putArray("uppers");
        uppers.addObject().put("peerId", ids.get(UPPER)).putArray("grants");
        uppers.addObject().put("peerId", ids.get(EXT_UPPER));
        var body = obj().put("apply", "NOW");
        body.set("patch", patch);
        valid("configureDevice", body);
        String device = ids.get(IPC);
        long revision = app.devices().deviceRevision(SCENE, device);
        var plan = app.devices().previewConfigure(SCENE, device, revision, body, "revocation");
        var receipt = app.devices().executeConfigure(app.operations(), "revoke-grant", "revocation", SCENE, device,
                revision, plan.path("planId").asText(), body);
        success(app.operations().awaitTerminal(receipt.path("operationId").asText(), 3000));
        assertThat(app.devices().grantedChannelsForPeer(SCENE, device, ids.get(UPPER))).isEmpty();
    }

    @Test
    void grantWithdrawalOnlyReleasesTheAffectedBinding() throws Exception {
        String gb = play(open(C1, true), C1);
        String onvif = play(open(C7a, true), C7a);
        revokeUpper();
        assertThat(labs.getSession(SCENE, onvif).path("state").asText()).isEqualTo("ACTIVE");
        assertThat(labs.getSession(SCENE, gb).path("state").asText()).isEqualTo("RELEASED");
        assertThat(stopped).containsExactly(gb);
    }

    @Test
    void reRegistrationCannotResurrectOldReplayControl() throws Exception {
        var body = obj().put("transport", "UDP");
        body.putObject("media").put("type", "REPLAY").putObject("window")
                .put("start", "2026-12-24T00:00:00Z").put("end", "2026-12-24T00:00:10Z");
        String id = success(write("play", open(C1, true), body)).required("sessionId").asText();
        for (String action : List.of("UNREGISTER", "REGISTER")) {
            success(request("registration", binding(), Map.of(), obj().put("action", action)));
        }
        assertThatThrownBy(() -> request("playbackControl", Map.of("sceneId", SCENE, "sessionId", id),
                Map.of(), obj().put("action", "PAUSE"))).isInstanceOf(V2Exception.class)
                .extracting("code").isIn("PRECONDITION", "EXPIRED");
        assertThat(controlled).isEmpty();
        assertThat(stopped).containsExactly(id);
    }

    private ObjectNode receiver(String lab, String view, String session) {
        var req = obj().put("labId", lab).put("viewId", view);
        req.putObject("source").put("source", "RECEIVER").put("sessionId", session);
        return req;
    }

    @Test
    void receiverLeaseBelongsToTheExactViewAndLab() throws Exception {
        String lab = open(C1, true);
        String session = play(lab, C1);
        String other = open(C7a, true);
        for (var req : List.of(receiver(lab, "wrong-view", session), receiver(other, VIEW, session))) {
            assertThatThrownBy(() -> write("openPreview", null, req)).isInstanceOf(V2Exception.class)
                    .extracting("code").isEqualTo("TARGET_DENIED");
        }
        assertThat(labs.getLab(SCENE, other).path("previewIds")).isEmpty();
        String preview = success(write("openPreview", null, receiver(lab, VIEW, session))).required("previewId").asText();
        assertThat(labs.getLab(SCENE, lab).at("/previewIds/0").asText()).isEqualTo(preview);
        revokeUpper();
        assertThat(labs.getLab(SCENE, lab).path("previewIds")).isEmpty();
    }

    @Test
    void releasedSessionCannotOpenANewReceiverLease() throws Exception {
        String lab = open(C1, true);
        String session = play(lab, C1);
        success(request("stopSession", Map.of("sceneId", SCENE, "sessionId", session),
                Map.of(), obj().put("action", "STOP")));
        assertThatThrownBy(() -> write("openPreview", null, receiver(lab, VIEW, session)))
                .isInstanceOf(V2Exception.class).extracting("code").isIn("EXPIRED", "PRECONDITION");
        assertThat(labs.getLab(SCENE, lab).path("previewIds")).isEmpty();
    }

    @Test
    void unrelatedRegistrationRejectedBeforeMutationOrLabRecording() throws Exception {
        String other = open(C7a, true);
        assertThatThrownBy(() -> request("registration", binding(), Map.of(),
                obj().put("action", "UNREGISTER").put("labId", other)))
                .isInstanceOf(V2Exception.class).extracting("code").isIn("ROLE_MISMATCH", "TARGET_DENIED");
        assertThat(labs.extract(SCENE, other, obj().put("scope", "ALL")).path("steps")).isEmpty();
        assertThat(app.devices().isChannelGrantedToPeer(SCENE, ids.get(IPC), ids.get(UPPER), "C1")).isTrue();
    }

    @Test
    void stoppingTheUpperRetiresOnlyItsDialogsAndRelations() throws Exception {
        String gb = play(open(C1, true), C1);
        String onvif = play(open(C7a, true), C7a);
        success(request("peerPower", Map.of("sceneId", SCENE, "peerId", ids.get(UPPER)),
                Map.of(), obj().put("action", "STOP")));
        var relations = app.peers().relations(SCENE, ids.get(IPC), null, ids.get(UPPER), false);
        assertThat(relations).singleElement().satisfies(r -> assertThat(r.path("state").asText()).isEqualTo("EXPIRED"));
        assertThat(labs.getSession(SCENE, gb).path("state").asText()).isEqualTo("RELEASED");
        assertThat(labs.getSession(SCENE, onvif).path("state").asText()).isEqualTo("ACTIVE");
        assertThat(stopped).containsExactly(gb);
    }
}
