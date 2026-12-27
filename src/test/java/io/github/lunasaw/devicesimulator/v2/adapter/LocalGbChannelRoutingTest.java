package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.message.Request;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.lunasaw.devicesimulator.v2.adapter.LoopbackSipSupport.*;
import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

/** Both SIP workers use in-memory datagrams. Only U1's C2 is shared, under a binding-specific code. */
class LocalGbChannelRoutingTest {
    private static final String SHARED = "34020000001319990002";
    private static final String PRIVATE = "34020000001310000001";
    private static final String LOCAL = "34020000001310000002";
    private static final String OTHER_UPPER = "34020000002000000002";
    private static final InetSocketAddress UPPER = new InetSocketAddress("127.0.0.1", 5060);
    private static final String START = "2026-12-26T00:00:00Z";
    private static final String END = "2026-12-26T01:00:00Z";
    private static final String STOP = "<PTZCmd>A50F0100000000B5</PTZCmd>";
    private static final String BOOT = "<TeleBoot>Boot</TeleBoot>";

    private UpperSipFixture sip;
    private LoopbackDeviceProtocolGateway device;
    private Udp wire;
    private final DeviceProtocolGateway.DeviceStateBridge bridge = mock(DeviceProtocolGateway.DeviceStateBridge.class);
    private final ObjectNode upper = obj().put("peerId", "U1");

    private static ObjectNode grant(String channel, String code) {
        return obj().put("channelId", channel).put("gbId", code);
    }

