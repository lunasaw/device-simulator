package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import javax.sip.message.Request;
import java.net.DatagramPacket;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.channels.DatagramChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;

/** In-memory datagrams between the production device adapter and an isolated Digest registrar. */
class ExternalGbCredentialTest {
    @TempDir Path dir;
    private final Properties properties = new Properties();
    private final List<Integer> responses = new ArrayList<>();
    private MockedStatic<DatagramChannel> channels;
    private V2Application app;
    private UpperSipFixture.Udp udp;
    private UpperRegistrationTable remote;
    private ObjectNode binding;

    @BeforeEach void isolateTransport() throws Exception {
        channels = mockStatic(DatagramChannel.class);
        udp = new UpperSipFixture.Udp(SOURCE.getPort());
        channels.when(() -> DatagramChannel.open(StandardProtocolFamily.INET)).thenReturn(udp.channel);
        properties.setProperty("gb.remote.host", "127.0.0.1");
        properties.setProperty("gb.remote.port", "5060");
        doAnswer(invocation -> {
            DatagramPacket packet = invocation.getArgument(0);
            assertThat(packet.getSocketAddress()).isEqualTo(new InetSocketAddress("127.0.0.1", 5060));
            Request request = (Request) LoopbackSipSupport.parseSip(packet.getData(), packet.getLength());
            remote.handle(request, SOURCE, "test", (reply, ignored) -> {
                if (Request.REGISTER.equals(request.getMethod())) responses.add(reply.getStatusCode());
                udp.receive(reply, (InetSocketAddress) packet.getSocketAddress());
            }, (client, message) -> false);
            return null;
        }).when(udp.socket).send(any());
    }

    @AfterEach void close() {
        try {
            if (app != null) app.close();
        } finally {
            channels.close();
        }
    }

    private static ObjectNode external() {
        return config().put("name", "外部上级").put("source", "EXTERNAL").put("targetRef", "remote");
    }

    private void registrar(String serverId, String expected) {
        remote = new UpperRegistrationTable("remote", serverId, 1, config().put("gbId", serverId), launch(expected),
                app.adapterBundle().registry(), Clock.systemUTC(), event -> {}, client -> {});
    }

    private void open(ObjectNode peer, String expected) throws Exception {
        app = V2Application.withLoopbackAdapters(dir.resolve("state"), "run", "test", "page", false, properties);
        boolean local = "LOCAL".equals(peer.path("source").asText());
        if (local) {
            var server = new UpperSipFixture.Udp(5060);
            channels.when(() -> DatagramChannel.open(StandardProtocolFamily.INET)).thenReturn(server.channel, udp.channel);
        }
        registrar(peer.path("gbId").asText(SERVER), expected);
        String id = app.peers().createPeerDirectly("S1", peer, local);
        binding = obj().put("peerId", id);
    }

    private String anotherScene() throws Exception {
        var op = app.scenes().createScene(app.operations(), "new-scene", "new-scene", "另一个场景", "EMPTY");
        return app.operations().awaitTerminal(op.path("operationId").asText(), 3000).required("sceneId").asText();
    }

    private String start(String sceneId) {
        ObjectNode device = obj().put("name", "国标设备").put("templateId", "fixed").put("startNow", true);
        var overrides = device.putObject("overrides");
        overrides.putArray("protocols").add("GB28181");
        overrides.putArray("uppers").add(binding);
        return app.devices().createDeviceDirectly(sceneId, device, null);
    }

    private JsonNode status(String sceneId, String device) {
        return app.devices().getDevice(sceneId, device).at("/status/bindings/0");
    }

