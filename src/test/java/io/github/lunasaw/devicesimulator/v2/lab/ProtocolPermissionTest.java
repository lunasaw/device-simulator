package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.*;

class ProtocolPermissionTest extends PeerLabFixture {
    @Test
    void quickDeviceObservationDoesNotSelectTheFirstChannel() throws Exception {
        var quick = obj().put("viewId", VIEW).put("protocol", "GB28181").put("role", "GB_UPPER");
        quick.set("target", target(IPC));
        var id = success(write("quickPair", null, quick)).path("labId").asText();
        assertThat(labs.getLab(SCENE, id).at("/pair/channelId").isMissingNode()).isTrue();
        assertThatThrownBy(() -> write("play", id, C1.live(false)))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
        assertThat(outbound).isEmpty();
    }

    @Test
    void silentGatewayCannotConfirmQueriesOrMutateTheLocalDevice() throws Exception {
        String lab = open(C1, true);
        var before = app.devices().getChannel(SCENE, ids.get(IPC), "C1").path("ptz").deepCopy();
        var query = write("query", lab, C1.query());
        var result = labs.getQueryResult(SCENE, lab, query.path("operationId").asText(), new CursorCodec(), "q", 10, null);
        assertThat(result.path("complete").asBoolean()).isFalse();
        assertThat(result.path("entries")).isEmpty();
        assertThat(result.at("/issue/code").asText()).isEqualTo("UNREACHABLE");
        assertThat(query.path("state").asText()).isEqualTo("FAILED");
        var ptz = write("remotePtz", lab, obj().put("action", "SAVE_PRESET").put("presetId", "p1").put("name", "门口"));
        assertThat(ptz.path("state").asText()).isEqualTo("FAILED");
        assertThat(app.devices().getChannel(SCENE, ids.get(IPC), "C1").path("ptz")).isEqualTo(before);
        assertThat(outbound).containsExactly("query", "remotePtz");
    }

    @Test
    void localObservationDoesNotBypassAnUnregisteredBinding() throws Exception {
        String lab = open(C1, true);
        var binding = app.devices().getDevice(SCENE, ids.get(IPC)).at("/status/bindings/0");
        assertThat(binding.path("peerId").asText()).isEqualTo(ids.get(UPPER));
        assertThat(read("capabilities", Map.of("sceneId", SCENE, "labId", lab, "action", "play"))
                .at("/items/0/available").asBoolean()).isTrue();
        success(request("registration", Map.of("sceneId", SCENE, "deviceId", ids.get(IPC),
                "bindingId", binding.path("bindingId").asText()), Map.of(), obj().put("action", "UNREGISTER")));
        assertThat(app.devices().grantedChannelsForPeer(SCENE, ids.get(IPC), ids.get(UPPER))).isEmpty();
        assertThat(read("capabilities", Map.of("sceneId", SCENE, "labId", lab, "action", "play"))
                .at("/items/0/available").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> write("play", lab, C1.live(true))).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("PRECONDITION");
        assertThat(labs.listAllSessions(null)).isEmpty();
        assertThat(outbound).isEmpty();
    }

    @Test
    void requestedMediaTransportIsNeverSilentlyReplaced() throws Exception {
        String lab = open(C1, true);
        for (String value : java.util.List.of("TCP", "TCP_ACTIVE", "TCP_PASSIVE", "RTSP_TCP")) {
            ObjectNode media = C1.live(true).put("transport", value);
            assertThatThrownBy(() -> write("play", lab, media)).isInstanceOf(V2Exception.class)
                    .extracting("code").isEqualTo("UNSUPPORTED");
        }
        assertThat(labs.listAllSessions(null)).isEmpty();
        assertThat(outbound).isEmpty();
    }

    @Test
    void rejectedAndClosedViewsCannotCreateMoreSubscriptions() throws Exception {
        String lab = open(C1, true);
        var sub = write("subscribe", lab, obj().put("type", "ALARM").put("leaseSeconds", 60));
        assertThat(sub.path("state").asText()).isEqualTo("FAILED");
        assertThat(labs.listSubscriptions(SCENE, lab, null)).isEmpty();
        success(write("closeLab", lab, obj().put("viewId", VIEW)));
        assertThatThrownBy(() -> write("query", lab, C1.query())).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("EXPIRED");
    }
}
