package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** The app owns both sides and the physical state. UDP is replaced by two in-memory queues. */
class LocalGbLabWireTest {
    private static final String SHARED = "34020000001319990002";

    private static void connect(Udp from, InetSocketAddress address, Udp to) throws Exception {
        doAnswer(invocation -> {
            DatagramPacket packet = invocation.getArgument(0);
            to.receiveWire(packet.getData(), address);
            return null;
        }).when(from.socket).send(any());
    }

    @Test void saveAndQueryByAliasOnlyTouchTheSecondPhysicalChannel(@TempDir Path dir) throws Exception {
        try (var sip = new UpperSipFixture();
             var app = new V2Application(dir, "run-1", "test", "page", false, sip.registry.deploymentProps(),
                     new LoopbackDeviceProtocolGateway(sip.registry), sip.gateway,
                     PreviewStreamGateway.defaultSyntheticGateway(), MediaSessionGateway.defaultLocalGateway(), Clock.systemUTC())) {
            sip.registry.setGbUpperResolver((deviceId, peerId, credentialRef) ->
                    app.peers().resolveGbUpper(app.devices().findSceneIdForDevice(deviceId), peerId, credentialRef));
            var cfg = config().put("name", "Upper").put("authMode", "NONE");
            cfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5060);
            String upper = app.peers().createPeerDirectly("S1", cfg, true);
            var wire = sip.useSocket(SOURCE.getPort());
            connect(sip.udp, new InetSocketAddress("127.0.0.1", 5060), wire);
            connect(wire, SOURCE, sip.udp);
            var body = obj().put("templateId", "ptz").put("channelCount", 2).put("startNow", true);
            var overrides = body.putObject("overrides");
            overrides.putArray("protocols").add("GB28181");
            var channels = overrides.putArray("channels");
            for (String id : java.util.List.of("C1", "C2")) {
                var channel = channels.addObject().put("channelId", id).put("name", id).put("enabled", true);
                channel.putObject("source").put("type", "BUILTIN");
                channel.putArray("capabilities").add("PTZ").add("PRESET");
            }
            overrides.putArray("uppers").addObject().put("peerId", upper).putArray("grants")
                    .addObject().put("channelId", "C2").put("gbId", SHARED);
            String device = app.devices().createDeviceDirectly("S1", body, null);
            assertThat(app.devices().hasRegisteredUpper("S1", device, upper)).isTrue();

            var pair = obj().put("protocol", "GB28181").put("channelId", SHARED);
            pair.putObject("initiator").put("kind", "DEVICE").put("sceneId", "S1").put("id", device);
            pair.putObject("responder").put("kind", "PEER").put("sceneId", "S1").put("id", upper);
            String lab = app.labs().openLabDirectly("S1", "V1", pair);
            var ops = app.operations();
            ObjectNode command = obj().put("action", "SAVE_PRESET").put("name", "Gate").put("presetId", "99");
            var receipt = app.labs().remotePtz(ops, "command", "cmd", "S1", lab, command);
            assertThat(ops.awaitTerminal(receipt.path("operationId").asText(), 3000).path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(app.devices().getChannel("S1", device, "C1").at("/ptz/presets")).isEmpty();
            assertThat(app.devices().getChannel("S1", device, "C2").at("/ptz/presets/0/presetId").asText()).isEqualTo("P99");

            String op = app.labs().query(ops, "query", "q", "S1", lab, obj().put("type", "PRESETS")).path("operationId").asText();
            assertThat(ops.awaitTerminal(op, 3000).path("state").asText()).isEqualTo("SUCCEEDED");
            var result = app.labs().getQueryResult("S1", lab, op, new CursorCodec(), "f", 10, null);
            assertThat(result.at("/entries/0/target/id").asText()).isEqualTo("C2");
            assertThat(result.at("/entries/0/fields/0/value").asText()).isEqualTo("P99");

            pair.put("channelId", "C1");
            String privateLab = app.labs().openLabDirectly("S1", "V2", pair);
            assertThatThrownBy(() -> app.labs().query(ops, "forbidden", "q2", "S1", privateLab, obj().put("type", "PRESETS")))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_SHARED");
        }
    }
}
