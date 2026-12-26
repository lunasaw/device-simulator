package io.github.lunasaw.devicesimulator.v2.lab;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.IPC;
import static org.assertj.core.api.Assertions.assertThat;

class RegistrationActorTest extends PeerLabFixture {
    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"C1", "C2"})
    void webRegistrationUsesTheLocalDeviceAsActorAndTheUpperAsPeer(Route route) throws Exception {
        var lab = open(route, false);
        var query = new HashMap<>(Map.of("sceneId", SCENE, "labId", lab, "action", "registration",
                "deviceId", ids.get(IPC), "peerId", ids.get(route.controller),
                "protocol", "GB28181", "role", "GB_DEVICE", "source", "LOCAL"));
        var row = read("capabilities", query).at("/items/0");
        assertThat(row.path("available").asBoolean()).as(row.toString()).isTrue();
        assertThat(row.path("role").asText()).isEqualTo("GB_DEVICE");
        assertThat(row.path("source").asText()).isEqualTo("LOCAL");
        query.put("source", "EXTERNAL");
        assertThat(read("capabilities", query).at("/items/0/code").asText()).isEqualTo("TARGET_DENIED");
        query.put("role", "GB_UPPER");
        query.put("source", route.externalController() ? "EXTERNAL" : "LOCAL");
        assertThat(read("capabilities", query).at("/items/0/code").asText()).isEqualTo("TARGET_DENIED");
        assertThat(outbound).isEmpty();
    }
}
