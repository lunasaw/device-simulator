package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sip.message.Request;
import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperInboundMessageTest.*;
import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UpperExpiryAndSafetyTest {
    private final AtomicLong now = new AtomicLong(Instant.parse("2026-12-26T12:00:00Z").toEpochMilli());
    private UpperSipFixture f;

    @BeforeEach void setup() throws Exception {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(i -> now.get());
        f = new UpperSipFixture(clock);
    }

    @AfterEach void close() { f.close(); }

    @Test void heartbeatNeverExtendsLeaseAndExpiryIsRecordedExactlyOnce() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 10)).getStatusCode()).isEqualTo(200);
        var registered = f.event();
        now.addAndGet(9_000);
        assertThat(f.udp.reply(heartbeat(DEVICE, 2)).getStatusCode()).isEqualTo(200);
        assertThat(f.event().occurredAt()).isEqualTo("2026-12-26T12:00:09Z");
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
        now.addAndGet(1_000);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        var terminal = f.gateway.registrations("U1", 3).get(0);
        assertThat(terminal.at("/state/state").asText()).isEqualTo("EXPIRED");
        assertThat(terminal.at("/state/heartbeat").asText()).isEqualTo("STALE");
        assertThat(terminal.at("/state/issue/code").asText()).isEqualTo("EXPIRED");
        assertThat(terminal.path("expiresAt").asText()).isEqualTo("2026-12-26T12:00:10Z");
        assertThat(terminal.at("/state/lastAckAt").asText()).isEqualTo("2026-12-26T12:00:09Z");
        var catalog = OpenApiCatalog.load();
        assertThat(new OpenApiSchemaValidator(catalog).validate(catalog.schema("DS2Registration"), terminal)).isEmpty();
        assertThat(f.udp.reply(heartbeat(DEVICE, 3)).getStatusCode()).isEqualTo(403);
        var expired = f.event();
        assertThat(expired.method()).isEqualTo("EXPIRED");
        assertThat(expired.observation()).isEqualTo("LOCAL");
        assertThat(expired.sipStatus()).isZero();
        assertThat(expired.leaseId()).isEqualTo(registered.leaseId());
        assertThat(f.event().sipStatus()).isEqualTo(403);
        assertThat(f.gateway.registrations("U1", 3)).containsExactly(terminal);
        assertThat(f.udp.reply(register(4, 10)).getStatusCode()).isEqualTo(200);
        assertThat(f.event().leaseId()).isNotEqualTo(registered.leaseId());
        assertThat(f.events).isEmpty();
    }

    @Test void scheduledExpiryNeedsNoUiPolling() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 1)).getStatusCode()).isEqualTo(200);
        var start = f.event();
        now.addAndGet(1_000);
        var expired = f.event();
        assertThat(expired.method()).isEqualTo("EXPIRED");
        assertThat(expired.leaseId()).isEqualTo(start.leaseId());
    }

    @Test void anExpiredChallengeCannotStartARegistration() throws Exception {
        f.start(config(), launch(SECRET));
        var challenge = f.udp.reply(register(1, 90));
        now.addAndGet(61_000);
        assertThat(f.udp.reply(authorize(register(2, 90), challenge, DEVICE, SECRET)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }

    @Test void staleDigestForARenewalCannotCreateANewLeaseAfterExpiry() throws Exception {
        f.start(config(), launch(SECRET));
        var first = f.udp.reply(register(1, 5));
        assertThat(f.udp.reply(authorize(register(2, 5), first, DEVICE, SECRET)).getStatusCode()).isEqualTo(200);
        var renew = f.udp.reply(register(3, 90));
        assertThat(renew.getStatusCode()).isEqualTo(401);
        now.addAndGet(5_000);
        assertThat(f.udp.reply(authorize(register(4, 90), renew, DEVICE, SECRET)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }

    @Test void expiredLeaseCannotCompletePendingCommandOrIssueAnother() throws Exception {
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        f.startNone();
        assertThat(f.udp.reply(register(1, 10)).getStatusCode()).isEqualTo(200);
        var command = io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj().put("action", "RESTART");
        var pending = CompletableFuture.supplyAsync(() -> f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181", command));
        var issued = (Request) f.udp.next(SOURCE);
        now.addAndGet(10_000);
        f.udp.receive(SipRequestUtils.createResponse(200, issued), SOURCE);
        assertThat(pending.get(1, TimeUnit.SECONDS)).isFalse();
        assertThat(f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181", command)).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
    }

    @Test void failedReplyCannotUpdateLeaseOrLeaveARetransmissionThatClaimsSuccess() throws Exception {
        f.startNone();
        doThrow(new IOException("simulated send failure")).doAnswer(i -> {
            f.udp.outgoing.add(i.getArgument(0));
            return null;
        }).when(f.udp.socket).send(any(DatagramPacket.class));
        var first = register(1, 90);
        f.udp.receive(first, SOURCE);
        assertThat(f.udp.reply(heartbeat(DEVICE, 2)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.registrations("U1", 3)).isEmpty();
        assertThat(f.udp.reply(first).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
    }

    @Test void failedCandidateClosesOnlyItsOwnSocketAndKeepsTheActiveGeneration() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        var candidate = f.useSocket(5099);
        doThrow(new BindException("occupied")).when(candidate.socket).bind(any());
        assertThatThrownBy(() -> f.gateway.startPeer("U1", ROLE, config(), 4, launch(SECRET)))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(BindException.class)
                .hasMessageNotContaining(SECRET);
        assertThat(candidate.socket.isClosed()).isTrue();
        assertThat(f.registry.openSocketCount()).isOne();
        assertThat(f.registry.peer("U1").generation()).isEqualTo(3);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
        assertThat(f.udp.reply(heartbeat(DEVICE, 2)).getStatusCode()).isEqualTo(200);
    }

    @Test void deploymentRestrictionsCannotBeRelaxedByConfiguration() throws Exception {
        f.registry.deploymentProps().remove("v2.allowNoAuth");
        assertThatThrownBy(f::startNone).isInstanceOf(V2Exception.class);
        f.start(config(), launch(SECRET));
        assertThat(f.udp.reply(register(1, 90), new InetSocketAddress("192.168.8.7", 8999)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }
}
