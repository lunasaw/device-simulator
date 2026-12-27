package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackMediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackPeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.SyntheticMediaCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure offline isolated loopback UDP regression suite for Phase 2A submodule B:
 * - External inbound SIP INVITE / ACK / CANCEL / BYE / MESSAGE / SUBSCRIBE ownership & lifecycle (P2-01, §6.2)
 * - Authorized local UDP media binding & C3 external device receiver visibility (§6.1, §6.4, §6.5)
 * - §8.3 dual assertions (422 ROLE_MISMATCH on external-upper play + real inbound INVITE/ACK/BYE observation)
 */
class InboundSessionAndUdpMediaTest {
    private static final String EXT_SERVER_ID = "34020000002000009001";
    private static final String EXT_SECRET = "synth-ext-upper-secret";
    private static final String CHANNEL_GRANT_GB = "34020000001319991001";
    private static final String UNGRANTED_CH_GB = "34020000001319991002";
    private static final String UNKNOWN_CH_GB = "34020000001319999999";

    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

    // ==================== 1. Zero-lab & Multi-lab Inbound Ownership ====================

    @Test
    void zeroLabAndMultiLabExternalInboundInviteShareSingleFactWithoutArbitraryLabBinding(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties())) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);

            // --- Part A: Zero open labs ---
            assertThat(app.labs().listLabs("S1", null, null)).isEmpty();
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-zero-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        101L, "z9hG4bK-zero-1", "from-zero-1", "127.0.0.1", rtpSink.port(), 10000123L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                assertThat(toTag).isNotBlank();

                // Before ACK: NEGOTIATING, no labId, no sender, no receiver, 0 RTP packets sent
                List<ObjectNode> sessions = app.labs().listSessions("S1", devId, null, null);
                assertThat(sessions).hasSize(1);
                ObjectNode negotiating = sessions.get(0);
                assertSchema("DS2Session", negotiating);
                String sid = negotiating.path("sessionId").asText();
                String opId = negotiating.path("operationId").asText();
                assertThat(negotiating.has("labId")).isFalse();
                assertThat(negotiating.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(negotiating.path("mediaEngine").asText()).isEqualTo("BUILTIN");
                assertThat(negotiating.path("state").asText()).isEqualTo("NEGOTIATING");
                assertThat(negotiating.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
                assertThat(negotiating.has("sender")).isFalse();
                assertThat(negotiating.has("receiver")).isFalse();

                // Operation retrievable via both operation(opId) and byRequest(requestId)
                ObjectNode op = app.operations().getOperation(opId);
                assertSchema("DS2Operation", op);
                assertThat(op.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(op.path("sessionId").asText()).isEqualTo(sid);
                assertThat(op.has("labId")).isFalse();
                assertThat(app.operations().getByRequest(op.path("requestId").asText())).isEqualTo(op);

                // Strictly no RTP packets sent before ACK
                assertThat(rtpSink.awaitPacket(200)).isFalse();

                // Send valid ACK -> ACTIVE + real RTP sending begins
                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                awaitCondition(() -> app.labs().getSession("S1", sid).path("sender").path("packets").asLong() > 0, 2000);

                ObjectNode active = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", active);
                assertThat(active.has("labId")).isFalse();
                assertThat(active.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(active.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(active.path("sender").path("packets").asLong()).isGreaterThan(0);
                assertThat(active.path("sender").path("bytes").asLong()).isGreaterThan(0);
                assertThat(active.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
                assertThat(active.has("receiver")).isFalse();
                assertStage(active, "SIGNAL", "SUCCEEDED");
                assertStage(active, "SEND", "SUCCEEDED");
                assertStage(active, "FIRST_PACKET", "UNCONFIRMED");
                assertStage(active, "DECODE", "UNCONFIRMED");
                assertStage(active, "PRESENT", "UNCONFIRMED");

                ObjectNode opActive = app.operations().getOperation(opId);
                assertSchema("DS2Operation", opActive);
                assertThat(opActive.path("state").asText()).isEqualTo("UNCONFIRMED");
                assertThat(opActive.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(app.operations().getByRequest(opActive.path("requestId").asText())).isEqualTo(opActive);

                // Timeline queryable without any lab
                TimelineService timeline = extractTimeline(app);
                ObjectNode tl = timeline.query("S1", 0L, 100, null, opId, sid, null, true, 0);
                assertThat(tl.path("items")).isNotEmpty();
                assertThat(tl.path("items")).allSatisfy(ev -> {
                    assertThat(ev.has("labId")).isFalse();
                    assertThat(ev.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                });

                // Send BYE -> RELEASED
                Response byeOk = ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 102L, "from-zero-1", toTag),
                        devAddr, 2000);
                assertThat(byeOk.getStatusCode()).isEqualTo(200);
                ObjectNode released = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", released);
                assertThat(released.path("state").asText()).isEqualTo("RELEASED");
                assertThat(released.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(released.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");
                assertThat(released.path("cleanup").path("remaining")).isEmpty();
            }

            // --- Part B: Multiple open views sharing one inbound session without arbitrary labId binding ---
            String lab1 = app.labs().openLabDirectly("S1", "VIEW-1", gbPair("S1", devId, extPeer, "C1"));
            String lab2 = app.labs().openLabDirectly("S1", "VIEW-2", gbPair("S1", devId, extPeer, "C1"));
            assertThat(lab1).isNotEqualTo(lab2);

            try (var rtpSink = new RtpSink()) {
                int beforeCount = app.labs().listAllSessions(devId).size();
                String callId = "inb-multi-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        201L, "z9hG4bK-multi-1", "from-multi-1", "127.0.0.1", rtpSink.port(), 10000456L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();

                // Exactly ONE new session (never duplicated per view), and NO arbitrary labId binding!
                List<ObjectNode> allSessions = app.labs().listSessions("S1", devId, null, null);
                assertThat(allSessions).hasSize(beforeCount + 1);
                ObjectNode multi = allSessions.get(allSessions.size() - 1);
                String multiSid = multi.path("sessionId").asText();
                String multiOpId = multi.path("operationId").asText();
                awaitCondition(() -> app.labs().getSession("S1", multiSid).path("sender").path("packets").asLong() > 0, 2000);
                multi = app.labs().getSession("S1", multiSid);
                assertSchema("DS2Session", multi);
                assertThat(multi.has("labId")).isFalse();
                assertThat(app.operations().getOperation(multiOpId).has("labId")).isFalse();

                // Both lab views share the single session via labView, listLabs, listSessions, timeline, and extract!
                assertThat(app.labs().getLab("S1", lab1).path("sessionIds").toString()).contains(multiSid);
                assertThat(app.labs().getLab("S1", lab2).path("sessionIds").toString()).contains(multiSid);
                assertThat(app.labs().listLabs("S1", null, multiSid))
                        .extracting(l -> l.path("labId").asText())
                        .containsExactlyInAnyOrder(lab1, lab2);
                assertThat(app.labs().listSessions("S1", null, lab1, null))
                        .extracting(s -> s.path("sessionId").asText()).contains(multiSid);
                assertThat(app.labs().listSessions("S1", null, lab2, null))
                        .extracting(s -> s.path("sessionId").asText()).contains(multiSid);

                TimelineService timeline = extractTimeline(app);
                assertThat(timeline.query("S1", 0L, 100, lab1, multiOpId, null, null, true, 0).path("items")).isNotEmpty();
                assertThat(timeline.query("S1", 0L, 100, lab2, multiOpId, null, null, true, 0).path("items")).isNotEmpty();

                ObjectNode ext1 = app.labs().extract("S1", lab1, obj().put("scope", "ALL"));
                ObjectNode ext2 = app.labs().extract("S1", lab2, obj().put("scope", "ALL"));
                assertSchema("DS2Extract", ext1);
                assertSchema("DS2Extract", ext2);
                assertThat(ext1.path("steps")).anySatisfy(s -> {
                    assertThat(s.path("sessionId").asText()).isEqualTo(multiSid);
                    assertThat(s.path("owner").asText()).isEqualTo("PLATFORM");
                    assertThat(s.path("client").asText()).isEqualTo("EXTERNAL");
                });
                assertThat(ext2.path("steps")).anySatisfy(s -> {
                    assertThat(s.path("sessionId").asText()).isEqualTo(multiSid);
                    assertThat(s.path("owner").asText()).isEqualTo("PLATFORM");
                    assertThat(s.path("client").asText()).isEqualTo("EXTERNAL");
                });

                Response byeOk = ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 202L, "from-multi-1", toTag),
                        devAddr, 2000);
                assertThat(byeOk.getStatusCode()).isEqualTo(200);
                assertThat(app.labs().getSession("S1", multiSid).path("state").asText()).isEqualTo("RELEASED");
            }
            assertThat(app.adapterBundle().registry().openSocketCount()).isEqualTo(1); // only device SIP socket
        }
    }

    @Test
    void broadcastRequiresBoundSourceAndAnswersWithReversePcma(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties());
             var rtp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            String device = createDeviceBoundToUpper(app, createExternalUpperPeer(app, "extplat"), true);
            String id = app.adapterBundle().registry().gbDevice(device).gbId();
            var addr = deviceSipAddress(app, device);
            String xml = "<Notify><CmdType>Broadcast</CmdType><SN>82</SN><DeviceID>" + id
                    + "</DeviceID><SourceID>" + EXT_SERVER_ID + "</SourceID><TargetID>" + CHANNEL_GRANT_GB
                    + "</TargetID></Notify>";
            Request bad = buildMessage(EXT_SERVER_ID, ext.port(), id, addr, xml.replace(EXT_SERVER_ID, UNKNOWN_CH_GB), 80);
            assertThat(ext.sendAndAwaitResponse(bad, addr, 2000).getStatusCode()).isEqualTo(403);
            Request hidden = buildMessage(EXT_SERVER_ID, ext.port(), id, addr, xml.replace(CHANNEL_GRANT_GB, UNGRANTED_CH_GB), 81);
            assertThat(ext.sendAndAwaitResponse(hidden, addr, 2000).getStatusCode()).isEqualTo(403);
            Request notify = buildMessage(EXT_SERVER_ID, ext.port(), id, addr, xml, 82);
            assertThat(ext.sendAndAwaitResponse(notify, addr, 2000).getStatusCode()).isEqualTo(200);
            Request receipt = ext.awaitInboundRequest(2000);
            assertThat(new String(receipt.getRawContent(), StandardCharsets.UTF_8))
                    .contains("<Response>", "<CmdType>Broadcast</CmdType>", "<SN>82</SN>", "<Result>OK</Result>");
            ext.sendOnly(SipRequestUtils.createResponse(200, receipt), addr);
            Request invite = ext.awaitInboundRequest(2000);
            assertThat(invite.getMethod()).isEqualTo("INVITE");
            String sdp = new String(invite.getRawContent(), StandardCharsets.US_ASCII);
            assertThat(sdp).contains("s=Broadcast", "a=recvonly", "a=rtpmap:8 PCMA/8000");
            int port = Integer.parseInt(sdp.split("m=audio ")[1].split(" ")[0]);
            String wireSsrc = sdp.split("y=")[1].trim();
            assertThat(((javax.sip.header.SubjectHeader) invite.getHeader("Subject")).getSubject())
                    .isEqualTo(EXT_SERVER_ID + ":" + wireSsrc + "," + CHANNEL_GRANT_GB + ":0");
            long ssrc = Long.parseLong(wireSsrc);
            Response ok = SipRequestUtils.createResponse(200, invite);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag("broadcast-platform");
            ok.setContent(sdp.replace("m=audio " + port, "m=audio " + rtp.getLocalPort())
                    .replace("a=recvonly", "a=sendonly"), SipRequestUtils.createContentTypeHeader("application", "sdp"));
            ext.sendOnly(ok, addr);
            Request ack = ext.awaitInboundRequest(2000);
            assertThat(ack.getMethod()).isEqualTo("ACK");
            byte[] tone = SyntheticMediaCodec.encodePcmaTone(0, 160);
            byte[] audio = SyntheticMediaCodec.packetizeRtp(tone, 8, (int) ssrc, 1, 0, false).get(0);
            rtp.send(new DatagramPacket(audio, audio.length, new InetSocketAddress("127.0.0.1", port)));
            awaitCondition(() -> app.labs().listSessions("S1", device, null, null).stream().anyMatch(s ->
                    s.at("/receiver/decodedFrames").asInt() == 1 && "BROADCAST".equals(s.path("type").asText())), 2000);
            String call = ((CallIdHeader) invite.getHeader(CallIdHeader.NAME)).getCallId();
            String tag = ((FromHeader) invite.getHeader(FromHeader.NAME)).getTag();
            Request bye = buildBye(EXT_SERVER_ID, ext.port(), id, addr, call, 83, "broadcast-platform", tag);
            assertThat(ext.sendAndAwaitResponse(bye, addr, 2000).getStatusCode()).isEqualTo(200);
            assertThat(app.labs().listSessions("S1", device, null, null).get(0).path("state").asText()).isEqualTo("RELEASED");
        }
    }

    @Test
    void externalAudioCountsOnlyReceivedPcmaAndHonoursDirection(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties());
             var rtp = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            String peer = createExternalUpperPeer(app, "extplat");
            String device = createDeviceBoundToUpper(app, peer, true);
            InetSocketAddress addr = deviceSipAddress(app, device);
            for (String direction : List.of("sendonly", "sendrecv")) {
                boolean duplex = direction.equals("sendrecv");
                String call = UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, addr, call,
                        101L, "z9hG4bK-" + direction, "audio", "127.0.0.1", rtp.getLocalPort(), 10000123L);
                String offer = new String(invite.getRawContent(), StandardCharsets.US_ASCII)
                        .replace("s=Play", "s=Talk").replace("m=video", "m=audio")
                        .replace("AVP 96", "AVP 8").replace("96 PS/90000", "8 PCMA/8000")
                        .replace("a=recvonly", "a=" + direction);
                invite.setContent(offer, SipRequestUtils.createContentTypeHeader("application", "sdp"));
                Response ok = ext.sendAndAwaitResponse(invite, addr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String answer = new String(ok.getRawContent(), StandardCharsets.US_ASCII);
                assertThat(answer).contains(duplex ? "a=sendrecv" : "a=recvonly");
                int port = Integer.parseInt(answer.split("m=audio ")[1].split(" ")[0]);
                var destination = new InetSocketAddress("127.0.0.1", port);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                String sid = app.labs().listSessions("S1", device, null, null).stream()
                        .filter(s -> "NEGOTIATING".equals(s.path("state").asText())).findFirst().orElseThrow()
                        .path("sessionId").asText();
                ext.sendOnly(buildAck(invite, toTag), addr);
                awaitCondition(() -> "ACTIVE".equals(app.labs().getSession("S1", sid).path("state").asText()), 2000);
                byte[] tone = SyntheticMediaCodec.encodePcmaTone(0, 160);
                byte[] malformed = SyntheticMediaCodec.packetizeRtp(tone, 96, 10000123, 1, 0, false).get(0);
                rtp.send(new DatagramPacket(malformed, malformed.length, destination));
                rtp.setSoTimeout(duplex ? 2000 : 150);
                var pkt = new DatagramPacket(new byte[512], 512);
                if (duplex) {
                    rtp.receive(pkt);
                    assertThat(pkt.getLength()).isEqualTo(172);
                } else {
                    assertThatThrownBy(() -> rtp.receive(pkt)).isInstanceOf(SocketTimeoutException.class);
                }
                assertThat(app.labs().getSession("S1", sid).has("receiver")).isFalse();
                byte[] audio = SyntheticMediaCodec.packetizeRtp(tone, 8, 10000123, 2, 160, false).get(0);
                rtp.send(new DatagramPacket(audio, audio.length, destination));
                awaitCondition(() -> app.labs().getSession("S1", sid).has("receiver"), 2000);
                ObjectNode sess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sess);
                assertThat(sess.path("type").asText()).isEqualTo(duplex ? "TALK" : "BROADCAST");
                assertThat(sess.path("receiverObservation").asText()).isEqualTo("OBSERVED");
                assertThat(sess.at("/receiver/decodedFrames").asInt()).isEqualTo(1);
                assertThat(sess.at("/receiver/levelDbfs").asDouble()).isBetween(-50.0, -1.0);
                assertStage(sess, "DECODE", "SUCCEEDED");
                assertStage(sess, "PRESENT", "SKIPPED");
                assertThat(ext.sendAndAwaitResponse(buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, addr,
                        call, 102L, "audio", toTag), addr, 2000).getStatusCode()).isEqualTo(200);
                assertThat(app.labs().getSession("S1", sid).at("/receiver/packets").asLong()).isEqualTo(1);
            }
        }
    }

    // ==================== 2. INVITE Retransmission Deduplication ====================

    @Test
    void inviteRetransmissionIsIdempotentAndNeverCreatesDuplicateOperationOrSession(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties());
             var rtpSink = new RtpSink()) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            String callId = "inb-retrans-" + UUID.randomUUID() + "@127.0.0.1";
            Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                    301L, "z9hG4bK-retrans-1", "from-rt-1", "127.0.0.1", rtpSink.port(), 10000789L);

            Response ok1 = ext.sendAndAwaitResponse(invite, devAddr, 2000);
            assertThat(ok1.getStatusCode()).isEqualTo(200);
            String toTag1 = ((ToHeader) ok1.getHeader(ToHeader.NAME)).getTag();
            String sdp1 = new String(ok1.getRawContent(), StandardCharsets.US_ASCII);
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets + 1);

            // Retransmit exact same INVITE (same branch, Call-ID, CSeq, method)
            Response ok2 = ext.sendAndAwaitResponse(invite, devAddr, 2000);
            assertThat(ok2.getStatusCode()).isEqualTo(200);
            assertThat(((ToHeader) ok2.getHeader(ToHeader.NAME)).getTag()).isEqualTo(toTag1);
            assertThat(new String(ok2.getRawContent(), StandardCharsets.US_ASCII)).isEqualTo(sdp1);

            // Still exactly 1 session, 1 operation, 1 RTP socket!
            assertThat(app.labs().listSessions("S1", devId, null, null)).hasSize(1);
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets + 1);

            // Complete ACK + BYE cleanly
            ext.sendOnly(buildAck(invite, toTag1), devAddr);
            assertThat(rtpSink.awaitPacket(2000)).isTrue();
            Response byeOk = ext.sendAndAwaitResponse(
                    buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 302L, "from-rt-1", toTag1),
                    devAddr, 2000);
            assertThat(byeOk.getStatusCode()).isEqualTo(200);
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
        }
    }

    // ==================== 3. Early CANCEL vs Late CANCEL After ACK ====================

    @Test
    void earlyCancelReleasesReservationWhileLateCancelAfterAckNeverStopsActiveSession(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties())) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            // --- Case A: Early CANCEL during NEGOTIATING ---
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-cancel-early-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        401L, "z9hG4bK-can-early", "from-can-1", "127.0.0.1", rtpSink.port(), 10001111L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                String sid = app.labs().listSessions("S1", devId, null, null).get(0).path("sessionId").asText();
                String opId = app.labs().getSession("S1", sid).path("operationId").asText();
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("NEGOTIATING");
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets + 1);

                Response cancelResp = ext.sendAndAwaitResponse(buildCancel(invite), devAddr, 2000);
                assertThat(cancelResp.getStatusCode()).isEqualTo(200);

                ObjectNode cancelledSess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", cancelledSess);
                assertThat(cancelledSess.path("state").asText()).isEqualTo("RELEASED");
                assertThat(cancelledSess.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(cancelledSess.path("cleanup").path("remaining")).isEmpty();
                assertThat(app.operations().getOperation(opId).path("state").asText()).isEqualTo("CANCELLED");
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets);

                // Late ACK after CANCEL must NOT resurrect session or start RTP
                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(200)).isFalse();
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("RELEASED");
            }

            // --- Case B: Late CANCEL after ACK (ACTIVE dialog) MUST NOT stop session ---
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-cancel-late-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        402L, "z9hG4bK-can-late", "from-can-2", "127.0.0.1", rtpSink.port(), 10002222L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                List<ObjectNode> all = app.labs().listSessions("S1", devId, null, null);
                String sid = all.get(all.size() - 1).path("sessionId").asText();

                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");

                // Send late CANCEL -> must NOT terminate active dialog!
                Response lateCancel = ext.sendAndAwaitResponse(buildCancel(invite), devAddr, 2000);
                assertThat(lateCancel.getStatusCode()).isIn(200, 481);
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");
                int beforePkts = rtpSink.receivedCount();
                awaitCondition(() -> rtpSink.receivedCount() > beforePkts + 2, 1500);
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");

                // Valid BYE terminates cleanly
                Response byeOk = ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 403L, "from-can-2", toTag),
                        devAddr, 2000);
                assertThat(byeOk.getStatusCode()).isEqualTo(200);
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("RELEASED");
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
            }
        }
    }

    // ==================== 4. ACK Timeout Cleanup ====================

    @Test
    void ackTimeoutEndsNegotiatingReservationAndReleasesSocket(@TempDir Path dir) throws Exception {
        Properties extra = new Properties();
        extra.setProperty("v2.gb.ackTimeoutMs", "250");
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, extra);
             var rtpSink = new RtpSink()) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            String callId = "inb-ackto-" + UUID.randomUUID() + "@127.0.0.1";
            Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                    501L, "z9hG4bK-ackto-1", "from-to-1", "127.0.0.1", rtpSink.port(), 10003333L);
            Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
            assertThat(ok.getStatusCode()).isEqualTo(200);
            String sid = app.labs().listSessions("S1", devId, null, null).get(0).path("sessionId").asText();
            String opId = app.labs().getSession("S1", sid).path("operationId").asText();
            assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("NEGOTIATING");

            // Never send ACK -> timeout triggers cleanup
            awaitCondition(() -> "FAILED".equals(app.labs().getSession("S1", sid).path("state").asText()), 2500);
            ObjectNode timedOut = app.labs().getSession("S1", sid);
            assertSchema("DS2Session", timedOut);
            assertThat(timedOut.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
            assertThat(timedOut.path("cleanup").path("remaining")).isEmpty();
            assertThat(timedOut.path("issue").path("code").asText()).isEqualTo("TIMEOUT");
            assertThat(app.operations().getOperation(opId).path("state").asText()).isEqualTo("FAILED");
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
            assertThat(rtpSink.receivedCount()).isZero();
        }
    }

    // ==================== 5. Unauthorized SDP Destination Rejection ====================

    @Test
    void unauthorizedSdpDestinationRejectedWithNoSessionAndNoMediaSent(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties())) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            for (String badIp : List.of("0.0.0.0", "192.0.2.99", "192.168.50.88")) {
                String callId = "inb-badsdp-" + badIp + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        601L, "z9hG4bK-bad-" + badIp.replace('.', '-'), "from-bad", badIp, 31000, 10004444L);
                Response resp = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(resp.getStatusCode()).as("SDP host %s", badIp).isIn(403, 488);
            }
            assertThat(app.labs().listSessions("S1", devId, null, null)).isEmpty();
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
        }

        // Also verify with v2.allowPrivate=true: 0.0.0.0 and public IP STILL rejected, while 127.0.0.1 & authorized loopback/private allowed!
        Properties privProps = new Properties();
        privProps.setProperty("v2.allowPrivate", "true");
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir.resolve("priv"), ext, privProps)) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            for (String badIp : List.of("0.0.0.0", "192.0.2.99")) {
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr,
                        "priv-bad-" + badIp + "@127.0.0.1", 611L, "z9hG4bK-pbad-" + badIp.replace('.', '-'),
                        "from-pbad", badIp, 31000, 10004445L);
                assertThat(ext.sendAndAwaitResponse(invite, devAddr, 2000).getStatusCode()).isIn(403, 488);
            }
            assertThat(app.labs().listSessions("S1", devId, null, null)).isEmpty();
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets);

            // Non-127.0.0.1 loopback (127.0.0.2) is allowed by DeploymentPolicy.isHostAllowed -> must NOT be rejected by hardcoded "127.0.0.1" check!
            Request loop2Invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr,
                    "priv-ok-loop2@127.0.0.1", 612L, "z9hG4bK-pok-1", "from-pok", "127.0.0.2", 0, 10004446L);
            Response loop2Ok = ext.sendAndAwaitResponse(loop2Invite, devAddr, 2000);
            assertThat(loop2Ok.getStatusCode()).isEqualTo(200);
            String toTag = ((ToHeader) loop2Ok.getHeader(ToHeader.NAME)).getTag();
            ext.sendOnly(buildAck(loop2Invite, toTag), devAddr);
            ext.sendAndAwaitResponse(buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr,
                    "priv-ok-loop2@127.0.0.1", 613L, "from-pok", toTag), devAddr, 2000);
        }
    }

    // ==================== 6. Wrong Source / Unregistered / Stale Gen / BYE / Revoke / Stop ====================

    @Test
    void wrongSourceUnregisteredStaleGenRejectedAndByeRevokeDeviceStopReleaseIdempotently(@TempDir Path dir) throws Exception {
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var rogue = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties())) {
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            InetSocketAddress devAddr = deviceSipAddress(app, devId);
            var reg = app.adapterBundle().registry();
            int baseSockets = reg.openSocketCount();

            // 6a. Wrong source port rejected with 403, no session
            Request rogueInvite = buildInvite(EXT_SERVER_ID, rogue.port(), CHANNEL_GRANT_GB, devAddr,
                    "rogue-call@127.0.0.1", 701L, "z9hG4bK-rogue-1", "from-rogue", "127.0.0.1", 32000, 10005551L);
            assertThat(rogue.sendAndAwaitResponse(rogueInvite, devAddr, 2000).getStatusCode()).isEqualTo(403);

            // 6b. Ungranted channel -> 403; unknown channel -> 404
            Request ungrantedInv = buildInvite(EXT_SERVER_ID, ext.port(), UNGRANTED_CH_GB, devAddr,
                    "ungranted@127.0.0.1", 702L, "z9hG4bK-ungrant", "from-ug", "127.0.0.1", 32000, 10005552L);
            assertThat(ext.sendAndAwaitResponse(ungrantedInv, devAddr, 2000).getStatusCode()).isEqualTo(403);
            Request unknownInv = buildInvite(EXT_SERVER_ID, ext.port(), UNKNOWN_CH_GB, devAddr,
                    "unknown@127.0.0.1", 703L, "z9hG4bK-unknown", "from-uk", "127.0.0.1", 32000, 10005553L);
            assertThat(ext.sendAndAwaitResponse(unknownInv, devAddr, 2000).getStatusCode()).isEqualTo(404);
            assertThat(app.labs().listSessions("S1", devId, null, null)).isEmpty();

            // 6c. Valid INVITE + ACK -> rogue BYE (403) & wrong-tag BYE (481) rejected; valid BYE & duplicate BYE idempotent
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-bye-idem-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        710L, "z9hG4bK-bye-1", "from-bye-1", "127.0.0.1", rtpSink.port(), 10005554L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                String sid = app.labs().listSessions("S1", devId, null, null).get(0).path("sessionId").asText();
                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();

                // Rogue source BYE -> 403, session stays ACTIVE
                assertThat(rogue.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, rogue.port(), CHANNEL_GRANT_GB, devAddr, callId, 711L, "from-bye-1", toTag),
                        devAddr, 2000).getStatusCode()).isEqualTo(403);
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");

                // Wrong toTag BYE -> 481, session stays ACTIVE
                assertThat(ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 712L, "from-bye-1", "wrong-tag"),
                        devAddr, 2000).getStatusCode()).isEqualTo(481);
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");

                // Valid BYE -> 200 OK, RELEASED
                assertThat(ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 713L, "from-bye-1", toTag),
                        devAddr, 2000).getStatusCode()).isEqualTo(200);
                ObjectNode cleanup1 = (ObjectNode) app.labs().getSession("S1", sid).path("cleanup").deepCopy();
                assertThat(cleanup1.path("local").asText()).isEqualTo("RELEASED");
                assertThat(cleanup1.path("remote").asText()).isEqualTo("CONFIRMED");
                assertThat(cleanup1.path("remaining")).isEmpty();

                // Duplicate BYE -> idempotent 200 OK, cleanup preserved
                assertThat(ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 714L, "from-bye-1", toTag),
                        devAddr, 2000).getStatusCode()).isEqualTo(200);
                assertThat(app.labs().getSession("S1", sid).path("cleanup")).isEqualTo(cleanup1);

                // Duplicate stopSession via control plane -> idempotent SUCCEEDED with original cleanup
                ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "stop-idem-1", "fp-si1", "S1", sid));
                assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(stopOp.path("cleanup")).isEqualTo(cleanup1);
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
            }

            // 6d. Channel grant revocation releases active inbound session & stops RTP
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-revoke-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        720L, "z9hG4bK-rev-1", "from-rev-1", "127.0.0.1", rtpSink.port(), 10005555L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                List<ObjectNode> list = app.labs().listSessions("S1", devId, null, null);
                String sid = list.get(list.size() - 1).path("sessionId").asText();
                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                assertThat(app.labs().getSession("S1", sid).path("state").asText()).isEqualTo("ACTIVE");

                // Revoke C1 grant from extPeer via configureDevice NOW
                ObjectNode revokePatch = obj();
                revokePatch.putArray("uppers").addObject().put("peerId", extPeer).putArray("grants");
                app.devices().patchDeviceDirectly("S1", devId, revokePatch, "NOW");

                awaitCondition(() -> "RELEASED".equals(app.labs().getSession("S1", sid).path("state").asText()), 2000);
                ObjectNode revokedSess = app.labs().getSession("S1", sid);
                assertThat(revokedSess.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(revokedSess.path("cleanup").path("remaining")).isEmpty();
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets);

                // Re-grant C1 for device stop + generation check
                ObjectNode regrantPatch = obj();
                regrantPatch.putArray("uppers").addObject().put("peerId", extPeer)
                        .putArray("grants").addObject().put("channelId", "C1").put("gbId", CHANNEL_GRANT_GB);
                app.devices().patchDeviceDirectly("S1", devId, regrantPatch, "NOW");
            }

            // 6e. Device STOP releases active inbound session; restarted generation-2 session immune to stale gen-1 BYE
            String staleCallId;
            String staleToTag;
            try (var rtpSink = new RtpSink()) {
                staleCallId = "inb-stop-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, staleCallId,
                        730L, "z9hG4bK-stp-1", "from-stp-1", "127.0.0.1", rtpSink.port(), 10005556L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                staleToTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();
                List<ObjectNode> list = app.labs().listSessions("S1", devId, null, null);
                String sid = list.get(list.size() - 1).path("sessionId").asText();
                ext.sendOnly(buildAck(invite, staleToTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();

                // Stop device -> session RELEASED, all device sockets closed
                awaitOp(app, app.devices().power(app.operations(), "dev-stop-1", "fp-ds1", "S1", devId, "STOP"));
                awaitCondition(() -> "RELEASED".equals(app.labs().getSession("S1", sid).path("state").asText()), 2000);
                assertThat(app.labs().getSession("S1", sid).path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(reg.openSocketCount()).isZero();
            }

            // Restart device -> generation 2!
            awaitOp(app, app.devices().power(app.operations(), "dev-start-2", "fp-ds2", "S1", devId, "START"));
            InetSocketAddress devAddrGen2 = deviceSipAddress(app, devId);
            assertThat(app.devices().getDevice("S1", devId).at("/status/generation").asLong()).isGreaterThanOrEqualTo(2L);

            try (var rtpSink = new RtpSink()) {
                String gen2Call = "inb-gen2-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite2 = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddrGen2, gen2Call,
                        740L, "z9hG4bK-g2-1", "from-g2-1", "127.0.0.1", rtpSink.port(), 10005557L);
                Response ok2 = ext.sendAndAwaitResponse(invite2, devAddrGen2, 2000);
                assertThat(ok2.getStatusCode()).isEqualTo(200);
                String toTag2 = ((ToHeader) ok2.getHeader(ToHeader.NAME)).getTag();
                List<ObjectNode> list = app.labs().listSessions("S1", devId, null, null);
                String gen2Sid = list.get(list.size() - 1).path("sessionId").asText();
                ext.sendOnly(buildAck(invite2, toTag2), devAddrGen2);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();

                // Stale gen-1 BYE MUST be rejected (481) and NOT affect gen-2 session
                Response staleBye = ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddrGen2, staleCallId, 741L, "from-stp-1", staleToTag),
                        devAddrGen2, 2000);
                assertThat(staleBye.getStatusCode()).isEqualTo(481);
                assertThat(app.labs().getSession("S1", gen2Sid).path("state").asText()).isEqualTo("ACTIVE");

                // Unregister binding -> releases gen-2 session and rejects further INVITE with 403
                String bindingId = app.devices().getDevice("S1", devId).at("/status/bindings/0/bindingId").asText();
                awaitOp(app, app.devices().registration(app.operations(), "unreg-ext", "fp-unreg-ext",
                        "S1", devId, bindingId, obj().put("action", "UNREGISTER")));
                awaitCondition(() -> "RELEASED".equals(app.labs().getSession("S1", gen2Sid).path("state").asText()), 2000);
                Request afterUnreg = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddrGen2,
                        "after-unreg@127.0.0.1", 750L, "z9hG4bK-au-1", "from-au", "127.0.0.1", rtpSink.port(), 10005558L);
                assertThat(ext.sendAndAwaitResponse(afterUnreg, devAddrGen2, 2000).getStatusCode()).isEqualTo(403);
            }
        }
    }

    // ==================== 7. §8.3 Dual Assertions + Inbound MESSAGE/SUBSCRIBE + Extract ====================

    @Test
    void section83ExternalUpperPlayRejectedAndRealInboundInviteAckByePlusMessagesAndExtract(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (var ext = new FakeExternalUpper(EXT_SERVER_ID);
             var rogue = new FakeExternalUpper(EXT_SERVER_ID);
             var app = openAppWithExternalUpper(dir, ext, new Properties())) {
            reg = app.adapterBundle().registry();
            String extPeer = createExternalUpperPeer(app, "extplat");
            String devId = createDeviceBoundToUpper(app, extPeer, true);
            String devGbId = app.devices().getDevice("S1", devId).at("/active/identity/gbId").asText();
            InetSocketAddress devAddr = deviceSipAddress(app, devId);

            // --- §8.3 Group 1: Local play on external upper view MUST fail 422 ROLE_MISMATCH with zero side effects ---
            String extLab = app.labs().openLabDirectly("S1", "V-EXT", gbPair("S1", devId, extPeer, "C1"));
            ObjectNode playBody = obj().put("observationMs", 1500).put("transport", "UDP");
            playBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            int baseSockets = reg.openSocketCount();
            assertThatThrownBy(() -> app.labs().play(app.operations(), "play-ext-83", "fp-83", "S1", extLab, playBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");
            assertThat(app.labs().listAllSessions(null)).isEmpty();
            assertThat(reg.openSocketCount()).isEqualTo(baseSockets);
            assertThat(app.labs().extract("S1", extLab, obj().put("scope", "ALL")).path("steps")).isEmpty();

            // --- Inbound MESSAGE (Catalog + DeviceInfo) & SUBSCRIBE: authorized accepted & timeline recorded, rogue rejected ---
            String catalogXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                    + "<Query><CmdType>Catalog</CmdType><SN>901</SN><DeviceID>" + devGbId + "</DeviceID></Query>";
            Response rogueMsgResp = rogue.sendAndAwaitResponse(
                    buildMessage(EXT_SERVER_ID, rogue.port(), devGbId, devAddr, catalogXml, 801L), devAddr, 2000);
            assertThat(rogueMsgResp.getStatusCode()).isEqualTo(403);
            Response rogueSubResp = rogue.sendAndAwaitResponse(
                    buildSubscribe(EXT_SERVER_ID, rogue.port(), devGbId, devAddr, 802L), devAddr, 2000);
            assertThat(rogueSubResp.getStatusCode()).isEqualTo(403);

            Response catResp = ext.sendAndAwaitResponse(
                    buildMessage(EXT_SERVER_ID, ext.port(), devGbId, devAddr, catalogXml, 803L), devAddr, 2000);
            assertThat(catResp.getStatusCode()).isEqualTo(200);
            Request catBiz = ext.awaitInboundRequest(2000);
            assertThat(catBiz.getMethod()).isEqualTo(Request.MESSAGE);
            assertThat(new String(catBiz.getRawContent(), StandardCharsets.UTF_8)).contains(CHANNEL_GRANT_GB);
            ext.sendOnly(SipRequestUtils.createResponse(200, catBiz), devAddr);

            Response subResp = ext.sendAndAwaitResponse(
                    buildSubscribe(EXT_SERVER_ID, ext.port(), devGbId, devAddr, 804L), devAddr, 2000);
            assertThat(subResp.getStatusCode()).isEqualTo(200);

            TimelineService timeline = extractTimeline(app);
            ObjectNode msgTl = timeline.query("S1", 0L, 100, null, null, null, "SIP", true, 0);
            assertThat(msgTl.path("items")).anySatisfy(ev -> {
                assertThat(ev.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(ev.path("message").asText()).contains("Catalog");
            });
            assertThat(msgTl.path("items")).anySatisfy(ev -> {
                assertThat(ev.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(ev.path("message").asText()).contains("SUBSCRIBE");
            });

            // --- §8.3 Group 2: Real external inbound INVITE + ACK + BYE + Manual note -> extract PLATFORM/EXTERNAL + MANUAL ---
            try (var rtpSink = new RtpSink()) {
                String callId = "inb-s83-" + UUID.randomUUID() + "@127.0.0.1";
                Request invite = buildInvite(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId,
                        810L, "z9hG4bK-s83-1", "from-s83-1", "127.0.0.1", rtpSink.port(), 10008383L);
                Response ok = ext.sendAndAwaitResponse(invite, devAddr, 2000);
                assertThat(ok.getStatusCode()).isEqualTo(200);
                String toTag = ((ToHeader) ok.getHeader(ToHeader.NAME)).getTag();

                List<ObjectNode> sessions = app.labs().listSessions("S1", devId, null, null);
                assertThat(sessions).hasSize(1);
                String sid = sessions.get(0).path("sessionId").asText();
                String opId = sessions.get(0).path("operationId").asText();

                ext.sendOnly(buildAck(invite, toTag), devAddr);
                assertThat(rtpSink.awaitPacket(2000)).isTrue();
                awaitCondition(() -> app.labs().getSession("S1", sid).path("sender").path("packets").asLong() > 0, 2000);

                ObjectNode active = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", active);
                assertThat(active.path("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
                assertThat(active.path("operationId").asText()).isEqualTo(opId);
                assertThat(active.path("sender").path("packets").asLong()).isGreaterThan(0);
                assertThat(active.path("sender").path("bytes").asLong()).isGreaterThan(0);
                assertThat(active.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
                assertThat(active.has("receiver")).isFalse();
                assertStage(active, "SIGNAL", "SUCCEEDED");
                assertStage(active, "SEND", "SUCCEEDED");
                assertStage(active, "FIRST_PACKET", "UNCONFIRMED");
                assertStage(active, "DECODE", "UNCONFIRMED");
                assertStage(active, "PRESENT", "UNCONFIRMED");

                // Add manual operator note on extLab
                awaitOp(app, app.labs().noteManualStep(app.operations(), "note-83", "fp-n83", "S1", extLab,
                        obj().put("viewId", "V-EXT").put("intent", "VERIFY_RESULT").put("note", "外部平台页面已人工核对")));

                // Send BYE -> RELEASED & ports returned
                Response byeOk = ext.sendAndAwaitResponse(
                        buildBye(EXT_SERVER_ID, ext.port(), CHANNEL_GRANT_GB, devAddr, callId, 811L, "from-s83-1", toTag),
                        devAddr, 2000);
                assertThat(byeOk.getStatusCode()).isEqualTo(200);
                ObjectNode released = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", released);
                assertThat(released.path("state").asText()).isEqualTo("RELEASED");
                assertThat(released.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(released.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");
                assertThat(released.path("cleanup").path("remaining")).isEmpty();
                assertThat(reg.openSocketCount()).isEqualTo(baseSockets);

                // Extract MUST classify external inbound as owner=PLATFORM, client=EXTERNAL and manual note as MANUAL
                ObjectNode extracted = app.labs().extract("S1", extLab, obj().put("scope", "ALL"));
                assertSchema("DS2Extract", extracted);
                assertThat(extracted.path("steps")).anySatisfy(step -> {
                    assertThat(step.path("sessionId").asText()).isEqualTo(sid);
                    assertThat(step.path("owner").asText()).isEqualTo("PLATFORM");
                    assertThat(step.path("client").asText()).isEqualTo("EXTERNAL");
                });
                assertThat(extracted.path("steps")).anySatisfy(step -> {
                    assertThat(step.path("action").asText()).isEqualTo("noteManualStep");
                    assertThat(step.path("owner").asText()).isEqualTo("MANUAL");
                    assertThat(step.has("client")).isFalse();
                });
            }
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 8. C3 External Device -> Local GB_UPPER Authorized UDP Media ====================

    @Test
    void c3ExternalRegisteredDeviceMediaUsesUpperBindIpAndRecordsRealFirstPacketAndDemuxWithoutFakeDecode(@TempDir Path dir) throws Exception {
        String extDevGbId = "34020000001320009777";
        String extChGbId = "34020000001310009777";
        String upperGbId = "34020000002000009777";

        try (var fakeExtDev = new FakeExternalGbDevice(extDevGbId, extChGbId, "127.0.0.1")) {
            Properties props = new Properties();
            props.setProperty("v2.allowNoAuth", "true");
            props.setProperty("v2.allowPrivate", "true");
            props.setProperty("v2.allowOpenRegistration", "true");
            props.setProperty("v2.endpoint.extcam.role", "GB_DEVICE");
            props.setProperty("v2.endpoint.extcam.address", "127.0.0.1:" + fakeExtDev.sipPort());

            var policy = new io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy(props);
            var registry = new LoopbackProtocolRegistry(policy, props, null);
            var realPeerGw = new LoopbackPeerProtocolGateway(registry);
            var realMediaGw = new LoopbackMediaSessionGateway(registry);
            var observedFlags = new CopyOnWriteArrayList<Boolean>();
            var observedBindIps = new CopyOnWriteArrayList<String>();
            var extDevPeerIdRef = new java.util.concurrent.atomic.AtomicReference<String>();

            // Wrap PeerProtocolGateway ONLY to attach catalogChannels to the real registered lease snapshot (p2a-lease contract)
            PeerProtocolGateway catalogAwarePeerGw = new DelegatingPeerGateway(realPeerGw) {
                @Override
                public List<ObjectNode> registrations(String peerId, long generation) {
                    List<ObjectNode> rows = super.registrations(peerId, generation);
                    List<ObjectNode> enriched = new ArrayList<>(rows.size());
                    for (ObjectNode row : rows) {
                        ObjectNode copy = row.deepCopy();
                        if (extDevGbId.equals(copy.path("deviceGbId").asText())
                                && "REGISTERED".equals(copy.at("/state/state").asText())) {
                            copy.put("catalogComplete", true).put("channelCount", 1);
                            String managedPeerId = extDevPeerIdRef.get() != null
                                    ? extDevPeerIdRef.get() : copy.at("/target/id").asText();
                            ObjectNode entry = copy.putArray("catalogChannels").addObject()
                                    .put("name", "ExtCam-CH1")
                                    .put("online", true)
                                    .put("sharedCode", extChGbId);
                            entry.putObject("target")
                                    .put("kind", "CHANNEL")
                                    .put("id", extChGbId)
                                    .put("sceneId", "S1")
                                    .put("peerId", managedPeerId);
                        }
                        enriched.add(copy);
                    }
                    return enriched;
                }
            };

            MediaSessionGateway spyingMediaGw = new MediaSessionGateway() {
                @Override
                public Observation observe(String id, String protocol, ObjectNode input, int ms, boolean observable) {
                    return realMediaGw.observe(id, protocol, input, ms, observable);
                }

                @Override
                public Observation startSession(SessionContext ctx) {
                    observedFlags.add(ctx.receiverObservable());
                    var ep = registry.peer(ctx.peerId());
                    if (ep != null) observedBindIps.add(ep.bindIp());
                    return realMediaGw.startSession(ctx);
                }

                @Override
                public ObjectNode stopSession(String sessionId, boolean external) {
                    return realMediaGw.stopSession(sessionId, external);
                }

                @Override
                public List<WireStep> drainSessionWireSteps(String sessionId) {
                    return realMediaGw.drainSessionWireSteps(sessionId);
                }

                @Override
                public void close() {
                    realMediaGw.close();
                }
            };

            try (var app = new V2Application(dir, "run-c3", "tok-c3", "pg-c3", false, props,
                    DeviceProtocolGateway.defaultLocalGateway(), catalogAwarePeerGw,
                    PreviewStreamGateway.defaultSyntheticGateway(), spyingMediaGw, Clock.systemUTC())) {
                // Local GB_UPPER listening on wildcard 0.0.0.0 with explicit advertisedIp 127.0.0.1
                ObjectNode upperCfg = obj()
                        .put("name", "本地C3上级")
                        .put("source", "LOCAL")
                        .put("role", "GB_UPPER")
                        .put("gbId", upperGbId)
                        .put("authMode", "NONE");
                upperCfg.putObject("network")
                        .put("mode", "SHARED_IP")
                        .put("bindIp", "0.0.0.0")
                        .put("advertisedIp", "127.0.0.1");
                String upperPeerId = app.peers().createPeerDirectly("S1", upperCfg, true);
                int upperSipPort = realPeerGw.boundSipPort(upperPeerId);
                assertThat(registry.peer(upperPeerId).bindIp()).isEqualTo("0.0.0.0");

                // External GB_DEVICE peer record (NO local GbDeviceEndpoint in registry!)
                String extDevPeerId = app.peers().createPeerDirectly("S1", obj()
                        .put("name", "外部摄像机C3")
                        .put("source", "EXTERNAL")
                        .put("role", "GB_DEVICE")
                        .put("targetRef", "extcam")
                        .put("gbId", extDevGbId), false);
                extDevPeerIdRef.set(extDevPeerId);
                assertThat(registry.gbDevice(extDevPeerId)).isNull();

                // Fake external device registers over real loopback UDP to local GB_UPPER
                assertThat(fakeExtDev.registerTo(upperGbId, "127.0.0.1", upperSipPort)).isEqualTo(200);
                assertThat(realPeerGw.upperRegisteredCount(upperPeerId)).isEqualTo(1);

                // Open C3 lab (EXTERNAL GB_DEVICE -> LOCAL GB_UPPER) with catalog channel
                ObjectNode c3Pair = obj().put("protocol", "GB28181").put("channelId", extChGbId);
                c3Pair.set("initiator", obj().put("kind", "PEER").put("id", extDevPeerId).put("sceneId", "S1"));
                c3Pair.set("responder", obj().put("kind", "PEER").put("id", upperPeerId).put("sceneId", "S1"));
                String c3Lab = app.labs().openLabDirectly("S1", "V-C3", c3Pair);

                ObjectNode playBody = obj().put("observationMs", 2500).put("transport", "UDP");
                playBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
                ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "c3-play-1", "fp-c3p1", "S1", c3Lab, playBody));
                String sid = playOp.path("sessionId").asText();
                ObjectNode sess = app.labs().getSession("S1", sid);
                assertSchema("DS2Session", sess);

                // Verify receiverObservable=true, bindIp used, SDP advertised non-wildcard 127.0.0.1
                assertThat(observedFlags).containsExactly(true);
                assertThat(observedBindIps).containsExactly("0.0.0.0");
                assertThat(fakeExtDev.lastOfferSdp()).contains("c=IN IP4 127.0.0.1").doesNotContain("0.0.0.0");

                // Honest receiver evidence: FIRST_PACKET + DEMUX, NO fake sender, NO fake decode/present!
                assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(sess.path("receiverObservation").asText()).isEqualTo("OBSERVED");
                assertThat(sess.has("sender")).isFalse();
                assertThat(sess.path("receiver").path("packets").asLong()).isGreaterThan(0);
                assertThat(sess.path("receiver").path("bytes").asLong()).isGreaterThan(0);
                assertThat(sess.path("receiver").has("decodedFrames")).isFalse();
                assertStage(sess, "SIGNAL", "SUCCEEDED");
                assertStage(sess, "SEND", "UNCONFIRMED");
                assertStage(sess, "FIRST_PACKET", "SUCCEEDED");
                assertStage(sess, "DECODE", "UNCONFIRMED");
                assertStage(sess, "PRESENT", "UNCONFIRMED");

                // Timeline has real DEMUX checkpoint
                TimelineService timeline = extractTimeline(app);
                ObjectNode tl = timeline.query("S1", 0L, 100, c3Lab, null, sid, "RTP", true, 0);
                assertThat(tl.path("items")).anySatisfy(ev -> {
                    assertThat(ev.path("observation").asText()).isEqualTo("RECEIVED");
                    assertThat(ev.path("checkpoint").asText()).isEqualTo("DEMUX");
                });

                // Stop session -> sends real SIP BYE and releases local UDP receiver socket
                ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "c3-stop-1", "fp-c3s1", "S1", sid));
                assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
                ObjectNode stopped = app.labs().getSession("S1", sid);
                assertThat(stopped.path("state").asText()).isEqualTo("RELEASED");
                assertThat(stopped.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
                assertThat(stopped.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");
                assertThat(fakeExtDev.byeCount()).isEqualTo(1);

                // Unauthorized remote media SDP IP (e.g. unapproved public IP 192.0.2.55 or 0.0.0.0) must be rejected cleanly
                int socketsBeforeReject = registry.openSocketCount();
                fakeExtDev.setAnswerIpOverride("192.0.2.55");
                ObjectNode badSdpOp = awaitOp(app, app.labs().play(app.operations(), "c3-play-bad-ip", "fp-c3bad1", "S1", c3Lab, playBody));
                assertThat(badSdpOp.path("state").asText()).isEqualTo("FAILED");
                ObjectNode badSdpSess = app.labs().getSession("S1", badSdpOp.path("sessionId").asText());
                assertThat(badSdpSess.path("state").asText()).isEqualTo("FAILED");
                assertThat(badSdpSess.path("issue").path("code").asText()).isEqualTo("PEER_REJECTED");
                assertThat(registry.openSocketCount()).isEqualTo(socketsBeforeReject);
                fakeExtDev.setAnswerIpOverride("0.0.0.0");
                ObjectNode wildcardSdpOp = awaitOp(app, app.labs().play(app.operations(), "c3-play-wild-ip", "fp-c3bad2", "S1", c3Lab, playBody));
                assertThat(wildcardSdpOp.path("state").asText()).isEqualTo("FAILED");
                assertThat(app.labs().getSession("S1", wildcardSdpOp.path("sessionId").asText()).path("issue").path("code").asText())
                        .isEqualTo("PEER_REJECTED");
                assertThat(registry.openSocketCount()).isEqualTo(socketsBeforeReject);
                fakeExtDev.setAnswerIpOverride(null);
            }
            assertThat(registry.openSocketCount()).isZero();
            assertThat(registry.activeSessionBufferCount()).isZero();
        }
    }

    // ==================== Helpers & Isolated Loopback Test Doubles ====================

    private V2Application openAppWithExternalUpper(Path dir, FakeExternalUpper ext, Properties extra) throws Exception {
        Files.createDirectories(dir);
        Path pwFile = Files.writeString(dir.resolve("ext.pass"), EXT_SECRET + "\n");
        Properties props = new Properties();
        props.setProperty("gb.extplat.host", "127.0.0.1");
        props.setProperty("gb.extplat.port", String.valueOf(ext.port()));
        props.setProperty("gb.extplat.serverId", EXT_SERVER_ID);
        props.setProperty("gb.extplat.passwordFile", pwFile.toString());
        props.putAll(extra);
        return V2Application.withLoopbackAdapters(dir.resolve("state"), "run-inb", "tok-inb", "pg-inb", false, props);
    }

    private static String createExternalUpperPeer(V2Application app, String targetRef) {
        return app.peers().createPeerDirectly("S1", obj()
                .put("name", "外部测试上级")
                .put("source", "EXTERNAL")
                .put("role", "GB_UPPER")
                .put("gbId", EXT_SERVER_ID)
                .put("targetRef", targetRef), false);
    }

    private static String createDeviceBoundToUpper(V2Application app, String upperPeerId, boolean grantC1Only) {
        ObjectNode req = obj().put("name", "入站测试设备").put("templateId", "ptz")
                .put("channelCount", 2).put("startNow", true);
        ObjectNode ov = req.putObject("overrides");
        ov.putArray("protocols").add("GB28181");
        var chArr = ov.putArray("channels");
        chArr.addObject().put("channelId", "C1").put("name", "CH1").put("enabled", true)
                .put("gbId", CHANNEL_GRANT_GB).putObject("source").put("type", "BUILTIN");
        chArr.addObject().put("channelId", "C2").put("name", "CH2").put("enabled", true)
                .put("gbId", UNGRANTED_CH_GB).putObject("source").put("type", "BUILTIN");
        ObjectNode up = ov.putArray("uppers").addObject().put("peerId", upperPeerId);
        if (grantC1Only) {
            up.putArray("grants").addObject().put("channelId", "C1").put("gbId", CHANNEL_GRANT_GB);
        }
        String devId = app.devices().createDeviceDirectly("S1", req, null);
        assertThat(app.devices().getDevice("S1", devId).at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
        return devId;
    }

    private static InetSocketAddress deviceSipAddress(V2Application app, String devId) {
        var ep = app.adapterBundle().registry().gbDevice(devId);
        assertThat(ep).isNotNull();
        return new InetSocketAddress(ep.advertisedIp(), ep.sipPort());
    }

    private static ObjectNode gbPair(String sceneId, String devId, String peerId, String channelId) {
        ObjectNode pair = obj().put("protocol", "GB28181").put("channelId", channelId);
        pair.set("initiator", obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId));
        pair.set("responder", obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
        return pair;
    }

    private static ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws InterruptedException {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 5000);
    }

    private static TimelineService extractTimeline(V2Application app) throws Exception {
        var f = V2Application.class.getDeclaredField("timeline");
        f.setAccessible(true);
        return (TimelineService) f.get(app);
    }

    private void assertSchema(String schemaName, ObjectNode node) {
        assertThat(validator.validate(catalog.schema(schemaName), node))
                .as("%s: %s", schemaName, node).isEmpty();
    }

    private static void assertStage(ObjectNode session, String phase, String expectedState) {
        assertThat(session.path("stages")).anySatisfy(st -> {
            assertThat(st.path("phase").asText()).isEqualTo(phase);
            assertThat(st.path("state").asText()).isEqualTo(expectedState);
        });
    }

    private static void awaitCondition(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    private static Request buildInvite(String serverId, int localSipPort, String channelGbId, InetSocketAddress devAddr,
                                       String callId, long cseq, String branch, String fromTag,
                                       String mediaIp, int mediaPort, long ssrc) throws Exception {
        String sdp = "v=0\r\n"
                + "o=" + serverId + " 0 0 IN IP4 " + mediaIp + "\r\n"
                + "s=Play\r\n"
                + "c=IN IP4 " + mediaIp + "\r\n"
                + "b=AS:1500\r\n"
                + "t=0 0\r\n"
                + "m=video " + mediaPort + " RTP/AVP 96\r\n"
                + "a=recvonly\r\n"
                + "a=rtpmap:96 PS/90000\r\n"
                + "y=" + String.format("%010d", ssrc) + "\r\n";
        FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", localSipPort, "UDP");
        from.setFromTag(fromTag);
        ToDevice to = ToDevice.getInstance(channelGbId, devAddr.getAddress().getHostAddress(), devAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createInviteRequest(from, to, sdp,
                channelGbId + ":" + ssrc + "," + serverId + ":0", callId);
        ((FromHeader) req.getHeader(FromHeader.NAME)).setTag(fromTag);
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch(branch);
        return req;
    }

    private static Request buildAck(Request invite, String toTag) throws Exception {
        Request ack = (Request) invite.clone();
        ack.setMethod(Request.ACK);
        ((CSeqHeader) ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
        ((ToHeader) ack.getHeader(ToHeader.NAME)).setTag(toTag);
        ((ViaHeader) ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-ack-" + UUID.randomUUID().toString().substring(0, 8));
        ack.removeContent();
        return ack;
    }

    private static Request buildCancel(Request invite) throws Exception {
        Request cancel = (Request) invite.clone();
        cancel.setMethod(Request.CANCEL);
        ((CSeqHeader) cancel.getHeader(CSeqHeader.NAME)).setMethod(Request.CANCEL);
        cancel.removeContent();
        return cancel;
    }

    private static Request buildBye(String serverId, int localSipPort, String channelGbId, InetSocketAddress devAddr,
                                    String callId, long cseq, String fromTag, String toTag) throws Exception {
        FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", localSipPort, "UDP");
        from.setFromTag(fromTag);
        ToDevice to = ToDevice.getInstance(channelGbId, devAddr.getAddress().getHostAddress(), devAddr.getPort(), "UDP");
        Request bye = SipRequestBuilderFactory.createByeRequest(from, to, callId);
        ((FromHeader) bye.getHeader(FromHeader.NAME)).setTag(fromTag);
        ((ToHeader) bye.getHeader(ToHeader.NAME)).setTag(toTag);
        ((CSeqHeader) bye.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) bye.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-bye-" + UUID.randomUUID().toString().substring(0, 8));
        return bye;
    }

    private static Request buildMessage(String serverId, int localSipPort, String targetGbId, InetSocketAddress devAddr,
                                        String xml, long cseq) throws Exception {
        FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", localSipPort, "UDP");
        ToDevice to = ToDevice.getInstance(targetGbId, devAddr.getAddress().getHostAddress(), devAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml, "msg-" + cseq + "@127.0.0.1");
        req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-msg-" + cseq);
        return req;
    }

    private static Request buildSubscribe(String serverId, int localSipPort, String targetGbId, InetSocketAddress devAddr,
                                          long cseq) throws Exception {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
                + "<Query><CmdType>Catalog</CmdType><SN>" + cseq + "</SN><DeviceID>" + targetGbId + "</DeviceID></Query>";
        FromDevice from = FromDevice.getInstance(serverId, "127.0.0.1", localSipPort, "UDP");
        ToDevice to = ToDevice.getInstance(targetGbId, devAddr.getAddress().getHostAddress(), devAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml, "sub-" + cseq + "@127.0.0.1");
        req.setMethod(Request.SUBSCRIBE);
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setMethod(Request.SUBSCRIBE);
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(cseq);
        ((ViaHeader) req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-sub-" + cseq);
        req.setHeader(SipRequestUtils.createExpiresHeader(300));
        req.setHeader(SipRequestUtils.createHeader("Event", "Catalog"));
        req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        return req;
    }

    private static byte[] encodeSip(Message msg) {
        return ((SIPMessage) msg).encodeAsBytes("UDP");
    }

    private static SIPMessage parseSip(byte[] data, int len) throws Exception {
        byte[] slice = new byte[len];
        System.arraycopy(data, 0, slice, 0, len);
        return new StringMsgParser().parseSIPMessage(slice, true, true, null);
    }

    /** Isolated loopback UDP fake external GB28181 upper server. */
    private static final class FakeExternalUpper implements AutoCloseable {
        final String serverId;
        final DatagramSocket socket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final BlockingQueue<Response> responses = new LinkedBlockingQueue<>();
        private final BlockingQueue<Request> inboundRequests = new LinkedBlockingQueue<>();
        private final Thread rxThread;

        FakeExternalUpper(String serverId) throws IOException {
            this.serverId = serverId;
            this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.rxThread = new Thread(this::loop, "test-ext-upper-" + socket.getLocalPort());
            this.rxThread.setDaemon(true);
            this.rxThread.start();
        }

        int port() { return socket.getLocalPort(); }

        private void loop() {
            byte[] buf = new byte[16384];
            while (!closed.get() && !socket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    SIPMessage msg = parseSip(pkt.getData(), pkt.getLength());
                    if (msg instanceof Request req) {
                        if (Request.REGISTER.equals(req.getMethod())) {
                            Response ok = SipRequestUtils.createResponse(200, req);
                            sendOnly(ok, src);
                        } else if (Request.MESSAGE.equals(req.getMethod())) {
                            String xml = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.UTF_8);
                            if (xml.contains("<CmdType>Keepalive</CmdType>")) {
                                sendOnly(SipRequestUtils.createResponse(200, req), src);
                            } else {
                                inboundRequests.offer(req);
                            }
                        } else {
                            inboundRequests.offer(req);
                        }
                    } else if (msg instanceof Response resp) {
                        responses.offer(resp);
                    }
                } catch (Exception ignored) {
                    if (closed.get() || socket.isClosed()) break;
                }
            }
        }

        void sendOnly(Message msg, InetSocketAddress dest) throws IOException {
            byte[] data = encodeSip(msg);
            socket.send(new DatagramPacket(data, data.length, dest));
        }

        Response sendAndAwaitResponse(Request req, InetSocketAddress dest, long timeoutMs) throws Exception {
            responses.clear();
            sendOnly(req, dest);
            String expectedCallId = ((CallIdHeader) req.getHeader(CallIdHeader.NAME)).getCallId();
            long expectedCseq = ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).getSeqNumber();
            String expectedMethod = req.getMethod();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                long remain = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                Response r = responses.poll(Math.max(10, remain), TimeUnit.MILLISECONDS);
                if (r == null) continue;
                String cid = ((CallIdHeader) r.getHeader(CallIdHeader.NAME)).getCallId();
                CSeqHeader cs = (CSeqHeader) r.getHeader(CSeqHeader.NAME);
                if (expectedCallId.equals(cid) && cs.getSeqNumber() == expectedCseq && expectedMethod.equals(cs.getMethod())) {
                    return r;
                }
            }
            throw new AssertionError("Timed out awaiting SIP response for " + expectedMethod + " " + expectedCallId);
        }

        Request awaitInboundRequest(long timeoutMs) throws InterruptedException {
            Request r = inboundRequests.poll(timeoutMs, TimeUnit.MILLISECONDS);
            assertThat(r).as("expected inbound SIP request from device").isNotNull();
            return r;
        }

        @Override
        public void close() {
            closed.set(true);
            socket.close();
        }
    }

    /** Isolated loopback UDP sink counting real RTP datagrams received from the device. */
    private static final class RtpSink implements AutoCloseable {
        final DatagramSocket socket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicInteger count = new AtomicInteger();
        private final Thread thread;

        RtpSink() throws IOException {
            this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.socket.setSoTimeout(100);
            this.thread = new Thread(() -> {
                byte[] buf = new byte[2048];
                while (!closed.get() && !socket.isClosed()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        socket.receive(p);
                        if (p.getLength() >= 12) count.incrementAndGet();
                    } catch (SocketTimeoutException ignored) {
                    } catch (IOException ignored) {
                        break;
                    }
                }
            }, "test-rtp-sink-" + socket.getLocalPort());
            this.thread.setDaemon(true);
            this.thread.start();
        }

        int port() { return socket.getLocalPort(); }
        int receivedCount() { return count.get(); }

        boolean awaitPacket(long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (count.get() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(15);
            }
            return count.get() > 0;
        }

        @Override
        public void close() {
            closed.set(true);
            socket.close();
        }
    }

    /** Isolated loopback UDP fake external GB28181 device for C3 end-to-end verification. */
    private static final class FakeExternalGbDevice implements AutoCloseable {
        final String deviceGbId;
        final String channelGbId;
        final String localIp;
        final DatagramSocket sipSocket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final BlockingQueue<Response> responses = new LinkedBlockingQueue<>();
        private final AtomicReference<String> lastOfferSdp = new AtomicReference<>("");
        private final AtomicReference<String> answerIpOverride = new AtomicReference<>();
        private final AtomicInteger byeCount = new AtomicInteger();
        private final AtomicLong frameSeq = new AtomicLong();
        private volatile DatagramSocket rtpTxSocket;
        private volatile Thread rtpTxThread;
        private volatile String activeCallId;
        private volatile String destIp;
        private volatile int destPort;
        private volatile long activeSsrc;
        private final Thread sipThread;

        FakeExternalGbDevice(String deviceGbId, String channelGbId, String localIp) throws IOException {
            this.deviceGbId = deviceGbId;
            this.channelGbId = channelGbId;
            this.localIp = localIp;
            this.sipSocket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(localIp), 0));
            this.sipThread = new Thread(this::sipLoop, "test-ext-gb-dev-" + sipSocket.getLocalPort());
            this.sipThread.setDaemon(true);
            this.sipThread.start();
        }

        int sipPort() { return sipSocket.getLocalPort(); }
        String lastOfferSdp() { return lastOfferSdp.get(); }
        void setAnswerIpOverride(String ip) { answerIpOverride.set(ip); }
        int byeCount() { return byeCount.get(); }

        int registerTo(String upperGbId, String upperIp, int upperPort) throws Exception {
            FromDevice from = FromDevice.getInstance(deviceGbId, localIp, sipPort(), "UDP");
            ToDevice to = ToDevice.getInstance(upperGbId, upperIp, upperPort, "UDP");
            Request reg = SipRequestBuilderFactory.createRegisterRequest(from, to, 3600, "c3-reg-" + UUID.randomUUID() + "@" + localIp);
            ((ToHeader) reg.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(deviceGbId, upperIp + ":" + upperPort));
            ((ContactHeader) reg.getHeader(ContactHeader.NAME)).setExpires(3600);
            ((CSeqHeader) reg.getHeader(CSeqHeader.NAME)).setSeqNumber(1L);
            ((ViaHeader) reg.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-c3reg-" + UUID.randomUUID().toString().substring(0, 8));
            byte[] bytes = encodeSip(reg);
            sipSocket.send(new DatagramPacket(bytes, bytes.length, new InetSocketAddress(upperIp, upperPort)));
            Response r = responses.poll(3, TimeUnit.SECONDS);
            assertThat(r).as("REGISTER response from local GB_UPPER").isNotNull();
            return r.getStatusCode();
        }

        private void sipLoop() {
            byte[] buf = new byte[16384];
            while (!closed.get() && !sipSocket.isClosed()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sipSocket.receive(pkt);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    SIPMessage msg = parseSip(pkt.getData(), pkt.getLength());
                    if (msg instanceof Response resp) {
                        responses.offer(resp);
                    } else if (msg instanceof Request req) {
                        switch (req.getMethod()) {
                            case Request.INVITE -> handleInvite(req, src);
                            case Request.ACK -> startSendingRtp();
                            case Request.BYE -> {
                                byeCount.incrementAndGet();
                                stopRtp();
                                byte[] ok = encodeSip(SipRequestUtils.createResponse(200, req));
                                sipSocket.send(new DatagramPacket(ok, ok.length, src));
                            }
                            default -> {
                                byte[] ok = encodeSip(SipRequestUtils.createResponse(200, req));
                                sipSocket.send(new DatagramPacket(ok, ok.length, src));
                            }
                        }
                    }
                } catch (Exception ignored) {
                    if (closed.get() || sipSocket.isClosed()) break;
                }
            }
        }

        private void handleInvite(Request req, InetSocketAddress src) throws Exception {
            String sdp = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            lastOfferSdp.set(sdp);
            String host = localIp;
            int port = 0;
            long ssrc = 100001L;
            for (String rawLine : sdp.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.startsWith("c=IN IP4 ")) host = line.substring(9).trim();
                else if (line.startsWith("m=video ")) port = Integer.parseInt(line.split("\\s+")[1]);
                else if (line.startsWith("y=")) ssrc = Long.parseLong(line.substring(2).trim());
            }
            stopRtp();
            this.destIp = host;
            this.destPort = port;
            this.activeSsrc = ssrc;
            this.activeCallId = ((CallIdHeader) req.getHeader(CallIdHeader.NAME)).getCallId();
            this.rtpTxSocket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(localIp), 0));
            int txPort = rtpTxSocket.getLocalPort();
            String ansIp = answerIpOverride.get() != null ? answerIpOverride.get() : localIp;
            String answerSdp = "v=0\r\n"
                    + "o=" + channelGbId + " 0 0 IN IP4 " + ansIp + "\r\n"
                    + "s=Play\r\n"
                    + "c=IN IP4 " + ansIp + "\r\n"
                    + "t=0 0\r\n"
                    + "m=video " + txPort + " RTP/AVP 96\r\n"
                    + "a=sendonly\r\n"
                    + "a=rtpmap:96 PS/90000\r\n"
                    + "y=" + String.format("%010d", ssrc) + "\r\n";
            Response ok = SipRequestUtils.createResponse(200, req);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag("extdev-tag-1");
            ok.setContent(answerSdp, SipRequestUtils.createContentTypeHeader("application", "sdp"));
            byte[] bytes = encodeSip(ok);
            sipSocket.send(new DatagramPacket(bytes, bytes.length, src));
        }

        private void startSendingRtp() {
            DatagramSocket tx = rtpTxSocket;
            if (tx == null || tx.isClosed() || destPort <= 0) return;
            Thread t = new Thread(() -> {
                try {
                    InetSocketAddress target = new InetSocketAddress(InetAddress.getByName(destIp), destPort);
                    int rtpSeq = 1;
                    while (!closed.get() && !tx.isClosed() && Thread.currentThread() == rtpTxThread) {
                        long seq = frameSeq.incrementAndGet();
                        byte[] h264 = SyntheticMediaCodec.buildH264AccessUnit("ext-c3:ch1", seq, System.currentTimeMillis());
                        byte[] ps = SyntheticMediaCodec.wrapMpeg2Ps(h264, seq * 3600L, false, (int) seq);
                        List<byte[]> pkts = SyntheticMediaCodec.packetizeRtp(ps, SyntheticMediaCodec.PS_PAYLOAD_TYPE,
                                (int) activeSsrc, rtpSeq, (int) (seq * 3600L), true);
                        rtpSeq += pkts.size();
                        for (byte[] p : pkts) {
                            tx.send(new DatagramPacket(p, p.length, target));
                        }
                        Thread.sleep(30);
                    }
                } catch (Exception ignored) {}
            }, "test-ext-gb-rtp-" + activeCallId);
            t.setDaemon(true);
            rtpTxThread = t;
            t.start();
        }

        private void stopRtp() {
            rtpTxThread = null;
            DatagramSocket tx = rtpTxSocket;
            rtpTxSocket = null;
            if (tx != null && !tx.isClosed()) tx.close();
        }

        @Override
        public void close() {
            closed.set(true);
            stopRtp();
            sipSocket.close();
        }
    }

    private static class DelegatingPeerGateway implements PeerProtocolGateway {
        private final PeerProtocolGateway delegate;
        DelegatingPeerGateway(PeerProtocolGateway delegate) { this.delegate = delegate; }
        @Override public void startPeer(String id, String role, ObjectNode cfg, long gen) { delegate.startPeer(id, role, cfg, gen); }
        @Override public void startPeer(String id, String role, ObjectNode cfg, long gen, Launch l) { delegate.startPeer(id, role, cfg, gen, l); }
        @Override public void stopPeer(String id, String role, long gen) { delegate.stopPeer(id, role, gen); }
        @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String b, ObjectNode u, long g) { return delegate.registerLowerBinding(id, b, u, g); }
        @Override public void unregisterLowerBinding(String id, String b, long g) { delegate.unregisterLowerBinding(id, b, g); }
        @Override public List<ObjectNode> discoverOnvif(String id, String ref, int ms) { return delegate.discoverOnvif(id, ref, ms); }
        @Override public List<ObjectNode> registrations(String peerId, long gen) { return delegate.registrations(peerId, gen); }
        @Override public boolean authoritativeRegistrations() { return delegate.authoritativeRegistrations(); }
        @Override public boolean matchesLocalRegistration(String id, String role, long gen, ObjectNode reg) { return delegate.matchesLocalRegistration(id, role, gen, reg); }
        @Override public void onUpperEvent(java.util.function.Consumer<UpperEvent> obs) { delegate.onUpperEvent(obs); }
        @Override public Integer boundSipPort(String peerId) { return delegate.boundSipPort(peerId); }
        @Override public QueryOutcome queryPeerDetailed(String s, String p, String d, String c, String sc, String pr, String qt, ObjectNode qb) { return delegate.queryPeerDetailed(s, p, d, c, sc, pr, qt, qb); }
        @Override public boolean sendRemotePtz(String s, String p, String d, String c, String pr, ObjectNode cmd) { return delegate.sendRemotePtz(s, p, d, c, pr, cmd); }
        @Override public boolean sendRemoteDevice(String s, String p, String d, String pr, ObjectNode body) { return delegate.sendRemoteDevice(s, p, d, pr, body); }
        @Override public List<ObjectNode> onvifProfiles(String s, String c, String m) { return delegate.onvifProfiles(s, c, m); }
        @Override public void close() { delegate.close(); }
    }
}
