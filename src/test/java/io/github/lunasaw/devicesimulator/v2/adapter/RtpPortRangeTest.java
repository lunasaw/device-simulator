package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import org.junit.jupiter.api.Test;

import java.net.BindException;
import java.net.InetAddress;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RtpPortRangeTest {
    @Test void usesEvenPortsAndFailsClosedUntilOneIsReleased() throws Exception {
        var props = new Properties();
        props.setProperty("v2.rtpPortRange", "33141-33145");
        var policy = new DeploymentPolicy(props);
        var local = InetAddress.getByName("127.0.0.1");
        try (var first = RtpSockets.bind(local, policy)) {
            int released;
            try (var second = RtpSockets.bind(local, policy)) {
                released = second.getLocalPort();
                assertThat(new int[]{first.getLocalPort(), released}).containsExactlyInAnyOrder(33142, 33144);
                assertThatThrownBy(() -> RtpSockets.bind(local, policy)).isInstanceOf(BindException.class);
            }
            try (var next = RtpSockets.bind(local, policy)) {
                assertThat(next.getLocalPort()).isEqualTo(released);
            }
        }
    }

    @Test void requiresRoomForTheRtcpPortInTheSameRange() {
        var props = new Properties();
        props.setProperty("v2.rtpPortRange", "33141-33142");
        assertThatThrownBy(() -> new DeploymentPolicy(props)).isInstanceOf(IllegalArgumentException.class);
    }
}
