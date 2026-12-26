package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DeviceStopBindingStateRegressionTest {

    private static DeviceProtocolGateway.RegistrationResult unreachable(String peerId) {
        ObjectNode iss = StrictJson.obj()
                .put("code", "UNREACHABLE")
                .put("message", "目标上级未运行或无可用地址: " + peerId)
                .put("phase", "SIGNAL")
                .put("retryable", true)
                .put("next", "先启动本地 GB_UPPER 测试端");
        return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
    }

    @Test
    void stopAndProtocolStopClearStaleBindingStateAndIssueWhilePreservingManualOff(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-stop", new Properties());
        PlanEngine plans = new PlanEngine("run-stop");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(new Properties());
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);

        Map<String, Boolean> peerRunning = new ConcurrentHashMap<>();
        peerRunning.put("P1", false);
        peerRunning.put("P2", true);
        peerRunning.put("P3", true);
        AtomicInteger unregisterCalls = new AtomicInteger();
        List<String> unregisteredBindings = new ArrayList<>();
        AtomicInteger registerCallsP3 = new AtomicInteger();

        DeviceProtocolGateway gateway = new DeviceProtocolGateway() {
            @Override public void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long gen) {}
            @Override public void stopProtocol(String deviceId, String protocol, long gen) {}
            @Override public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long gen) {
                String peerId = upper.path("peerId").asText();
                if ("P3".equals(peerId)) registerCallsP3.incrementAndGet();
                return Boolean.TRUE.equals(peerRunning.get(peerId))
                        ? new RegistrationResult("REGISTERED", "FRESH", null)
                        : unreachable(peerId);
            }
            @Override public void unregisterBinding(String deviceId, String bindingId, long gen) {
                unregisterCalls.incrementAndGet();
                unregisteredBindings.add(bindingId);
            }
            @Override public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long gen) {
                return List.of();
            }
        };

        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports, gateway);
        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            String scId = ops.awaitTerminal(scenes.createScene(ops, "req-sc", "fp-sc", "Skydive统一包复验", null)
                    .path("operationId").asText(), 3000).path("sceneId").asText();

            ObjectNode body = StrictJson.obj().put("templateId", "ptz").put("startNow", true);
            ObjectNode ov = body.putObject("overrides").put("name", "Skydive上级复验");
            ov.putArray("protocols").add("GB28181").add("ONVIF");
            ov.putArray("profiles").add("S").add("T");
            var uppers = ov.putArray("uppers");
            uppers.addObject().put("peerId", "P1");
            uppers.addObject().put("peerId", "P2");
            uppers.addObject().put("peerId", "P3");

            String planId = devices.previewCreate(scId, body, "fp-dev").path("planId").asText();
            String devId = ops.awaitTerminal(devices.executeCreate(ops, "req-dev", "fp-dev", scId, planId, body)
                    .path("operationId").asText(), 3000).path("deviceId").asText();

            // Explicitly unregister P3 -> MANUAL_OFF
            JsonNode initialBindings = devices.getDevice(scId, devId).path("status").path("bindings");
            String b1 = bindingIdFor(initialBindings, "P1");
            String b2 = bindingIdFor(initialBindings, "P2");
            String b3 = bindingIdFor(initialBindings, "P3");
            assertThat(findBinding(initialBindings, "P1").path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(findBinding(initialBindings, "P1").has("issue")).isTrue();
            assertThat(findBinding(initialBindings, "P1").has("lastAckAt")).isFalse();
            assertThat(findBinding(initialBindings, "P2").path("state").asText()).isEqualTo("REGISTERED");
            assertThat(findBinding(initialBindings, "P2").path("lastAckAt").asText()).isNotBlank();
            String p2AckBefore = findBinding(initialBindings, "P2").path("lastAckAt").asText();

            ops.awaitTerminal(devices.registration(ops, "req-unreg-p3", "fp-unreg-p3", scId, devId, b3,
                    StrictJson.obj().put("action", "UNREGISTER")).path("operationId").asText(), 3000);
            unregisterCalls.set(0);
            unregisteredBindings.clear();
            registerCallsP3.set(0);

            // 1. Device STOP: RECONNECTING+issue -> IDLE without issue; REGISTERED -> unregistered+IDLE; MANUAL_OFF preserved.
            ops.awaitTerminal(devices.power(ops, "req-stop", "fp-stop", scId, devId, "STOP")
                    .path("operationId").asText(), 3000);
            ObjectNode afterStop = devices.getDevice(scId, devId);
            assertThat(validator.validate(catalog.schema("DS2Device"), afterStop)).isEmpty();
            assertThat(afterStop.path("status").path("power").asText()).isEqualTo("OFF");
            assertThat(afterStop.path("status").path("gb").asText()).isEqualTo("STOPPED");
            assertThat(afterStop.path("status").path("onvif").asText()).isEqualTo("STOPPED");
            JsonNode stoppedBindings = afterStop.path("status").path("bindings");
            assertThat(findBinding(stoppedBindings, "P1").path("state").asText()).isEqualTo("IDLE");
            assertThat(findBinding(stoppedBindings, "P1").path("heartbeat").asText()).isEqualTo("NONE");
            assertThat(findBinding(stoppedBindings, "P1").has("issue")).isFalse();
            assertThat(findBinding(stoppedBindings, "P2").path("state").asText()).isEqualTo("IDLE");
            assertThat(findBinding(stoppedBindings, "P2").path("heartbeat").asText()).isEqualTo("NONE");
            assertThat(findBinding(stoppedBindings, "P2").has("issue")).isFalse();
            assertThat(findBinding(stoppedBindings, "P3").path("state").asText()).isEqualTo("MANUAL_OFF");
            assertThat(unregisteredBindings).containsExactly(b2);
            assertThat(b1).isNotBlank();

            // 2. Device START again with P1 still stopped and P2 now down:
            // P1 re-enters RECONNECTING+issue without fabricating lastAckAt;
            // P2 enters RECONNECTING+issue while preserving its previous real lastAckAt (not refreshed on failure);
            // P3 stays MANUAL_OFF (not auto-registered).
            peerRunning.put("P2", false);
            Thread.sleep(1100);
            ops.awaitTerminal(devices.power(ops, "req-start", "fp-start", scId, devId, "START")
                    .path("operationId").asText(), 3000);
            JsonNode restartedBindings = devices.getDevice(scId, devId).path("status").path("bindings");
            assertThat(findBinding(restartedBindings, "P1").path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(findBinding(restartedBindings, "P1").has("issue")).isTrue();
            assertThat(findBinding(restartedBindings, "P1").has("lastAckAt")).isFalse();
            assertThat(findBinding(restartedBindings, "P2").path("state").asText()).isEqualTo("RECONNECTING");
            assertThat(findBinding(restartedBindings, "P2").has("issue")).isTrue();
            assertThat(findBinding(restartedBindings, "P2").path("lastAckAt").asText()).isEqualTo(p2AckBefore);
            assertThat(findBinding(restartedBindings, "P3").path("state").asText()).isEqualTo("MANUAL_OFF");
            assertThat(registerCallsP3.get()).isZero();

            // 2b. Bring P2 back and restart: P2 succeeds with REGISTERED, clears issue, and refreshes lastAckAt.
            peerRunning.put("P2", true);
            ops.awaitTerminal(devices.power(ops, "req-restart-p2", "fp-restart-p2", scId, devId, "RESTART")
                    .path("operationId").asText(), 3000);
            JsonNode p2BackBindings = devices.getDevice(scId, devId).path("status").path("bindings");
            assertThat(findBinding(p2BackBindings, "P2").path("state").asText()).isEqualTo("REGISTERED");
            assertThat(findBinding(p2BackBindings, "P2").has("issue")).isFalse();
            assertThat(findBinding(p2BackBindings, "P2").path("lastAckAt").asText()).isNotEqualTo(p2AckBefore);

            // 3. protocolPower GB28181 STOP also clears RECONNECTING+issue and preserves MANUAL_OFF.
            ops.awaitTerminal(devices.protocolPower(ops, "req-gb-stop", "fp-gb-stop", scId, devId, "GB28181", "STOP")
                    .path("operationId").asText(), 3000);
            ObjectNode afterGbStop = devices.getDevice(scId, devId);
            assertThat(afterGbStop.path("status").path("power").asText()).isEqualTo("ON");
            assertThat(afterGbStop.path("status").path("gb").asText()).isEqualTo("STOPPED");
            assertThat(afterGbStop.path("status").path("onvif").asText()).isEqualTo("READY");
            JsonNode gbStoppedBindings = afterGbStop.path("status").path("bindings");
            assertThat(findBinding(gbStoppedBindings, "P1").path("state").asText()).isEqualTo("IDLE");
            assertThat(findBinding(gbStoppedBindings, "P1").has("issue")).isFalse();
            assertThat(findBinding(gbStoppedBindings, "P2").path("state").asText()).isEqualTo("IDLE");
            assertThat(findBinding(gbStoppedBindings, "P2").has("issue")).isFalse();
            assertThat(findBinding(gbStoppedBindings, "P3").path("state").asText()).isEqualTo("MANUAL_OFF");
        }
    }

    private static String bindingIdFor(JsonNode bindings, String peerId) {
        return findBinding(bindings, peerId).path("bindingId").asText();
    }

    private static JsonNode findBinding(JsonNode bindings, String peerId) {
        for (JsonNode b : bindings) {
            if (peerId.equals(b.path("peerId").asText())) return b;
        }
        throw new AssertionError("binding not found for peerId=" + peerId);
    }
}