    @Test void writeOnlyPasswordReachesDigestInsteadOfBindingPeerOrEndpointAliases() throws Exception {
        Path file = Files.writeString(dir.resolve("alias"), "synthetic-alias");
        properties.setProperty("gb.remote.passwordFile", file.toString());
        properties.setProperty("v2.credential.binding.passwordFile", file.toString());
        open(external().put("password", SECRET).put("credentialRef", "gb-remote"), SECRET);
        binding.put("credentialRef", "binding");
        String device = start("S1");
        assertThat(responses).containsExactly(401, 200);
        JsonNode state = status("S1", device);
        assertThat(state.path("state").asText()).isEqualTo("REGISTERED");
        assertThat(remote.registeredCount()).isOne();
        var upper = app.adapterBundle().registry().resolveGbUpper(device, binding.path("peerId").asText(), "binding");
        assertThat(upper.toString()).doesNotContain(SECRET);
        assertThat(StrictJson.MAPPER.writeValueAsString(upper)).doesNotContain(SECRET);
        var evidence = app.adapterBundle().deviceGateway().unregisterBindingDetailed(
                device, state.path("bindingId").asText(), state.path("generation").asLong());
        assertThat(evidence.sipStatus()).isEqualTo(200);
        assertThat(evidence.rawRedacted()).contains("[REDACTED]").doesNotContain(
                SECRET, "synthetic-alias", "Authorization:", "nonce=", "response=");
        assertThat(app.peers().getPeer("S1", binding.path("peerId").asText()).toString())
                .doesNotContain(SECRET, "synthetic-alias");
        assertThat(app.logBuffer().query(null, null, null, null, null, null, null, null).toString())
                .doesNotContain(SECRET, "synthetic-alias", "Authorization:", "nonce=", "response=");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "stale-peer", "stale-endpoint", "explicit-endpoint", "missing-binding", "local-binding"})
    void missingOrInvalidCredentialNeverSendsRegister(String reason) throws Exception {
        Path file = Files.writeString(dir.resolve("alias"), "synthetic-alias");
        ObjectNode cfg = external();
        if ("stale-peer".equals(reason)) {
            properties.setProperty("v2.credential.owner.passwordFile", file.toString());
            cfg.put("credentialRef", "owner").put("password", SECRET);
        }
        if ("stale-endpoint".equals(reason)) properties.setProperty("gb.remote.passwordFile", file.toString());
        if ("explicit-endpoint".equals(reason)) {
            properties.setProperty("v2.endpoint.remote.credentialRef", "owner");
            properties.setProperty("v2.credential.owner.passwordFile", file.toString());
            cfg.put("password", SECRET);
        }
        if (reason.endsWith("binding")) cfg.put("password", SECRET);
        open(cfg, LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
        if ("missing-binding".equals(reason)) binding.put("credentialRef", "gone");
        if ("local-binding".equals(reason)) binding.put("credentialRef", "gb-local-default");
        Files.delete(file);
        JsonNode state = status("S1", start("S1"));
        assertThat(responses).isEmpty();
        assertThat(state.at("/issue/code").asText()).isEqualTo("MISSING_REFERENCE");
        assertThat(state.path("state").asText()).isEqualTo("REJECTED");
        assertThat(state.toString()).doesNotContain(SECRET, file.toString(), "synthetic-alias");
    }

    @Test void externalUpperInAnotherSceneCannotBeContacted() throws Exception {
        open(external().put("password", SECRET), SECRET);
        String other = anotherScene();
        JsonNode state = status(other, start(other));
        assertThat(responses).isEmpty();
        assertThat(state.path("state").asText()).isEqualTo("REJECTED");
        assertThat(state.at("/issue/code").asText()).isEqualTo("TARGET_DENIED");
    }

    @Test void endpointAliasUsesDeploymentPolicyWithoutTrimmingSignificantSpaces() throws Exception {
        String value = "  synthetic-alias  ";
        properties.setProperty("gb.remote.passwordFile", Files.writeString(dir.resolve("alias"), value + "\r\n").toString());
        open(external(), value);
        String device = start("S1");
        assertThat(responses).containsExactly(401, 200);
        assertThat(status("S1", device).path("state").asText()).isEqualTo("REGISTERED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-scene", "missing-alias", "external-alias"})
    void localUpperCannotBypassSceneOrBindingCredentialChecks(String reason) throws Exception {
        properties.setProperty("gb.remote.passwordFile", Files.writeString(dir.resolve("alias"), SECRET).toString());
        open(config().put("name", "本地上级").put("password", SECRET), SECRET);
        String scene = "other-scene".equals(reason) ? anotherScene() : "S1";
        if ("missing-alias".equals(reason)) binding.put("credentialRef", "gone");
        if ("external-alias".equals(reason)) binding.put("credentialRef", "gb-remote");
        JsonNode state = status(scene, start(scene));
        assertThat(responses).isEmpty();
        assertThat(state.path("state").asText()).isEqualTo("REJECTED");
        assertThat(state.at("/issue/code").asText()).isEqualTo(scene.equals("S1") ? "MISSING_REFERENCE" : "TARGET_DENIED");
    }

    @Test void renewalDoesNotAcquirePeerMonitorWhileHoldingDeviceMonitor() throws Exception {
        properties.setProperty("gb.remote.passwordFile", Files.writeString(dir.resolve("alias"), SECRET).toString());
        open(external(), SECRET);
        String device = start("S1");
        JsonNode state = status("S1", device);
        assertThat(state.path("state").asText()).isEqualTo("REGISTERED");
        synchronized (app.peers()) {
            var renewal = CompletableFuture.supplyAsync(() -> {
                synchronized (app.devices()) {
                    return app.adapterBundle().deviceGateway().registerBindingDetailed(
                            device, state.path("bindingId").asText(), binding, state.path("generation").asLong());
                }
            });
            assertThat(renewal.get(3, TimeUnit.SECONDS).state()).isEqualTo("REGISTERED");
        }
        assertThat(responses).containsExactly(401, 200, 401, 200);
    }

    @Test void unregisterCannotReuseAnExpiredCredential() throws Exception {
        Path file = Files.writeString(dir.resolve("alias"), SECRET);
        properties.setProperty("gb.remote.passwordFile", file.toString());
        open(external(), SECRET);
        String device = start("S1");
        JsonNode state = status("S1", device);
        assertThat(state.path("state").asText()).isEqualTo("REGISTERED");
        Files.delete(file);
        var evidence = app.adapterBundle().deviceGateway().unregisterBindingDetailed(
                device, state.path("bindingId").asText(), state.path("generation").asLong());
        assertThat(responses).containsExactly(401, 200);
        assertThat(evidence.issue().path("code").asText()).isEqualTo("MISSING_REFERENCE");
        assertThat(evidence.rawRedacted()).isNull();
    }

    @Test void explicitBindingAliasOverridesPeerAliasOnlyWhenNoWriteOnlySecretExists() throws Exception {
        properties.setProperty("gb.remote.passwordFile", Files.writeString(dir.resolve("alias"), "other").toString());
        properties.setProperty("v2.credential.owner.passwordFile", Files.writeString(dir.resolve("owner"), SECRET).toString());
        open(external().put("credentialRef", "gb-remote"), SECRET);
        binding.put("credentialRef", "owner");
        assertThat(status("S1", start("S1")).path("state").asText()).isEqualTo("REGISTERED");
        assertThat(responses).containsExactly(401, 200);
    }

    @Test void stagedReplacementKeepsActiveCredentialUntilAppliedAndClearFallsBackToAlias() throws Exception {
        String rotated = "next-fixture";
        properties.setProperty("gb.remote.passwordFile", Files.writeString(dir.resolve("alias"), "alias-fixture").toString());
        open(external().put("password", SECRET), SECRET);
        String id = binding.path("peerId").asText();
        String device = start("S1");
        var state = status("S1", device);
        var gateway = app.adapterBundle().deviceGateway();
        String bindingId = state.path("bindingId").asText();
        long generation = state.path("generation").asLong();
        ObjectNode edit = obj().put("apply", "LATER").set("config", external().put("password", rotated));
        var peers = app.peers();
        var ops = app.operations();
        var plan = peers.previewConfigure("S1", id, 1L, edit, "edit");
        var op = peers.executeConfigure(ops, "edit", "edit", "S1", id, 1L, plan.required("planId").asText(), edit);
        assertThat(ops.awaitTerminal(op.required("operationId").asText(), 3000).path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(gateway.registerBindingDetailed(device, bindingId, binding, generation).state()).isEqualTo("REGISTERED");
        var apply = obj().put("action", "APPLY").put("revision", 2);
        plan = peers.previewApply("S1", id, 2L, apply, "apply");
        op = peers.executeApply(ops, "apply", "apply", "S1", id, 2L, plan.required("planId").asText(), apply);
        assertThat(ops.awaitTerminal(op.required("operationId").asText(), 3000).path("state").asText()).isEqualTo("SUCCEEDED");
        registrar(SERVER, rotated);
        assertThat(gateway.registerBindingDetailed(device, bindingId, binding, generation).state()).isEqualTo("REGISTERED");
        ObjectNode clear = obj().put("apply", "NOW").set("config", external().put("clearPassword", true));
        plan = peers.previewConfigure("S1", id, 2L, clear, "clear");
        op = peers.executeConfigure(ops, "clear", "clear", "S1", id, 2L, plan.required("planId").asText(), clear);
        assertThat(ops.awaitTerminal(op.required("operationId").asText(), 3000).path("state").asText()).isEqualTo("SUCCEEDED");
        registrar(SERVER, "alias-fixture");
        assertThat(gateway.registerBindingDetailed(device, bindingId, binding, generation).state()).isEqualTo("REGISTERED");
        assertThat(responses).containsExactly(401, 200, 401, 200, 401, 200, 401, 200);
    }

    @Test void externalServerIdentityComesFromPeerInsteadOfDeviceBinding() throws Exception {
        properties.setProperty("gb.remote.serverId", SERVER);
        open(external().put("gbId", "34020000002000000199").put("password", SECRET), SECRET);
        binding.put("gbId", OTHER);
        assertThat(status("S1", start("S1")).path("state").asText()).isEqualTo("REGISTERED");
        assertThat(responses).containsExactly(401, 200);
    }

    @Test void localUpperStillAuthenticatesWhenBindingHasNoOverride() throws Exception {
        open(config().put("name", "本地上级").put("password", SECRET), SECRET);
        assertThat(status("S1", start("S1")).path("state").asText()).isEqualTo("REGISTERED");
        assertThat(responses).containsExactly(401, 200);
    }

    @Test void foreignRoleCannotReceiveAnUpperRegistration() throws Exception {
        properties.setProperty("gb.remote.role", "GB_LOWER");
        open(external().put("role", "GB_LOWER").put("password", SECRET), SECRET);
        assertThat(status("S1", start("S1")).at("/issue/code").asText()).isEqualTo("ROLE_MISMATCH");
        assertThat(responses).isEmpty();
    }
}
