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
}
