package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.header.ContactHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

class UpperCommandRoutingTest {
    private UpperSipFixture f;

    @BeforeEach void setup() throws Exception {
        f = new UpperSipFixture();
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
    }

    @AfterEach void cleanup() { f.close(); }

    private boolean remote(String action) {
        return f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181", StrictJson.obj().put("action", action));
    }

    @ParameterizedTest @ValueSource(strings = {"SET_TIME", "FACTORY_RESET", "RESTART"})
    void noRouteOrUnsupportedOperationCannotProduceSuccess(String action) {
        f.startNone();
        assertThat(remote(action)).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
    }

    @Test void inviteCannotUseLocalRegistryAddressInsteadOfAnActiveLease() {
        f.startNone();
        var invite = f.registry.upperController("U1").inviteLive(DEVICE, "34020000001310000001",
                7000, 10001L, "UDP", "LIVE", 1000);
        assertThat(invite.sipStatus()).isEqualTo(404);
        assertThat(f.udp.outgoing).isEmpty();
    }

    @Test void restartUsesTheWireCommandAndChecksTheActualSenderOfTheReply() throws Exception {
        var config = config().put("authMode", "NONE");
        config.putObject("network").put("bindIp", "0.0.0.0").put("advertisedIp", "127.0.0.2");
        f.start(config, launch(null));
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var future = CompletableFuture.supplyAsync(() -> remote("RESTART"));
        var request = (Request) f.udp.next(SOURCE);
        assertThat(request.getMethod()).isEqualTo("MESSAGE");
        var xml = LoopbackSipSupport.parseManscdpXml(request.getRawContent());
        assertThat(xml.cmdType()).isEqualTo("DeviceControl");
        assertThat(xml.fields()).containsEntry("TeleBoot", "Boot");
        assertThat(((ViaHeader) request.getHeader(ViaHeader.NAME)).getHost()).isEqualTo("127.0.0.2");
        assertThat(request.getHeader(ContactHeader.NAME).toString()).contains("127.0.0.2").doesNotContain("0.0.0.0");
        f.udp.receive(SipRequestUtils.createResponse(200, request), new InetSocketAddress("127.0.0.1", 5111));
        f.udp.receive(SipRequestUtils.createResponse(403, request), SOURCE);
        assertThat(future.get(3, TimeUnit.SECONDS)).isFalse();
        var successful = CompletableFuture.supplyAsync(() -> remote("RESTART"));
        var retry = (Request) f.udp.next(SOURCE);
        f.udp.receive(SipRequestUtils.createResponse(200, retry), SOURCE);
        assertThat(successful.get(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test void inviteTimeoutCannotInventAnInboundSipMessage() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var trace = new ArrayList<MediaSessionGateway.WireStep>();
        var invite = f.registry.upperController("U1").inviteLive(DEVICE, "34020000001310000001",
                7000, 10001L, "UDP", "LIVE", 1000, trace::add);
        assertThat(invite.sipStatus()).isEqualTo(408);
        assertThat(trace).hasSize(1);
    }

    @Test void missingUpperReturnsAnExplicitFailure() {
        var outcome = f.gateway.queryPeerDetailed("S1", "U1", "D1", null, "GB28181", "CATALOG", StrictJson.obj());
        assertThat(outcome).isNotNull();
        assertThat(outcome.complete()).isFalse();
        assertThat(outcome.issue().path("code").asText()).isEqualTo("UNREACHABLE");
    }
}
