package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.lunasaw.devicesimulator.v2.adapter.RegistrationIdentityTest.link;
import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** C1. Run both SIP workers and the control-plane read models. Only datagram transport is in memory. */
class LocalGbAlarmDeliveryTest {
    private static final String SHARED = "34020000001319990002";
    @TempDir Path dir;
    private UpperSipFixture sip;
    private Udp wire;
    private V2Application app;
    private OpenApiSchemaValidator schema;
    private String peerId;
    private String deviceId;
    private String operationId;

    @AfterEach void close() {
        try { if (app != null) app.close(); }
        finally { if (sip != null) sip.close(); }
    }

    private void open(DeviceProtocolGateway substitute) throws Exception {
        var props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        if (substitute == null) {
            sip = new UpperSipFixture();
            app = V2Application.withLoopbackAdapters(dir, "run-1", "test", "page", false, props);
        } else {
            app = new V2Application(dir, "run-1", "test", "page", false, props, substitute,
                    null, null, null, Clock.systemUTC());
        }
        schema = new OpenApiSchemaValidator(app.catalog());
        var upper = config().put("name", "Alarm upper").put("authMode", "NONE");
        upper.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5060);
        peerId = app.peers().createPeerDirectly("S1", upper, true);
    }

    private void connect() throws Exception {
        wire = sip.useSocket(SOURCE.getPort());
        link(wire, sip.udp);
    }

    private void createDevice(String grant) throws Exception {
        if (sip != null) connect();
        var input = obj().put("templateId", "nvr-4").put("channelCount", 2).put("startNow", true);
        var config = input.putObject("overrides");
        config.putArray("protocols").add("GB28181");
        config.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", SOURCE.getPort());
        var upper = config.putArray("uppers").addObject().put("peerId", peerId).put("gbId", OTHER);
        if (grant != null) {
            var grants = upper.putArray("grants");
            if (!grant.isEmpty()) grants.addObject().put("channelId", grant).put("gbId", SHARED);
        }
        assertThat(schema.validate(app.catalog().operation("createDevice").requestBodySchema(), input)).isEmpty();
        deviceId = app.devices().createDeviceDirectly("S1", input, null);
        assertThat(app.devices().hasRegisteredUpper("S1", deviceId, peerId)).isTrue();
        app.adapterBundle().deviceGateway().setBindingHeartbeatPaused(deviceId, binding().path("bindingId").asText(), true, 1);
    }

    private ObjectNode binding() {
        return (ObjectNode) app.devices().deviceSnapshot("S1", deviceId).at("/status/bindings/0");
    }

    private JsonNode call(String operation, ObjectNode body, Map<String, String> query) throws Exception {
        var op = app.catalog().operation(operation);
        if (body != null) assertThat(schema.validate(op.requestBodySchema(), body)).isEmpty();
        var path = op.pathTemplate().replace("{sceneId}", "S1").replace("{deviceId}", deviceId).replace("{channelId}", "C1");
        var request = new V2Router.RequestContext(op, op.method(), path, path, op.matchPath(path), query, Map.of(),
                body, "run-1", "alarm-request", null, null, null, false);
        var response = app.router().handler(operation).handle(request);
        assertThat(response.status()).isEqualTo(body == null ? 200 : 202);
        var result = StrictJson.MAPPER.readTree(response.body());
        assertThat(schema.validate(op.responseSchemas().get(response.status()), result)).as(operation).isEmpty();
        return result;
    }

    private JsonNode trigger() throws Exception {
        var receipt = call("alarm", obj().put("action", "TRIGGER").put("type", "MOTION"), Map.of());
        operationId = receipt.path("operationId").asText();
        var operation = app.operations().awaitTerminal(operationId, 5000);
        assertThat(schema.validate(app.catalog().schema("DS2Operation"), operation)).isEmpty();
        assertThat(operation.path("state").asText()).isEqualTo("SUCCEEDED");
        var alarms = call("alarms", null, Map.of()).path("items");
        assertThat(alarms).hasSize(1);
        assertThat(alarms.at("/0/state").asText()).isEqualTo("ACTIVE");
        assertThat(alarms.at("/0/alarmId")).isEqualTo(operation.path("alarmId"));
        return alarms.at("/0/deliveries");
    }

    private JsonNode event() throws Exception {
        var events = call("timeline", null, Map.of("operationId", operationId, "waitMs", "500")).path("items");
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    private void assertUpperCount(int count) {
        var rows = app.peers().registrations("S1", peerId);
        var row = rows.stream().filter(r -> OTHER.equals(r.path("deviceGbId").asText())).findFirst().orElseThrow();
        assertThat(schema.validate(app.catalog().schema("DS2Registration"), row)).isEmpty();
        assertThat(row.at("/target/id").asText()).isEqualTo(deviceId);
        assertThat(row.path("alarmCount").asInt(-1)).isEqualTo(count);
        assertThat(app.peers().getPeer("S1", peerId).at("/status/alarmCount").asInt(-1)).isEqualTo(count);
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void usesTheSharedChannelCodeAndRegisteredFromAndCountsOnceOnRetry(boolean remapped) throws Exception {
        open(null);
        createDevice(remapped ? "C1" : null);
        String localCode = app.devices().deviceSnapshot("S1", deviceId).at("/active/channels/0/gbId").asText();
        var deliveries = trigger();
        assertThat(deliveries).hasSize(1);
        assertThat(deliveries.at("/0/target/id").asText()).isEqualTo(peerId);
        assertThat(deliveries.at("/0/state").asText()).isEqualTo("CONFIRMED");
        assertThat(deliveries.at("/0/sentAt").asText()).isNotBlank();
        var event = event();
        assertThat(event.path("bindingId")).isEqualTo(binding().path("bindingId"));
        assertThat(event.path("observation").asText()).isEqualTo("CONFIRMED");
        assertThat(event.path("raw").asText()).contains("MESSAGE sip:" + SERVER, "sip:" + OTHER,
                "<DeviceID>" + (remapped ? SHARED : localCode) + "</DeviceID>", "SIP/2.0 200");
        assertThat(trigger()).isEqualTo(deliveries);
        assertUpperCount(1);
    }

    @ParameterizedTest @ValueSource(strings = {"", "C2"})
    void explicitEmptyOrUnrelatedGrantDoesNotDiscloseC1(String grant) throws Exception {
        open(null);
        createDevice(grant);
        assertThat(trigger()).isEmpty();
        assertThat(event().path("observation").asText()).isEqualTo("LOCAL");
        assertUpperCount(0);
    }

    @Test void anAlarmAddressedToAnotherRegisteredDeviceIsRejectedByTheUpper() throws Exception {
        open(null);
        var other = register(SHARED, SERVER, 1, 120, "other@127.0.0.1");
        assertThat(sip.udp.reply(other, new InetSocketAddress("127.0.0.1", 5088)).getStatusCode()).isEqualTo(200);
        createDevice("C1");
        var deliveries = trigger();
        assertThat(deliveries.at("/0/state").asText()).isEqualTo("FAILED");
        assertThat(deliveries.at("/0/sentAt").asText()).isNotBlank();
        var event = event();
        assertThat(event.path("observation").asText()).isEqualTo("RECEIVED");
        assertThat(event.path("raw").asText()).contains("SIP/2.0 403");
        assertUpperCount(0);
    }

    @ParameterizedTest @ValueSource(strings = {"dropped", "wrongSource", "wrongFrom", "wrongTo", "wrongTransport"})
    void receiptAtTheUpperCannotReplaceTheMatchingFinalResponse(String fault) throws Exception {
        open(null);
        createDevice("C1");
        doAnswer(inv -> {
            DatagramPacket packet = inv.getArgument(0);
            if ("dropped".equals(fault)) return null;
            String reply = new String(packet.getData(), StandardCharsets.UTF_8);
            String altered = switch (fault) {
                case "wrongFrom" -> reply.replace(OTHER, DEVICE);
                case "wrongTo" -> reply.replace(SERVER, DEVICE);
                case "wrongTransport" -> reply.replace("SIP/2.0/UDP", "SIP/2.0/TCP");
                default -> reply;
            };
            int port = "wrongSource".equals(fault) ? 5099 : 5060;
            wire.receiveWire(altered.getBytes(StandardCharsets.UTF_8), new InetSocketAddress("127.0.0.1", port));
            return null;
        }).when(sip.udp.socket).send(any());
        try {
            var deliveries = trigger();
            assertThat(deliveries.at("/0/state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(deliveries.at("/0/sentAt").asText()).isNotBlank();
            assertThat(event().path("observation").asText()).isEqualTo("SENT");
            assertUpperCount(1);
        } finally {
            link(wire, sip.udp);
        }
    }

    @Test void failedDatagramSendHasNoSendTimestampOrConfirmation() throws Exception {
        open(null);
        createDevice("C1");
        doThrow(new IOException("synthetic transport failure")).when(wire.socket).send(any());
        var deliveries = trigger();
        assertThat(deliveries.at("/0/state").asText()).isEqualTo("FAILED");
        assertThat(deliveries.get(0).has("sentAt")).isFalse();
        assertThat(event().path("observation").asText()).isNotIn("SENT", "CONFIRMED");
        assertUpperCount(0);
    }

    @Test void previousDeviceGenerationCannotSendThroughReusedBindingId() throws Exception {
        open(null);
        createDevice("C1");
        var previous = binding();
        app.devices().setPowerDirectly("S1", deviceId, "STOP");
        connect();
        app.devices().setPowerDirectly("S1", deviceId, "START");
        assertThat(binding().path("bindingId")).isEqualTo(previous.path("bindingId"));
        assertThat(binding().path("generation")).isNotEqualTo(previous.path("generation"));
        app.adapterBundle().deviceGateway().deliverAlarmDetailed("S1", deviceId, "C1",
                obj().put("type", "MOTION"), List.of(previous));
        assertUpperCount(0);
        assertThat(trigger().at("/0/state").asText()).isEqualTo("CONFIRMED");
        assertUpperCount(1);
    }

    @Test void aRestartedUpperCannotInheritThePreviousSendSession() throws Exception {
        open(null);
        createDevice("C1");
        var previous = binding();
        app.peers().stopScenePeers("S1");
        var next = sip.useSocket(5060);
        link(wire, next);
        app.peers().startScenePeers("S1");
        clearInvocations(wire.socket);
        app.adapterBundle().deviceGateway().deliverAlarmDetailed("S1", deviceId, "C1",
                obj().put("type", "MOTION"), List.of(previous));
        verify(wire.socket, never()).send(any());
        assertThat(app.peers().getPeer("S1", peerId).at("/status/alarmCount").asInt(-1)).isZero();
    }

    @ParameterizedTest @ValueSource(strings = {"peer", "identity", "channel", "generation", "absentGeneration"})
    void directGatewayCallsStillRequireTheCurrentBindingAndGrant(String mismatch) throws Exception {
        open(null);
        createDevice("C1");
        var stale = binding();
        switch (mismatch) {
            case "peer" -> stale.put("peerId", "P99");
            case "identity" -> stale.put("gbId", DEVICE);
            case "generation" -> stale.put("generation", 91);
            case "absentGeneration" -> stale.remove("generation");
        }
        String channel = "channel".equals(mismatch) ? "C2" : "C1";
        clearInvocations(wire.socket);
        app.adapterBundle().deviceGateway().deliverAlarmDetailed("S1", deviceId, channel,
                obj().put("type", "MOTION"), List.of(stale));
        verify(wire.socket, never()).send(any());
        assertUpperCount(0);
    }

    @Test void missingGatewayEvidenceStaysLocalEvenWhenTheBindingIsRegistered() throws Exception {
        open(DeviceProtocolGateway.defaultLocalGateway());
        createDevice("C1");
        assertThat(trigger()).isEmpty();
        assertThat(event().path("observation").asText()).isEqualTo("LOCAL");
    }

    @Test void unsharedBindingsAreRemovedBeforeEitherGatewayRuns() throws Exception {
        var substitute = spy(DeviceProtocolGateway.defaultLocalGateway());
        open(substitute);
        createDevice("");
        var detailed = new AtomicReference<List<ObjectNode>>(List.of());
        var legacy = new AtomicReference<List<ObjectNode>>(List.of());
        doAnswer(inv -> { detailed.set(inv.getArgument(4)); return null; })
                .when(substitute).deliverAlarmDetailed(any(), any(), any(), any(), any());
        doAnswer(inv -> { legacy.set(inv.getArgument(4)); return List.of(); })
                .when(substitute).deliverAlarm(any(), any(), any(), any(), any());
        assertThat(trigger()).isEmpty();
        assertThat(detailed.get()).isEmpty();
        assertThat(legacy.get()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"unrelated", "oldBinding", "legacy", "incomplete"})
    void unrelatedOrIncompleteAdapterResultsCannotBecomeDeliveryEvidence(String variant) throws Exception {
        var substitute = spy(DeviceProtocolGateway.defaultLocalGateway());
        open(substitute);
        createDevice("C1");
        if ("legacy".equals(variant) || "incomplete".equals(variant)) {
            var row = obj().put("protocol", "GB28181");
            row.putObject("target").put("kind", "PEER").put("id", peerId).put("sceneId", "S1");
            if ("legacy".equals(variant)) {
                row.put("state", "SENT");
                ((ObjectNode) row.get("target")).put("sceneId", "S2");
            }
            doReturn(List.of(row)).when(substitute).deliverAlarm(any(), any(), any(), any(), any());
        } else {
            var evidence = new DeviceProtocolGateway.AlarmDeliveryEvidence(
                    "unrelated".equals(variant) ? "P99" : peerId,
                    "oldBinding".equals(variant) ? "B99" : binding().path("bindingId").asText(),
                    "GB28181", "CONFIRMED", 200, 0, null, StrictJson.nowUtc());
            doReturn(List.of(evidence)).when(substitute).deliverAlarmDetailed(any(), any(), any(), any(), any());
        }
        assertThat(trigger()).isEmpty();
        assertThat(event().path("observation").asText()).isEqualTo("LOCAL");
    }

    @Test void gatewayReceivesDetachedBindingSnapshots() throws Exception {
        var substitute = spy(DeviceProtocolGateway.defaultLocalGateway());
        open(substitute);
        createDevice("C1");
        var before = binding();
        doAnswer(inv -> {
            List<ObjectNode> rows = inv.getArgument(4);
            rows.get(0).put("state", "MANUAL_OFF").withArray("sharedChannels").removeAll();
            return List.of();
        }).when(substitute).deliverAlarmDetailed(any(), any(), any(), any(), any());
        assertThat(trigger()).isEmpty();
        assertThat(binding()).isEqualTo(before);
    }

    @Test void unregisteredBindingDoesNotSendThroughTriggerOrDirectCall() throws Exception {
        open(null);
        createDevice("C1");
        var previous = binding();
        var unreg = app.devices().registration(app.operations(), "unreg-alarm", "fp-unreg-alarm", "S1",
                deviceId, previous.path("bindingId").asText(), obj().put("action", "UNREGISTER"));
        assertThat(app.operations().awaitTerminal(unreg.path("operationId").asText(), 5000).path("state").asText())
                .isEqualTo("SUCCEEDED");
        assertThat(binding().path("state").asText()).isEqualTo("MANUAL_OFF");
        clearInvocations(wire.socket);
        assertThat(trigger()).isEmpty();
        assertThat(event().path("observation").asText()).isEqualTo("LOCAL");
        assertThat(app.adapterBundle().deviceGateway().deliverAlarmDetailed("S1", deviceId, "C1",
                obj().put("type", "MOTION"), List.of(previous))).isEmpty();
        verify(wire.socket, never()).send(any());
        assertUpperCount(0);
    }

    @Test void explicitBusyRejectionRecordsFailedDeliveryAndDoesNotIncrementUpperCount() throws Exception {
        open(null);
        createDevice("C1");
        doAnswer(inv -> {
            DatagramPacket packet = inv.getArgument(0);
            var req = (javax.sip.message.Request) LoopbackSipSupport.parseSip(packet.getData(), packet.getLength());
            wire.receive(SipRequestUtils.createResponse(486, req), new InetSocketAddress("127.0.0.1", 5060));
            return null;
        }).when(wire.socket).send(any());
        try {
            var deliveries = trigger();
            assertThat(deliveries).hasSize(1);
            assertThat(deliveries.at("/0/state").asText()).isEqualTo("FAILED");
            assertThat(deliveries.at("/0/sentAt").asText()).isNotBlank();
            var event = event();
            assertThat(event.path("observation").asText()).isEqualTo("RECEIVED");
            assertThat(event.path("raw").asText()).contains("SIP/2.0 486");
            assertUpperCount(0);
        } finally {
            link(wire, sip.udp);
        }
    }
}
