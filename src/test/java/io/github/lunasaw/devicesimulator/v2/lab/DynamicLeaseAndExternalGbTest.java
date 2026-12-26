package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import javax.sip.address.SipURI;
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
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Pure offline in-memory UDP tests for Phase 2A Lease Lifecycle, External Direct GB,
 * Multi-Batch Catalog Aggregation, and C3/C6 External Managed Query/Control/Invite helpers.
 */
class DynamicLeaseAndExternalGbTest {
    private static final String SCENE = "S1";
    private static final String VIEW = "V1";
    private static final String UPPER1_GB = "34020000002000000101";
    private static final String UPPER2_GB = "34020000002000000102";
    private static final String EXT_UPPER_GB = "34020000002000000199";
    private static final String DEV_GB = "34020000001320000501";
    private static final String LOWER_GB = "34020000002000000502";
    private static final String CH1_GB = "34020000001310000501";
    private static final String CH2_GB = "34020000001310000502";
    private static final String CH3_GB = "34020000001310000503";
    private static final String CH_UNANNOUNCED = "34020000001310000999";
    private static final String SECRET = "synthetic-p2a-secret";

    @TempDir Path dir;
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
    private MockedStatic<DatagramChannel> channels;
    private final Queue<DatagramChannel> queuedChannels = new ArrayDeque<>();
    private V2Application app;
    private OpenApiSchemaValidator validator;
    private final AtomicInteger reqSeq = new AtomicInteger();

    private static final class MutableClock extends Clock {
        volatile Instant current;
        MutableClock(Instant initial) { this.current = initial; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
        void advanceSeconds(long seconds) { current = current.plusSeconds(seconds); }
    }

    /** In-memory datagram socket double for deterministic SIP exchanges with zero real OS sockets. */
    private static final class MemoryUdp {
        final DatagramChannel channel = mock(DatagramChannel.class);
        final DatagramSocket socket = mock(DatagramSocket.class);
        final BlockingQueue<DatagramPacket> incoming = new LinkedBlockingQueue<>();
        final BlockingQueue<DatagramPacket> outgoing = new LinkedBlockingQueue<>();
        final int port;
        private final DatagramPacket stop = new DatagramPacket(new byte[0], 0);
        private volatile boolean closed;

        MemoryUdp(int port) throws Exception {
            this.port = port;
            when(channel.socket()).thenReturn(socket);
            when(socket.getLocalPort()).thenReturn(port);
            when(socket.isClosed()).thenAnswer(inv -> closed);
            doAnswer(inv -> {
                closed = true;
                incoming.offer(stop);
                return null;
            }).when(socket).close();
            doAnswer(inv -> {
                DatagramPacket pkt = incoming.take();
                if (pkt == stop) throw new SocketException("closed");
                DatagramPacket dest = inv.getArgument(0);
                dest.setSocketAddress(pkt.getSocketAddress());
                dest.setData(pkt.getData(), 0, pkt.getLength());
                return null;
            }).when(socket).receive(any());
            doAnswer(inv -> {
                DatagramPacket pkt = inv.getArgument(0);
                byte[] copy = Arrays.copyOfRange(pkt.getData(), pkt.getOffset(), pkt.getOffset() + pkt.getLength());
                outgoing.add(new DatagramPacket(copy, copy.length, pkt.getSocketAddress()));
                return null;
            }).when(socket).send(any());
        }

        void receive(Message msg, InetSocketAddress source) {
            String transport = ((ViaHeader) msg.getHeader(ViaHeader.NAME)).getTransport();
            byte[] data = ((SIPMessage) msg).encodeAsBytes(transport);
            incoming.add(new DatagramPacket(data, data.length, source));
        }

        Message pollOutgoing(InetSocketAddress expectedDest) throws Exception {
            DatagramPacket pkt = outgoing.poll(3, TimeUnit.SECONDS);
            assertThat(pkt).as("expected SIP datagram to %s", expectedDest).isNotNull();
            assertThat(pkt.getSocketAddress()).isEqualTo(expectedDest);
            return new gov.nist.javax.sip.parser.StringMsgParser()
                    .parseSIPMessage(Arrays.copyOf(pkt.getData(), pkt.getLength()), true, true, null);
        }

        Response sendAndGetReply(Request req, InetSocketAddress source) throws Exception {
            receive(req, source);
            return (Response) pollOutgoing(source);
        }
    }

    private void startApp(Properties extra) {
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        if (extra != null) props.putAll(extra);
        channels = mockStatic(DatagramChannel.class);
        channels.when(() -> DatagramChannel.open(StandardProtocolFamily.INET)).thenAnswer(inv -> {
            DatagramChannel next = queuedChannels.poll();
            if (next == null) throw new IllegalStateException("No queued MemoryUdp channel");
            return next;
        });
        app = V2Application.withLoopbackAdapters(dir.resolve("state"), "run-p2a-1", "tok", "page-tok", false, props, clock);
        validator = new OpenApiSchemaValidator(app.catalog());
    }

    private MemoryUdp queueUdp(int port) throws Exception {
        MemoryUdp udp = new MemoryUdp(port);
        queuedChannels.add(udp.channel);
        return udp;
    }

    @AfterEach
    void tearDown() {
        try {
            if (app != null) app.close();
        } finally {
            if (channels != null) channels.close();
            queuedChannels.clear();
        }
    }

    private String startLocalUpper(String name, String gbId, int port) throws Exception {
        ObjectNode cfg = obj().put("name", name).put("source", "LOCAL").put("role", "GB_UPPER")
                .put("gbId", gbId).put("authMode", "NONE").put("registrationPolicy", "OPEN");
        cfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", port);
        return app.peers().createPeerDirectly(SCENE, cfg, true);
    }

    private Request buildRegister(String fromGb, String toGb, InetSocketAddress fromAddr,
                                  InetSocketAddress toAddr, int seq, int expires, String callId) throws Exception {
        FromDevice from = FromDevice.getInstance(fromGb, fromAddr.getAddress().getHostAddress(), fromAddr.getPort(), "UDP");
        ToDevice to = ToDevice.getInstance(toGb, toAddr.getAddress().getHostAddress(), toAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, callId);
        ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(
                SipRequestUtils.createAddress(fromGb, toAddr.getAddress().getHostAddress() + ":" + toAddr.getPort()));
        ((ContactHeader) req.getHeader(ContactHeader.NAME)).setExpires(expires);
        assignSeqAndBranch(req, seq);
        return req;
    }

    private Request buildMessage(String fromGb, String toGb, InetSocketAddress fromAddr,
                                 InetSocketAddress toAddr, String xml, int seq) throws Exception {
        FromDevice from = FromDevice.getInstance(fromGb, fromAddr.getAddress().getHostAddress(), fromAddr.getPort(), "UDP");
        ToDevice to = ToDevice.getInstance(toGb, toAddr.getAddress().getHostAddress(), toAddr.getPort(), "UDP");
        Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                "msg-" + seq + "-" + UUID.randomUUID().toString().substring(0, 8) + "@127.0.0.1");
        req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        assignSeqAndBranch(req, seq);
        return req;
    }

    private static void assignSeqAndBranch(Request req, long seq) throws Exception {
        ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setSeqNumber(seq);
        ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
        via.setBranch("z9hG4bK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        via.setRPort();
    }

    private static String extractXmlTag(Request req, String tag) {
        String raw = new String(req.getRawContent(), StandardCharsets.UTF_8);
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int a = raw.indexOf(open);
        int b = raw.indexOf(close);
        return a >= 0 && b > a ? raw.substring(a + open.length(), b).trim() : "";
    }

    private static String requestUser(Request req) {
        return ((SipURI) req.getRequestURI()).getUser();
    }

    private static String catalogResponseXml(String sn, String deviceId, int sumNum, String... itemSpecs) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<Response>")
                .append("<CmdType>Catalog</CmdType>")
                .append("<SN>").append(sn).append("</SN>")
                .append("<DeviceID>").append(deviceId).append("</DeviceID>")
                .append("<SumNum>").append(sumNum).append("</SumNum>")
                .append("<DeviceList Num=\"").append(itemSpecs.length).append("\">");
        for (String spec : itemSpecs) {
            String[] parts = spec.split("\\|", -1);
            sb.append("<Item><DeviceID>").append(parts[0]).append("</DeviceID>")
                    .append("<Name>").append(parts[1]).append("</Name>")
                    .append("<Status>").append(parts.length > 2 ? parts[2] : "ON").append("</Status></Item>");
        }
        sb.append("</DeviceList></Response>");
        return sb.toString();
    }

