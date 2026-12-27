package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RegistrationIdentityTest {
    private static final InetSocketAddress DEST = new InetSocketAddress("127.0.0.1", 5060);
    @TempDir Path temp;

    private static ObjectNode upper() {
        ObjectNode cfg = config().put("name", "identity-upper");
        cfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5060);
        return cfg;
    }

    private V2Application app(Properties policy) {
        return V2Application.withLoopbackAdapters(temp, "test-registration-run", "test", "test", false, policy);
    }

    // Transport double. Both gateways still parse, authenticate, authorize and serialize the actual SIP messages.
    static void link(Udp client, Udp server) throws Exception {
        doAnswer(inv -> {
            DatagramPacket d = inv.getArgument(0);
            assertThat(d.getSocketAddress()).isEqualTo(DEST);
            server.receiveWire(Arrays.copyOfRange(d.getData(), d.getOffset(), d.getOffset() + d.getLength()), SOURCE);
            return null;
        }).when(client.socket).send(any());
        doAnswer(inv -> {
            DatagramPacket d = inv.getArgument(0);
            assertThat(d.getSocketAddress()).isEqualTo(SOURCE);
            client.receiveWire(Arrays.copyOfRange(d.getData(), d.getOffset(), d.getOffset() + d.getLength()), DEST);
            return null;
        }).when(server.socket).send(any());
    }

    @org.junit.jupiter.api.Test
    void deviceRejectsBusyUpperWithValidIssueAndNoLease() throws Exception {
        try (var f = new UpperSipFixture(); var a = app(new Properties())) {
            var config = upper().put("password", SECRET).put("responsePolicy", "REJECT_BUSY");
            String id = a.peers().createPeerDirectly("S1", config, true);
            link(f.useSocket(5062), f.udp);
            var input = obj().put("templateId", "ptz").put("startNow", true);
            var overrides = input.putObject("overrides");
            overrides.putArray("protocols").add("GB28181");
            overrides.putArray("uppers").addObject().put("peerId", id);
            overrides.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5062);
            var schema = new OpenApiSchemaValidator(a.catalog());
            assertThat(schema.validate(a.catalog().operation("createDevice").requestBodySchema(), input)).isEmpty();
            String device = a.devices().createDeviceDirectly("S1", input, null);
            var binding = a.devices().getDevice("S1", device).at("/status/bindings/0");
            assertThat(schema.validate(a.catalog().schema("DS2Binding"), binding)).isEmpty();
            assertThat(binding.at("/state").asText()).isEqualTo("REJECTED");
            assertThat(binding.at("/issue/code").asText()).isEqualTo("PEER_REJECTED");
            assertThat(binding.has("lastAckAt")).isFalse();
            assertThat(a.adapterBundle().peerGateway().registrations(id, 1)).isEmpty();
            assertThat(a.peers().getPeer("S1", id).at("/status/registeredCount").asInt(-1)).isZero();
            // The projected registration list also shows failed local bindings. They never acquire a lease.
            assertThat(a.peers().registrations("S1", id)).singleElement().satisfies(row -> {
                assertThat(schema.validate(a.catalog().schema("DS2Registration"), row)).isEmpty();
                assertThat(row.path("state")).isEqualTo(binding);
                assertThat(row.has("leaseId")).isFalse();
                assertThat(row.path("authenticated").asBoolean(true)).isFalse();
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"advertised", "identity", "both", "plain"})
    void localBindingMergesByWireSourceAndIdentityUsedForThisUpper(String variant) throws Exception {
        try (var f = new UpperSipFixture(); var a = app(new Properties())) {
            String id = a.peers().createPeerDirectly("S1", upper().put("password", SECRET), true);
            link(f.useSocket(5062), f.udp);
            var input = obj().put("templateId", "ptz").put("startNow", true);
            var overrides = input.putObject("overrides");
            overrides.putArray("protocols").add("GB28181");
            var up = overrides.putArray("uppers").addObject().put("peerId", id);
            if (variant.equals("identity") || variant.equals("both")) up.put("gbId", OTHER);
            String advertised = variant.equals("advertised") || variant.equals("both") ? "127.0.0.2" : "127.0.0.1";
            overrides.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1")
                    .put("advertisedIp", advertised).put("sipPort", 5062);
            var schema = new OpenApiSchemaValidator(a.catalog());
            assertThat(schema.validate(a.catalog().operation("createDevice").requestBodySchema(), input)).isEmpty();
            String did = a.devices().createDeviceDirectly("S1", input, null);
            var rows = a.peers().registrations("S1", id);
            assertThat(rows).hasSize(1);
            var row = rows.get(0);
            assertThat(row.path("origin").asText()).isEqualTo("LOCAL_DEVICE");
            assertThat(row.at("/target/id").asText()).isEqualTo(did);
            assertThat(row.at("/state/state").asText()).isEqualTo("REGISTERED");
            assertThat(row.at("/remoteAddress/ip").asText()).isEqualTo("127.0.0.1");
            if (up.has("gbId")) assertThat(row.path("deviceGbId").asText()).isEqualTo(OTHER);
            assertThat(row.path("leaseId").asText()).isNotBlank();
            assertThat(schema.validate(a.catalog().schema("DS2Registration"), row)).isEmpty();
            assertThat(a.peers().getPeer("S1", id).at("/status/registeredCount").asInt()).isEqualTo(1);
            a.peers().stopScenePeers("S1");
            assertThat(a.peers().relations("S1", did, null, id, false)).singleElement()
                    .satisfies(r -> assertThat(r.path("state").asText()).isEqualTo("EXPIRED"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GB_DEVICE", "GB_LOWER", "mismatchedId", "mismatchedSource", "ambiguous"})
    void knownExternalRequiresExactUniqueAddressAndProtocolIdentity(String mode) throws Exception {
        Properties policy = new Properties();
        policy.setProperty("v2.allowNoAuth", "true");
        String role = "GB_LOWER".equals(mode) ? "GB_LOWER" : "GB_DEVICE";
        policy.setProperty("v2.endpoint.incoming.role", role);
        policy.setProperty("v2.endpoint.incoming.address", "mismatchedSource".equals(mode) ? "127.0.0.1:5098" : "127.0.0.1:5062");
        try (var f = new UpperSipFixture(); var a = app(policy)) {
            String upper = a.peers().createPeerDirectly("S1", upper().put("authMode", "NONE"), true);
            var profile = obj().put("name", "incoming").put("role", role).put("source", "EXTERNAL")
                    .put("targetRef", "incoming").put("gbId", "mismatchedId".equals(mode) ? OTHER : DEVICE);
            var schema = new OpenApiSchemaValidator(a.catalog());
            assertThat(schema.validate(a.catalog().operation("createPeer").requestBodySchema(), profile)).isEmpty();
            String id = a.peers().createPeerDirectly("S1", profile, false);
            if ("ambiguous".equals(mode)) a.peers().createPeerDirectly("S1", profile.deepCopy().put("name", "second"), false);
            assertThat(f.udp.reply(register(1, 120)).getStatusCode()).isEqualTo(200);
            var rows = a.peers().registrations("S1", upper);
            assertThat(rows).hasSize(1);
            var row = rows.get(0);
            if (mode.startsWith("GB_")) {
                assertThat(row.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
                assertThat(row.at("/target/id").asText()).isEqualTo(id);
                assertThat(row.path("resolvedRole").asText()).isEqualTo(role);
            } else {
                assertThat(row.path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");
                assertThat(row.at("/target/id").asText()).startsWith("dyn-");
                assertThat(row.has("resolvedRole")).isFalse();
            }
            assertThat(schema.validate(a.catalog().schema("DS2Registration"), row)).isEmpty();
            var relations = a.peers().relations("S1", null, null, upper, false);
            assertThat(relations).singleElement().satisfies(r -> {
                assertThat(schema.validate(a.catalog().schema("DS2Relation"), r)).isEmpty();
                assertThat(r.at("/pair/initiator/id")).isEqualTo(row.at("/target/id"));
                assertThat(r.path("leaseId")).isEqualTo(row.path("leaseId"));
            });
        }
    }
}
