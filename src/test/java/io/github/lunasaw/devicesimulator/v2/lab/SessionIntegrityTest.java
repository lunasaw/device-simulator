package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.C1;
import static org.assertj.core.api.Assertions.*;

class SessionIntegrityTest extends PeerLabFixture {
    private boolean releasePending;
    private int stops;
    private int controls;

    @Override MediaSessionGateway mediaGateway() {
        return new MediaSessionGateway() {
            @Override public Observation observe(String id, String protocol, ObjectNode media, int ms, boolean observable) {
                return Observation.decoded(7, 800, 6, 704, 2);
            }
            @Override public void controlSession(String id, String action, ObjectNode body) {
                controls++;
                throw V2Exception.unprocessable("OBSERVATION_MISSING", "未收到应答", "确认状态");
            }
            @Override public ObjectNode stopSession(String id, boolean external) {
                stops++;
                ObjectNode state = obj().put("local", releasePending ? "PENDING" : "RELEASED")
                        .put("remote", "UNCONFIRMED").put("restored", "NOT_NEEDED");
                state.putArray("remaining");
                return state;
            }
        };
    }

    private String replay() throws Exception {
        ObjectNode body = obj().put("transport", "UDP");
        body.putObject("media").put("type", "REPLAY").putObject("window")
                .put("start", "2026-12-24T00:00:00Z").put("end", "2026-12-24T00:00:10Z");
        var op = success(write("play", open(C1, true), body));
        return op.path("sessionId").asText();
    }

    private ObjectNode stop(String session) throws Exception {
        return request("stopSession", Map.of("sceneId", SCENE, "sessionId", session), Map.of(), obj().put("action", "STOP"));
    }

    private ObjectNode control(String session, ObjectNode command) throws Exception {
        return request("playbackControl", Map.of("sceneId", SCENE, "sessionId", session), Map.of(), command);
    }

    @Test void releaseIsRetryableUntilAllLocalResourcesAreFreed() throws Exception {
        String session = replay();
        releasePending = true;
        var pending = stop(session);
        assertThat(pending.at("/issue/code").asText()).isEqualTo("RELEASE_PENDING");
        assertThat(pending.path("state").asText()).isNotEqualTo("SUCCEEDED");
        assertThat(labs.getSession(SCENE, session).path("state").asText()).isEqualTo("STOPPING");
        assertThat(labs.activeSessionIdsForScene(SCENE)).contains(session);
        releasePending = false;
        var done = success(stop(session));
        assertThat(done.at("/cleanup/remote").asText()).isEqualTo("UNCONFIRMED");
        assertThat(labs.getSession(SCENE, session).path("state").asText()).isEqualTo("RELEASED");
        assertThat(labs.activeSessionIdsForScene(SCENE)).doesNotContain(session);
        assertThat(success(stop(session)).path("cleanup")).isEqualTo(done.path("cleanup"));
        assertThat(stops).isEqualTo(2);
    }

    @Test void sceneCleanupCanBeRetriedAndDoesNotFabricateAnEndTime() throws Exception {
        String session = replay();
        releasePending = true;
        labs.stopSceneSessions(SCENE);
        assertThat(labs.getSession(SCENE, session).has("endedAt")).isFalse();
        assertThat(labs.activeSessionIdsForScene(SCENE)).containsExactly(session);
        releasePending = false;
        labs.stopSceneSessions(SCENE);
        assertThat(labs.activeSessionIdsForScene(SCENE)).isEmpty();
        assertThat(stops).isEqualTo(2);
    }

    @Test void localStateDoesNotAdvanceWhenPlaybackControlFails() throws Exception {
        String session = replay();
        var prior = labs.getSession(SCENE, session);
        var receipt = control(session, obj().put("action", "PAUSE"));
        assertThat(receipt.path("state").asText()).isNotEqualTo("SUCCEEDED");
        assertThat(controls).isOne();
        assertThat(labs.getSession(SCENE, session)).isEqualTo(prior);
    }

    @Test void withdrawalPreventsFurtherReplayControlButAllowsRelease() throws Exception {
        String session = replay();
        String binding = app.devices().getDevice(SCENE, ids.get(IPC)).at("/status/bindings/0/bindingId").asText();
        success(request("registration", Map.of("sceneId", SCENE, "deviceId", ids.get(IPC),
                "bindingId", binding), Map.of(), obj().put("action", "UNREGISTER")));
        assertThatThrownBy(() -> control(session, obj().put("action", "PAUSE")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
        assertThat(controls).isZero();
        success(stop(session));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SPEED", "SEEK"})
    void unsupportedReplayCommandsAreRejectedBeforeDispatch(String action) throws Exception {
        String session = replay();
        ObjectNode body = obj().put("action", action);
        if ("SPEED".equals(action)) body.put("rate", 2.0);
        else body.put("at", "2026-12-24T00:00:05Z");
        assertThatThrownBy(() -> control(session, body)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("UNSUPPORTED");
        assertThat(controls).isZero();
    }

    @Test void aReleasedSessionCannotBeResumed() throws Exception {
        String session = replay();
        success(stop(session));
        assertThatThrownBy(() -> control(session, obj().put("action", "RESUME")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
        assertThat(controls).isZero();
        assertThat(labs.getSession(SCENE, session).path("state").asText()).isEqualTo("RELEASED");
    }

    @Test void controlOperationCarriesTheActualInitiatorAndEngine() throws Exception {
        var op = success(write("play", open(C1, true), C1.live(true)));
        assertThat(op.path("initiatedBy").asText()).isEqualTo("LOCAL_CONTROLLER");
        assertThat(op.path("mediaEngine").asText()).isEqualTo("BUILTIN");
        schema("DS2Operation", op);
    }
}