    @BeforeEach void start() throws Exception {
        sip = new UpperSipFixture();
        sip.startNone();
        sip.registry.setGbUpperResolver((deviceId, peerId, credentialRef) -> {
            var endpoint = sip.registry.peer(peerId);
            if (!"D1".equals(deviceId) || !"U1".equals(peerId) || endpoint == null || credentialRef != null) return null;
            return new LoopbackProtocolRegistry.GbUpper(false, null, endpoint.serverId(), null);
        });
        wire = sip.useSocket(SOURCE.getPort());
        device = new LoopbackDeviceProtocolGateway(sip.registry);
        device.attachStateBridge(bridge);
        ObjectNode config = obj();
        config.putObject("identity").put("gbId", DEVICE);
        config.putObject("clock").put("timeZone", "Asia/Shanghai");
        config.putArray("channels").add(grant("C1", PRIVATE)).add(grant("C2", LOCAL));
        // The same code means C1 on another binding. A global reverse lookup would return C1.
        var uppers = config.putArray("uppers");
        uppers.addObject().put("peerId", "U2").putArray("grants").add(grant("C1", SHARED));
        upper.putArray("grants").add(grant("C2", SHARED));
        uppers.add(upper);
        when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of(grant("C2", SHARED)));
        when(bridge.isChannelGranted("D1", "U1", "C2")).thenReturn(true);
        device.startProtocol("D1", "GB28181", config, 1);
    }

    private void bind() throws Exception {
        var registration = CompletableFuture.supplyAsync(() -> device.registerBinding("D1", "B1", upper, 1));
        var reply = sip.udp.reply((Request) wire.next(UPPER));
        assertThat(reply.getStatusCode()).isEqualTo(200);
        wire.receive(reply, UPPER);
        assertThat(registration.get(3, TimeUnit.SECONDS).state()).isEqualTo("REGISTERED");
        device.setBindingHeartbeatPaused("D1", "B1", true, 1);
    }

    @AfterEach void close() {
        if (device != null) device.close();
        if (sip != null) sip.close();
    }

    private PeerProtocolGateway.QueryOutcome query(String type, String channel) {
        ObjectNode body = obj().put("type", type);
        if ("RECORDINGS".equals(type)) body.putObject("window").put("start", START).put("end", END);
        return sip.gateway.queryPeerDetailed("S1", "U1", "D1", channel, "GB28181", type, body);
    }

    private Request forwardQuery() throws Exception {
        Request request = (Request) sip.udp.next(SOURCE);
        var receipt = wire.reply(request, UPPER);
        sip.udp.receive(receipt, SOURCE);
        assertThat(receipt.getStatusCode()).isEqualTo(200);
        var business = (Request) wire.next(UPPER);
        var ack = sip.udp.reply(business);
        wire.receive(ack, UPPER);
        assertThat(ack.getStatusCode()).isEqualTo(200);
        return request;
    }

    @ParameterizedTest @ValueSource(strings = {"RECORDINGS", "PRESETS"})
    void onlyTheGrantedChannelCanSupplyQueryResults(String type) throws Exception {
        bind();
        ObjectNode view = obj();
        var channels = view.putObject("status").putArray("channels");
        for (String id : List.of("C1", "C2")) {
            channels.addObject().put("channelId", id).putObject("ptz").putArray("presets")
                    .addObject().put("presetId", id).put("name", "from-" + id);
            var segment = obj().put("segmentId", "from-" + id);
            segment.putObject("window").put("start", START).put("end", END);
            when(bridge.archiveSegments("D1", id, START, END)).thenReturn(List.of(segment));
        }
        when(bridge.deviceView("D1")).thenReturn(view);
        var future = CompletableFuture.supplyAsync(() -> query(type, "C2"));
        Request request = forwardQuery();
        var result = future.get(3, TimeUnit.SECONDS);
        assertThat(result.complete()).isTrue();
        assertThat(result.entries()).hasSize(1);
        ObjectNode row = result.entries().get(0);
        assertAll(
                () -> assertThat(requestUser(request)).isEqualTo(SHARED),
                () -> assertThat(toUser(request)).isEqualTo(SHARED),
                () -> assertThat(parseManscdpXml(request.getRawContent()).deviceId()).isEqualTo(SHARED),
                () -> assertThat(row.at("/target/id").asText()).isEqualTo("C2"),
                () -> assertThat(row.path("name").asText()).isEqualTo("from-C2"));
    }

    @ParameterizedTest @ValueSource(strings = {"CATALOG", "DEVICE_INFO", "STATUS"})
    void deviceQueriesStillWorkWithoutAChannel(String type) throws Exception {
        bind();
        var future = CompletableFuture.supplyAsync(() -> query(type, null));
        Request request = forwardQuery();
        assertThat(requestUser(request)).isEqualTo(DEVICE);
        var result = future.get(3, TimeUnit.SECONDS);
        assertThat(result.complete()).isTrue();
        if ("CATALOG".equals(type)) {
            assertThat(result.entries()).singleElement().satisfies(row -> {
                assertThat(row.at("/target/id").asText()).isEqualTo("C2");
                assertThat(row.path("sharedCode").asText()).isEqualTo(SHARED);
            });
        }
    }

    @ParameterizedTest @ValueSource(strings = {"absent", "device", "duplicateCode", "duplicateChannel", "invalid"})
    void noQueryIsSentWithoutAUniqueCurrentChannel(String problem) throws Exception {
        bind();
        List<ObjectNode> grants = switch (problem) {
            case "device" -> List.of(grant("C2", DEVICE));
            case "duplicateCode" -> List.of(grant("C2", SHARED), grant("C1", SHARED));
            case "duplicateChannel" -> List.of(grant("C2", SHARED), grant("C2", LOCAL));
            case "invalid" -> List.of(grant("C2", "C2"));
            default -> List.of();
        };
        when(bridge.grantedChannels("D1", "U1")).thenReturn(grants);
        var result = query("PRESETS", "C2");
        assertThat(result.complete()).isFalse();
        assertThat(sip.udp.outgoing).isEmpty();
    }

    private Request request(String server, String target, String xml) throws Exception {
        var from = FromDevice.getInstance(server, "127.0.0.1", 5060, "UDP");
        var to = ToDevice.getInstance(target, "127.0.0.1", 5062, "UDP");
        Request request = SipRequestBuilderFactory.createMessageRequest(from, to, xml, "inbound@127.0.0.1");
        assignSequenceAndBranch(request, 10);
        return request;
    }

    @ParameterizedTest @CsvSource({"RecordInfo,device", "RecordInfo,unknown", "PresetQuery,local",
            "PresetQuery,private", "PresetQuery,duplicate", "RecordInfo,mismatch", "PresetQuery,revoked"})
    void deviceRefusesAnUnmappedOrAmbiguousQueryBeforeReadingState(String type, String problem) throws Exception {
        bind();
        String target = switch (problem) {
            case "device" -> DEVICE;
            case "local" -> LOCAL;
            case "private" -> PRIVATE;
            case "unknown" -> OTHER;
            default -> SHARED;
        };
        if ("duplicate".equals(problem)) {
            when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of(grant("C2", SHARED), grant("C1", SHARED)));
        }
        if ("revoked".equals(problem)) when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of());
        var req = request(SERVER, "mismatch".equals(problem) ? PRIVATE : target, manscdp("Query", type, "7", target, ""));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(403);
        verify(bridge, never()).deviceView(any());
        verify(bridge, never()).archiveSegments(any(), any(), any(), any());
    }

    @ParameterizedTest @CsvSource({"ptz,missing", "boot,missing", "ptz,wrongServer", "boot,wrongPort",
            "boot,wrongHost", "ptz,unknown", "boot,unknown", "ptz,device", "boot,channel", "ptz,local",
            "ptz,mismatch", "boot,mismatch", "ptz,revoked", "ptz,duplicate"})
    void invalidControlNeverReachesPhysicalState(String command, String problem) throws Exception {
        if (!"missing".equals(problem)) bind();
        if ("revoked".equals(problem)) when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of());
        if ("duplicate".equals(problem)) {
            when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of(grant("C2", SHARED), grant("C1", SHARED)));
        }
        boolean ptz = "ptz".equals(command);
        String target = switch (problem) {
            case "unknown" -> OTHER;
            case "local" -> LOCAL;
            case "device" -> DEVICE;
            case "channel" -> SHARED;
            default -> ptz ? SHARED : DEVICE;
        };
        String server = "wrongServer".equals(problem) ? OTHER_UPPER : SERVER;
        var source = switch (problem) {
            case "wrongPort" -> new InetSocketAddress("127.0.0.1", 5001);
            case "wrongHost" -> new InetSocketAddress("127.0.0.2", 5060);
            default -> UPPER;
        };
        var req = request(server, "mismatch".equals(problem) ? PRIVATE : target,
                manscdp("Control", "DeviceControl", "8", target, ptz ? STOP : BOOT));
        int status = wire.reply(req, source).getStatusCode();
        assertAll(
                () -> assertThat(status).isEqualTo(403),
                () -> verify(bridge, never()).applyProtocolPtz(any(), any(), any()),
                () -> verify(bridge, never()).applyProtocolReboot(any()));
    }

    @Test void validPtzUsesTheBindingAliasEvenWhenAnotherUpperUsesItForC1() throws Exception {
        bind();
        var req = request(SERVER, SHARED, manscdp("Control", "DeviceControl", "8", SHARED, STOP));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(200);
        verify(bridge).applyProtocolPtz("D1", "C2", obj().put("action", "STOP"));
    }

    @Test void platformCanAddressTheDeviceAndControlAnExplicitlyGrantedChannel() throws Exception {
        bind();
        var req = request(SERVER, DEVICE, manscdp("Control", "DeviceControl", "20", SHARED, STOP));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(200);
        verify(bridge).applyProtocolPtz("D1", "C2", obj().put("action", "STOP"));
    }

    @ParameterizedTest @ValueSource(strings = {PRIVATE, LOCAL, OTHER, DEVICE})
    void deviceAddressCannotSelectAnUnsharedChannel(String target) throws Exception {
        bind();
        var req = request(SERVER, DEVICE, manscdp("Control", "DeviceControl", "21", target, STOP));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(403);
        verify(bridge, never()).applyProtocolPtz(any(), any(), any());
    }

    @Test void platformQueriesRecordsInDeviceLocalTimeViaItsRegisteredAddress() throws Exception {
        bind();
        var segment = obj().put("segmentId", "clip");
        segment.putObject("window").put("start", START).put("end", END);
        when(bridge.archiveSegments("D1", "C2", START, END)).thenReturn(List.of(segment));
        String start = "<StartTime>2026-12-26T08:00:00</StartTime>";
        String end = "<EndTime>2026-12-26T09:00:00</EndTime>";
        var req = request(SERVER, DEVICE, manscdp("Query", "RecordInfo", "22", SHARED, start + end));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(200);
        var result = (Request) wire.next(UPPER);
        wire.receive(SipRequestUtils.createResponse(200, result), UPPER);
        assertThat(new String(result.getRawContent(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("<DeviceID>" + SHARED + "</DeviceID>", "<SumNum>1</SumNum>", start, end);
        verify(bridge).archiveSegments("D1", "C2", START, END);
    }

    @Test void validRebootIsAddressedToTheBoundDevice() throws Exception {
        bind();
        var req = request(SERVER, DEVICE, manscdp("Control", "DeviceControl", "8", DEVICE, BOOT));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(200);
        verify(bridge).applyProtocolReboot("D1");
    }

    @Test void aChangedAliasCannotRedirectTheAuthorizedQuery() throws Exception {
        bind();
        var result = sip.gateway.queryPeerDetailed("S1", "U1", "D1", "C2", LOCAL, "GB28181", "PRESETS", obj());
        assertThat(result.issue().path("code").asText()).isEqualTo("NOT_SHARED");
        assertThat(sip.udp.outgoing).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"wrong", "missing", "revoked"})
    void queryCannotRelabelAnUnconfirmedChannelItem(String problem) throws Exception {
        bind();
        var future = CompletableFuture.supplyAsync(() -> query("RECORDINGS", "C2"));
        Request req = (Request) sip.udp.next(SOURCE);
        sip.udp.receive(SipRequestUtils.createResponse(200, req), SOURCE);
        var xml = parseManscdpXml(req.getRawContent());
        if ("revoked".equals(problem)) when(bridge.grantedChannels("D1", "U1")).thenReturn(List.of());
        String itemId = "missing".equals(problem) ? "" : xmlTag("DeviceID", "wrong".equals(problem) ? PRIVATE : SHARED);
        var response = manscdp("Response", "RecordInfo", xml.sn(), xml.deviceId(),
                "<SumNum>1</SumNum><RecordList><Item>" + itemId + "<Name>private</Name></Item></RecordList>");
        sip.udp.reply(message(DEVICE, response, 15));
        var result = future.get(3, TimeUnit.SECONDS);
        assertThat(result.complete()).isFalse();
        assertThat(result.entries()).isEmpty();
    }

    @Test void unregisteredBindingCannotRebootTheDevice() throws Exception {
        bind();
        var closed = CompletableFuture.runAsync(() -> device.unregisterBinding("D1", "B1", 1));
        wire.receive(sip.udp.reply((Request) wire.next(UPPER)), UPPER);
        closed.get(3, TimeUnit.SECONDS);
        var req = request(SERVER, DEVICE, manscdp("Control", "DeviceControl", "9", DEVICE, BOOT));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(403);
        verify(bridge, never()).applyProtocolReboot(any());
    }

    @Test void rejectedPtzInstructionMustNotBecomeAStop() throws Exception {
        bind();
        var req = request(SERVER, SHARED, manscdp("Control", "DeviceControl", "9", SHARED,
                "<PTZCmd>A50F0140000000F5</PTZCmd>"));
        assertThat(wire.reply(req, UPPER).getStatusCode()).isEqualTo(400);
        verify(bridge, never()).applyProtocolPtz(any(), any(), any());
    }

    @Test void gotoCannotTurnIntoASuccessfulStopOnTheWire() throws Exception {
        bind();
        var command = obj().put("action", "GOTO");
        command.putObject("pose").put("panDeg", 45).put("tiltDeg", 20).put("zoom", 2);
        boolean sent = sip.gateway.sendRemotePtz("S1", "U1", "D1", "C2", "GB28181", command);
        assertThat(sent).isFalse();
        assertThat(sip.udp.outgoing).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"GOTO", "UNKNOWN", "CRUISE", "SCAN", "MOVE", ""})
    void codecRejectsCommandsThatCannotBeCarriedByOneInstruction(String action) {
        assertThatThrownBy(() -> encodeGbPtzHex(obj().put("action", action)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest @ValueSource(strings = {"gate", "0", "P256", "other1", "-2", "123456789012345"})
    void presetCannotBeSilentlyRedirectedToAnotherId(String id) {
        assertThatThrownBy(() -> encodeGbPtzHex(obj().put("action", "CALL_PRESET").put("presetId", id)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest @CsvSource({"SAVE_PRESET,p1,P1", "CALL_PRESET,99,P99", "DELETE_PRESET,P255,P255"})
    void numericPresetCommandsKeepTheirActionAndSlot(String action, String id, String slot) {
        var command = obj().put("action", action).put("presetId", id);
        var decoded = decodeGbPtzHex(encodeGbPtzHex(command));
        assertThat(decoded.path("action").asText()).isEqualTo(action);
        assertThat(decoded.path("presetId").asText()).isEqualTo(slot);
    }

    @ParameterizedTest @ValueSource(strings = {"A50F0140000000F5", "A50F0103000000B8", "A50F018200000037",
            "A50F0200000000B6", "A50E0100000000B4"})
    void invalidOrUnsupportedInstructionsAreNotStopOrMove(String hex) {
        assertThatThrownBy(() -> decodeGbPtzHex(hex)).isInstanceOf(IllegalArgumentException.class);
    }
}
