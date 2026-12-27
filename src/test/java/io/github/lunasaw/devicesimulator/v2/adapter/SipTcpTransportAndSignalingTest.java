package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.CapabilityCatalog;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.address.SipURI;
import javax.sip.header.ContactHeader;
import javax.sip.header.Header;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure offline loopback TDD regression suite for Phase 3B:
 * RFC 3261 SIP-over-TCP framing, SipTcpServer/SipTcpClient connection management,
 * full GB28181 SIP TCP signaling with independent UDP media, disconnect/reconnect,
 * old-generation/old-connection isolation, and strict UDP/TCP transport isolation.
 */
class SipTcpTransportAndSignalingTest {
    private static final String SCENE = "S1";
    private static final String UPPER_GB = "34020000002000003001";
    private static final String EXT_DEV_GB = "34020000001320003009";
    private static final String SECRET = "synth-siptcp-p3-secret";

    // ==================== 1. SipTcpFramer Unit Tests ====================

    private static byte[] sipMessageBytes(String callId, String body, String contentLengthHeaderName) {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String header = "MESSAGE sip:" + UPPER_GB + "@127.0.0.1:5060;transport=tcp SIP/2.0\r\n"
                + "Via: SIP/2.0/TCP 127.0.0.1:5100;branch=z9hG4bK-" + callId + "\r\n"
                + "From: <sip:" + EXT_DEV_GB + "@127.0.0.1:5100>;tag=from1\r\n"
                + "To: <sip:" + UPPER_GB + "@127.0.0.1:5060>\r\n"
                + "Call-ID: " + callId + "@127.0.0.1\r\n"
                + "CSeq: 1 MESSAGE\r\n"
                + "Content-Type: Application/MANSCDP+xml\r\n"
                + contentLengthHeaderName + ": " + bodyBytes.length + "\r\n"
                + "\r\n";
        byte[] hdrBytes = header.getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = new byte[hdrBytes.length + bodyBytes.length];
        System.arraycopy(hdrBytes, 0, out, 0, hdrBytes.length);
        System.arraycopy(bodyBytes, 0, out, hdrBytes.length, bodyBytes.length);
        return out;
    }

