package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.GroupService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.domain.TemplateService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Regression: PeerService.lowerRegistration only sets lastAckAt on REGISTERED with no issue. */
class PeerLowerRegistrationLastAckTest {

    @Test
    void lowerRegistrationOnlyWritesLastAckAtOnSuccessfulRegisteredAck(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        Properties props = new Properties();
        InstanceRuntime rt = new InstanceRuntime(store, "run-peer-ack", props);
        PlanEngine plans = new PlanEngine("run-peer-ack");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(props);
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);
        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports,
                DeviceProtocolGateway.defaultLocalGateway());

        ObjectNode unreachable = StrictJson.obj()
                .put("code", "UNREACHABLE")
                .put("message", "目标上级未运行")
                .put("phase", "SIGNAL")
                .put("retryable", true)
                .put("next", "先启动上级");
        AtomicReference<DeviceProtocolGateway.RegistrationResult> nextResult = new AtomicReference<>(
                new DeviceProtocolGateway.RegistrationResult("IDLE", "NONE", unreachable));

        PeerProtocolGateway gw = new PeerProtocolGateway() {
            @Override public void startPeer(String peerId, String role, ObjectNode activeConfig, long generation) {}
            @Override public void stopPeer(String peerId, String role, long generation) {}
            @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(
                    String peerId, String bindingId, ObjectNode upper, long generation) {
                return nextResult.get();
            }
            @Override public void unregisterLowerBinding(String peerId, String bindingId, long generation) {}
            @Override public List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs) { return List.of(); }
        };
        PeerService peers = new PeerService(store, rt, plans, settings, policy, scenes, devices, ports, gw);

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            String upperId = peers.createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "上级甲").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode lowerCfg = StrictJson.obj()
                    .put("name", "下级甲").put("source", "LOCAL").put("role", "GB_LOWER");
            ArrayNode uppers = lowerCfg.putArray("uppers");
            uppers.add(StrictJson.obj().put("peerId", upperId));
            String lowerId = peers.createPeerDirectly("S1", lowerCfg, true);

            String bindingId = peers.getPeer("S1", lowerId).path("status").path("bindings").get(0).path("bindingId").asText();
            ObjectNode regBody = StrictJson.obj().put("action", "REGISTER");

            // 1. Initial failure: must NOT fabricate lastAckAt; records issue and IDLE/NONE.
            ops.awaitTerminal(peers.lowerRegistration(ops, "r-fail-1", "fp-fail-1", "S1", lowerId, bindingId, regBody)
                    .path("operationId").asText(), 3000);
            JsonNode b1 = peers.getPeer("S1", lowerId).path("status").path("bindings").get(0);
            assertThat(b1.path("state").asText()).isEqualTo("IDLE");
            assertThat(b1.has("lastAckAt")).isFalse();
            assertThat(b1.path("issue").path("code").asText()).isEqualTo("UNREACHABLE");

            // 2. Success: writes lastAckAt and clears issue.
            nextResult.set(new DeviceProtocolGateway.RegistrationResult("REGISTERED", "FRESH", null));
            ops.awaitTerminal(peers.lowerRegistration(ops, "r-ok-1", "fp-ok-1", "S1", lowerId, bindingId, regBody)
                    .path("operationId").asText(), 3000);
            JsonNode b2 = peers.getPeer("S1", lowerId).path("status").path("bindings").get(0);
            assertThat(b2.path("state").asText()).isEqualTo("REGISTERED");
            assertThat(b2.path("heartbeat").asText()).isEqualTo("FRESH");
            assertThat(b2.has("issue")).isFalse();
            String firstAck = b2.path("lastAckAt").asText();
            assertThat(firstAck).isNotBlank();

            // 3. Subsequent failure: keeps historical lastAckAt intact and records new issue.
            nextResult.set(new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", unreachable));
            ops.awaitTerminal(peers.lowerRegistration(ops, "r-fail-2", "fp-fail-2", "S1", lowerId, bindingId, regBody)
                    .path("operationId").asText(), 3000);
            JsonNode b3 = peers.getPeer("S1", lowerId).path("status").path("bindings").get(0);
            assertThat(b3.path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(b3.path("lastAckAt").asText()).isEqualTo(firstAck);
            assertThat(b3.path("issue").path("code").asText()).isEqualTo("UNREACHABLE");

            // 4. Non-REGISTERED state with null issue: must NOT fabricate/advance lastAckAt and clears stale issue.
            nextResult.set(new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", null));
            ops.awaitTerminal(peers.lowerRegistration(ops, "r-nonreg", "fp-nonreg", "S1", lowerId, bindingId, regBody)
                    .path("operationId").asText(), 3000);
            JsonNode b4 = peers.getPeer("S1", lowerId).path("status").path("bindings").get(0);
            assertThat(b4.path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(b4.path("lastAckAt").asText()).isEqualTo(firstAck);
            assertThat(b4.has("issue")).isFalse();
        }
    }
}