    private ObjectNode callRoute(String action, Map<String, String> path, Map<String, String> query,
                                 ObjectNode body, Long revision, String planId, boolean confirm) throws Exception {
        var op = app.catalog().operation(action);
        if (body != null) {
            assertThat(validator.validate(op.requestBodySchema(), body)).as("request %s", action).isEmpty();
        }
        String url = op.pathTemplate();
        for (var e : path.entrySet()) url = url.replace("{" + e.getKey() + "}", e.getValue());
        String mode = op.supportsPreview() ? (planId == null ? "PREVIEW" : "EXECUTE") : null;
        var ctx = new V2Router.RequestContext(op, op.method(), url, url, path, query, Map.of(), body,
                app.runtime().runId(), "req-p2a-" + reqSeq.incrementAndGet(),
                revision == null ? null : revision.toString(), mode, planId, confirm);
        if (body != null) PlanEngine.setHttpBodyFingerprint(M1Routes.bodyFp(ctx));
        try {
            var resp = app.router().handler(action).handle(ctx);
            ObjectNode parsed = (ObjectNode) StrictJson.MAPPER.readTree(resp.body());
            if (resp.status() != 202) return parsed;
            return app.operations().awaitTerminal(parsed.required("operationId").asText(), 5000);
        } finally {
            PlanEngine.clearHttpBodyFingerprint();
        }
    }

    private ObjectNode schema(String name, ObjectNode node) {
        assertThat(validator.validate(app.catalog().schema(name), node)).as(name).isEmpty();
        return node;
    }

    private ObjectNode openLabInput(ObjectNode target, String upperPeerId, String managedRole, String leaseId, String channelId) {
        ObjectNode body = obj().put("viewId", VIEW);
        ObjectNode pair = body.putObject("pair").put("protocol", "GB28181");
        pair.set("initiator", target.deepCopy());
        pair.putObject("responder").put("kind", "PEER").put("id", upperPeerId).put("sceneId", SCENE);
        if (managedRole != null) pair.put("managedRole", managedRole);
        if (leaseId != null) pair.put("leaseId", leaseId);
        if (channelId != null) pair.put("channelId", channelId);
        return body;
    }

    private ObjectNode queryResult(String labId, ObjectNode op) {
        return schema("DS2QueryResult", app.labs().getQueryResult(SCENE, labId,
                op.required("operationId").asText(), new CursorCodec(), "q", 50, null));
    }

