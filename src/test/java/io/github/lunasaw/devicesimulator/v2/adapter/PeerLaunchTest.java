package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.Test;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class PeerLaunchTest {
    @Test
    void secretCannotLeakViaLoggingOrJacksonAndAdmissionSetIsFrozen() throws Exception {
        Set<String> allowed = new HashSet<>(Set.of("34020000001320000001"));
        var access = new PeerProtocolGateway.Launch("S1", "run", "non-exportable", allowed);
        allowed.clear();
        assertThat(access.secret()).isEqualTo("non-exportable");
        assertThat(access.allowedGbIds()).containsExactly("34020000001320000001");
        assertThatThrownBy(() -> access.allowedGbIds().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(access.toString()).doesNotContain("non-exportable", "34020000001320000001");
        assertThat(StrictJson.MAPPER.writeValueAsString(access)).doesNotContain("non-exportable");
    }

    @Test
    void runtimeEndpointsDoNotExposePrivateMaterial() throws Exception {
        var gb = new LoopbackProtocolRegistry.PeerEndpoint("P3", "GB_UPPER", "127.0.0.1", 3001, "id", "secret-A", 1);
        var endpoint = new LoopbackProtocolRegistry.OnvifDeviceEndpoint("D2", "IPC", "serial", null,
                null, "admin", "secret-B", true, java.util.Map.of(), java.util.Map.of(), 1);
        for (Object value : java.util.List.of(gb, endpoint)) {
            assertThat(value.toString()).doesNotContain("secret-A", "secret-B");
            assertThat(StrictJson.MAPPER.writeValueAsString(value)).doesNotContain("secret-A", "secret-B");
        }
    }
}
