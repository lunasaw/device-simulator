package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;

class LowerAdmissionTest {
    private static ObjectNode cfg(String role, String id, int port, String password) {
        var body = obj().put("source", "LOCAL").put("role", role).put("name", role).put("gbId", id)
                .put("password", password);
        body.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", port);
        return body;
    }

    @ParameterizedTest
    @ValueSource(strings = {"badCredential", "busy", "normal", "mapped", "advertised", "staleGeneration", "restart"})
    void lowerFollowsUpperAdmissionAndDoesNotBorrowItsSecret(String kind, @TempDir Path temp) throws Exception {
        try (var f = new UpperSipFixture(); var app = V2Application.withLoopbackAdapters(temp, "run", "token",
                "page", false, new Properties())) {
            var peers = app.peers();
            var ops = app.operations();
            var schema = new OpenApiSchemaValidator(app.catalog());
            var upperConfig = cfg("GB_UPPER", SERVER, 5060, SECRET)
                    .put("responsePolicy", "busy".equals(kind) ? "REJECT_BUSY" : "STANDARD");
            String upper = peers.createPeerDirectly("S1", upperConfig, true);
            RegistrationIdentityTest.link(f.useSocket(5062), f.udp);
            var lowerCfg = cfg("GB_LOWER", DEVICE, 5062, kind.equals("badCredential") ? "different-local-password" : SECRET);
            var target = lowerCfg.putArray("uppers").addObject().put("peerId", upper);
            if (kind.equals("mapped")) target.put("gbId", OTHER);
            if (kind.equals("advertised")) ((ObjectNode) lowerCfg.get("network")).put("advertisedIp", "127.0.0.2");
            assertThat(schema.validate(app.catalog().operation("createPeer").requestBodySchema(), lowerCfg)).isEmpty();
            String lower = peers.createPeerDirectly("S1", lowerCfg, true);
            String binding = peers.getPeer("S1", lower).at("/status/bindings/0/bindingId").asText();
            var gateway = app.adapterBundle().peerGateway();
            if (kind.equals("staleGeneration")) {
                var rejected = gateway.registerLowerBinding(lower, binding, target, 999);
                assertThat(rejected.state()).isNotEqualTo("REGISTERED");
                assertThat(gateway.registrations(upper, 1)).isEmpty();
                return;
            }
            var request = peers.lowerRegistration(ops, "register", "register", "S1", lower, binding, obj().put("action", "REGISTER"));
            var op = ops.awaitTerminal(request.required("operationId").asText(), 5000);
            var state = peers.getPeer("S1", lower).at("/status/bindings/0");
            assertThat(schema.validate(app.catalog().schema("DS2Binding"), state)).isEmpty();
            assertThat(schema.validate(app.catalog().schema("DS2Operation"), op)).isEmpty();
            if (kind.equals("badCredential") || kind.equals("busy")) {
                String error = kind.equals("busy") ? "PEER_REJECTED" : "AUTH_FAILED";
                assertThat(op.path("state").asText()).isEqualTo("FAILED");
                assertThat(op.at("/issue/code").asText()).isEqualTo(error);
                assertThat(state.path("state").asText()).isEqualTo("REJECTED");
                assertThat(state.at("/issue/code").asText()).isEqualTo(error);
                assertThat(state.has("lastAckAt")).isFalse();
                assertThat(peers.getPeer("S1", upper).at("/status/registeredCount").asInt()).isZero();
                return;
            }
            assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
            var registrations = peers.registrations("S1", upper);
            assertThat(registrations).hasSize(1);
            var row = registrations.get(0);
            assertThat(row.path("origin").asText()).isEqualTo("LOCAL_LOWER");
            assertThat(row.at("/state/state").asText()).isEqualTo("REGISTERED");
            assertThat(row.path("deviceGbId").asText()).isEqualTo(target.path("gbId").asText(DEVICE));
            if (kind.equals("restart")) {
                String oldLease = row.required("leaseId").asText();
                gateway.stopPeer(lower, "GB_LOWER", 1);
                assertThat(gateway.registrations(upper, 1)).noneMatch(r -> "REGISTERED".equals(r.at("/state/state").asText()));
                RegistrationIdentityTest.link(f.useSocket(5062), f.udp);
                lowerCfg.remove("password");
                gateway.startPeer(lower, "GB_LOWER", lowerCfg, 2, new PeerProtocolGateway.Launch("S1", "run", SECRET, java.util.Set.of()));
                assertThat(gateway.registerLowerBinding(lower, binding, target, 2).state()).isEqualTo("REGISTERED");
                assertThat(gateway.registrations(upper, 1)).anyMatch(r -> "REGISTERED".equals(r.at("/state/state").asText())
                        && !oldLease.equals(r.path("leaseId").asText()));
                gateway.unregisterLowerBinding(lower, binding, 1);
                assertThat(gateway.registrations(upper, 1)).anyMatch(r -> "REGISTERED".equals(r.at("/state/state").asText()));
                gateway.stopPeer(lower, "GB_LOWER", 2);
            }
        }
    }

    @org.junit.jupiter.api.Test
    void relinkingRunningUpperSocketConcurrentlyWithReceiveLoopNeverKillsWorker(@TempDir Path temp) throws Exception {
        try (var f = new UpperSipFixture(); var app = V2Application.withLoopbackAdapters(temp, "run", "token",
                "page", false, new Properties())) {
            var peers = app.peers();
            var ops = app.operations();
            String upper = peers.createPeerDirectly("S1", cfg("GB_UPPER", SERVER, 5060, SECRET), true);
            Udp lowerWire = f.useSocket(5062);
            // Keep the upper receiveLoop cycling through isClosed()/receive() while relinking f.udp.
            for (int i = 0; i < 200; i++) {
                f.udp.receiveWire(new byte[1], SOURCE);
                RegistrationIdentityTest.link(lowerWire, f.udp);
            }
            var lowerCfg = cfg("GB_LOWER", DEVICE, 5062, SECRET);
            lowerCfg.putArray("uppers").addObject().put("peerId", upper);
            String lower = peers.createPeerDirectly("S1", lowerCfg, true);
            String binding = peers.getPeer("S1", lower).at("/status/bindings/0/bindingId").asText();
            var request = peers.lowerRegistration(ops, "register-concurrent", "register-concurrent", "S1", lower, binding,
                    obj().put("action", "REGISTER"));
            var op = ops.awaitTerminal(request.required("operationId").asText(), 5000);
            assertThat(op.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(peers.registrations("S1", upper)).hasSize(1);
            app.adapterBundle().peerGateway().stopPeer(lower, "GB_LOWER", 1);
        }
    }
}