    @Test
    void framerHandlesByteByByteSplitHeadersSplitBodiesAndUtf8ByteLength() throws Exception {
        SipTcpTransport.SipTcpFramer framer = new SipTcpTransport.SipTcpFramer();
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Notify><Name>中文通道测试</Name></Notify>";
        byte[] wire = sipMessageBytes("split-1", xml, "Content-Length");

        // Feed byte by byte
        List<byte[]> collected = new ArrayList<>();
        for (int i = 0; i < wire.length; i++) {
            collected.addAll(framer.feed(wire, i, 1));
            if (i < wire.length - 1) {
                assertThat(collected).isEmpty();
            }
        }
        assertThat(collected).hasSize(1);
        assertThat(collected.get(0)).isEqualTo(wire);

        // Split right across \r\n\r\n and body in 3 parts
        int sepIdx = new String(wire, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n");
        assertThat(framer.feed(wire, 0, sepIdx + 3)).isEmpty();
        assertThat(framer.feed(wire, sepIdx + 3, 5)).isEmpty();
        List<byte[]> completed = framer.feed(wire, sepIdx + 8, wire.length - (sepIdx + 8));
        assertThat(completed).hasSize(1);
        assertThat(completed.get(0)).isEqualTo(wire);
    }

    @Test
    void framerHandlesCoalescedStickyFramesCrlfKeepalivesAndCompactContentLength() throws Exception {
        SipTcpTransport.SipTcpFramer framer = new SipTcpTransport.SipTcpFramer();
        byte[] m1 = sipMessageBytes("sticky-1", "<Notify>one</Notify>", "content-length");
        byte[] m2 = sipMessageBytes("sticky-2", "", "l");
        byte[] m3 = sipMessageBytes("sticky-3", "<Notify>three-payload</Notify>", "L");
        byte[] keepalive = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

        byte[] combined = concat(keepalive, m1, "\r\n".getBytes(StandardCharsets.US_ASCII), m2, keepalive, m3);
        List<byte[]> frames = framer.feed(combined);
        assertThat(frames).hasSize(3);
        assertThat(frames.get(0)).isEqualTo(m1);
        assertThat(frames.get(1)).isEqualTo(m2);
        assertThat(frames.get(2)).isEqualTo(m3);

        // Split keepalive CR and LF across separate reads followed by a valid message
        assertThat(framer.feed(new byte[]{'\r'})).isEmpty();
        assertThat(framer.feed(new byte[]{'\n'})).isEmpty();
        assertThat(framer.feed(m2)).containsExactly(m2);
    }

    @Test
    void framerRejectsMissingNegativeDuplicateMalformedAndOversizedContentLength() {
        String base = "REGISTER sip:" + UPPER_GB + "@127.0.0.1:5060;transport=tcp SIP/2.0\r\n"
                + "Via: SIP/2.0/TCP 127.0.0.1:5100;branch=z9hG4bK-bad\r\n"
                + "From: <sip:" + EXT_DEV_GB + "@127.0.0.1:5100>;tag=t1\r\n"
                + "To: <sip:" + EXT_DEV_GB + "@127.0.0.1:5060>\r\n"
                + "Call-ID: bad@127.0.0.1\r\n"
                + "CSeq: 1 REGISTER\r\n";

        // Missing Content-Length
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer()
                .feed((base + "\r\n").getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(SipTcpTransport.FramingException.class);

        // Negative Content-Length
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer()
                .feed((base + "Content-Length: -5\r\n\r\n").getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(SipTcpTransport.FramingException.class);

        // Non-numeric Content-Length
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer()
                .feed((base + "Content-Length: 12abc\r\n\r\n").getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(SipTcpTransport.FramingException.class);

        // Duplicate Content-Length
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer()
                .feed((base + "Content-Length: 0\r\nl: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(SipTcpTransport.FramingException.class);

        // Oversized Content-Length (> 1 MiB default) rejected immediately before body arrives (prevents OOM)
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer()
                .feed((base + "Content-Length: 2097152\r\n\r\n").getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(SipTcpTransport.FramingException.class);

        // Oversized header exceeding custom maxFrameBytes
        byte[] hugeHeader = new byte[512];
        Arrays.fill(hugeHeader, (byte) 'X');
        assertThatThrownBy(() -> new SipTcpTransport.SipTcpFramer(256).feed(hugeHeader))
                .isInstanceOf(SipTcpTransport.FramingException.class);
    }

    // ==================== 2. SipTcpServer & SipTcpClient Transport Isolation ====================

    @Test
    void tcpServerRepliesOnSameConnectionClosesMalformedPeerAndClientEnforcesDeploymentPolicy() throws Exception {
        Properties props = new Properties();
        LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(new DeploymentPolicy(props), props, null);
        Map<String, String> connByCallId = new ConcurrentHashMap<>();
        CountDownLatch closedBad = new CountDownLatch(1);

        var serverRef = new java.util.concurrent.atomic.AtomicReference<SipTcpTransport.SipTcpServer>();
        try (SipTcpTransport.SipTcpServer server = new SipTcpTransport.SipTcpServer(
                "srv-test", "127.0.0.1", 0, 1L, registry, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES,
                (conn, frame) -> {
                    try {
                        SIPMessage parsed = LoopbackSipSupport.parseSip(frame, frame.length);
                        if (parsed instanceof Request req) {
                            connByCallId.put(LoopbackSipSupport.callId(req), conn.connectionId());
                            Response ok = SipRequestUtils.createResponse(200, req);
                            ok.addHeader(SipRequestUtils.createHeader("X-Conn-Id", conn.connectionId()));
                            serverRef.get().sendOn(conn, LoopbackSipSupport.encodeSip(ok));
                        }
                    } catch (Exception ignored) {}
                },
                conn -> closedBad.countDown())) {
            serverRef.set(server);
            server.start();
            int port = server.localPort();

            // Client rejects unapproved host via DeploymentPolicy before connecting
            try (SipTcpTransport.SipTcpClient deniedClient = new SipTcpTransport.SipTcpClient(
                    "denied", "127.0.0.1", "192.0.2.99", port, 1L, registry,
                    SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, 500, (c, f) -> {}, c -> {})) {
                assertThatThrownBy(deniedClient::ensureConnected)
                        .isInstanceOf(V2Exception.class)
                        .extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
            }

            // Two concurrent clients -> each receives response on its OWN connection
            BlockingQueue<byte[]> rx1 = new LinkedBlockingQueue<>();
            BlockingQueue<byte[]> rx2 = new LinkedBlockingQueue<>();
            try (SipTcpTransport.SipTcpClient c1 = new SipTcpTransport.SipTcpClient(
                    "c1", "127.0.0.1", "127.0.0.1", port, 1L, registry,
                    SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, 1500, (c, f) -> rx1.add(f), c -> {});
                 SipTcpTransport.SipTcpClient c2 = new SipTcpTransport.SipTcpClient(
                         "c2", "127.0.0.1", "127.0.0.1", port, 1L, registry,
                         SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, 1500, (c, f) -> rx2.add(f), c -> {})) {
                c1.ensureConnected();
                c2.ensureConnected();
                c1.sendOnCurrent(sipMessageBytes("call-a", "<Ping>A</Ping>", "Content-Length"));
                c2.sendOnCurrent(sipMessageBytes("call-b", "<Ping>B</Ping>", "Content-Length"));

                byte[] reply1 = rx1.poll(3, TimeUnit.SECONDS);
                byte[] reply2 = rx2.poll(3, TimeUnit.SECONDS);
                assertThat(reply1).isNotNull();
                assertThat(reply2).isNotNull();
                Response r1 = (Response) LoopbackSipSupport.parseSip(reply1, reply1.length);
                Response r2 = (Response) LoopbackSipSupport.parseSip(reply2, reply2.length);
                assertThat(LoopbackSipSupport.callId(r1)).isEqualTo("call-a@127.0.0.1");
                assertThat(LoopbackSipSupport.callId(r2)).isEqualTo("call-b@127.0.0.1");
                assertThat(r1.getHeader("X-Conn-Id").toString()).contains(connByCallId.get("call-a@127.0.0.1"));
                assertThat(r2.getHeader("X-Conn-Id").toString()).contains(connByCallId.get("call-b@127.0.0.1"));
                assertThat(connByCallId.get("call-a@127.0.0.1")).isNotEqualTo(connByCallId.get("call-b@127.0.0.1"));
            }

            // Rogue client sends SIP message WITHOUT Content-Length -> server closes illegal connection
            try (Socket bad = new Socket("127.0.0.1", port)) {
                bad.setSoTimeout(2000);
                String missingCl = "REGISTER sip:" + UPPER_GB + "@127.0.0.1:" + port + ";transport=tcp SIP/2.0\r\n"
                        + "Via: SIP/2.0/TCP 127.0.0.1:5999;branch=z9hG4bK-missingcl\r\n"
                        + "From: <sip:" + EXT_DEV_GB + "@127.0.0.1:5999>;tag=bad\r\n"
                        + "To: <sip:" + EXT_DEV_GB + "@127.0.0.1:" + port + ">\r\n"
                        + "Call-ID: bad-nocl@127.0.0.1\r\n"
                        + "CSeq: 1 REGISTER\r\n\r\n";
                bad.getOutputStream().write(missingCl.getBytes(StandardCharsets.US_ASCII));
                bad.getOutputStream().flush();
                assertThat(bad.getInputStream().read()).isEqualTo(-1);
                assertThat(closedBad.await(2, TimeUnit.SECONDS)).isTrue();
            }
        }
        assertThat(registry.openSocketCount()).isZero();
    }

    // ==================== 3. Full SIP TCP End-to-End Closed Loop + Independent UDP Media ====================

    @Test
    void fullSipTcpSignalingClosedLoopWithIndependentUdpMediaAndPortCoexistence(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "siptcp-e2e", "tok", "page", false, new Properties())) {
            reg = app.adapterBundle().registry();
            OpenApiSchemaValidator validator = new OpenApiSchemaValidator(app.catalog());

            // Pick a free port and prove TCP GB_UPPER and UDP GB_UPPER can share the exact same port number!
            int sharedPort = findFreePort();
            ObjectNode tcpUpperCfg = obj().put("name", "TCP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", UPPER_GB).put("password", SECRET);
            tcpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", sharedPort).put("transport", "TCP");
            String tcpUpperId = app.peers().createPeerDirectly(SCENE, tcpUpperCfg, true);

            ObjectNode udpUpperCfg = obj().put("name", "同端口UDP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", "34020000002000003002").put("password", SECRET);
            udpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", sharedPort).put("transport", "UDP");
            String udpUpperId = app.peers().createPeerDirectly(SCENE, udpUpperCfg, true);

            assertThat(app.ports().listPorts("127.0.0.1", sharedPort, "TCP")).hasSize(1);
            assertThat(app.ports().listPorts("127.0.0.1", sharedPort, "UDP")).hasSize(1);
            assertThat(app.peers().getPeer(SCENE, tcpUpperId).at("/status/transport").asText()).isEqualTo("TCP");
            assertThat(app.peers().getPeer(SCENE, udpUpperId).at("/status/transport").asText()).isEqualTo("UDP");

            // Create local PTZ device bound to TCP upper with transport=TCP
            ObjectNode devReq = obj().put("templateId", "ptz").put("startNow", true);
            ObjectNode ov = devReq.putObject("overrides");
            ov.putArray("protocols").add("GB28181");
            ov.putArray("uppers").addObject().put("peerId", tcpUpperId).put("transport", "TCP");
            ov.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "TCP");
            String devId = app.devices().createDeviceDirectly(SCENE, devReq, null);

            // Verify registration over real SIP TCP (Digest 401 -> 200) and NO UDP listener for TCP device
            ObjectNode devView = app.devices().getDevice(SCENE, devId);
            assertThat(devView.at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
            assertThat(devView.at("/status/bindings/0/transport").asText()).isEqualTo("TCP");
            assertThat(app.ports().listPorts("127.0.0.1", null, "UDP"))
                    .noneMatch(p -> p.path("owners").toString().contains(devId));

            List<ObjectNode> regs = app.peers().registrations(SCENE, tcpUpperId);
            assertThat(regs).hasSize(1);
            ObjectNode regRow = regs.get(0);
            assertThat(validator.validate(app.catalog().schema("DS2Registration"), regRow)).isEmpty();
            assertThat(regRow.path("origin").asText()).isEqualTo("LOCAL_DEVICE");
            assertThat(regRow.at("/target/id").asText()).isEqualTo(devId);
            assertThat(regRow.path("transport").asText()).isEqualTo("TCP");
            assertThat(regRow.at("/state/transport").asText()).isEqualTo("TCP");
            assertThat(regRow.path("authenticated").asBoolean()).isTrue();

            // Wait for Keepalive over TCP to confirm heartbeat FRESH on upper registration table
            awaitCondition(() -> app.peers().registrations(SCENE, tcpUpperId).stream()
                    .anyMatch(r -> r.has("lastHeartbeatAt")
                            && "FRESH".equals(r.at("/state/heartbeat").asText())), 3000);

            // Open Lab on TCP pair
            ObjectNode pair = obj().put("protocol", "GB28181").put("channelId", "C1");
            pair.putObject("initiator").put("kind", "DEVICE").put("id", devId).put("sceneId", SCENE);
            pair.putObject("responder").put("kind", "PEER").put("id", tcpUpperId).put("sceneId", SCENE);
            String labId = app.labs().openLabDirectly(SCENE, "V-TCP", pair);

            // Capability check: sipTransport=TCP allowed, sipTransport=UDP rejected, mediaTransport=UDP allowed, mediaTransport=TCP rejected!
            CapabilityCatalog caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            assertThat(caps.query(Map.of("sceneId", SCENE, "labId", labId, "action", "play",
                    "sipTransport", "TCP", "mediaTransport", "UDP")).get(0).path("available").asBoolean()).isTrue();
            assertThat(caps.query(Map.of("sceneId", SCENE, "labId", labId, "action", "play",
                    "sipTransport", "UDP")).get(0).path("available").asBoolean()).isFalse();
            assertThat(caps.query(Map.of("sceneId", SCENE, "labId", labId, "action", "play",
                    "sipTransport", "TCP", "mediaTransport", "TCP")).get(0).path("available").asBoolean()).isFalse();

            // 1. Catalog Query over TCP
            ObjectNode catOp = awaitOp(app, app.labs().query(app.operations(), "q-cat-tcp", "fp-cat",
                    SCENE, labId, obj().put("type", "CATALOG")));
            assertThat(catOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode catRes = app.labs().getQueryResult(SCENE, labId, catOp.path("operationId").asText(),
                    new CursorCodec(), "c", 50, null);
            assertThat(catRes.path("complete").asBoolean()).isTrue();
            assertThat(catRes.path("entries")).hasSize(1);

            // 2. DeviceInfo & DeviceStatus Query over TCP
            ObjectNode infoOp = awaitOp(app, app.labs().query(app.operations(), "q-info-tcp", "fp-info",
                    SCENE, labId, obj().put("type", "DEVICE_INFO")));
            assertThat(infoOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode statusOp = awaitOp(app, app.labs().query(app.operations(), "q-stat-tcp", "fp-stat",
                    SCENE, labId, obj().put("type", "STATUS")));
            assertThat(statusOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // 3. PTZ Control over TCP (real physical pose update!)
            double panBefore = app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble();
            ObjectNode ptzOp = awaitOp(app, app.labs().remotePtz(app.operations(), "ptz-tcp", "fp-ptz",
                    SCENE, labId, obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.2).put("zoom", 0.0)));
            assertThat(ptzOp.path("state").asText()).isEqualTo("SUCCEEDED");
            double panAfter = app.devices().getChannel(SCENE, devId, "C1").at("/ptz/pose/panDeg").asDouble();
            assertThat(panAfter).isNotEqualTo(panBefore);

            // 4. Media TCP on BUILTIN engine MUST STILL be rejected even when SIP is TCP!
            ObjectNode mediaTcpPlay = obj().put("transport", "TCP").put("observationMs", 1500);
            mediaTcpPlay.putObject("media").put("type", "LIVE");
            assertThatThrownBy(() -> app.labs().play(app.operations(), "play-mtcp", "fp-mtcp", SCENE, labId, mediaTcpPlay))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            // 5. INVITE + 200 OK + ACK over SIP TCP, with independent UDP media stream!
            ObjectNode playBody = obj().put("observationMs", 3000);
            playBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "play-tcp-udp", "fp-play",
                    SCENE, labId, playBody));
            String sessionId = playOp.path("sessionId").asText();
            ObjectNode sess = app.labs().getSession(SCENE, sessionId);
            assertThat(new OpenApiSchemaValidator(app.catalog()).validate(app.catalog().schema("DS2Session"), sess)).isEmpty();
            assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(sess.path("transport").asText()).isEqualTo("UDP"); // Media stays UDP, never inferred as TCP!
            assertThat(sess.path("mediaEngine").asText()).isEqualTo("BUILTIN");
            assertThat(sess.path("receiver").path("packets").asLong()).isGreaterThan(0);

            // 6. BYE over SIP TCP releases session cleanly
            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "stop-tcp", "fp-stop",
                    SCENE, sessionId));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
            ObjectNode released = app.labs().getSession(SCENE, sessionId);
            assertThat(released.path("state").asText()).isEqualTo("RELEASED");
            assertThat(released.path("cleanup").path("local").asText()).isEqualTo("RELEASED");
            assertThat(released.path("cleanup").path("remote").asText()).isEqualTo("CONFIRMED");
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 4. Disconnect, Reconnect & Old-Connection Isolation ====================

    @Test
    void tcpDisconnectDetectedAndExplicitReconnectRestoresSignalingWithNewConnectionId(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "siptcp-reconn", "tok", "page", false, new Properties())) {
            reg = app.adapterBundle().registry();
            LoopbackPeerProtocolGateway peerGw = (LoopbackPeerProtocolGateway) app.adapterBundle().peerGateway();
            LoopbackDeviceProtocolGateway devGw = (LoopbackDeviceProtocolGateway) app.adapterBundle().deviceGateway();

            ObjectNode upperCfg = obj().put("name", "重连TCP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", UPPER_GB).put("password", SECRET);
            upperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "TCP");
            String upperId = app.peers().createPeerDirectly(SCENE, upperCfg, true);

            ObjectNode devReq = obj().put("templateId", "ptz").put("startNow", true);
            devReq.putObject("overrides").putArray("protocols").add("GB28181");
            devReq.withObject("/overrides").putArray("uppers").addObject().put("peerId", upperId).put("transport", "TCP");
            devReq.withObject("/overrides").putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "TCP");
            String devId = app.devices().createDeviceDirectly(SCENE, devReq, null);
            String bindingId = app.devices().getDevice(SCENE, devId).at("/status/bindings/0/bindingId").asText();

            String connId1 = devGw.activeTcpConnectionId(devId, bindingId);
            String lease1 = app.peers().registrations(SCENE, upperId).get(0).path("leaseId").asText();
            assertThat(connId1).isNotBlank();
            assertThat(devGw.isTcpConnected(devId, bindingId)).isTrue();
            assertThat(peerGw.upperActiveTcpConnectionCount(upperId)).isEqualTo(1);

            // Server abruptly drops the TCP connection
            peerGw.disconnectUpperTcpClients(upperId);

            // Both server and device detect disconnect and retire the dead connection/lease
            awaitCondition(() -> !devGw.isTcpConnected(devId, bindingId)
                    && peerGw.upperRegisteredCount(upperId) == 0, 3000);
            assertThat(devGw.activeTcpConnectionId(devId, bindingId)).isNull();
            List<ObjectNode> regsAfterDrop = app.peers().registrations(SCENE, upperId);
            assertThat(regsAfterDrop).hasSize(1);
            assertThat(regsAfterDrop.get(0).path("origin").asText()).isEqualTo("LOCAL_DEVICE");
            assertThat(regsAfterDrop.get(0).at("/state/state").asText()).isEqualTo("EXPIRED");

            // Explicit reconnect via REGISTER establishes a BRAND NEW connection with new connectionId & leaseId
            ObjectNode regOp = awaitOp(app, app.devices().registration(app.operations(), "reconn-1", "fp-rc1",
                    SCENE, devId, bindingId, obj().put("action", "REGISTER")));
            assertThat(regOp.path("state").asText()).isEqualTo("SUCCEEDED");

            String connId2 = devGw.activeTcpConnectionId(devId, bindingId);
            String lease2 = app.peers().registrations(SCENE, upperId).get(0).path("leaseId").asText();
            assertThat(connId2).isNotBlank().isNotEqualTo(connId1);
            assertThat(lease2).isNotBlank().isNotEqualTo(lease1);
            assertThat(devGw.isTcpConnected(devId, bindingId)).isTrue();
            assertThat(peerGw.upperRegisteredCount(upperId)).isEqualTo(1);

            // Verify signaling works cleanly after reconnect
            ObjectNode pair = obj().put("protocol", "GB28181").put("channelId", "C1");
            pair.putObject("initiator").put("kind", "DEVICE").put("id", devId).put("sceneId", SCENE);
            pair.putObject("responder").put("kind", "PEER").put("id", upperId).put("sceneId", SCENE);
            String labId = app.labs().openLabDirectly(SCENE, "V-RECONN", pair);
            ObjectNode catOp = awaitOp(app, app.labs().query(app.operations(), "q-after-reconn", "fp-qar",
                    SCENE, labId, obj().put("type", "CATALOG")));
            assertThat(catOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // Also verify client-side abrupt disconnect + reconnect creates connId3 without old callback breaking connId3
            devGw.forceCloseTcpConnection(devId, bindingId);
            awaitCondition(() -> !devGw.isTcpConnected(devId, bindingId)
                    && peerGw.upperRegisteredCount(upperId) == 0, 3000);
            ObjectNode regOp2 = awaitOp(app, app.devices().registration(app.operations(), "reconn-2", "fp-rc2",
                    SCENE, devId, bindingId, obj().put("action", "REGISTER")));
            assertThat(regOp2.path("state").asText()).isEqualTo("SUCCEEDED");
            String connId3 = devGw.activeTcpConnectionId(devId, bindingId);
            assertThat(connId3).isNotBlank().isNotEqualTo(connId2);
            assertThat(devGw.isTcpConnected(devId, bindingId)).isTrue();
            assertThat(peerGw.upperRegisteredCount(upperId)).isEqualTo(1);

            // Clean UNREGISTER (Expires=0) must not leave a phantom DYNAMIC_EXTERNAL ghost row
            ObjectNode unregOp = awaitOp(app, app.devices().registration(app.operations(), "unreg-1", "fp-ur1",
                    SCENE, devId, bindingId, obj().put("action", "UNREGISTER")));
            assertThat(unregOp.path("state").asText()).isEqualTo("SUCCEEDED");
            List<ObjectNode> regsAfterUnreg = app.peers().registrations(SCENE, upperId);
            assertThat(regsAfterUnreg).hasSize(1);
            assertThat(regsAfterUnreg.get(0).path("origin").asText()).isEqualTo("LOCAL_DEVICE");
            assertThat(regsAfterUnreg.get(0).at("/state/state").asText()).isEqualTo("MANUAL_OFF");
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 5. Old-Generation Isolation & Spoofed-Header Rejection ====================

    @Test
    void upperRestartGenerationIsolationDropsOldEventsAndPreventsStaleConnectionPollution(@TempDir Path dir) throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "siptcp-gen", "tok", "page", false, props)) {
            reg = app.adapterBundle().registry();
            LoopbackPeerProtocolGateway peerGw = (LoopbackPeerProtocolGateway) app.adapterBundle().peerGateway();
            int port = findFreePort();

            ObjectNode upperCfg = obj().put("name", "代次隔离TCP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", UPPER_GB).put("authMode", "NONE");
            upperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", port).put("transport", "TCP");
            String upperId = app.peers().createPeerDirectly(SCENE, upperCfg, true);
            long gen1 = app.peers().generation(SCENE, upperId);

            // External raw TCP client registers on gen1 using fragmented/sticky writes
            try (Socket oldSock = new Socket("127.0.0.1", port)) {
                oldSock.setSoTimeout(2000);
                Request regGen1 = buildTcpRegister(EXT_DEV_GB, UPPER_GB, oldSock.getLocalPort(), port, 1, 120, "gen1@127.0.0.1");
                byte[] wire = LoopbackSipSupport.encodeSip(regGen1);
                // Split wire into 2 chunks across TCP stream
                OutputStream out = oldSock.getOutputStream();
                out.write(wire, 0, wire.length / 2);
                out.flush();
                Thread.sleep(20);
                out.write(wire, wire.length / 2, wire.length - wire.length / 2);
                out.flush();
                Response ok1 = readOneTcpResponse(oldSock.getInputStream());
                assertThat(ok1.getStatusCode()).isEqualTo(200);
                assertThat(peerGw.upperRegisteredCount(upperId)).isEqualTo(1);
                String gen1Lease = app.peers().registrations(SCENE, upperId).get(0).path("leaseId").asText();

                // Second concurrent TCP connection attempting to hijack same deviceGbId while oldSock is open MUST get 403!
                try (Socket hijack = new Socket("127.0.0.1", port)) {
                    hijack.setSoTimeout(2000);
                    Request hijackReq = buildTcpRegister(EXT_DEV_GB, UPPER_GB, hijack.getLocalPort(), port, 1, 120, "hijack@127.0.0.1");
                    hijack.getOutputStream().write(LoopbackSipSupport.encodeSip(hijackReq));
                    hijack.getOutputStream().flush();
                    Response hijackResp = readOneTcpResponse(hijack.getInputStream());
                    assertThat(hijackResp.getStatusCode()).isEqualTo(403);
                    assertThat(app.peers().registrations(SCENE, upperId).get(0).path("leaseId").asText()).isEqualTo(gen1Lease);
                }

                // Restart upper into generation 2!
                ObjectNode restartOp = awaitOp(app, app.peers().peerPower(app.operations(), "rst-tcp", "fp-rst",
                        SCENE, upperId, "RESTART"));
                assertThat(restartOp.path("state").asText()).isEqualTo("SUCCEEDED");
                long gen2 = app.peers().generation(SCENE, upperId);
                assertThat(gen2).isGreaterThan(gen1);
                assertThat(peerGw.upperRegisteredCount(upperId)).isZero();
                assertThat(app.peers().registrations(SCENE, upperId)).isEmpty();

                // Late write on old gen-1 socket must NOT create a lease or pollute gen-2!
                try {
                    Request lateKeepalive = buildTcpKeepalive(EXT_DEV_GB, UPPER_GB, oldSock.getLocalPort(), port, 2);
                    out.write(LoopbackSipSupport.encodeSip(lateKeepalive));
                    out.flush();
                } catch (IOException expectedClosed) {
                    // Expected: server closed gen-1 socket on restart
                }
                assertThat(peerGw.upperRegisteredCount(upperId)).isZero();
                assertThat(app.peers().registrations(SCENE, upperId)).isEmpty();

                // New client registers cleanly on gen-2 while oldSock closes asynchronously
                try (Socket gen2Sock = new Socket("127.0.0.1", port)) {
                    gen2Sock.setSoTimeout(2000);
                    Request regGen2 = buildTcpRegister(EXT_DEV_GB, UPPER_GB, gen2Sock.getLocalPort(), port, 1, 120, "gen2@127.0.0.1");
                    gen2Sock.getOutputStream().write(LoopbackSipSupport.encodeSip(regGen2));
                    gen2Sock.getOutputStream().flush();
                    Response ok2 = readOneTcpResponse(gen2Sock.getInputStream());
                    assertThat(ok2.getStatusCode()).isEqualTo(200);
                    assertThat(peerGw.upperRegisteredCount(upperId)).isEqualTo(1);
                    List<ObjectNode> gen2Regs = app.peers().registrations(SCENE, upperId);
                    assertThat(gen2Regs).hasSize(1);
                    assertThat(gen2Regs.get(0).path("upperGeneration").asLong()).isEqualTo(gen2);
                    assertThat(gen2Regs.get(0).path("leaseId").asText()).isNotEqualTo(gen1Lease);
                    assertThat(gen2Regs.get(0).path("transport").asText()).isEqualTo("TCP");

                    // Closing oldSock now must NOT disturb gen2Sock's active lease!
                    oldSock.close();
                    Thread.sleep(50);
                    assertThat(peerGw.upperRegisteredCount(upperId)).isEqualTo(1);
                    assertThat(app.peers().registrations(SCENE, upperId).get(0).at("/state/state").asText()).isEqualTo("REGISTERED");
                }
            }
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== 6. Strict Transport Isolation (UDP vs TCP Never Mix or Downgrade) ====================

    @Test
    void udpAndTcpMismatchRejectedAtControlPlaneAndWireLevelWithoutSilentDowngrade(@TempDir Path dir) throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "siptcp-iso", "tok", "page", false, props)) {
            int tcpPort = findFreePort();
            ObjectNode tcpUpperCfg = obj().put("name", "TCP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", UPPER_GB).put("authMode", "NONE");
            tcpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", tcpPort).put("transport", "TCP");
            String tcpUpperId = app.peers().createPeerDirectly(SCENE, tcpUpperCfg, true);

            ObjectNode udpUpperCfg = obj().put("name", "UDP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", "34020000002000003003").put("authMode", "NONE");
            udpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "UDP");
            String udpUpperId = app.peers().createPeerDirectly(SCENE, udpUpperCfg, true);

            // 1. UDP device binding to TCP upper -> rejected 422 UNSUPPORTED
            ObjectNode udpDevToTcpUpper = obj().put("templateId", "fixed").put("startNow", true);
            udpDevToTcpUpper.putObject("overrides").putArray("uppers").addObject().put("peerId", tcpUpperId).put("transport", "UDP");
            assertThatThrownBy(() -> app.devices().createDeviceDirectly(SCENE, udpDevToTcpUpper, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            // 2. TCP device binding to UDP upper -> rejected 422 UNSUPPORTED
            ObjectNode tcpDevToUdpUpper = obj().put("templateId", "fixed").put("startNow", true);
            tcpDevToUdpUpper.putObject("overrides").putArray("uppers").addObject().put("peerId", udpUpperId).put("transport", "TCP");
            assertThatThrownBy(() -> app.devices().createDeviceDirectly(SCENE, tcpDevToUdpUpper, null))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "UNSUPPORTED");

            // 3. Wire-level: TCP upper rejects REGISTER with UDP Via or missing transport=tcp on Request-URI/Contact
            try (Socket s = new Socket("127.0.0.1", tcpPort)) {
                s.setSoTimeout(2000);
                // 3a. UDP Via over TCP socket -> 403
                Request udpVia = buildTcpRegister(EXT_DEV_GB, UPPER_GB, s.getLocalPort(), tcpPort, 1, 60, "bad-via@127.0.0.1");
                ((ViaHeader) udpVia.getHeader(ViaHeader.NAME)).setTransport("UDP");
                byte[] udpViaBytes = ((SIPMessage) udpVia).encodeAsBytes("UDP");
                s.getOutputStream().write(udpViaBytes);
                s.getOutputStream().flush();
                assertThat(readOneTcpResponse(s.getInputStream()).getStatusCode()).isEqualTo(403);

                // 3b. Missing transport=tcp on Request-URI -> 403
                Request noRuriTcp = buildTcpRegister(EXT_DEV_GB, UPPER_GB, s.getLocalPort(), tcpPort, 2, 60, "bad-ruri@127.0.0.1");
                ((SipURI) noRuriTcp.getRequestURI()).removeParameter("transport");
                s.getOutputStream().write(LoopbackSipSupport.encodeSip(noRuriTcp));
                s.getOutputStream().flush();
                assertThat(readOneTcpResponse(s.getInputStream()).getStatusCode()).isEqualTo(403);

                // 3c. Missing transport=tcp on Contact -> 403
                Request noContactTcp = buildTcpRegister(EXT_DEV_GB, UPPER_GB, s.getLocalPort(), tcpPort, 3, 60, "bad-contact@127.0.0.1");
                ContactHeader ch = (ContactHeader) noContactTcp.getHeader(ContactHeader.NAME);
                ((SipURI) ch.getAddress().getURI()).removeParameter("transport");
                s.getOutputStream().write(LoopbackSipSupport.encodeSip(noContactTcp));
                s.getOutputStream().flush();
                assertThat(readOneTcpResponse(s.getInputStream()).getStatusCode()).isEqualTo(403);
            }
            assertThat(app.peers().registrations(SCENE, tcpUpperId)).isEmpty();
        }
    }