    private void awaitTimelineEvent(String upperPeerId, String methodToken) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            ObjectNode page = callRoute("timeline", Map.of("sceneId", SCENE),
                    Map.of("peerId", upperPeerId, "includeHeartbeat", "true"), null, null, null, false);
            for (JsonNode ev : page.path("items")) {
                if (ev.path("message").asText().contains(methodToken)) return;
            }
            Thread.sleep(20);
        }
    }

    @Test
    void sameDeviceGbIdIsolatedAcrossTwoLocalUppersAndIndependentExpiryAndSave() throws Exception {
        startApp(null);
        MemoryUdp udp1 = queueUdp(5160);
        MemoryUdp udp2 = queueUdp(5161);
        String u1 = startLocalUpper("上级甲", UPPER1_GB, 5160);
        String u2 = startLocalUpper("上级乙", UPPER2_GB, 5161);

        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5201);
        InetSocketAddress u1Addr = new InetSocketAddress("127.0.0.1", 5160);
        InetSocketAddress u2Addr = new InetSocketAddress("127.0.0.1", 5161);

        assertThat(udp1.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, u1Addr, 1, 60, "c-u1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        assertThat(udp2.sendAndGetReply(buildRegister(DEV_GB, UPPER2_GB, devAddr, u2Addr, 1, 180, "c-u2@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);

        ObjectNode reg1 = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        ObjectNode reg2 = schema("DS2Registration", app.peers().registrations(SCENE, u2).get(0));
        assertThat(reg1.path("leaseId").asText()).isNotEqualTo(reg2.path("leaseId").asText());
        assertThat(reg1.at("/target/id").asText()).startsWith("dyn-").isNotEqualTo(reg2.at("/target/id").asText());

        // Open independent labs on U1 and U2 and populate independent catalog caches
        String lab1 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg1.path("target"), u1, "GB_DEVICE", reg1.path("leaseId").asText(), null),
                null, null, false).required("labId").asText();
        String lab2 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg2.path("target"), u2, "GB_DEVICE", reg2.path("leaseId").asText(), null),
                null, null, false).required("labId").asText();

        // Query catalog on U1 -> CH1, on U2 -> CH2
        CompletableFuture<ObjectNode> q1 = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", lab1), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq1 = (Request) udp1.pollOutgoing(devAddr);
        udp1.receive(SipRequestUtils.createResponse(200, catReq1), devAddr);
        String sn1 = extractXmlTag(catReq1, "SN");
        assertThat(udp1.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, u1Addr,
                catalogResponseXml(sn1, DEV_GB, 1, CH1_GB + "|甲通道1|ON"), 2), devAddr).getStatusCode()).isEqualTo(200);
        assertThat(q1.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");

        CompletableFuture<ObjectNode> q2 = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", lab2), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq2 = (Request) udp2.pollOutgoing(devAddr);
        udp2.receive(SipRequestUtils.createResponse(200, catReq2), devAddr);
        String sn2 = extractXmlTag(catReq2, "SN");
        assertThat(udp2.sendAndGetReply(buildMessage(DEV_GB, UPPER2_GB, devAddr, u2Addr,
                catalogResponseXml(sn2, DEV_GB, 1, CH2_GB + "|乙通道2|ON"), 2), devAddr).getStatusCode()).isEqualTo(200);
        assertThat(q2.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");

        assertThat(app.peers().registrations(SCENE, u1).get(0).at("/catalogChannels/0/sharedCode").asText()).isEqualTo(CH1_GB);
        assertThat(app.peers().registrations(SCENE, u2).get(0).at("/catalogChannels/0/sharedCode").asText()).isEqualTo(CH2_GB);

        // Save only U1's dynamic registration as persistent external peer -> U2 stays DYNAMIC_EXTERNAL
        ObjectNode saveU1 = obj().put("name", "甲下外部设备").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("upperPeerId", u1).put("gbId", DEV_GB);
        ObjectNode refU1 = saveU1.putObject("registrationRef");
        refU1.set("target", reg1.path("target").deepCopy());
        refU1.put("runId", reg1.path("runId").asText()).put("upperGeneration", reg1.path("upperGeneration").asLong())
                .put("leaseId", reg1.path("leaseId").asText());
        String savedPeer = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), saveU1, null, null, false)
                .required("peerId").asText();
        assertThat(app.peers().registrations(SCENE, u1).get(0).path("origin").asText()).isEqualTo("EXTERNAL_PEER");
        assertThat(app.peers().registrations(SCENE, u1).get(0).at("/target/id").asText()).isEqualTo(savedPeer);
        assertThat(app.peers().registrations(SCENE, u2).get(0).path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");

        // Expire U1 (65s > 60s), while U2 (180s) stays active with its catalog intact!
        clock.advanceSeconds(65);
        ObjectNode expired1 = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        ObjectNode stillActive2 = schema("DS2Registration", app.peers().registrations(SCENE, u2).get(0));
        assertThat(expired1.at("/state/state").asText()).isEqualTo("EXPIRED");
        assertThat(expired1.path("catalogComplete").asBoolean(true)).isFalse();
        assertThat(expired1.path("catalogChannels")).isEmpty();
        assertThat(stillActive2.at("/state/state").asText()).isEqualTo("REGISTERED");
        assertThat(stillActive2.path("catalogComplete").asBoolean()).isTrue();
        assertThat(stillActive2.at("/catalogChannels/0/sharedCode").asText()).isEqualTo(CH2_GB);
    }

    @Test
    void expiredLeaseReRegistrationIssuesNewLeaseAndOldLabCannotSilentlyRedirect() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5162);
        String u1 = startLocalUpper("上级", UPPER1_GB, 5162);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5202);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5162);

        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 60, "call-1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode r1 = app.peers().registrations(SCENE, u1).get(0);
        String lease1 = r1.path("leaseId").asText();
        String dyn1 = r1.at("/target/id").asText();

        String lab1 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) r1.path("target"), u1, "GB_DEVICE", lease1, null),
                null, null, false).required("labId").asText();

        // Advance clock past expiry
        clock.advanceSeconds(65);
        assertThat(app.peers().registrations(SCENE, u1).get(0).at("/state/state").asText()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> callRoute("query", Map.of("sceneId", SCENE, "labId", lab1), Map.of(),
                obj().put("type", "CATALOG"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(410, "EXPIRED");

        // Re-register -> new leaseId and new temporary target
        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 60, "call-2@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode r2 = app.peers().registrations(SCENE, u1).get(0);
        String lease2 = r2.path("leaseId").asText();
        String dyn2 = r2.at("/target/id").asText();
        assertThat(lease2).isNotEqualTo(lease1);
        assertThat(dyn2).isNotEqualTo(dyn1);

        // Old lab tab MUST STILL fail with 410 EXPIRED and never silently point to lease2!
        assertThatThrownBy(() -> callRoute("query", Map.of("sceneId", SCENE, "labId", lab1), Map.of(),
                obj().put("type", "CATALOG"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
        assertThat(udp.outgoing).isEmpty();

        // Opening new lab on lease2 works cleanly
        String lab2 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) r2.path("target"), u1, "GB_DEVICE", lease2, null),
                null, null, false).required("labId").asText();
        assertThat(lab2).isNotEqualTo(lab1);
    }

    @Test
    void dynamicTargetRequiresExplicitRoleCannotSwitchUpperAndBrowsingDoesNotPersist() throws Exception {
        startApp(null);
        MemoryUdp udp1 = queueUdp(5163);
        MemoryUdp udp2 = queueUdp(5164);
        String u1 = startLocalUpper("上级1", UPPER1_GB, 5163);
        String u2 = startLocalUpper("上级2", UPPER2_GB, 5164);
        int peersBefore = app.peers().countPeers(SCENE);

        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5203);
        InetSocketAddress lowerAddr = new InetSocketAddress("127.0.0.1", 5204);
        InetSocketAddress u1Addr = new InetSocketAddress("127.0.0.1", 5163);

        assertThat(udp1.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, u1Addr, 1, 120, "d1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        assertThat(udp1.sendAndGetReply(buildRegister(LOWER_GB, UPPER1_GB, lowerAddr, u1Addr, 1, 120, "l1@127.0.0.1"), lowerAddr)
                .getStatusCode()).isEqualTo(200);

        List<ObjectNode> rows = app.peers().registrations(SCENE, u1);
        ObjectNode devRow = rows.stream().filter(r -> DEV_GB.equals(r.path("deviceGbId").asText())).findFirst().orElseThrow();
        ObjectNode lowerRow = rows.stream().filter(r -> LOWER_GB.equals(r.path("deviceGbId").asText())).findFirst().orElseThrow();
        assertThat(devRow.has("resolvedRole")).isFalse();
        assertThat(lowerRow.has("resolvedRole")).isFalse();

        // Missing managedRole rejected (no guessing from GB prefix or IP!)
        assertThatThrownBy(() -> callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) devRow.path("target"), u1, null, devRow.path("leaseId").asText(), null),
                null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");

        // Switching U1's dynamic lease to U2 rejected!
        assertThatThrownBy(() -> callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) devRow.path("target"), u2, "GB_DEVICE", devRow.path("leaseId").asText(), null),
                null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");

        // Open C3 (GB_DEVICE) and C6 (GB_LOWER) with valid leaseId + managedRole
        String labC3 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) devRow.path("target"), u1, "GB_DEVICE", devRow.path("leaseId").asText(), null),
                null, null, false).required("labId").asText();
        String labC6 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) lowerRow.path("target"), u1, "GB_LOWER", lowerRow.path("leaseId").asText(), null),
                null, null, false).required("labId").asText();

        ObjectNode viewC3 = schema("DS2Lab", app.labs().getLab(SCENE, labC3));
        ObjectNode viewC6 = schema("DS2Lab", app.labs().getLab(SCENE, labC6));
        assertThat(viewC3.path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");
        assertThat(viewC3.path("resolvedRole").asText()).isEqualTo("GB_DEVICE");
        assertThat(viewC3.path("leaseId").asText()).isEqualTo(devRow.path("leaseId").asText());
        assertThat(viewC6.path("resolvedRole").asText()).isEqualTo("GB_LOWER");
        assertThat(app.peers().countPeers(SCENE)).isEqualTo(peersBefore); // Browsing does NOT persist!

        // Query catalog on C6
        CompletableFuture<ObjectNode> catC6 = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labC6), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request req = (Request) udp1.pollOutgoing(lowerAddr);
        udp1.receive(SipRequestUtils.createResponse(200, req), lowerAddr);
        String sn = extractXmlTag(req, "SN");
        assertThat(udp1.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, lowerAddr, u1Addr,
                catalogResponseXml(sn, LOWER_GB, 1, CH3_GB + "|下级通道3|ON"), 2), lowerAddr).getStatusCode()).isEqualTo(200);
        ObjectNode opC6 = catC6.get(3, TimeUnit.SECONDS);
        assertThat(opC6.path("state").asText()).isEqualTo("SUCCEEDED");
        ObjectNode qr = queryResult(labC6, opC6);
        assertThat(qr.path("complete").asBoolean()).isTrue();
        assertThat(qr.path("leaseId").asText()).isEqualTo(lowerRow.path("leaseId").asText());
        assertThat(qr.at("/entries/0/sharedCode").asText()).isEqualTo(CH3_GB);

        // Stop upper -> subsequent openLab and query rejected with 410 EXPIRED
        callRoute("peerPower", Map.of("sceneId", SCENE, "peerId", u1), Map.of(), obj().put("action", "STOP"), null, null, false);
        assertThatThrownBy(() -> callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) devRow.path("target"), u1, "GB_DEVICE", devRow.path("leaseId").asText(), null),
                null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
        assertThatThrownBy(() -> callRoute("query", Map.of("sceneId", SCENE, "labId", labC3), Map.of(),
                obj().put("type", "CATALOG"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
        assertThat(udp2.outgoing).isEmpty();
    }

    @Test
    void idempotentSaveOfDynamicRegistrationConflictExpiryHistoryAndCopyRestoreIsolation() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5165);
        String u1 = startLocalUpper("上级", UPPER1_GB, 5165);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5205);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5165);

        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 120, "save-1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        awaitTimelineEvent(u1, "REGISTER 200");

        ObjectNode rawReg = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        String leaseId = rawReg.path("leaseId").asText();
        ObjectNode regRef = obj().put("runId", rawReg.path("runId").asText())
                .put("upperGeneration", rawReg.path("upperGeneration").asLong())
                .put("leaseId", leaseId);
        regRef.set("target", rawReg.path("target").deepCopy());

        // 1. First save creates persistent EXTERNAL peer without re-registration
        ObjectNode saveBody = obj().put("name", "已存外部摄像机").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("upperPeerId", u1).put("gbId", DEV_GB);
        saveBody.set("registrationRef", regRef.deepCopy());
        ObjectNode createOp1 = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), saveBody, null, null, false);
        assertThat(createOp1.path("state").asText()).isEqualTo("SUCCEEDED");
        String savedId = createOp1.required("peerId").asText();
        ObjectNode savedPeer = schema("DS2Peer", app.peers().getPeer(SCENE, savedId));
        assertThat(savedPeer.at("/saved").has("registrationRef")).isFalse();
        assertThat(savedPeer.at("/active/upperPeerId").asText()).isEqualTo(u1);
        int countAfterFirstSave = app.peers().countPeers(SCENE);

        // Registrations now show EXTERNAL_PEER with persistent peerId and resolvedRole, keeping same leaseId
        ObjectNode promoted = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(promoted.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
        assertThat(promoted.at("/target/id").asText()).isEqualTo(savedId);
        assertThat(promoted.path("resolvedRole").asText()).isEqualTo("GB_DEVICE");
        assertThat(promoted.path("leaseId").asText()).isEqualTo(leaseId);

        // Send a Keepalive AFTER saving -> new timeline event has EXTERNAL_PEER, historical REGISTER keeps DYNAMIC_EXTERNAL!
        String kaXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Notify><CmdType>Keepalive</CmdType><SN>10</SN>"
                + "<DeviceID>" + DEV_GB + "</DeviceID><Status>OK</Status></Notify>";
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr, kaXml, 2), devAddr).getStatusCode())
                .isEqualTo(200);
        awaitTimelineEvent(u1, "KEEPALIVE 200");

        ObjectNode tl = callRoute("timeline", Map.of("sceneId", SCENE),
                Map.of("peerId", u1, "includeHeartbeat", "true"), null, null, null, false);
        assertThat(tl.path("items")).anySatisfy(ev -> {
            assertThat(ev.path("message").asText()).contains("REGISTER 200");
            assertThat(ev.path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");
        });
        assertThat(tl.path("items")).anySatisfy(ev -> {
            assertThat(ev.path("message").asText()).contains("KEEPALIVE 200");
            assertThat(ev.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
        });

        // 2. Repeat save with different Idempotency-Key & same role -> idempotent, returns same peerId!
        ObjectNode createOp2 = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), saveBody.deepCopy(), null, null, false);
        assertThat(createOp2.path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(createOp2.required("peerId").asText()).isEqualTo(savedId);
        assertThat(app.peers().countPeers(SCENE)).isEqualTo(countAfterFirstSave);

        // 3. Role conflict (GB_LOWER vs existing GB_DEVICE) -> 422 ROLE_MISMATCH
        ObjectNode conflictRole = saveBody.deepCopy().put("role", "GB_LOWER");
        assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), conflictRole, null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");
        assertThat(app.peers().countPeers(SCENE)).isEqualTo(countAfterFirstSave);

        // 4. Multi-candidate conflict -> create a second matching external peer (direct address), then saveLease -> 409 RESOURCE_CONFLICT
        ObjectNode secondDirect = obj().put("name", "重复外部直连").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("gbId", DEV_GB);
        secondDirect.putObject("address").put("ip", "127.0.0.1").put("port", 5205);
        app.peers().createPeerDirectly(SCENE, secondDirect, false);
        assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), saveBody.deepCopy(), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

        // 5. Copy scene does NOT resurrect live lease, and remaps passive upperPeerId
        ObjectNode copySceneOp = callRoute("createScene", Map.of(), Map.of(), obj().put("name", "副本场景").put("template", "EMPTY"),
                null, null, false);
        String dstScene = copySceneOp.required("sceneId").asText();
        Map<String, String> peerMap = app.peers().copyScenePeers(SCENE, dstScene);
        app.peers().remapLowerPeerReferences(dstScene, peerMap, Map.of());
        String copiedUpper = peerMap.get(u1);
        String copiedPassive = peerMap.get(savedId);
        assertThat(app.peers().registrations(dstScene, copiedUpper)).isEmpty();
        assertThat(app.peers().getPeer(dstScene, copiedPassive).at("/active/upperPeerId").asText()).isEqualTo(copiedUpper);

        // 6. Expired lease rejected on save
        clock.advanceSeconds(130);
        assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), saveBody.deepCopy(), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(410, "EXPIRED");
    }

    @Test
    void externalGbDirectAddressValidationEditMutualExclusivityAndDeviceRegistration() throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.endpoint.approvedUpper.role", "GB_UPPER");
        props.setProperty("v2.endpoint.approvedUpper.address", "127.0.0.1:5170");
        startApp(props);

        // Authorized direct external GB_UPPER with password
        ObjectNode directUpper = obj().put("name", "直连外部上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                .put("gbId", EXT_UPPER_GB).put("realm", "3402000000").put("password", SECRET);
        directUpper.putObject("address").put("ip", "127.0.0.1").put("port", 5168);
        String extUpperId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), directUpper, null, null, false)
                .required("peerId").asText();
        ObjectNode view = schema("DS2Peer", app.peers().getPeer(SCENE, extUpperId));
        assertThat(view.toString()).doesNotContain(SECRET);
        assertThat(view.at("/active/address/ip").asText()).isEqualTo("127.0.0.1");
        assertThat(view.at("/active/address/port").asInt()).isEqualTo(5168);
        assertThat(view.at("/status/passwordConfigured").asBoolean()).isTrue();
        assertThat(view.at("/status/credentialReady").asBoolean()).isTrue();

        // Unauthorized IPs rejected (0.0.0.0, public IP, private IP when allowPrivate=false)
        for (String badIp : List.of("0.0.0.0", "192.0.2.7", "10.1.2.3")) {
            ObjectNode denied = obj().put("name", "未授权").put("source", "EXTERNAL").put("role", "GB_UPPER")
                    .put("gbId", EXT_UPPER_GB).put("password", SECRET);
            denied.putObject("address").put("ip", badIp).put("port", 5060);
            assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), denied, null, null, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");
        }

        // Edit direct external GB_UPPER to another authorized port, reject unauthorized IP edit
        ObjectNode editOk = obj().put("apply", "NOW");
        ObjectNode editCfg = obj().put("name", "直连外部上级-改").put("source", "EXTERNAL").put("role", "GB_UPPER")
                .put("gbId", EXT_UPPER_GB).put("realm", "3402000000");
        editCfg.putObject("address").put("ip", "127.0.0.1").put("port", 5169);
        editOk.set("config", editCfg);
        String planId = callRoute("configurePeer", Map.of("sceneId", SCENE, "peerId", extUpperId), Map.of(),
                editOk, 1L, null, false).required("planId").asText();
        assertThat(callRoute("configurePeer", Map.of("sceneId", SCENE, "peerId", extUpperId), Map.of(),
                editOk, 1L, planId, false).path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(app.peers().getPeer(SCENE, extUpperId).at("/active/address/port").asInt()).isEqualTo(5169);

        ObjectNode editBad = obj().put("apply", "NOW");
        ObjectNode badCfg = editCfg.deepCopy();
        badCfg.withObject("/address").put("ip", "0.0.0.0");
        editBad.set("config", badCfg);
        assertThatThrownBy(() -> callRoute("configurePeer", Map.of("sceneId", SCENE, "peerId", extUpperId), Map.of(),
                editBad, 2L, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "TARGET_DENIED");

        // Passive external GB_DEVICE pointing to missing/non-local upper rejected
        ObjectNode passiveMissing = obj().put("name", "缺上级").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("upperPeerId", "P999").put("gbId", DEV_GB);
        assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), passiveMissing, null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

        ObjectNode passiveToExternal = obj().put("name", "指外部上级").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("upperPeerId", extUpperId).put("gbId", DEV_GB);
        assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), passiveToExternal, null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");

        // Mutual exclusivity check directly at service layer
        ObjectNode bothRefAndAddr = obj().put("name", "互斥").put("source", "EXTERNAL").put("role", "GB_UPPER")
                .put("targetRef", "approvedUpper");
        bothRefAndAddr.putObject("address").put("ip", "127.0.0.1").put("port", 5169);
        assertThatThrownBy(() -> app.peers().createPeer(app.operations(), "mut-1", "mut-1", SCENE, bothRefAndAddr))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

        // Portable scene import still rejects direct GB address
        ObjectNode importDoc = obj().put("formatVersion", "2").put("name", "portable");
        importDoc.putArray("devices");
        importDoc.putArray("groups");
        importDoc.putArray("recipes");
        ObjectNode badImportPeer = obj().put("name", "直连").put("source", "EXTERNAL").put("role", "GB_UPPER");
        badImportPeer.putObject("address").put("ip", "127.0.0.1").put("port", 5169);
        importDoc.putArray("peers").addObject().put("peerId", "P1").set("config", badImportPeer);
        byte[] raw = StrictJson.toBytes(importDoc);
        ObjectNode staged = callRoute("stageFile", Map.of(), Map.of(),
                obj().put("purpose", "SCENE").put("format", "JSON")
                        .put("sha256", StrictJson.sha256Hex(raw))
                        .put("contentBase64", Base64.getEncoder().encodeToString(raw)),
                null, null, false);
        ObjectNode importPreview = app.scenes().previewImport(
                obj().put("fileId", staged.required("fileId").asText()).put("name", "imported"), "fp-imp");
        assertThat(importPreview.path("executable").asBoolean()).isFalse();

        // Direct external GB_UPPER WITHOUT credentials -> device registration fails with MISSING_REFERENCE and sends no SIP
        ObjectNode noCredUpper = obj().put("name", "无凭据直连上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                .put("gbId", EXT_UPPER_GB);
        noCredUpper.putObject("address").put("ip", "127.0.0.1").put("port", 5171);
        String noCredId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), noCredUpper, null, null, false)
                .required("peerId").asText();
        MemoryUdp noCredDevUdp = queueUdp(5210);
        ObjectNode devNoCred = obj().put("name", "无凭据测试机").put("templateId", "fixed").put("startNow", true);
        devNoCred.putObject("overrides").putArray("protocols").add("GB28181");
        devNoCred.withObject("/overrides").putArray("uppers").addObject().put("peerId", noCredId);
        devNoCred.withObject("/overrides").putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5210);
        String devNoCredId = app.devices().createDeviceDirectly(SCENE, devNoCred, null);
        JsonNode noCredBinding = app.devices().getDevice(SCENE, devNoCredId).at("/status/bindings/0");
        assertThat(noCredBinding.path("state").asText()).isEqualTo("REJECTED");
        assertThat(noCredBinding.at("/issue/code").asText()).isEqualTo("MISSING_REFERENCE");
        assertThat(noCredDevUdp.outgoing).isEmpty();

        // Device registers to authorized direct external GB_UPPER (127.0.0.1:5169) with real SIP Digest 401 -> 200!
        MemoryUdp devUdp = queueUdp(5211);
        List<Integer> digestStatuses = new ArrayList<>();
        InetSocketAddress extAddr = new InetSocketAddress("127.0.0.1", 5169);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5211);
        // Simulate external Digest registrar responding on devUdp
        AtomicReference<String> nonceRef = new AtomicReference<>("nonce-p2a-direct");
        doAnswer(inv -> {
            DatagramPacket pkt = inv.getArgument(0);
            assertThat(pkt.getSocketAddress()).isEqualTo(extAddr);
            Request req = (Request) new gov.nist.javax.sip.parser.StringMsgParser()
                    .parseSIPMessage(Arrays.copyOfRange(pkt.getData(), pkt.getOffset(), pkt.getOffset() + pkt.getLength()),
                            true, true, null);
            if (Request.REGISTER.equals(req.getMethod())) {
                if (req.getHeader("Authorization") == null) {
                    Response challenge = SipRequestUtils.createResponse(401, req);
                    challenge.addHeader(SipRequestUtils.createHeader("WWW-Authenticate",
                            "Digest realm=\"3402000000\", nonce=\"" + nonceRef.get() + "\", algorithm=MD5, qop=\"auth\""));
                    digestStatuses.add(401);
                    devUdp.receive(challenge, extAddr);
                } else {
                    boolean valid = io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper
                            .doAuthenticatePlainTextPassword(req, SECRET);
                    int code = valid ? 200 : 403;
                    digestStatuses.add(code);
                    devUdp.receive(SipRequestUtils.createResponse(code, req), extAddr);
                }
            }
            return null;
        }).when(devUdp.socket).send(any());

        ObjectNode devReq = obj().put("name", "直连注册设备").put("templateId", "fixed").put("startNow", true);
        devReq.putObject("overrides").putArray("protocols").add("GB28181");
        devReq.withObject("/overrides").putArray("uppers").addObject().put("peerId", extUpperId);
        devReq.withObject("/overrides").putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5211);
        String devId = app.devices().createDeviceDirectly(SCENE, devReq, null);
        assertThat(digestStatuses).containsExactly(401, 200);
        assertThat(app.devices().getDevice(SCENE, devId).at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
        assertThat(devAddr.getPort()).isEqualTo(5211);
    }

    @Test
    void multiBatchCatalogAggregationEmptyMissingBatchLateBatchAndClearOnUnregister() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5172);
        String u1 = startLocalUpper("上级目录", UPPER1_GB, 5172);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5220);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5172);

        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 120, "cat-1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode reg = app.peers().registrations(SCENE, u1).get(0);
        String leaseId = reg.path("leaseId").asText();
        String labId = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg.path("target"), u1, "GB_DEVICE", leaseId, null),
                null, null, false).required("labId").asText();

        // 1. Multi-batch (3 batches, SumNum=3) with duplicate DeviceID in batch 2 and Chinese names
        CompletableFuture<ObjectNode> multiOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, catReq), devAddr);
        String sn1 = extractXmlTag(catReq, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn1, DEV_GB, 3, CH1_GB + "|东门枪机|ON"), 2), devAddr).getStatusCode()).isEqualTo(200);
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn1, DEV_GB, 3, CH1_GB + "|东门枪机|ON", CH2_GB + "|西门球机|OFF"), 3), devAddr).getStatusCode()).isEqualTo(200);
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn1, DEV_GB, 3, CH3_GB + "|北门半球|ON"), 4), devAddr).getStatusCode()).isEqualTo(200);

        ObjectNode op1 = multiOp.get(3, TimeUnit.SECONDS);
        assertThat(op1.path("state").asText()).isEqualTo("SUCCEEDED");
        ObjectNode qr1 = queryResult(labId, op1);
        assertThat(qr1.path("complete").asBoolean()).isTrue();
        assertThat(qr1.path("total").asInt()).isEqualTo(3);
        assertThat(qr1.path("entries")).extracting(e -> e.path("sharedCode").asText())
                .containsExactly(CH1_GB, CH2_GB, CH3_GB);
        assertThat(qr1.at("/entries/1/online").asBoolean()).isFalse();
        assertThat(qr1.at("/entries/0/target/peerId").asText()).isEqualTo(reg.at("/target/id").asText());

        ObjectNode cachedReg1 = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(cachedReg1.path("catalogComplete").asBoolean()).isTrue();
        assertThat(cachedReg1.path("channelCount").asInt()).isEqualTo(3);
        assertThat(cachedReg1.path("catalogChannels")).hasSize(3);

        // 2. Confirmed empty catalog (SumNum=0) -> complete=true, entries=[]
        CompletableFuture<ObjectNode> emptyOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq2 = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, catReq2), devAddr);
        String sn2 = extractXmlTag(catReq2, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn2, DEV_GB, 0), 5), devAddr).getStatusCode()).isEqualTo(200);
        ObjectNode qr2 = queryResult(labId, emptyOp.get(3, TimeUnit.SECONDS));
        assertThat(qr2.path("complete").asBoolean()).isTrue();
        assertThat(qr2.path("total").asInt()).isZero();
        assertThat(qr2.path("entries")).isEmpty();
        assertThat(qr2.has("issue")).isFalse();
        assertThat(app.peers().registrations(SCENE, u1).get(0).path("catalogComplete").asBoolean()).isTrue();
        assertThat(app.peers().registrations(SCENE, u1).get(0).path("catalogChannels")).isEmpty();

        // 3. Missing batch timeout -> preserves received entries, complete=false, TIMEOUT issue
        CompletableFuture<ObjectNode> partialOp = CompletableFuture.supplyAsync(() -> {
            try {
                return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(),
                        obj().put("type", "CATALOG").put("timeoutMs", 350), null, null, false);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq3 = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, catReq3), devAddr);
        String sn3 = extractXmlTag(catReq3, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn3, DEV_GB, 2, CH1_GB + "|部分通道1|ON"), 6), devAddr).getStatusCode()).isEqualTo(200);
        ObjectNode op3 = partialOp.get(3, TimeUnit.SECONDS);
        assertThat(op3.path("state").asText()).isEqualTo("FAILED");
        ObjectNode qr3 = queryResult(labId, op3);
        assertThat(qr3.path("complete").asBoolean()).isFalse();
        assertThat(qr3.path("entries")).hasSize(1);
        assertThat(qr3.at("/entries/0/sharedCode").asText()).isEqualTo(CH1_GB);
        assertThat(qr3.at("/issue/code").asText()).isEqualTo("TIMEOUT");
        ObjectNode partialReg = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(partialReg.path("catalogComplete").asBoolean()).isFalse();
        assertThat(partialReg.path("catalogChannels")).hasSize(1);

        // 4. Newer query succeeds with CH2; late batch from sn3 MUST NOT overwrite new query's catalog cache!
        CompletableFuture<ObjectNode> freshOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request catReq4 = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, catReq4), devAddr);
        String sn4 = extractXmlTag(catReq4, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn4, DEV_GB, 1, CH2_GB + "|最新通道2|ON"), 7), devAddr).getStatusCode()).isEqualTo(200);
        assertThat(freshOp.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");

        // Late batch for sn3 arrives -> rejected (481), cache remains [CH2] complete=true
        Response lateResp = udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn3, DEV_GB, 2, CH3_GB + "|迟到通道3|ON"), 8), devAddr);
        assertThat(lateResp.getStatusCode()).isEqualTo(481);
        ObjectNode latestReg = app.peers().registrations(SCENE, u1).get(0);
        assertThat(latestReg.path("catalogComplete").asBoolean()).isTrue();
        assertThat(latestReg.path("catalogChannels")).hasSize(1);
        assertThat(latestReg.at("/catalogChannels/0/sharedCode").asText()).isEqualTo(CH2_GB);

        // 5. Unregister clears catalog cache
        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 2, 0, "cat-1@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode unreg = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(unreg.at("/state/state").asText()).isEqualTo("MANUAL_OFF");
        assertThat(unreg.path("catalogComplete").asBoolean(true)).isFalse();
        assertThat(unreg.path("catalogChannels")).isEmpty();
    }

    @Test
    void c3AndC6ExternalManagedQueriesPtzChannelGuardRemoteDeviceDeniedAndInviteForLease() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5173);
        String u1 = startLocalUpper("上级C3C6", UPPER1_GB, 5173);
        InetSocketAddress extAddr = new InetSocketAddress("127.0.0.1", 5230);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5173);

        // Pre-create passive external GB_LOWER (C6)
        ObjectNode passiveLower = obj().put("name", "外部下级平台").put("source", "EXTERNAL").put("role", "GB_LOWER")
                .put("upperPeerId", u1).put("gbId", LOWER_GB);
        String lowerPeerId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), passiveLower, null, null, false)
                .required("peerId").asText();

        assertThat(udp.sendAndGetReply(buildRegister(LOWER_GB, UPPER1_GB, extAddr, uAddr, 1, 120, "c6@127.0.0.1"), extAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode reg = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(reg.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
        assertThat(reg.at("/target/id").asText()).isEqualTo(lowerPeerId);
        String leaseId = reg.path("leaseId").asText();

        // Before catalog query, selecting a channel for PTZ is rejected with 422 PRECONDITION
        String labUnannounced = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg.path("target"), u1, "GB_LOWER", leaseId, CH_UNANNOUNCED),
                null, null, false).required("labId").asText();
        assertThatThrownBy(() -> callRoute("remotePtz", Map.of("sceneId", SCENE, "labId", labUnannounced), Map.of(),
                obj().put("action", "STOP"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
        assertThat(udp.outgoing).isEmpty();

        // Open device-level lab and query Catalog, DeviceInfo, DeviceStatus
        String labBase = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg.path("target"), u1, "GB_LOWER", leaseId, null),
                null, null, false).required("labId").asText();

        // Catalog -> announces CH1_GB only
        CompletableFuture<ObjectNode> qCat = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labBase), Map.of(), obj().put("type", "CATALOG"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request reqCat = (Request) udp.pollOutgoing(extAddr);
        udp.receive(SipRequestUtils.createResponse(200, reqCat), extAddr);
        assertThat(udp.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, extAddr, uAddr,
                catalogResponseXml(extractXmlTag(reqCat, "SN"), LOWER_GB, 1, CH1_GB + "|共享通道1|ON"), 2), extAddr)
                .getStatusCode()).isEqualTo(200);
        assertThat(qCat.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");

        // DeviceInfo
        CompletableFuture<ObjectNode> qInfo = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labBase), Map.of(), obj().put("type", "DEVICE_INFO"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request reqInfo = (Request) udp.pollOutgoing(extAddr);
        udp.receive(SipRequestUtils.createResponse(200, reqInfo), extAddr);
        String infoXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><CmdType>DeviceInfo</CmdType><SN>"
                + extractXmlTag(reqInfo, "SN") + "</SN><DeviceID>" + LOWER_GB
                + "</DeviceID><Result>OK</Result><DeviceName>ExternalLower</DeviceName><Manufacturer>ExtVendor</Manufacturer></Response>";
        assertThat(udp.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, extAddr, uAddr, infoXml, 3), extAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode qrInfo = queryResult(labBase, qInfo.get(3, TimeUnit.SECONDS));
        assertThat(qrInfo.path("complete").asBoolean()).isTrue();
        assertThat(qrInfo.at("/entries/0/target/kind").asText()).isEqualTo("PEER");
        assertThat(qrInfo.at("/entries/0/name").asText()).isEqualTo("ExternalLower");

        // DeviceStatus
        CompletableFuture<ObjectNode> qStat = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labBase), Map.of(), obj().put("type", "STATUS"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request reqStat = (Request) udp.pollOutgoing(extAddr);
        udp.receive(SipRequestUtils.createResponse(200, reqStat), extAddr);
        String statXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><CmdType>DeviceStatus</CmdType><SN>"
                + extractXmlTag(reqStat, "SN") + "</SN><DeviceID>" + LOWER_GB
                + "</DeviceID><Result>OK</Result><Online>ONLINE</Online><Status>OK</Status></Response>";
        assertThat(udp.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, extAddr, uAddr, statXml, 4), extAddr)
                .getStatusCode()).isEqualTo(200);
        assertThat(queryResult(labBase, qStat.get(3, TimeUnit.SECONDS)).at("/entries/0/online").asBoolean()).isTrue();

        // After complete catalog, selecting UNANNOUNCED channel is rejected with 403 NOT_SHARED!
        assertThatThrownBy(() -> callRoute("remotePtz", Map.of("sceneId", SCENE, "labId", labUnannounced), Map.of(),
                obj().put("action", "STOP"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(403, "NOT_SHARED");
        assertThat(udp.outgoing).isEmpty();

        // remoteDevice is strictly forbidden for external targets (422 ROLE_MISMATCH)
        assertThatThrownBy(() -> callRoute("remoteDevice", Map.of("sceneId", SCENE, "labId", labBase), Map.of(),
                obj().put("action", "RESTART"), null, null, false))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(422, "ROLE_MISMATCH");
        assertThat(udp.outgoing).isEmpty();

        // Open channel lab for announced CH1_GB -> real SIP PTZ, RecordInfo, and PresetQuery!
        String labCh1 = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg.path("target"), u1, "GB_LOWER", leaseId, CH1_GB),
                null, null, false).required("labId").asText();

        // Real SIP PTZ to announced CH1_GB
        CompletableFuture<ObjectNode> ptzOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("remotePtz", Map.of("sceneId", SCENE, "labId", labCh1), Map.of(), obj().put("action", "STOP"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request ptzReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(requestUser(ptzReq)).isEqualTo(CH1_GB);
        assertThat(extractXmlTag(ptzReq, "DeviceID")).isEqualTo(CH1_GB);
        udp.receive(SipRequestUtils.createResponse(200, ptzReq), extAddr);
        assertThat(ptzOp.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");

        // Real SIP PresetQuery to announced CH1_GB
        CompletableFuture<ObjectNode> presetOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labCh1), Map.of(), obj().put("type", "PRESETS"), null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request presetReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(requestUser(presetReq)).isEqualTo(CH1_GB);
        udp.receive(SipRequestUtils.createResponse(200, presetReq), extAddr);
        String presetXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><CmdType>PresetQuery</CmdType><SN>"
                + extractXmlTag(presetReq, "SN") + "</SN><DeviceID>" + CH1_GB
                + "</DeviceID><SumNum>1</SumNum><PresetList Num=\"1\"><Item><PresetID>1</PresetID><PresetName>入口</PresetName></Item></PresetList></Response>";
        assertThat(udp.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, extAddr, uAddr, presetXml, 5), extAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode qrPreset = queryResult(labCh1, presetOp.get(3, TimeUnit.SECONDS));
        assertThat(qrPreset.path("complete").asBoolean()).isTrue();
        assertThat(qrPreset.at("/entries/0/target/peerId").asText()).isEqualTo(lowerPeerId);

        // Real SIP RecordInfo to announced CH1_GB
        ObjectNode recBody = obj().put("type", "RECORDINGS");
        recBody.putObject("window").put("start", "2026-12-26T00:00:00Z").put("end", "2026-12-26T01:00:00Z");
        CompletableFuture<ObjectNode> recOp = CompletableFuture.supplyAsync(() -> {
            try { return callRoute("query", Map.of("sceneId", SCENE, "labId", labCh1), Map.of(), recBody, null, null, false); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        Request recReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(requestUser(recReq)).isEqualTo(CH1_GB);
        udp.receive(SipRequestUtils.createResponse(200, recReq), extAddr);
        String recXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Response><CmdType>RecordInfo</CmdType><SN>"
                + extractXmlTag(recReq, "SN") + "</SN><DeviceID>" + CH1_GB
                + "</DeviceID><SumNum>1</SumNum><RecordList Num=\"1\"><Item><DeviceID>" + CH1_GB
                + "</DeviceID><Name>SEG-EXT-1</Name><StartTime>2026-12-26T00:10:00Z</StartTime>"
                + "<EndTime>2026-12-26T00:20:00Z</EndTime></Item></RecordList></Response>";
        assertThat(udp.sendAndGetReply(buildMessage(LOWER_GB, UPPER1_GB, extAddr, uAddr, recXml, 6), extAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode qrRec = queryResult(labCh1, recOp.get(3, TimeUnit.SECONDS));
        assertThat(qrRec.path("complete").asBoolean()).isTrue();
        assertThat(qrRec.at("/entries/0/segment/segmentId").asText()).isEqualTo("SEG-EXT-1");

        // Parallel media branch helper: registeredClientByLease & inviteLiveForLease + sendBye!
        LoopbackProtocolRegistry.GbUpperController ctrl = app.adapterBundle().registry().upperController(u1);
        var leaseClient = ctrl.registeredClientByLease(leaseId);
        assertThat(leaseClient).isNotNull();
        assertThat(leaseClient.deviceGbId()).isEqualTo(LOWER_GB);
        assertThat(leaseClient.source()).isEqualTo(extAddr);
        assertThat(leaseClient.leaseId()).isEqualTo(leaseId);

        List<MediaSessionGateway.WireStep> trace = new ArrayList<>();
        CompletableFuture<LoopbackProtocolRegistry.GbUpperController.InviteHandle> invFut =
                CompletableFuture.supplyAsync(() -> ctrl.inviteLiveForLease(
                        leaseId, CH1_GB, 19000, 100001L, "UDP", "LIVE", 2000, trace::add));
        Request invReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(invReq.getMethod()).isEqualTo(Request.INVITE);
        assertThat(requestUser(invReq)).isEqualTo(CH1_GB);
        Response ok200 = SipRequestUtils.createResponse(200, invReq);
        ((ToHeader) ok200.getHeader(ToHeader.NAME)).setTag("ext-to-tag");
        String sdp = "v=0\r\ns=Play\r\nc=IN IP4 127.0.0.1\r\nm=video 19002 RTP/AVP 96\r\ny=0000100001\r\n";
        ok200.setContent(sdp.getBytes(StandardCharsets.US_ASCII), SipRequestUtils.createContentTypeHeader("application", "sdp"));
        udp.receive(ok200, extAddr);
        Request ackReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(ackReq.getMethod()).isEqualTo(Request.ACK);

        var handle = invFut.get(3, TimeUnit.SECONDS);
        assertThat(handle.sipStatus()).isEqualTo(200);
        assertThat(handle.dialogId()).isNotBlank();
        assertThat(handle.remotePort()).isEqualTo(19002);
        assertThat(trace).hasSize(3);

        // BYE closes the dialog on the external client
        CompletableFuture<Boolean> byeFut = CompletableFuture.supplyAsync(() -> ctrl.sendBye(handle.dialogId(), 2000));
        Request byeReq = (Request) udp.pollOutgoing(extAddr);
        assertThat(byeReq.getMethod()).isEqualTo(Request.BYE);
        udp.receive(SipRequestUtils.createResponse(200, byeReq), extAddr);
        assertThat(byeFut.get(3, TimeUnit.SECONDS)).isTrue();

        // After lease expiry, registeredClientByLease returns null & inviteLiveForLease fails 404 without sending SIP
        clock.advanceSeconds(130);
        assertThat(ctrl.registeredClientByLease(leaseId)).isNull();
        var expiredInv = ctrl.inviteLiveForLease(leaseId, CH1_GB, 19000, 100002L, "UDP", "LIVE", 1000, null);
        assertThat(expiredInv.sipStatus()).isEqualTo(404);
        assertThat(expiredInv.dialogId()).isNull();
        assertThat(udp.outgoing).isEmpty();
    }

    @Test
    void allowPrivatePermitsPrivateDirectIpWhileStillForbiddingWildcardAndPublicAndDirectExternalDeviceMatchesSource() throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.allowPrivate", "true");
        startApp(props);
        MemoryUdp udp = queueUdp(5175);
        String u1 = startLocalUpper("上级私网", UPPER1_GB, 5175);

        // Private IPv4 allowed when v2.allowPrivate=true
        ObjectNode privUpper = obj().put("name", "私网直连上级").put("source", "EXTERNAL").put("role", "GB_UPPER")
                .put("gbId", EXT_UPPER_GB).put("password", SECRET);
        privUpper.putObject("address").put("ip", "10.10.20.30").put("port", 5060);
        String privId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), privUpper, null, null, false)
                .required("peerId").asText();
        assertThat(app.peers().getPeer(SCENE, privId).at("/active/address/ip").asText()).isEqualTo("10.10.20.30");

        // 0.0.0.0 and public IP STILL rejected even when v2.allowPrivate=true!
        for (String forbidden : List.of("0.0.0.0", "192.0.2.99")) {
            ObjectNode bad = obj().put("name", "禁止地址").put("source", "EXTERNAL").put("role", "GB_UPPER")
                    .put("gbId", EXT_UPPER_GB).put("password", SECRET);
            bad.putObject("address").put("ip", forbidden).put("port", 5060);
            assertThatThrownBy(() -> callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), bad, null, null, false))
                    .isInstanceOf(V2Exception.class).extracting("httpStatus", "code", "field")
                    .containsExactly(403, "TARGET_DENIED", "/address/ip");
        }

        // Direct external GB_DEVICE with address(127.0.0.1, 5240) matches inbound registration ONLY from exact ip:port
        ObjectNode directDev = obj().put("name", "直连外部设备").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("gbId", DEV_GB);
        directDev.putObject("address").put("ip", "127.0.0.1").put("port", 5240);
        String directDevId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), directDev, null, null, false)
                .required("peerId").asText();

        InetSocketAddress wrongPort = new InetSocketAddress("127.0.0.1", 5241);
        InetSocketAddress exactPort = new InetSocketAddress("127.0.0.1", 5240);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5175);

        // Registration from mismatched port stays DYNAMIC_EXTERNAL
        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, wrongPort, uAddr, 1, 60, "mismatch@127.0.0.1"), wrongPort)
                .getStatusCode()).isEqualTo(200);
        assertThat(app.peers().registrations(SCENE, u1).get(0).path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");

        // Unregister mismatched port, register from exact port -> promoted to EXTERNAL_PEER!
        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, wrongPort, uAddr, 2, 0, "mismatch@127.0.0.1"), wrongPort)
                .getStatusCode()).isEqualTo(200);
        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, exactPort, uAddr, 1, 120, "exact@127.0.0.1"), exactPort)
                .getStatusCode()).isEqualTo(200);
        ObjectNode matched = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(matched.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
        assertThat(matched.at("/target/id").asText()).isEqualTo(directDevId);
        assertThat(matched.path("resolvedRole").asText()).isEqualTo("GB_DEVICE");
    }

    @Test
    void backupRestoreNeverResurrectsLiveLeaseAndPassiveUpperCannotBeDeletedWhileReferenced() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5176);
        String u1 = startLocalUpper("上级备份", UPPER1_GB, 5176);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5250);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5176);

        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 120, "bk@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode reg = app.peers().registrations(SCENE, u1).get(0);
        ObjectNode save = obj().put("name", "被动保存设备").put("source", "EXTERNAL").put("role", "GB_DEVICE")
                .put("upperPeerId", u1).put("gbId", DEV_GB);
        ObjectNode ref = save.putObject("registrationRef");
        ref.set("target", reg.path("target").deepCopy());
        ref.put("runId", reg.path("runId").asText()).put("upperGeneration", reg.path("upperGeneration").asLong())
                .put("leaseId", reg.path("leaseId").asText());
        String savedId = callRoute("createPeer", Map.of("sceneId", SCENE), Map.of(), save, null, null, false)
                .required("peerId").asText();

        // Local upper cannot be deleted while referenced by passive external peer
        ObjectNode delPreview = callRoute("deletePeer", Map.of("sceneId", SCENE, "peerId", u1), Map.of(),
                obj().put("confirm", "DELETE"), 1L, null, false);
        assertThat(delPreview.path("executable").asBoolean()).isFalse();
        assertThat(delPreview.at("/issues/0/code").asText()).isEqualTo("RESOURCE_CONFLICT");

        // Backup while live lease exists, then restore -> no lease resurrected!
        ObjectNode bkOp = callRoute("backup", Map.of(), Map.of(), obj().put("name", "lease-backup"), null, null, false);
        String bkId = bkOp.at("/results/0/target/id").asText();
        String sha = callRoute("backups", Map.of(), Map.of(), null, null, null, false).at("/items/0/sha256").asText();
        ObjectNode restoreBody = obj().put("confirm", "RESTORE").put("sha256", sha);
        String restorePlan = callRoute("restore", Map.of("backupId", bkId), Map.of(), restoreBody, null, null, false)
                .required("planId").asText();
        ObjectNode restoreOp = callRoute("restore", Map.of("backupId", bkId), Map.of(), restoreBody, null, restorePlan, true);
        assertThat(restoreOp.path("state").asText()).isEqualTo("SUCCEEDED");

        // After restore, passive peer exists without registrationRef and upper has ZERO leases (even after restart!)
        assertThat(app.peers().getPeer(SCENE, savedId).at("/active/upperPeerId").asText()).isEqualTo(u1);
        assertThat(app.peers().registrations(SCENE, u1)).isEmpty();
        queueUdp(5176);
        callRoute("peerPower", Map.of("sceneId", SCENE, "peerId", u1), Map.of(), obj().put("action", "START"), null, null, false);
        assertThat(app.peers().registrations(SCENE, u1)).isEmpty();
    }

    @Test
    void concurrentOlderCatalogTimeoutCannotOverwriteNewerCompletedCatalog() throws Exception {
        startApp(null);
        MemoryUdp udp = queueUdp(5177);
        String u1 = startLocalUpper("上级并发目录", UPPER1_GB, 5177);
        InetSocketAddress devAddr = new InetSocketAddress("127.0.0.1", 5260);
        InetSocketAddress uAddr = new InetSocketAddress("127.0.0.1", 5177);

        assertThat(udp.sendAndGetReply(buildRegister(DEV_GB, UPPER1_GB, devAddr, uAddr, 1, 120, "conc@127.0.0.1"), devAddr)
                .getStatusCode()).isEqualTo(200);
        ObjectNode reg = app.peers().registrations(SCENE, u1).get(0);
        String labId = callRoute("openLab", Map.of("sceneId", SCENE), Map.of(),
                openLabInput((ObjectNode) reg.path("target"), u1, "GB_DEVICE", reg.path("leaseId").asText(), null),
                null, null, false).required("labId").asText();

        // Start Query 1 (slower timeout=600ms, receives 1 of 2 items -> waits for missing 2nd batch)
        CompletableFuture<ObjectNode> slowQ1 = CompletableFuture.supplyAsync(() -> {
            try {
                return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(),
                        obj().put("type", "CATALOG").put("timeoutMs", 600), null, null, false);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        Request req1 = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, req1), devAddr);
        String sn1 = extractXmlTag(req1, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn1, DEV_GB, 2, CH1_GB + "|旧部分1|ON"), 2), devAddr).getStatusCode()).isEqualTo(200);

        // Start Query 2 BEFORE Query 1 times out, and complete Query 2 immediately with CH3!
        CompletableFuture<ObjectNode> fastQ2 = CompletableFuture.supplyAsync(() -> {
            try {
                return callRoute("query", Map.of("sceneId", SCENE, "labId", labId), Map.of(),
                        obj().put("type", "CATALOG").put("timeoutMs", 1500), null, null, false);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        Request req2 = (Request) udp.pollOutgoing(devAddr);
        udp.receive(SipRequestUtils.createResponse(200, req2), devAddr);
        String sn2 = extractXmlTag(req2, "SN");
        assertThat(udp.sendAndGetReply(buildMessage(DEV_GB, UPPER1_GB, devAddr, uAddr,
                catalogResponseXml(sn2, DEV_GB, 1, CH3_GB + "|新完整3|ON"), 3), devAddr).getStatusCode()).isEqualTo(200);

        assertThat(fastQ2.get(3, TimeUnit.SECONDS).path("state").asText()).isEqualTo("SUCCEEDED");
        // Now wait for slowQ1 to time out
        ObjectNode op1 = slowQ1.get(3, TimeUnit.SECONDS);
        assertThat(op1.path("state").asText()).isEqualTo("FAILED");

        // Lease catalog cache MUST still hold fastQ2's newer complete result [CH3], NOT slowQ1's partial [CH1]!
        ObjectNode latest = schema("DS2Registration", app.peers().registrations(SCENE, u1).get(0));
        assertThat(latest.path("catalogComplete").asBoolean()).isTrue();
        assertThat(latest.path("catalogChannels")).hasSize(1);
        assertThat(latest.at("/catalogChannels/0/sharedCode").asText()).isEqualTo(CH3_GB);
    }
}
