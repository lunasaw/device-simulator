package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.Test;

import java.net.BindException;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LowerSipPortTest {
    @Test void lowerUsesAssignedPortAndReleasesOnlyTheMatchingGeneration() throws Exception {
        try (var f = new UpperSipFixture()) {
            var config = StrictJson.obj();
            config.putObject("network").put("sipPort", 5060);
            f.gateway.startPeer("L1", "GB_LOWER", config, 3);
            verify(f.udp.socket).bind(new InetSocketAddress("127.0.0.1", 5060));
            f.gateway.stopPeer("L1", "GB_LOWER", 2);
            assertThat(f.gateway.boundSipPort("L1")).isEqualTo(5060);
            assertThat(f.registry.peer("L1").sipPort()).isEqualTo(5060);
            f.gateway.stopPeer("L1", "GB_LOWER", 3);
            assertThat(f.registry.openSocketCount()).isZero();
            assertThat(f.udp.socket.isClosed()).isTrue();
        }
    }

    @Test void noPortMeansEphemeralLoopbackAndReportsTheActualAllocation() throws Exception {
        try (var f = new UpperSipFixture()) {
            f.gateway.startPeer("L1", "GB_LOWER", StrictJson.obj(), 1);
            verify(f.udp.socket).bind(new InetSocketAddress("127.0.0.1", 0));
            assertThat(f.gateway.boundSipPort("L1")).isEqualTo(5060);
            f.gateway.close();
            assertThat(f.registry.activePeerCount()).isZero();
        }
    }

    @Test void bindFailureClosesTheUnpublishedSocket() throws Exception {
        try (var f = new UpperSipFixture()) {
            var config = StrictJson.obj();
            config.putObject("network").put("sipPort", 5060);
            doThrow(new BindException("occupied")).when(f.udp.socket).bind(any());
            assertThatThrownBy(() -> f.gateway.startPeer("L1", "GB_LOWER", config, 1))
                    .hasCauseInstanceOf(BindException.class);
            assertThat(f.udp.socket.isClosed()).isTrue();
            assertThat(f.registry.openSocketCount()).isZero();
            assertThat(f.registry.peer("L1")).isNull();
        }
    }
}
