package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeviceIdentityOwnershipProtectionTest {

    private static DeviceProtocolGateway noopGateway() {
        return new DeviceProtocolGateway() {
            @Override public void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long gen) {}
            @Override public void stopProtocol(String deviceId, String protocol, long gen) {}
            @Override public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long gen) {
                return new RegistrationResult("IDLE", "NONE", null);
            }
            @Override public void unregisterBinding(String deviceId, String bindingId, long gen) {}
            @Override public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long gen) {
                return List.of();
            }
        };
    }

    private static ObjectNode baseReq(String name, boolean startNow) {
        ObjectNode req = StrictJson.obj().put("templateId", "ptz").put("startNow", startNow);
        ObjectNode ov = req.putObject("overrides").put("name", name);
        ov.putArray("protocols").add("GB28181").add("ONVIF");
        ov.putArray("profiles").add("S").add("T");
        return req;
    }

    @Test
    void directCreateRejectsIdentityHijackAndKeepsOwnerIntactAcrossCleanupAndPreservePaths(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        InstanceRuntime rt = new InstanceRuntime(store, "run-id-own", new Properties());
        PlanEngine plans = new PlanEngine("run-id-own");
        SettingsService settings = new SettingsService(store, rt, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(new Properties());
        StagedFileStore files = new StagedFileStore(store);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        TemplateService templates = new TemplateService(store, rt, plans);
        SceneService scenes = new SceneService(store, rt, plans, settings, files);
        GroupService groups = new GroupService(store, rt, plans, scenes);
        DeviceService devices = new DeviceService(store, rt, plans, settings, templates, scenes, groups, ids, ports, noopGateway());

        try (OperationEngine ops = new OperationEngine(store, rt.instanceId(), rt.runId())) {
            String s1 = "S1";
            String s2 = ops.awaitTerminal(scenes.createScene(ops, "req-s2", "fp-s2", "ImportPreserve", null)
                    .path("operationId").asText(), 3000).path("sceneId").asText();
            String s3 = ops.awaitTerminal(scenes.createScene(ops, "req-s3", "fp-s3", "CopyPreserve", null)
                    .path("operationId").asText(), 3000).path("sceneId").asText();

            // 1. Existing D1 owns GB/serial/MAC/onvifUuid + channel gbId.
            String d1 = devices.createDeviceDirectly(s1, baseReq("D1-Owner", false), null);
            ObjectNode d1Cfg = (ObjectNode) devices.getDevice(s1, d1).path("saved");
            ObjectNode d1Identity = (ObjectNode) d1Cfg.path("identity").deepCopy();
            List<String> d1ChCodes = new ArrayList<>();
            for (JsonNode ch : d1Cfg.path("channels")) {
                if (ch.has("gbId")) d1ChCodes.add(ch.path("gbId").asText());
            }
            assertThat(d1Identity.path("gbId").asText()).matches("[0-9]{20}");
            assertThat(d1ChCodes).isNotEmpty();

            // 2. Every single conflicting explicitIdentity field is rejected with 409 RESOURCE_CONFLICT pointing at D1.
            for (String field : List.of("gbId", "serial", "mac", "onvifUuid")) {
                ObjectNode conflict = StrictJson.obj().put(field, d1Identity.path(field).asText());
                assertThatThrownBy(() -> devices.createDeviceDirectly(s1, baseReq("Temp-" + field, false), conflict))
                        .isInstanceOf(V2Exception.class)
                        .satisfies(ex -> {
                            V2Exception ve = (V2Exception) ex;
                            assertThat(ve.httpStatus).isEqualTo(409);
                            assertThat(ve.code).isEqualTo("RESOURCE_CONFLICT");
                            assertThat(ve.toIssueNode().path("target").path("id").asText()).isEqualTo(d1);
                        });
            }
            // Also rejected when passing the full identity object (temporary pressure task path).
            assertThatThrownBy(() -> devices.createDeviceDirectly(s1, baseReq("Temp-Full", true), d1Identity))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

            // No orphan devices left in S1.
            assertThat(devices.listDevices(s1, null, null, null, null)).hasSize(1);

            // 3. Even after unrelated temp device creation + cleanup, D1 ownership stays completely intact
            //    and repeated conflicting creation is STILL rejected.
            String tempClean = devices.createDeviceDirectly(s1, baseReq("Temp-Unrelated", false), null);
            devices.deleteDeviceDirectly(s1, tempClean);
            assertThat(ids.findConflictEntries(d1Identity, d1ChCodes, "other-owner"))
                    .hasSize(4 + d1ChCodes.size())
                    .allSatisfy(entry -> assertThat(entry.ownerId()).isEqualTo(d1));
            assertThatThrownBy(() -> devices.createDeviceDirectly(s1, baseReq("Temp-Repeat", false), d1Identity))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

            // Ordinary previewCreate reports RESOURCE_CONFLICT (not executable) and executeCreate rejects executing it.
            ObjectNode execConflict = baseReq("Normal-Conflict", false);
            ((ObjectNode) execConflict.path("overrides")).set("identity", d1Identity.deepCopy());
            ObjectNode conflictPlan = devices.previewCreate(s1, execConflict, "fp-pc");
            assertThat(conflictPlan.path("executable").asBoolean()).isFalse();
            assertThat(conflictPlan.path("issues").get(0).path("code").asText()).isEqualTo("RESOURCE_CONFLICT");
            assertThatThrownBy(() -> devices.executeCreate(ops, "req-exec-c", "fp-pc", s1,
                    conflictPlan.path("planId").asText(), execConflict))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // 4. Legitimate PRESERVE scene import path:
            //    (a) Rejects startNow=true.
            assertThatThrownBy(() -> devices.createDeviceForPreserveImport(s2, baseReq("BadStart", true), d1Identity))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
            //    (b) Conflicting identity saves a STOPPED copy with preserved identity WITHOUT hijacking D1.
            String preserveConflictId = devices.createDeviceForPreserveImport(s2, baseReq("PreserveConflict", false), d1Identity);
            ObjectNode preservedDoc = devices.getDevice(s2, preserveConflictId);
            assertThat(preservedDoc.path("status").path("power").asText()).isEqualTo("OFF");
            assertThat(preservedDoc.path("saved").path("identity").path("gbId").asText())
                    .isEqualTo(d1Identity.path("gbId").asText());
            assertThat(ids.findConflictEntries(d1Identity, d1ChCodes, "other-owner"))
                    .allSatisfy(entry -> assertThat(entry.ownerId()).isEqualTo(d1));
            //    Deleting the preserved copy leaves D1 ownership untouched; repeat conflict still fails with 409.
            devices.deleteSceneDevices(s2);
            assertThat(ids.findConflictEntries(d1Identity, d1ChCodes, "other-owner"))
                    .hasSize(4 + d1ChCodes.size())
                    .allSatisfy(entry -> assertThat(entry.ownerId()).isEqualTo(d1));
            assertThatThrownBy(() -> devices.createDeviceDirectly(s1, baseReq("AfterPreserveDelete", false), d1Identity))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

            //    (c) Unused identity in PRESERVE import succeeds and claims ownership for the imported copy.
            ObjectNode freshId = StrictJson.obj()
                    .put("serial", "SN-IMPORT-FRESH-1")
                    .put("mac", "02:AA:BB:CC:DD:01")
                    .put("gbId", "34020000001320999901")
                    .put("onvifUuid", "urn:uuid:00000000-0000-4000-8000-000000999901");
            String preserveFreshId = devices.createDeviceForPreserveImport(s3, baseReq("PreserveFresh", false), freshId);
            assertThat(ids.findConflictEntries(freshId, List.of(), "other-owner"))
                    .hasSize(4)
                    .allSatisfy(entry -> assertThat(entry.ownerId()).isEqualTo(preserveFreshId));

            // 5. PRESERVE scene copy keeps D1 owning the identity even after deleting the copied scene.
            devices.copySceneDevices(s1, s3, "PRESERVE", null);
            devices.deleteSceneDevices(s3);
            assertThat(ids.findConflictEntries(d1Identity, d1ChCodes, "other-owner"))
                    .hasSize(4 + d1ChCodes.size())
                    .allSatisfy(entry -> assertThat(entry.ownerId()).isEqualTo(d1));

            // 6. Concurrent attempts to claim the same free explicitIdentity: exactly 1 succeeds, 1 gets 409.
            ObjectNode raceId = StrictJson.obj()
                    .put("serial", "SN-RACE-001")
                    .put("mac", "02:AA:BB:CC:DD:99")
                    .put("gbId", "34020000001320999999")
                    .put("onvifUuid", "urn:uuid:00000000-0000-4000-8000-000000999999");
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger conflict409 = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<?>> futs = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    int idx = i;
                    futs.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                            devices.createDeviceDirectly(s1, baseReq("Race-" + idx, false), raceId);
                            ok.incrementAndGet();
                        } catch (V2Exception ve) {
                            if (ve.httpStatus == 409 && "RESOURCE_CONFLICT".equals(ve.code)) {
                                conflict409.incrementAndGet();
                            } else {
                                throw new AssertionError(ve);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    }));
                }
                ready.await();
                go.countDown();
                for (Future<?> f : futs) f.get();
            } finally {
                pool.shutdownNow();
            }
            assertThat(ok.get()).isEqualTo(1);
            assertThat(conflict409.get()).isEqualTo(1);
        }
    }
}
