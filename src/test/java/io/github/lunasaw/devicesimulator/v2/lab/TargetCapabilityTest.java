package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.assertThat;

class TargetCapabilityTest extends PeerLabFixture {
    private ObjectNode capability(Map<String, String> filters) throws Exception {
        var rows = read("capabilities", filters).path("items");
        assertThat(rows).hasSize(1);
        assertThat(outbound).isEmpty();
        return schema("DS2Capability", (ObjectNode) rows.get(0));
    }

    @ParameterizedTest
    @CsvSource({"channelId,C8", "protocol,ONVIF", "role,ONVIF_CLIENT", "source,EXTERNAL",
            "leaseId,other", "managedPeerId,P9999", "peerId,P8888", "deviceId,D8888"})
    void conflictingSelectionsCannotRedirectAnExistingLab(String key, String value) throws Exception {
        var filters = new HashMap<>(Map.of("action", "play", "sceneId", SCENE, "labId", open(C1, true)));
        filters.put(key, value);
        var cap = capability(filters);
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("reason").asText()).isNotBlank();
    }

    @ParameterizedTest
    @CsvSource({"mediaTransport,RTSP_TCP", "sipTransport,TCP", "mediaEngine,ZLM"})
    void unsupportedTransportIsUnavailableWithAnExplanation(String key, String value) throws Exception {
        var cap = capability(Map.of("action", "play", "sceneId", SCENE, "labId", open(C1, true), key, value));
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("code").asText()).isEqualTo("UNSUPPORTED");
        assertThat(cap.path("reason").asText()).isNotBlank();
    }

    @Test
    void localDeviceCannotBeControlledFromAnUnrelatedController() throws Exception {
        var cap = capability(Map.of("action", "query", "sceneId", SCENE, "deviceId", ids.get(SPARE),
                "peerId", ids.get(UPPER), "protocol", "GB28181"));
        assertThat(cap.path("available").asBoolean()).isFalse();
        assertThat(cap.path("code").asText()).isEqualTo("PRECONDITION");
    }

    @Test
    void closingOneViewDoesNotDisableAnUnrelatedSession() throws Exception {
        String lab = open(C1, true);
        String other = open(C7a, true);
        success(write("closeLab", lab, obj().put("viewId", VIEW)));
        var closed = capability(Map.of("action", "play", "sceneId", SCENE, "labId", lab));
        assertThat(closed.path("available").asBoolean()).isFalse();
        assertThat(closed.path("code").asText()).isEqualTo("EXPIRED");
        var available = capability(Map.of("action", "play", "sceneId", SCENE, "labId", other, "profileToken", "prof-C1"));
        assertThat(available.path("available").asBoolean()).isTrue();
        assertThat(available.path("role").asText()).isEqualTo("ONVIF_CLIENT");
        assertThat(available.path("protocol").asText()).isEqualTo("ONVIF");
        assertThat(available.at("/target/deviceId").asText()).isEqualTo(ids.get(IPC));
    }

    @Test
    void peerPowerIsLocalAndDiscoveryIsOnlyAClientAction() throws Exception {
        for (End end : new End[]{EXT_UPPER, EXT_CLIENT, EXT_DEVICE, EXT_LOWER, EXT_ONVIF}) {
            var external = capability(Map.of("sceneId", SCENE, "peerId", ids.get(end), "action", "peerPower"));
            assertThat(external.path("available").asBoolean()).as(end.name()).isFalse();
        }
        for (End end : new End[]{UPPER, LOWER, CLIENT}) {
            var local = capability(Map.of("sceneId", SCENE, "peerId", ids.get(end), "action", "peerPower"));
            assertThat(local.path("available").asBoolean()).isTrue();
            var discover = capability(Map.of("sceneId", SCENE, "peerId", ids.get(end), "action", "discover"));
            assertThat(discover.path("available").asBoolean()).as(end.name()).isEqualTo(end == CLIENT);
        }
    }
}
