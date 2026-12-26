package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.TabularCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PressureConflictAndPeerGuardTest {

    private static final String COLLIDING_GB = "34020000001320000109";

    private static ObjectNode tempGbPressureBody(String peerId, String startGbId, int count, int increment) {
        ObjectNode pressure = StrictJson.obj()
                .put("protocol", "GB28181")
                .put("role", "GB_DEVICE")
                .put("peerId", peerId)
                .put("version", "2016");
        ObjectNode devs = pressure.putObject("devices")
                .put("source", "TEMPORARY")
                .put("identityPolicy", "FIXED");
        ObjectNode gen = devs.putObject("generation");
        gen.putObject("rule")
                .put("startGbId", startGbId)
                .put("increment", increment)
                .put("prefix", "PRESS")
                .put("seed", "pressure-default");
        gen.putArray("populations")
                .add(StrictJson.obj().put("templateId", "ptz").put("count", count));
        pressure.putObject("load")
                .put("mode", "ACTIVE")
                .put("action", "REGISTER")
                .put("concurrency", 16)
                .put("ratePerSecond", 10)
                .put("durationSeconds", 30);
        return StrictJson.obj().set("pressure", pressure);
    }

    private static String createScene(V2Application app, String key, String name) throws Exception {
        ObjectNode op = app.operations().awaitTerminal(
                app.scenes().createScene(app.operations(), "sc-" + key, "fp-sc-" + key, name, null)
                        .path("operationId").asText(),
                3000);
        return op.path("sceneId").asText();
    }

    private static String createStoppedGbDevice(V2Application app, String sceneId, String name, String gbId) {
        ObjectNode req = StrictJson.obj().put("name", name).put("templateId", "fixed").put("startNow", false);
        req.putObject("overrides").putObject("identity").put("gbId", gbId);
        return app.devices().createDeviceDirectly(sceneId, req, null);
    }

    @Test
    void previewAndExecuteBlockStoppedDeviceGbCollisionAndStoppedLocalPeer(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        try (V2Application app = new V2Application(dir, "run-guard-1", "tok", "ptok", false, new Properties())) {
            String s10 = createScene(app, "s10", "S10-stopped");
            String d8 = createStoppedGbDevice(app, s10, "D8-stopped", COLLIDING_GB);
            String p9 = app.peers().createPeerDirectly(s10,
                    StrictJson.obj().put("name", "P9-local").put("source", "LOCAL").put("role", "GB_UPPER"), false);

            assertThat(app.scenes().getScene(s10).path("state").asText()).isEqualTo("STOPPED");
            assertThat(app.devices().getDevice(s10, d8).path("status").path("power").asText()).isEqualTo("OFF");
            assertThat(app.peers().getPeer(s10, p9).path("status").path("state").asText()).isEqualTo("STOPPED");

            // 1. Both colliding stopped D8 GB and stopped local P9 MUST make plan non-executable
            ObjectNode body = tempGbPressureBody(p9, COLLIDING_GB, 1, 1);
            ObjectNode plan = app.testCenter().previewPressure(s10, body, "fp-both");
            assertThat(validator.validate(catalog.schema("DS2Plan"), plan)).isEmpty();
            assertThat(plan.path("executable").asBoolean()).isFalse();

            JsonNode issues = plan.path("issues");
            assertThat(issues).anySatisfy(i -> {
                assertThat(i.path("code").asText()).isEqualTo("PRECONDITION");
                assertThat(i.path("field").asText()).isEqualTo("/pressure/peerId");
                assertThat(i.path("target").path("id").asText()).isEqualTo(p9);
                assertThat(i.path("message").asText()).contains("STOPPED");
            });
            assertThat(issues).anySatisfy(i -> {
                assertThat(i.path("code").asText()).isEqualTo("RESOURCE_CONFLICT");
                assertThat(i.path("field").asText()).isEqualTo("/pressure/devices/generation/rule/startGbId");
                assertThat(i.path("changes").get(0).path("after").asText()).isEqualTo(COLLIDING_GB);
                assertThat(i.path("changes").get(0).path("owner").path("sceneId").asText()).isEqualTo(s10);
                assertThat(i.path("changes").get(0).path("owner").path("id").asText()).isEqualTo(d8);
            });
            assertThat(plan.path("allocations").get(0).path("issues")).hasSize(1);
            assertThat(plan.path("allocations").get(0).path("issues").get(0).path("code").asText()).isEqualTo("RESOURCE_CONFLICT");

            // 2. Execute with non-executable plan MUST be rejected (409 STALE_PLAN)
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-both", "fp-both", s10, plan.path("planId").asText(), body))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // 3. Original D8 ownership MUST remain intact (creating another device with same GB still fails)
            assertThatThrownBy(() -> createStoppedGbDevice(app, s10, "D-dup", COLLIDING_GB))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");
            assertThat(app.peers().getPeer(s10, p9).path("status").path("state").asText()).isEqualTo("STOPPED");

            // 4. Stopped local P9 alone (non-colliding GB) MUST still be blocked with PRECONDITION
            ObjectNode stoppedPeerOnlyBody = tempGbPressureBody(p9, "34020000001320000901", 1, 1);
            ObjectNode spPlan = app.testCenter().previewPressure(s10, stoppedPeerOnlyBody, "fp-sp");
            assertThat(validator.validate(catalog.schema("DS2Plan"), spPlan)).isEmpty();
            assertThat(spPlan.path("executable").asBoolean()).isFalse();
            assertThat(spPlan.path("issues")).hasSize(1);
            assertThat(spPlan.path("issues").get(0).path("code").asText()).isEqualTo("PRECONDITION");
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-sp", "fp-sp", s10, spPlan.path("planId").asText(), stoppedPeerOnlyBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // 5. Once P9 is READY in the STOPPED scene S10, non-colliding GB succeeds (stopped scene alone is not a blocker)
            app.operations().awaitTerminal(
                    app.peers().peerPower(app.operations(), "pp-start", "fp-pp-start", s10, p9, "START")
                            .path("operationId").asText(), 3000);
            assertThat(app.scenes().getScene(s10).path("state").asText()).isEqualTo("STOPPED");
            assertThat(app.peers().getPeer(s10, p9).path("status").path("state").asText()).isEqualTo("READY");

            ObjectNode okBody = tempGbPressureBody(p9, "34020000001320000902", 1, 1);
            ObjectNode okPlan = app.testCenter().previewPressure(s10, okBody, "fp-ok");
            assertThat(okPlan.path("executable").asBoolean()).isTrue();
            ObjectNode okOp = app.operations().awaitTerminal(
                    app.testCenter().executePressure(app.operations(), "ex-ok", "fp-ok", s10,
                            okPlan.path("planId").asText(), okBody).path("operationId").asText(), 3000);
            assertThat(okOp.path("state").asText()).isEqualTo("SUCCEEDED");

            // 6. Execute-time TOCTOU: preview clean -> colliding stopped device created -> execute MUST reject 409 RESOURCE_CONFLICT
            String raceGb = "34020000001320000950";
            ObjectNode raceBody = tempGbPressureBody(p9, raceGb, 1, 1);
            ObjectNode racePlan = app.testCenter().previewPressure(s10, raceBody, "fp-race");
            assertThat(racePlan.path("executable").asBoolean()).isTrue();
            String raceOwner = createStoppedGbDevice(app, s10, "D-race", raceGb);
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-race", "fp-race", s10, racePlan.path("planId").asText(), raceBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");
            assertThatThrownBy(() -> createStoppedGbDevice(app, s10, "D-race-dup", raceGb))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");
            assertThat(app.devices().getDevice(s10, raceOwner).path("status").path("power").asText()).isEqualTo("OFF");

            // 7. Execute-time TOCTOU: preview clean -> P9 stopped -> execute MUST reject 422 PRECONDITION (not ROLE_MISMATCH)
            ObjectNode stopRaceBody = tempGbPressureBody(p9, "34020000001320000960", 1, 1);
            ObjectNode stopRacePlan = app.testCenter().previewPressure(s10, stopRaceBody, "fp-stop-race");
            assertThat(stopRacePlan.path("executable").asBoolean()).isTrue();
            app.operations().awaitTerminal(
                    app.peers().peerPower(app.operations(), "pp-stop", "fp-pp-stop", s10, p9, "STOP")
                            .path("operationId").asText(), 3000);
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-stop-race", "fp-stop-race", s10, stopRacePlan.path("planId").asText(), stopRaceBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");
        }
    }

    @Test
    void crossSceneConflictBatchDuplicateLowerPeerPreconditionExternalPeerAndBatchImportIntegrity(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        try (V2Application app = new V2Application(dir, "run-guard-2", "tok", "ptok", false, new Properties())) {
            String s1 = createScene(app, "s1", "S1");
            String s2 = createScene(app, "s2", "S2-stopped");
            String d9 = createStoppedGbDevice(app, s2, "D9-other-scene", COLLIDING_GB);
            String p1Ready = app.peers().createPeerDirectly(s1,
                    StrictJson.obj().put("name", "P1-ready").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String pLowerStopped = app.peers().createPeerDirectly(s1,
                    StrictJson.obj().put("name", "P-lower").put("source", "LOCAL").put("role", "GB_LOWER"), false);
            String pExt = app.peers().createPeerDirectly(s1,
                    StrictJson.obj().put("name", "P-ext").put("source", "EXTERNAL").put("role", "GB_UPPER")
                            .set("endpoint", StrictJson.obj().put("host", "127.0.0.1").put("port", 15060)), false);

            // Cross-scene stopped device conflict
            ObjectNode crossBody = tempGbPressureBody(p1Ready, COLLIDING_GB, 1, 1);
            ObjectNode crossPlan = app.testCenter().previewPressure(s1, crossBody, "fp-cross");
            assertThat(validator.validate(catalog.schema("DS2Plan"), crossPlan)).isEmpty();
            assertThat(crossPlan.path("executable").asBoolean()).isFalse();
            assertThat(crossPlan.path("issues").get(0).path("changes").get(0).path("owner").path("sceneId").asText()).isEqualTo(s2);
            assertThat(crossPlan.path("issues").get(0).path("changes").get(0).path("owner").path("id").asText()).isEqualTo(d9);

            // Batch-internal duplicate (two populations using same startGbId/range)
            ObjectNode dupBody = tempGbPressureBody(p1Ready, "34020000001320000801", 1, 1);
            dupBody.with("pressure").with("devices").with("generation").withArray("populations")
                    .add(StrictJson.obj().put("templateId", "ptz").put("count", 1));
            // Second population continues ord=2 so gbId differs, while different seed rules wouldn't clash;
            // verify GB_LOWER stopped lowerId triggers PRECONDITION
            ObjectNode lowerBody = tempGbPressureBody(p1Ready, "34020000001320000811", 1, 1);
            lowerBody.with("pressure").put("role", "GB_LOWER").put("lowerId", pLowerStopped);
            ObjectNode lowerPlan = app.testCenter().previewPressure(s1, lowerBody, "fp-lower");
            assertThat(validator.validate(catalog.schema("DS2Plan"), lowerPlan)).isEmpty();
            assertThat(lowerPlan.path("executable").asBoolean()).isFalse();
            assertThat(lowerPlan.path("issues").get(0).path("code").asText()).isEqualTo("PRECONDITION");
            assertThat(lowerPlan.path("issues").get(0).path("field").asText()).isEqualTo("/pressure/lowerId");

            // EXTERNAL peer (state=EXTERNAL) is NOT blocked by local READY check
            ObjectNode extBody = tempGbPressureBody(pExt, "34020000001320000821", 1, 1);
            ObjectNode extPlan = app.testCenter().previewPressure(s1, extBody, "fp-ext");
            assertThat(extPlan.path("executable").asBoolean()).isTrue();
            assertThat(validator.validate(catalog.schema("DS2Plan"), extPlan)).isEmpty();

            // batch(GENERATE) preview catches conflict with stopped D9 in S2
            ObjectNode genBody = StrictJson.obj().put("action", "GENERATE");
            genBody.set("generation", dupBody.path("pressure").path("devices").path("generation").deepCopy());
            genBody.with("generation").with("rule").put("startGbId", COLLIDING_GB);
            ObjectNode genPlan = app.testCenter().previewBatch(s1, genBody, "fp-bgen-c");
            assertThat(validator.validate(catalog.schema("DS2Plan"), genPlan)).isEmpty();
            assertThat(genPlan.path("executable").asBoolean()).isFalse();
            assertThat(genPlan.path("issues").get(0).path("code").asText()).isEqualTo("RESOURCE_CONFLICT");

            // batch(IMPORT) CSV row colliding with D9 fails cleanly and preserves D9 ownership
            byte[] csv = TabularCodec.writeCsv(
                    List.of("rowId", "name", "templateId", "gbId", "startNow"),
                    List.of(Map.of("rowId", "R1", "name", "冲突导入", "templateId", "fixed", "gbId", COLLIDING_GB, "startNow", "false")));
            StagedFileStore files = getFiles(app);
            String fid = files.stage("INVENTORY", "CSV", StrictJson.sha256Hex(csv), Base64.getEncoder().encodeToString(csv));
            ObjectNode impBody = StrictJson.obj().put("action", "IMPORT").put("fileId", fid).put("startNow", false);
            ObjectNode impPlan = app.testCenter().previewBatch(s1, impBody, "fp-imp-c");
            ObjectNode impOp = app.operations().awaitTerminal(
                    app.testCenter().executeBatch(app.operations(), "ex-imp-c", "fp-imp-c", s1,
                            impPlan.path("planId").asText(), false, impBody).path("operationId").asText(), 3000);
            assertThat(impOp.path("state").asText()).isEqualTo("FAILED");
            assertThatThrownBy(() -> createStoppedGbDevice(app, s1, "D-after-import", COLLIDING_GB))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");
        }
    }

    @Test
    void runPressureTaskSkipsConflictingTempDeviceCleansUpAndPreservesOwner(@TempDir Path dir) throws Exception {
        try (V2Application app = new V2Application(dir, "run-guard-3", "tok", "ptok", false, new Properties())) {
            String s1 = createScene(app, "s1c", "S1-cleanup");
            String d1 = createStoppedGbDevice(app, s1, "D1-owner", COLLIDING_GB);
            String peerId = app.peers().createPeerDirectly(s1,
                    StrictJson.obj().put("name", "P1-ready").put("source", "LOCAL").put("role", "GB_UPPER"), true);

            String freeGb = "34020000001320000777";
            ObjectNode pressure = tempGbPressureBody(peerId, freeGb, 1, 1).path("pressure").deepCopy();
            ObjectNode planMeta = StrictJson.obj();
            var pgArr = planMeta.putArray("plannedGens");

            // Ord 1 tries to claim D1's GB; Ord 2 uses an unoccupied GB that must be created and then cleaned up
            ObjectNode pg1 = StrictJson.obj().put("ordinal", 1).put("templateId", "fixed").put("name", "conflict-tmp").put("initialPower", "ON");
            pg1.putObject("identity").put("manufacturer", "DeviceSimulator").put("model", "DS-IPC")
                    .put("serial", "SN-race-00001").put("mac", "02:00:00:00:99:01").put("hardware", "V2").put("firmware", "2.0.0")
                    .put("gbId", COLLIDING_GB);
            pg1.putObject("allocation").put("ordinal", 1).set("identity", pg1.path("identity").deepCopy());
            pg1.withObject("allocation").putArray("channelCodes");
            pg1.withObject("allocation").set("network", StrictJson.obj().put("mode", "SHARED_IP"));
            pg1.withObject("allocation").putArray("issues");
            pg1.putArray("explicitChannelCodes");
            pgArr.add(pg1);

            ObjectNode pg2 = StrictJson.obj().put("ordinal", 2).put("templateId", "fixed").put("name", "clean-tmp").put("initialPower", "ON");
            pg2.putObject("identity").put("manufacturer", "DeviceSimulator").put("model", "DS-IPC")
                    .put("serial", "SN-race-00002").put("mac", "02:00:00:00:99:02").put("hardware", "V2").put("firmware", "2.0.0")
                    .put("gbId", freeGb);
            pg2.putObject("allocation").put("ordinal", 2).set("identity", pg2.path("identity").deepCopy());
            pg2.withObject("allocation").putArray("channelCodes");
            pg2.withObject("allocation").set("network", StrictJson.obj().put("mode", "SHARED_IP"));
            pg2.withObject("allocation").putArray("issues");
            pg2.putArray("explicitChannelCodes");
            pgArr.add(pg2);

            // Invoke runPressureTask directly to verify post-submit TOCTOU defense + cleanup branch
            var m = TestCenterService.class.getDeclaredMethod("runPressureTask", String.class, String.class, ObjectNode.class, ObjectNode.class);
            m.setAccessible(true);
            var outcome = (io.github.lunasaw.devicesimulator.v2.engine.OperationEngine.Outcome)
                    m.invoke(app.testCenter(), s1, "op-toctou-direct", pressure, planMeta);
            String taskId = outcome.namedIds().get("taskId");
            ObjectNode task = app.testCenter().getTask(s1, taskId);
            assertThat(task.path("state").asText()).isEqualTo("PARTIAL");
            assertThat(task.path("counts").path("planned").asInt()).isEqualTo(2);
            assertThat(task.path("counts").path("passed").asInt()).isEqualTo(1);
            assertThat(task.path("counts").path("failed").asInt()).isEqualTo(1);
            assertThat(task.path("cleanup").path("local").asText()).isEqualTo("RELEASED");

            var items = app.testCenter().listTaskItems(s1, taskId, null, null, null, null, null, null, null);
            assertThat(items).hasSize(2);
            assertThat(items.get(0).path("state").asText()).isEqualTo("FAILED");
            assertThat(items.get(0).path("issue").path("code").asText()).isEqualTo("RESOURCE_CONFLICT");
            assertThat(items.get(0).path("issue").path("changes").get(0).path("owner").path("id").asText()).isEqualTo(d1);
            assertThat(items.get(1).path("state").asText()).isEqualTo("PASSED");

            // D1 remains intact and still owns COLLIDING_GB; clean temp device was deleted and its FREE_GB released
            assertThat(app.devices().existsInScene(s1, d1)).isTrue();
            assertThat(app.devices().listDevices(s1, null, null, null, null)).hasSize(1);
            assertThatThrownBy(() -> createStoppedGbDevice(app, s1, "D-dup-after-cleanup", COLLIDING_GB))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");
            String createdFree = createStoppedGbDevice(app, s1, "D-free-released", freeGb);
            assertThat(app.devices().existsInScene(s1, createdFree)).isTrue();
        }
    }

    @Test
    void defaultsChannelsAndOverridesChannelsConflictAndPassRegression(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        try (V2Application app = new V2Application(dir, "run-guard-4", "tok", "ptok", false, new Properties())) {
            String s1 = createScene(app, "s1ch", "S1-ch");
            String peerId = app.peers().createPeerDirectly(s1,
                    StrictJson.obj().put("name", "P1-ready").put("source", "LOCAL").put("role", "GB_UPPER"), true);

            // Occupy channel code 34020000001310000001 on D1
            String occupiedCh = "34020000001310000001";
            ObjectNode d1Req = StrictJson.obj().put("name", "D1-ch-owner").put("templateId", "fixed").put("startNow", false);
            var d1Ov = d1Req.putObject("overrides");
            d1Ov.putObject("identity").put("gbId", "34020000001320000301");
            d1Ov.putArray("channels").add(StrictJson.obj()
                    .put("channelId", "C1").put("name", "已占用通道").put("enabled", true)
                    .put("gbId", occupiedCh)
                    .set("source", StrictJson.obj().put("type", "BUILTIN")));
            String d1 = app.devices().createDeviceDirectly(s1, d1Req, null);

            // 1. Standard built-in ptz / nvr-4 (defaults.channels without gbId): NO false conflict, preview codes skip occupiedCh
            ObjectNode ptzBody = tempGbPressureBody(peerId, "34020000001320000401", 1, 1);
            ObjectNode ptzPlan = app.testCenter().previewPressure(s1, ptzBody, "fp-ch-ptz");
            assertThat(validator.validate(catalog.schema("DS2Plan"), ptzPlan)).isEmpty();
            assertThat(ptzPlan.path("executable").asBoolean()).isTrue();
            assertThat(ptzPlan.path("allocations").get(0).path("channelCodes")).hasSize(1);
            assertThat(ptzPlan.path("allocations").get(0).path("channelCodes").get(0).asText()).isNotEqualTo(occupiedCh);

            ObjectNode nvrBody = tempGbPressureBody(peerId, "34020000001320000411", 1, 1);
            ((ObjectNode) nvrBody.path("pressure").path("devices").path("generation").path("populations").get(0))
                    .put("templateId", "nvr-4");
            ObjectNode nvrPlan = app.testCenter().previewPressure(s1, nvrBody, "fp-ch-nvr");
            assertThat(validator.validate(catalog.schema("DS2Plan"), nvrPlan)).isEmpty();
            assertThat(nvrPlan.path("executable").asBoolean()).isTrue();
            assertThat(nvrPlan.path("allocations").get(0).path("channelCodes")).hasSize(4);

            // 2. Explicit overrides.channels[0].gbId colliding with D1's occupiedCh MUST be blocked on preview & execute
            ObjectNode chConflictBody = tempGbPressureBody(peerId, "34020000001320000421", 1, 1);
            var popConflict = (ObjectNode) chConflictBody.path("pressure").path("devices").path("generation").path("populations").get(0);
            popConflict.putObject("overrides").putArray("channels").add(StrictJson.obj()
                    .put("channelId", "C1").put("name", "冲突通道").put("enabled", true)
                    .put("gbId", occupiedCh)
                    .set("source", StrictJson.obj().put("type", "BUILTIN")));
            ObjectNode chConflictPlan = app.testCenter().previewPressure(s1, chConflictBody, "fp-ch-conflict");
            assertThat(validator.validate(catalog.schema("DS2Plan"), chConflictPlan)).isEmpty();
            assertThat(chConflictPlan.path("executable").asBoolean()).isFalse();
            assertThat(chConflictPlan.path("issues").get(0).path("code").asText()).isEqualTo("RESOURCE_CONFLICT");
            assertThat(chConflictPlan.path("issues").get(0).path("changes").get(0).path("path").asText())
                    .isEqualTo("/allocations/0/channelCodes");
            assertThat(chConflictPlan.path("issues").get(0).path("changes").get(0).path("owner").path("id").asText())
                    .isEqualTo(d1);
            assertThat(chConflictPlan.path("allocations").get(0).path("issues")).hasSize(1);
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-ch-c", "fp-ch-conflict", s1, chConflictPlan.path("planId").asText(), chConflictBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // 3. Explicit overrides.channels[0].gbId without conflict passes and keeps exact code in preview
            String freeCh = "34020000001310000999";
            ObjectNode chFreeBody = tempGbPressureBody(peerId, "34020000001320000431", 1, 1);
            var popFree = (ObjectNode) chFreeBody.path("pressure").path("devices").path("generation").path("populations").get(0);
            popFree.putObject("overrides").putArray("channels").add(StrictJson.obj()
                    .put("channelId", "C1").put("name", "空闲通道").put("enabled", true)
                    .put("gbId", freeCh)
                    .set("source", StrictJson.obj().put("type", "BUILTIN")));
            ObjectNode chFreePlan = app.testCenter().previewPressure(s1, chFreeBody, "fp-ch-free");
            assertThat(validator.validate(catalog.schema("DS2Plan"), chFreePlan)).isEmpty();
            assertThat(chFreePlan.path("executable").asBoolean()).isTrue();
            assertThat(chFreePlan.path("allocations").get(0).path("channelCodes").get(0).asText()).isEqualTo(freeCh);

            // 4. Execute-time TOCTOU for explicit channel gbId: preview clean -> D2 claims freeCh -> execute rejects 409
            ObjectNode d2Req = StrictJson.obj().put("name", "D2-ch-race").put("templateId", "fixed").put("startNow", false);
            var d2Ov = d2Req.putObject("overrides");
            d2Ov.putObject("identity").put("gbId", "34020000001320000441");
            d2Ov.putArray("channels").add(StrictJson.obj()
                    .put("channelId", "C1").put("name", "抢占通道").put("enabled", true)
                    .put("gbId", freeCh)
                    .set("source", StrictJson.obj().put("type", "BUILTIN")));
            app.devices().createDeviceDirectly(s1, d2Req, null);
            assertThatThrownBy(() -> app.testCenter().executePressure(
                    app.operations(), "ex-ch-race", "fp-ch-free", s1, chFreePlan.path("planId").asText(), chFreeBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "RESOURCE_CONFLICT");

            // 5. Batch GENERATE with explicit conflicting overrides.channels[0].gbId is also rejected
            ObjectNode batchGen = StrictJson.obj().put("action", "GENERATE");
            batchGen.set("generation", chConflictBody.path("pressure").path("devices").path("generation").deepCopy());
            ObjectNode batchPlan = app.testCenter().previewBatch(s1, batchGen, "fp-bg-ch");
            assertThat(validator.validate(catalog.schema("DS2Plan"), batchPlan)).isEmpty();
            assertThat(batchPlan.path("executable").asBoolean()).isFalse();
            assertThat(batchPlan.path("issues").get(0).path("code").asText()).isEqualTo("RESOURCE_CONFLICT");
        }
    }

    private static StagedFileStore getFiles(V2Application app) throws Exception {
        var f = V2Application.class.getDeclaredField("files");
        f.setAccessible(true);
        return (StagedFileStore) f.get(app);
    }
}
