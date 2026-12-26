package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.C1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalGbPtzPermissionTest extends PeerLabFixture {
    @ParameterizedTest @ValueSource(strings = {"query", "remotePtz"})
    void duplicateMappingIsRejectedEvenByTheIsolatedGateway(String action) throws Exception {
        var patch = obj();
        var grants = patch.putArray("uppers").addObject().put("peerId", ids.get(UPPER)).putArray("grants");
        grants.addObject().put("channelId", "C1").put("gbId", "34020000001319990001");
        grants.addObject().put("channelId", "C1").put("gbId", "34020000001319990002");
        app.devices().patchDeviceDirectly(SCENE, ids.get(IPC), patch, "NOW");
        var lab = open(C1, true);
        var command = "query".equals(action) ? obj().put("type", "PRESETS") : obj().put("action", "STOP");
        assertThatThrownBy(() -> write(action, lab, command))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
        assertThat(outbound).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"GOTO", "CRUISE", "SCAN", "CALL_PRESET", "MOVE"})
    void unrepresentableCommandsAreRejectedBeforeDispatch(String action) throws Exception {
        var lab = open(C1, true);
        var command = obj().put("action", action);
        switch (action) {
            case "GOTO" -> command.putObject("pose").put("panDeg", 90).put("tiltDeg", 20).put("zoom", 2);
            case "CRUISE" -> command.put("dwellSeconds", 3).putArray("presetIds").add("P1").add("P2");
            case "SCAN" -> command.put("leftDeg", 20).put("rightDeg", 40).put("speed", 0.8);
            case "CALL_PRESET" -> command.put("presetId", "gate");
            case "MOVE" -> command.put("pan", 0).put("tilt", 0).put("zoom", 0).put("timeoutMs", 300);
        }
        assertThatThrownBy(() -> write("remotePtz", lab, command))
                .isInstanceOfSatisfying(V2Exception.class, error -> {
                    assertThat(error.httpStatus).isEqualTo(422);
                    assertThat(error.code).isEqualTo("UNSUPPORTED");
                });
        assertThat(outbound).isEmpty();
    }
}
