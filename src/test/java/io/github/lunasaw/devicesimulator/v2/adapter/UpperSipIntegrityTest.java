package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UpperSipIntegrityTest {
    private UpperSipFixture f;

    @BeforeEach void setup() throws Exception { f = new UpperSipFixture(); }
    @AfterEach void close() { f.close(); }

    @ParameterizedTest @ValueSource(strings = {
            "<DeviceID>34020000001320000008</DeviceID><DeviceID>34020000001320000007</DeviceID>",
            "<Info><DeviceID>34020000001320000007</DeviceID></Info>",
            "<DeviceID>34020000001320000007</DeviceID><CmdType>Keepalive</CmdType>",
            "<DeviceID>34020000001320000007</DeviceID><SN>704</SN>"})
    void ambiguousOrNestedNotifyIdentityCannotAdvanceAnActiveHeartbeat(String fields) throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        String xml = "<Notify><CmdType>Keepalive</CmdType><SN>702</SN>" + fields + "<Status>OK</Status></Notify>";
        assertThat(f.udp.reply(message(DEVICE, xml, 2)).getStatusCode()).isNotEqualTo(200);
        assertThat(f.gateway.registrations("U1", 3).get(0).has("lastHeartbeatAt")).isFalse();
    }

    @ParameterizedTest @ValueSource(strings = {"2.0", "3.0"})
    void versionOnReceivedRegistrationIsPreservedThroughDigest(String version) throws Exception {
        f.start(config().put("version", "3.0".equals(version) ? "2022" : "2016"), launch(SECRET));
        Request initial = register(1, 60);
        initial.addHeader(SipRequestUtils.createHeader("X-GB-Ver", version));
        Response challenge = f.udp.reply(initial);
        assertThat(challenge.getStatusCode()).isEqualTo(401);
        assertThat(challenge.getHeader("X-GB-Ver")).isNotNull();
        assertThat(challenge.getHeader("X-GB-Ver").toString()).contains(version);
        Request retry = authorize(register(2, 60), challenge, DEVICE, SECRET);
        retry.addHeader(SipRequestUtils.createHeader("X-GB-Ver", version));
        Response ok = f.udp.reply(retry);
        assertThat(ok.getStatusCode()).isEqualTo(200);
        assertThat(ok.getHeader("X-GB-Ver").toString()).contains(version);
    }

    @Test void noVersionDoesNotInventAHeaderAndTheLegacyFixtureStillNeedsDigest() throws Exception {
        f.gateway.startPeer("U1", ROLE, config(), 3);
        Response first = f.udp.reply(register(1, 60));
        assertThat(first.getStatusCode()).isEqualTo(401);
        assertThat(first.getHeader("X-GB-Ver")).isNull();
        Request authenticated = authorize(register(2, 60), first, DEVICE, LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
        assertThat(f.udp.reply(authenticated).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
    }

    @Test void protectedTranscriptsOmitWholeAuthHeadersAndCredentialBearingUrls() throws Exception {
        f.start(config(), launch(SECRET));
        Response first = f.udp.reply(register(1, 60));
        Request authenticated = authorize(register(2, 60), first, DEVICE, SECRET);
        authenticated.addHeader(SipRequestUtils.createHeader("X-Note", "rtsp://tester:synthetic@127.0.0.1:8554/live"));
        String transcript = LoopbackSipSupport.redactSipMessage(first) + LoopbackSipSupport.redactSipMessage(authenticated);
        assertThat(transcript.contains("[REDACTED]")).isTrue();
        for (String forbidden : List.of("Authorization:", "WWW-Authenticate:", "nonce=", SECRET, "tester:synthetic")) {
            assertThat(transcript.contains(forbidden)).isFalse();
        }
    }

    @Test void missingOrReassignedLocalDeviceMustNotSendToAnUnrelatedLease() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5099, 9));
        assertThat(f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181",
                StrictJson.obj().put("action", "RESTART"))).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
    }

    @Test void ptzMustUseTheCurrentGrantedCodeAndCannotFallBackToTheDeviceId() throws Exception {
        f.startNone();
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        var bridge = mock(DeviceProtocolGateway.DeviceStateBridge.class);
        f.registry.attachStateBridge(bridge);
        var command = StrictJson.obj().put("action", "STOP");
        when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of(
                StrictJson.obj().put("channelId", "C1").put("gbId", "34020000001310000101")));
        assertThat(f.gateway.sendRemotePtz("S1", "U1", "D1", "C2", "GB28181", command)).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
        var future = CompletableFuture.supplyAsync(() -> f.gateway.sendRemotePtz("S1", "U1", "D1", "C1", "GB28181", command));
        Request ptz = (Request) f.udp.next(SOURCE);
        assertThat(LoopbackSipSupport.requestUser(ptz)).isEqualTo("34020000001310000101");
        assertThat(LoopbackSipSupport.parseManscdpXml(ptz.getRawContent()).deviceId()).isEqualTo("34020000001310000101");
        f.udp.receive(SipRequestUtils.createResponse(200, ptz), SOURCE);
        assertThat(future.get(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test void forgedResponseTransportCannotAcknowledgeAnOutboundCommand() throws Exception {
        f.startNone();
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        var command = StrictJson.obj().put("action", "RESTART");
        var pending = CompletableFuture.supplyAsync(() -> f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181", command));
        Request request = (Request) f.udp.next(SOURCE);
        Response tcp = SipRequestUtils.createResponse(200, request);
        ((ViaHeader) tcp.getHeader(ViaHeader.NAME)).setTransport("TCP");
        f.udp.receive(tcp, SOURCE);
        f.udp.receive(SipRequestUtils.createResponse(403, request), SOURCE);
        assertThat(pending.get(3, TimeUnit.SECONDS)).isFalse();
    }

    @Test void gbXmlUsesTheDeclaredWireCharset() throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"GB18030\"?>"
                + "<Notify><CmdType>Alarm</CmdType><SN>2</SN><DeviceID>" + DEVICE + "</DeviceID>"
                + "<AlarmDescription>通道状态</AlarmDescription></Notify>";
        var parsed = LoopbackSipSupport.parseManscdpXml(xml.getBytes(java.nio.charset.Charset.forName("GB18030")));
        assertThat(parsed.fields().get("AlarmDescription")).isEqualTo("通道状态");
    }

    @ParameterizedTest @ValueSource(strings = {"missing", "duplicate", "long", "short"})
    void malformedDatagramLengthNeverCreatesALease(String mismatch) throws Exception {
        f.startNone();
        String initial = java.nio.file.Files.readString(java.nio.file.Path.of("docs/contracts/product-v1/wire/register-01-initial.sip"))
                .stripTrailing().replace("\n", "\r\n") + "\r\n\r\n";
        String malformed = switch (mismatch) {
            case "missing" -> initial.replace("Content-Length: 0\r\n", "");
            case "duplicate" -> initial.replace("Content-Length: 0", "Content-Length: 0\r\nContent-Length: 3");
            case "long" -> initial + "EXTRA";
            default -> initial.replace("Content-Length: 0", "Content-Length: 3");
        };
        f.udp.receiveWire(malformed.getBytes(java.nio.charset.StandardCharsets.US_ASCII), SOURCE);
        // A well-formed request after the bad packet is a deterministic barrier on the receiver thread.
        f.udp.receive(register(OTHER, SERVER, 2, 90, "sentinel@127.0.0.1"), SOURCE);
        var next = (Response) f.udp.next(SOURCE);
        if (LoopbackSipSupport.callId(next).equals(CALL)) {
            assertThat(next.getStatusCode()).isBetween(400, 499);
            next = (Response) f.udp.next(SOURCE);
        }
        assertThat(next.getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.registrations("U1", 3)).singleElement()
                .satisfies(lease -> assertThat(lease.path("deviceGbId").asText()).isEqualTo(OTHER));
    }

    @Test void registrationCorrelationJoinsTheChallengeAndResponseWithoutPublishingCallId() throws Exception {
        f.start(config(), launch(SECRET));
        var challenge = f.udp.reply(register(1, 60));
        var challenged = f.event();
        assertThat(f.udp.reply(authorize(register(2, 60), challenge, DEVICE, SECRET)).getStatusCode()).isEqualTo(200);
        var authorized = f.event();
        assertThat(authorized.correlation()).isEqualTo(challenged.correlation()).doesNotContain(CALL);
        assertThat(authorized.correlation()).matches("[A-Za-z0-9][A-Za-z0-9_.:-]{1,95}");
    }

    @Test void spoofedResponseIdentityCannotAcknowledgeAnOutboundCommand() throws Exception {
        f.startNone();
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        var command = StrictJson.obj().put("action", "RESTART");
        var pending = CompletableFuture.supplyAsync(() -> f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181", command));
        Request request = (Request) f.udp.next(SOURCE);
        Response wrongIdentity = SipRequestUtils.createResponse(200, request);
        ((javax.sip.header.ToHeader) wrongIdentity.getHeader("To")).setAddress(
                SipRequestUtils.createAddress(OTHER, "127.0.0.1:5062"));
        f.udp.receive(wrongIdentity, SOURCE);
        f.udp.receive(SipRequestUtils.createResponse(403, request), SOURCE);
        assertThat(pending.get(3, TimeUnit.SECONDS)).isFalse();
    }

    @Test void stoppingRetainsOnlySanitizedTerminalRowsAndStartingAgainInvalidatesThem() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var leased = f.event();
        f.gateway.stopPeer("U1", ROLE, 3);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        assertThat(f.registry.upperController("U1")).isNull();
        var stopped = f.gateway.registrations("U1", 3);
        assertThat(stopped).singleElement().satisfies(row -> {
            assertThat(row.at("/state/state").asText()).isEqualTo("EXPIRED");
            assertThat(row.at("/state/heartbeat").asText()).isEqualTo("STALE");
            assertThat(row.path("leaseId").asText()).isEqualTo(leased.leaseId());
            assertThat(row.path("catalogComplete").asBoolean(true)).isFalse();
        });
        stopped.get(0).removeAll();
        assertThat(f.gateway.registrations("U1", 3).get(0).has("target")).isTrue();
        assertThat(f.event().method()).isEqualTo("EXPIRED");
        f.useSocket(5066);
        f.gateway.startPeer("U1", ROLE, config(), 4, launch(SECRET));
        assertThat(f.gateway.registrations("U1", 3)).isEmpty();
        assertThat(f.gateway.registrations("U1", 4)).isEmpty();
    }

    @Test void blockedCaseConsumerCannotStarveTheDigestHandshake() throws Exception {
        f.start(config(), launch(SECRET));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        f.gateway.onUpperEvent(event -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            f.events.add(event);
        });
        try {
            var first = f.udp.reply(register(1, 60));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(f.udp.reply(authorize(register(2, 60), first, DEVICE, SECRET)).getStatusCode()).isEqualTo(200);
        } finally {
            release.countDown();
        }
        assertThat(f.event().sipStatus()).isEqualTo(401);
        assertThat(f.event().sipStatus()).isEqualTo(200);
    }

    @ParameterizedTest @ValueSource(strings = {"lease", "generation"})
    void ptzCannotFollowAReplacementWhileResolvingChannelGrants(String replaced) throws Exception {
        f.startNone();
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        var bridge = mock(DeviceProtocolGateway.DeviceStateBridge.class);
        f.registry.attachStateBridge(bridge);
        when(bridge.grantedChannels("D1", "U1")).thenAnswer(invocation -> {
            if ("lease".equals(replaced)) {
                assertThat(f.udp.reply(register(2, 0)).getStatusCode()).isEqualTo(200);
                assertThat(f.udp.reply(register(3, 90)).getStatusCode()).isEqualTo(200);
            } else {
                f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 2));
            }
            return List.of(StrictJson.obj().put("channelId", "C1").put("gbId", "34020000001310000101"));
        });
        assertThat(f.gateway.sendRemotePtz("S1", "U1", "D1", "C1", "GB28181",
                StrictJson.obj().put("action", "STOP"))).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
    }

    @Test void loopbackNameInAnExplicitLaunchDoesNotGrantOtherScenesAccess() throws Exception {
        f.start(config().put("authMode", "NONE"), new PeerProtocolGateway.Launch("loopback", "local", null, java.util.Set.of()));
        f.registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint("D1", DEVICE, "127.0.0.1", 5062, 1));
        assertThat(f.udp.reply(register(1, 90)).getStatusCode()).isEqualTo(200);
        assertThat(f.gateway.sendRemoteDevice("S1", "U1", "D1", "GB28181",
                StrictJson.obj().put("action", "RESTART"))).isFalse();
        assertThat(f.udp.outgoing).isEmpty();
    }
}