    @Test
    void fixedPortRetriesOnlyTransientConnectConflict() throws Exception {
        Properties options = new Properties();
        var registry = new LoopbackProtocolRegistry(new DeploymentPolicy(options), options, null);
        var attempts = new ArrayList<Socket>();
        try (var server = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            int source = findFreePort();
            try (var client = new SipTcpTransport.SipTcpClient("handoff", "127.0.0.1", source, "127.0.0.1",
                         server.getLocalPort(), 1L, registry, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, 500, (c, f) -> {}, null)) {
                try (Socket connected = client.connectSocket(() -> {
                    Socket next = new Socket() {
                        @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                            assertThat(getLocalPort()).isEqualTo(source);
                            assertThat(((InetSocketAddress) endpoint).getPort()).isEqualTo(server.getLocalPort());
                            if (attempts.size() == 1) throw new BindException("previous connection still closing");
                            super.connect(endpoint, timeout);
                        }
                    };
                    attempts.add(next);
                    return next;
                })) {
                    assertThat(connected.isConnected()).isTrue();
                    assertThat(attempts).hasSize(2);
                    assertThat(attempts.get(0).isClosed()).isTrue();
                }
                AtomicInteger bindCalls = new AtomicInteger();
                assertThatThrownBy(() -> client.connectSocket(() -> new Socket() {
                    @Override public void bind(SocketAddress endpoint) throws IOException {
                        bindCalls.incrementAndGet();
                        throw new BindException("port in use");
                    }
                })).isInstanceOf(BindException.class).hasMessage("port in use");
                assertThat(bindCalls).hasValue(1);
            }
        }
        assertThat(registry.openSocketCount()).isZero();
    }

    @Test
    void sipTcpClientReconnectIsolatesOldConnectionCallbacksAndSupportsExternalTcpUpper(@TempDir Path dir) throws Exception {
        // Part A: Direct SipTcpClient old-connection isolation on reconnect
        Properties props = new Properties();
        LoopbackProtocolRegistry unitReg = new LoopbackProtocolRegistry(new DeploymentPolicy(props), props, null);
        BlockingQueue<String> clientFrames = new LinkedBlockingQueue<>();
        AtomicInteger disconnectCalls = new AtomicInteger();
        var srvRef = new java.util.concurrent.atomic.AtomicReference<SipTcpTransport.SipTcpServer>();
        try (SipTcpTransport.SipTcpServer server = new SipTcpTransport.SipTcpServer(
                "iso-srv", "127.0.0.1", 0, 1L, unitReg, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES,
                (conn, frame) -> {
                    try {
                        SIPMessage parsed = LoopbackSipSupport.parseSip(frame, frame.length);
                        if (parsed instanceof Request req) {
                            srvRef.get().sendOn(conn, LoopbackSipSupport.encodeSip(SipRequestUtils.createResponse(200, req)));
                        }
                    } catch (Exception ignored) {}
                }, null)) {
            srvRef.set(server);
            server.start();
            int fixedPort = findFreePort();
            try (SipTcpTransport.SipTcpClient client = new SipTcpTransport.SipTcpClient(
                    "iso-cli", "127.0.0.1", fixedPort, "127.0.0.1", server.localPort(), 1L, unitReg,
                    SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, 1500,
                    (conn, frame) -> clientFrames.add(conn.connectionId()),
                    conn -> disconnectCalls.incrementAndGet())) {
                SipTcpTransport.TcpConnection c1 = client.ensureConnected();
                SipTcpTransport.TcpConnection c2 = client.reconnect();
                assertThat(c1.localAddress().getPort()).isEqualTo(fixedPort);
                assertThat(c2.localAddress()).isEqualTo(c1.localAddress());
                assertThat(c2.connectionId()).isNotEqualTo(c1.connectionId());
                assertThat(c2.epoch()).isGreaterThan(c1.epoch());
                // Closing c1 (already retired) must NOT trigger disconnect on c2 or close c2!
                c1.close();
                Thread.sleep(50);
                assertThat(client.isConnected()).isTrue();
                assertThat(client.currentConnection()).isSameAs(c2);
                assertThat(disconnectCalls.get()).isZero();

                client.sendOnCurrent(sipMessageBytes("after-reconn", "<Ping/>", "Content-Length"));
                assertThat(clientFrames.poll(2, TimeUnit.SECONDS)).isEqualTo(c2.connectionId());
            }
        }
        assertThat(unitReg.openSocketCount()).isZero();

        // Part B: External GB_UPPER (TCP) with direct address -> local device registers over TCP
        LoopbackProtocolRegistry appReg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "ext-siptcp", "tok", "page", false, new Properties())) {
            appReg = app.adapterBundle().registry();
            var extSrvRef = new java.util.concurrent.atomic.AtomicReference<SipTcpTransport.SipTcpServer>();
            AtomicInteger extAuthSteps = new AtomicInteger();
            AtomicInteger registeredPort = new AtomicInteger();
            var restarting = new java.util.concurrent.atomic.AtomicBoolean();
            var duringRestart = new CountDownLatch(1);
            var afterManualOff = new CountDownLatch(1);
            try (SipTcpTransport.SipTcpServer fakeExtUpper = new SipTcpTransport.SipTcpServer(
                    "ext-upper-tcp", "127.0.0.1", 0, 1L, new LoopbackProtocolRegistry(new DeploymentPolicy(props), props, null),
                    SipTcpTransport.DEFAULT_MAX_FRAME_BYTES,
                    (conn, frame) -> {
                        try {
                            SIPMessage msg = LoopbackSipSupport.parseSip(frame, frame.length);
                            if (msg instanceof Request req && Request.REGISTER.equals(req.getMethod())) {
                                if (restarting.get()) {
                                    duringRestart.countDown();
                                    conn.close();
                                    return;
                                }
                                if (extAuthSteps.get() >= 4) afterManualOff.countDown();
                                registeredPort.set(conn.remoteAddress().getPort());
                                ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
                                assertThat(via.getTransport()).isEqualToIgnoringCase("TCP");
                                assertThat(((SipURI) req.getRequestURI()).getTransportParam()).isEqualToIgnoringCase("tcp");
                                if (req.getHeader("Authorization") == null) {
                                    extAuthSteps.incrementAndGet();
                                    Response ch = SipRequestUtils.createResponse(401, req);
                                    ch.addHeader(SipRequestUtils.createHeader("WWW-Authenticate",
                                            "Digest realm=\"3402000000\", nonce=\"ext-tcp-nonce\", algorithm=MD5, qop=\"auth\""));
                                    extSrvRef.get().sendOn(conn, LoopbackSipSupport.encodeSip(ch));
                                } else {
                                    boolean ok = io.github.lunasaw.gbproxy.server.transmit.request.register
                                            .DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(req, SECRET);
                                    extAuthSteps.incrementAndGet();
                                    extSrvRef.get().sendOn(conn, LoopbackSipSupport.encodeSip(
                                            SipRequestUtils.createResponse(ok ? 200 : 403, req)));
                                }
                            }
                        } catch (Exception ignored) {}
                    }, null)) {
                extSrvRef.set(fakeExtUpper);
                fakeExtUpper.start();

                ObjectNode extUpperCfg = obj().put("name", "外部TCP上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                        .put("gbId", UPPER_GB).put("transport", "TCP").put("password", SECRET);
                extUpperCfg.putObject("address").put("ip", "127.0.0.1").put("port", fakeExtUpper.localPort());
                String extUpperId = app.peers().createPeerDirectly(SCENE, extUpperCfg, false);

                // Device with ONLY binding transport=TCP (omitting network.transport) binds to external TCP upper without UDP socket
                ObjectNode devReq = obj().put("templateId", "fixed").put("startNow", true);
                devReq.putObject("overrides").putArray("protocols").add("GB28181");
                devReq.withObject("/overrides").putArray("uppers").addObject().put("peerId", extUpperId).put("transport", "TCP");
                int sipPort = findFreePort();
                devReq.withObject("/overrides").putObject("network").put("mode", "SHARED_IP").put("sipPort", sipPort);
                String devId = app.devices().createDeviceDirectly(SCENE, devReq, null);

                ObjectNode devView = app.devices().getDevice(SCENE, devId);
                assertThat(devView.at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
                assertThat(devView.at("/status/bindings/0/transport").asText()).isEqualTo("TCP");
                assertThat(extAuthSteps.get()).isEqualTo(2); // 401 challenge + 200 OK over real SIP TCP
                assertThat(registeredPort.get()).isEqualTo(sipPort);
                assertThat(app.ports().listPorts("127.0.0.1", null, "UDP")).isEmpty();

                String bindingId = devView.at("/status/bindings/0/bindingId").asText();
                var gateway = (LoopbackDeviceProtocolGateway) app.adapterBundle().deviceGateway();
                String original = gateway.activeTcpConnectionId(devId, bindingId);
                restarting.set(true);
                fakeExtUpper.closeAllConnections();
                assertThat(duringRestart.await(4, TimeUnit.SECONDS)).isTrue();
                awaitCondition(() -> app.devices().getDevice(SCENE, devId)
                        .at("/status/bindings/0/state").asText().equals("RECONNECTING"), 4000);
                restarting.set(false);
                awaitCondition(() -> extAuthSteps.get() == 4 && app.devices().getDevice(SCENE, devId)
                        .at("/status/bindings/0/state").asText().equals("REGISTERED"), 6000);
                assertThat(registeredPort.get()).isEqualTo(sipPort);
                assertThat(gateway.activeTcpConnectionId(devId, bindingId)).isNotBlank().isNotEqualTo(original);

                fakeExtUpper.closeAllConnections();
                awaitCondition(() -> !gateway.isTcpConnected(devId, bindingId), 3000);
                var off = awaitOp(app, app.devices().registration(app.operations(), "external-off", "external-off-fp",
                        SCENE, devId, bindingId, obj().put("action", "UNREGISTER")));
                assertThat(off.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(afterManualOff.await(1500, TimeUnit.MILLISECONDS)).isFalse();
                assertThat(app.devices().getDevice(SCENE, devId).at("/status/bindings/0/state").asText()).isEqualTo("MANUAL_OFF");

                ObjectNode optOut = devReq.deepCopy();
                ((ObjectNode) optOut.at("/overrides/uppers/0")).put("reconnect", false);
                optOut.withObject("/overrides/network").remove("sipPort");
                String another = app.devices().createDeviceDirectly(SCENE, optOut, null);
                assertThat(app.devices().getDevice(SCENE, another).at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
                int beforeDrop = extAuthSteps.get();
                fakeExtUpper.closeAllConnections();
                awaitCondition(() -> app.devices().getDevice(SCENE, another)
                        .at("/status/bindings/0/state").asText().equals("IDLE"), 3500);
                assertThat(extAuthSteps.get()).isEqualTo(beforeDrop);
            }
        }
        assertThat(appReg.openSocketCount()).isZero();
    }

    @Test
    void c4LocalGbLowerSipTcpClosedLoopWithSamePortUdpCoexistenceAndNoGhostRows(@TempDir Path dir) throws Exception {
        LoopbackProtocolRegistry reg;
        try (V2Application app = V2Application.withLoopbackAdapters(dir, "siptcp-lower", "tok", "page", false, new Properties())) {
            reg = app.adapterBundle().registry();
            LoopbackPeerProtocolGateway peerGw = (LoopbackPeerProtocolGateway) app.adapterBundle().peerGateway();

            // Coexist a UDP GB_UPPER and a TCP GB_UPPER on the EXACT same port number
            int sharedPort = findFreePort();
            ObjectNode udpUpperCfg = obj().put("name", "同端口UDP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", "34020000002000000811").put("password", SECRET);
            udpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", sharedPort).put("transport", "UDP");
            String udpUpperId = app.peers().createPeerDirectly(SCENE, udpUpperCfg, true);

            ObjectNode tcpUpperCfg = obj().put("name", "同端口TCP上级").put("source", "LOCAL").put("role", "GB_UPPER")
                    .put("gbId", "34020000002000000812").put("password", SECRET);
            tcpUpperCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("sipPort", sharedPort).put("transport", "TCP");
            String tcpUpperId = app.peers().createPeerDirectly(SCENE, tcpUpperCfg, true);

            // Create local source device whose channel will be cascaded through GB_LOWER
            ObjectNode srcReq = obj().put("templateId", "ptz").put("startNow", true);
            srcReq.putObject("overrides").putArray("protocols").add("GB28181");
            srcReq.withObject("/overrides").putArray("uppers");
            String srcDevId = app.devices().createDeviceDirectly(SCENE, srcReq, null);

            // Omitting network.transport (defaults to UDP) while setting uppers[0].transport=TCP MUST be rejected
            ObjectNode omittedNetLower = obj().put("name", "省略传输冲突下级").put("source", "LOCAL").put("role", "GB_LOWER")
                    .put("gbId", "34020000002010000810").put("password", SECRET);
            omittedNetLower.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1");
            omittedNetLower.putArray("sharedSources").addObject()
                    .put("channelId", "CH1").put("deviceId", srcDevId).put("sourceChannelId", "C1")
                    .put("gbId", "34020000001310000811");
            omittedNetLower.putArray("uppers").addObject().put("peerId", tcpUpperId).put("transport", "TCP");
            assertThatThrownBy(() -> app.peers().createPeerDirectly(SCENE, omittedNetLower, false))
                    .isInstanceOf(V2Exception.class)
                    .satisfies(ex -> assertThat(((V2Exception) ex).code).isEqualTo("UNSUPPORTED"));

            // Create LOCAL GB_LOWER with SIP TCP (shares port number with UDP upper — no UDP BindException!)
            ObjectNode tcpLowerCfg = obj().put("name", "TCP级联下级").put("source", "LOCAL").put("role", "GB_LOWER")
                    .put("gbId", "34020000002010000812").put("password", SECRET);
            tcpLowerCfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("transport", "TCP");
            tcpLowerCfg.putArray("sharedSources").addObject()
                    .put("channelId", "CH1").put("deviceId", srcDevId).put("sourceChannelId", "C1")
                    .put("gbId", "34020000001310000812");
            tcpLowerCfg.putArray("uppers").addObject().put("peerId", tcpUpperId).put("transport", "TCP");
            String lowerId = app.peers().createPeerDirectly(SCENE, tcpLowerCfg, true);
            String lowerBindId = app.peers().getPeer(SCENE, lowerId).at("/status/bindings/0/bindingId").asText();

            // Register GB_LOWER over real SIP TCP; UDP upper on same port must receive ZERO registration
            ObjectNode regOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), "lower-tcp-reg", "fp-ltr",
                    SCENE, lowerId, lowerBindId, obj().put("action", "REGISTER")));
            assertThat(regOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(peerGw.upperRegisteredCount(udpUpperId)).isZero();
            assertThat(peerGw.upperRegisteredCount(tcpUpperId)).isEqualTo(1);
            assertThat(peerGw.upperActiveTcpConnectionCount(tcpUpperId)).isEqualTo(1);

            List<ObjectNode> tcpRegs = app.peers().registrations(SCENE, tcpUpperId);
            assertThat(tcpRegs).hasSize(1);
            assertThat(tcpRegs.get(0).path("origin").asText()).isEqualTo("LOCAL_LOWER");
            assertThat(tcpRegs.get(0).path("transport").asText()).isEqualTo("TCP");
            assertThat(tcpRegs.get(0).at("/state/state").asText()).isEqualTo("REGISTERED");

            // Open C4 lab (LOCAL GB_LOWER <-> LOCAL GB_UPPER over SIP TCP) and run Catalog, PTZ, Play/Stop (independent UDP media)
            ObjectNode pair = obj().put("protocol", "GB28181").put("channelId", "CH1");
            pair.putObject("initiator").put("kind", "PEER").put("id", lowerId).put("sceneId", SCENE);
            pair.putObject("responder").put("kind", "PEER").put("id", tcpUpperId).put("sceneId", SCENE);
            String labId = app.labs().openLabDirectly(SCENE, "V-LOWER-TCP", pair);

            ObjectNode catOp = awaitOp(app, app.labs().query(app.operations(), "lower-tcp-cat", "fp-ltc",
                    SCENE, labId, obj().put("type", "CATALOG")));
            assertThat(catOp.path("state").asText()).isEqualTo("SUCCEEDED");

            ObjectNode ptzOp = awaitOp(app, app.labs().remotePtz(app.operations(), "lower-tcp-ptz", "fp-ltp",
                    SCENE, labId, obj().put("action", "MOVE").put("pan", 0.5).put("tilt", 0.0).put("zoom", 0.0)));
            assertThat(ptzOp.path("state").asText()).isEqualTo("SUCCEEDED");

            ObjectNode playBody = obj().put("observationMs", 3000);
            playBody.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            ObjectNode playOp = awaitOp(app, app.labs().play(app.operations(), "lower-tcp-play", "fp-ltpl",
                    SCENE, labId, playBody));
            assertThat(playOp.path("state").asText()).isIn("SUCCEEDED", "UNCONFIRMED");
            String sessionId = playOp.path("sessionId").asText();
            ObjectNode sess = app.labs().getSession(SCENE, sessionId);
            assertThat(new OpenApiSchemaValidator(app.catalog()).validate(app.catalog().schema("DS2Session"), sess)).isEmpty();
            assertThat(sess.path("state").asText()).isEqualTo("ACTIVE");
            assertThat(sess.path("transport").asText()).isEqualTo("UDP");
            assertThat(sess.path("receiver").path("packets").asLong()).isGreaterThan(0L);

            ObjectNode stopOp = awaitOp(app, app.labs().stopSession(app.operations(), "lower-tcp-stop", "fp-lts",
                    SCENE, sessionId));
            assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // Start a second active media session and abruptly drop the TCP connection mid-stream:
            // LocalGbLowerRuntime.onTcpDisconnect must immediately close the active lower RTP sender socket
            // and subscriptions without leaving a phantom DYNAMIC_EXTERNAL row; explicit reconnect restores signaling.
            int socketsBeforeMidDrop = reg.openSocketCount();
            ObjectNode playOp2 = awaitOp(app, app.labs().play(app.operations(), "lower-tcp-play2", "fp-ltpl2",
                    SCENE, labId, playBody));
            String sessionId2 = playOp2.path("sessionId").asText();
            assertThat(app.labs().getSession(SCENE, sessionId2).path("state").asText()).isEqualTo("ACTIVE");
            // 2 new UDP RTP sockets opened (upper receiver + lower sender)
            assertThat(reg.openSocketCount()).isGreaterThanOrEqualTo(socketsBeforeMidDrop + 2);

            peerGw.disconnectUpperTcpClients(tcpUpperId);
            awaitCondition(() -> peerGw.upperRegisteredCount(tcpUpperId) == 0, 3000);
            // Lower RTP sender socket + both sides of TCP socket must close immediately (only upper receiver socket remains until stop)
            awaitCondition(() -> reg.openSocketCount() <= socketsBeforeMidDrop, 3000);
            List<ObjectNode> regsAfterDrop = app.peers().registrations(SCENE, tcpUpperId);
            assertThat(regsAfterDrop).hasSize(1);
            assertThat(regsAfterDrop.get(0).path("origin").asText()).isEqualTo("LOCAL_LOWER");
            assertThat(regsAfterDrop.get(0).at("/state/state").asText()).isEqualTo("EXPIRED");

            // Clean up upper receiver session, then explicitly reconnect GB_LOWER over TCP and verify signaling recovers
            awaitOp(app, app.labs().stopSession(app.operations(), "lower-tcp-stop2", "fp-lts2", SCENE, sessionId2));
            ObjectNode reconnOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), "lower-tcp-reconn", "fp-ltr2",
                    SCENE, lowerId, lowerBindId, obj().put("action", "REGISTER")));
            assertThat(reconnOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(peerGw.upperRegisteredCount(tcpUpperId)).isEqualTo(1);
            ObjectNode catAfterReconn = awaitOp(app, app.labs().query(app.operations(), "lower-tcp-cat2", "fp-ltc2",
                    SCENE, labId, obj().put("type", "CATALOG")));
            assertThat(catAfterReconn.path("state").asText()).isEqualTo("SUCCEEDED");

            // Source device alarm forwards over SIP TCP to TCP upper with shared code
            var physField = V2Application.class.getDeclaredField("physical");
            physField.setAccessible(true);
            var physical = (io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService) physField.get(app);
            int alarmsBefore = app.peers().registrations(SCENE, tcpUpperId).get(0).path("alarmCount").asInt();
            ObjectNode alarmOp = awaitOp(app, physical.alarm(app.operations(), "lower-tcp-alarm", "fp-lta",
                    SCENE, srcDevId, "C1", obj().put("action", "TRIGGER").put("type", "MOTION")));
            assertThat(alarmOp.path("state").asText()).isEqualTo("SUCCEEDED");
            awaitCondition(() -> app.peers().registrations(SCENE, tcpUpperId).get(0).path("alarmCount").asInt() > alarmsBefore, 3000);

            // Clean UNREGISTER (Expires=0) must retire TCP connection without creating a DYNAMIC_EXTERNAL ghost row
            ObjectNode unregOp = awaitOp(app, app.peers().lowerRegistration(app.operations(), "lower-tcp-unreg", "fp-ltu",
                    SCENE, lowerId, lowerBindId, obj().put("action", "UNREGISTER")));
            assertThat(unregOp.path("state").asText()).isEqualTo("SUCCEEDED");
            List<ObjectNode> regsAfterUnreg = app.peers().registrations(SCENE, tcpUpperId);
            assertThat(regsAfterUnreg).hasSize(1);
            assertThat(regsAfterUnreg.get(0).path("origin").asText()).isEqualTo("LOCAL_LOWER");
            assertThat(regsAfterUnreg.get(0).at("/state/state").asText()).isEqualTo("MANUAL_OFF");
        }
        assertThat(reg.openSocketCount()).isZero();
    }

    // ==================== Helpers ====================

    private static Request buildTcpRegister(String fromId, String serverId, int localPort, int remotePort,
                                            long seq, int expires, String callId) throws Exception {
        FromDevice from = FromDevice.getInstance(fromId, "127.0.0.1", localPort, "TCP");
        ToDevice to = ToDevice.getInstance(serverId, "127.0.0.1", remotePort, "TCP");
        Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, callId);
        ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(fromId, "127.0.0.1:" + remotePort));
        ContactHeader ch = LoopbackSipSupport.createContactHeader(fromId, "127.0.0.1:" + localPort, "TCP");
        ch.setExpires(expires);
        req.setHeader(ch);
        LoopbackSipSupport.assignSequenceAndBranch(req, seq);
        LoopbackSipSupport.applyTransport(req, "TCP");
        return req;
    }

    private static Request buildTcpKeepalive(String fromId, String serverId, int localPort, int remotePort, long seq) throws Exception {
        String xml = LoopbackSipSupport.manscdp("Notify", "Keepalive", String.valueOf(seq), fromId,
                LoopbackSipSupport.xmlTag("Status", "OK"));
        FromDevice from = FromDevice.getInstance(fromId, "127.0.0.1", localPort, "TCP");
        ToDevice to = ToDevice.getInstance(serverId, "127.0.0.1", remotePort, "TCP");
        Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml, "ka-" + seq + "@127.0.0.1");
        req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        LoopbackSipSupport.assignSequenceAndBranch(req, seq);
        LoopbackSipSupport.applyTransport(req, "TCP");
        return req;
    }

    private static Response readOneTcpResponse(InputStream in) throws Exception {
        SipTcpTransport.SipTcpFramer framer = new SipTcpTransport.SipTcpFramer();
        byte[] buf = new byte[4096];
        while (true) {
            int n = in.read(buf);
            if (n < 0) throw new IOException("EOF before SIP response");
            List<byte[]> frames = framer.feed(buf, 0, n);
            if (!frames.isEmpty()) {
                return (Response) LoopbackSipSupport.parseSip(frames.get(0), frames.get(0).length);
            }
        }
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            return ss.getLocalPort();
        }
    }

    private static ObjectNode awaitOp(V2Application app, ObjectNode accepted) throws InterruptedException {
        return app.operations().awaitTerminal(accepted.required("operationId").asText(), 5000);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(25);
        }
        assertThat(cond.getAsBoolean()).as("condition timed out after %dms", timeoutMs).isTrue();
    }
}
