package io.github.lunasaw.devicesimulator.v2.task;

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
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.TabularCodec;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M6TestCenterTest {

    @Test
    void tabularCodecSupportsCsvAndMacroFreeXlsxAndRejectsMacrosAndFormulas() throws Exception {
        List<String> headers = List.of("rowId", "name", "templateId", "gbId", "startNow");
        List<Map<String, String>> rows = List.of(
                Map.of("rowId", "R1", "name", "南门IPC-1", "templateId", "fixed", "gbId", "34020000001320000001", "startNow", "true"),
                Map.of("rowId", "R2", "name", "南门IPC-2", "templateId", "ptz", "gbId", "34020000001320000002", "startNow", "false")
        );

        byte[] csv = TabularCodec.writeCsv(headers, rows);
        TabularCodec.Table parsedCsv = TabularCodec.parseCsv(csv);
        assertThat(parsedCsv.rows()).hasSize(2);
        assertThat(parsedCsv.rows().get(0).get("gbId")).isEqualTo("34020000001320000001");

        byte[] xlsx = TabularCodec.writeXlsx(headers, rows);
        TabularCodec.Table parsedXlsx = TabularCodec.parseXlsx(xlsx);
        assertThat(parsedXlsx.rows()).hasSize(2);
        assertThat(parsedXlsx.rows().get(1).get("gbId")).isEqualTo("34020000001320000002");

        byte[] macroXlsx = buildZip(Map.of("xl/vbaProject.bin", "macro".getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> TabularCodec.parseXlsx(macroXlsx))
                .isInstanceOf(V2Exception.class)
                .hasMessageContaining("宏");

        String formulaSheet = """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1"><c r="A1" t="inlineStr"><is><t>rowId</t></is></c></row>
                    <row r="2"><c r="A2"><f>1+1</f><v>2</v></c></row>
                  </sheetData>
                </worksheet>
                """;
        byte[] formulaXlsx = buildZip(Map.of("xl/worksheets/sheet1.xml", formulaSheet.getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> TabularCodec.parseXlsx(formulaXlsx))
                .isInstanceOf(V2Exception.class)
                .hasMessageContaining("公式");
    }

    @Test
    void recipesBatchImportRetryPressureCleanupConflictPassiveOmissionAndCompatibilityConformToSchema(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        V2FileStore store = new V2FileStore(dir);
        Properties props = new Properties();
        InstanceRuntime runtime = new InstanceRuntime(store, "run-m6", props);
        PlanEngine plans = new PlanEngine("run-m6");
        StagedFileStore files = new StagedFileStore(store);
        SettingsService settings = new SettingsService(store, runtime, plans, c -> {});
        DeploymentPolicy policy = new DeploymentPolicy(props);
        TemplateService templates = new TemplateService(store, runtime, plans);
        SceneService scenes = new SceneService(store, runtime, plans, settings, files);
        GroupService groups = new GroupService(store, runtime, plans, scenes);
        IdentityAllocator ids = new IdentityAllocator();
        ResourceRegistry ports = new ResourceRegistry(settings, policy);
        DeviceService devices = new DeviceService(store, runtime, plans, settings, templates, scenes, groups, ids, ports,
                DeviceProtocolGateway.defaultLocalGateway());
        PeerService peers = new PeerService(store, runtime, plans, settings, policy, scenes, devices, ports,
                PeerProtocolGateway.defaultLocalGateway());

        RecipeService recipes = new RecipeService(store, runtime, plans, scenes, templates, ids);
        TestCenterService tc = new TestCenterService(store, runtime, plans, settings, files, scenes, templates, groups,
                devices, peers, ids, recipes);

        try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            String peerId = peers.createPeerDirectly("S1", StrictJson.obj()
                    .put("name", "本地国标上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode extPeerCfg = StrictJson.obj().put("name", "外部ONVIF客户端").put("source", "EXTERNAL").put("role", "ONVIF_CLIENT");
            extPeerCfg.set("endpoint", StrictJson.obj().put("host", "127.0.0.1").put("port", 8080));
            String onvifPeerId = peers.createPeerDirectly("S1", extPeerCfg, false);

            // 1. Save, list, edit, delete recipes
            ObjectNode genSpec = StrictJson.obj();
            genSpec.set("rule", StrictJson.obj().put("startGbId", "34020000001320001001").put("increment", 1).put("prefix", "压测IPC").put("seed", "seed-a"));
            ArrayNode pops = genSpec.putArray("populations");
            pops.add(StrictJson.obj().put("templateId", "nvr-4").put("count", 1).put("initialPower", "OFF"));
            pops.add(StrictJson.obj().put("templateId", "fixed").put("count", 2).put("initialPower", "OFF"));
            ArrayNode links = genSpec.putArray("links");
            links.add(StrictJson.obj().put("nvrOrdinal", 1).put("channelId", "C1").put("ipcOrdinal", 2).put("access", "DIRECT"));

            ObjectNode recBody1 = StrictJson.obj().put("name", "混合NVR配方");
            recBody1.set("recipe", StrictJson.obj().put("type", "GENERATION").set("generation", genSpec));
            ObjectNode saveRecOp = await(ops, recipes.saveRecipe(ops, "rec-1", "fp-rec1", "S1", recBody1));
            assertThat(validator.validate(catalog.schema("DS2Operation"), saveRecOp)).isEmpty();
            String recipeId = saveRecOp.path("results").get(0).path("target").path("id").asText();
            assertThat(validator.validate(catalog.schema("DS2SavedRecipe"), recipes.getRecipe("S1", recipeId))).isEmpty();

            ObjectNode recBody2 = StrictJson.obj().put("name", "混合NVR配方-v2");
            recBody2.set("recipe", StrictJson.obj().put("type", "GENERATION").set("generation", genSpec));
            ObjectNode editRecOp = await(ops, recipes.editRecipe(ops, "rec-2", "fp-rec2", "S1", recipeId, 1L, recBody2));
            assertThat(editRecOp.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(recipes.getRecipe("S1", recipeId).path("revision").asLong()).isEqualTo(2L);

            // 2. Batch GENERATE from recipe (preview + execute)
            ObjectNode batchGenBody = StrictJson.obj().put("action", "GENERATE").put("recipeId", recipeId).put("recipeRevision", 2);
            ObjectNode genPlan = tc.previewBatch("S1", batchGenBody, "fp-bgen");
            assertThat(validator.validate(catalog.schema("DS2Plan"), genPlan)).isEmpty();
            assertThat(genPlan.path("allocations").size()).isEqualTo(3);

            ObjectNode genOp = await(ops, tc.executeBatch(ops, "bgen-1", "fp-bgen", "S1", genPlan.path("planId").asText(), false, batchGenBody));
            String genTaskId = genOp.path("taskId").asText();
            ObjectNode genTask = tc.getTask("S1", genTaskId);
            assertThat(validator.validate(catalog.schema("DS2Task"), genTask)).isEmpty();
            assertThat(genTask.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(genTask.path("counts").path("passed").asInt()).isEqualTo(3);

            // 3. Export inventory (XLSX) and stage CSV with 1 valid + 1 bad template row -> PARTIAL + retryItems
            List<String> createdDevIds = devices.listDevices("S1", null, null, null, null).stream()
                    .map(d -> d.path("status").path("deviceId").asText()).toList();
            assertThat(createdDevIds).hasSize(3);

            ObjectNode expBody = StrictJson.obj().put("format", "XLSX");
            expBody.set("selection", StrictJson.obj().set("deviceIds", StrictJson.arr().add(createdDevIds.get(0))));
            ObjectNode expOp = await(ops, tc.exportInventory(ops, "exp-1", "fp-exp1", "S1", expBody));
            String expFileId = expOp.path("fileId").asText();
            byte[] expBytes = Base64.getDecoder().decode(files.readExport(expFileId).path("contentBase64").asText());
            TabularCodec.Table exportedTable = TabularCodec.parseXlsx(expBytes);
            assertThat(exportedTable.rows()).hasSize(1);

            byte[] partialCsv = TabularCodec.writeCsv(
                    List.of("rowId", "name", "templateId", "startNow"),
                    List.of(
                            Map.of("rowId", "ROW1", "name", "导入成功IPC", "templateId", "fixed", "startNow", "false"),
                            Map.of("rowId", "ROW2", "name", "导入失败IPC", "templateId", "T_UNKNOWN", "startNow", "false")
                    )
            );
            String csvFileId = files.stage("INVENTORY", "CSV", StrictJson.sha256Hex(partialCsv),
                    Base64.getEncoder().encodeToString(partialCsv));
            ObjectNode impBody = StrictJson.obj().put("action", "IMPORT").put("fileId", csvFileId).put("startNow", false);
            ObjectNode impPlan = tc.previewBatch("S1", impBody, "fp-imp");
            ObjectNode impOp = await(ops, tc.executeBatch(ops, "imp-1", "fp-imp", "S1", impPlan.path("planId").asText(), false, impBody));
            String impTaskId = impOp.path("taskId").asText();
            ObjectNode impTask = tc.getTask("S1", impTaskId);
            assertThat(impTask.path("state").asText()).isEqualTo("PARTIAL");
            assertThat(impTask.path("counts").path("passed").asInt()).isEqualTo(1);
            assertThat(impTask.path("counts").path("failed").asInt()).isEqualTo(1);

            List<ObjectNode> failedItems = tc.listTaskItems("S1", impTaskId, null, null, null, null, null, true, false);
            assertThat(failedItems).hasSize(1);
            String failedItemId = failedItems.get(0).path("itemId").asText();
            assertThat(validator.validate(catalog.schema("DS2TaskItem"), failedItems.get(0))).isEmpty();

            ObjectNode retryBody = StrictJson.obj().put("mode", "FAILED_ITEMS");
            retryBody.set("itemIds", StrictJson.arr().add(failedItemId));
            ObjectNode retryPlan = tc.previewRetryItems("S1", impTaskId, retryBody, "fp-ret1");
            assertThat(validator.validate(catalog.schema("DS2Plan"), retryPlan)).isEmpty();
            ObjectNode retryOp = await(ops, tc.executeRetryItems(ops, "ret-1", "fp-ret1", "S1", impTaskId, retryPlan.path("planId").asText(), retryBody));
            assertThat(retryOp.has("taskId")).isTrue();

            // 4. Pressure EXISTING device with concurrent external edit -> cleanup.remaining conflict + retryItems(CLEANUP)
            String targetDev = createdDevIds.get(1);
            ObjectNode pressExisting = StrictJson.obj()
                    .put("protocol", "GB28181").put("role", "GB_DEVICE").put("peerId", peerId).put("version", "2022");
            ObjectNode pressDevs = StrictJson.obj().put("source", "EXISTING");
            pressDevs.set("selection", StrictJson.obj().set("deviceIds", StrictJson.arr().add(targetDev)));
            pressExisting.set("devices", pressDevs);
            pressExisting.set("load", StrictJson.obj().put("mode", "ACTIVE").put("action", "REGISTER")
                    .put("concurrency", 1).put("ratePerSecond", 1).put("durationSeconds", 1));
            ObjectNode pressInput = StrictJson.obj();
            pressInput.set("pressure", pressExisting);
            ObjectNode pressPlan = tc.previewPressure("S1", pressInput, "fp-pr1");
            assertThat(validator.validate(catalog.schema("DS2Plan"), pressPlan)).isEmpty();

            tc.setBeforeCleanupHookForTest(taskId -> {
                devices.patchDeviceDirectly("S1", targetDev, StrictJson.obj().put("name", "用户外部并发修改名"), "LATER");
            });
            ObjectNode prOp = await(ops, tc.executePressure(ops, "pr-1", "fp-pr1", "S1", pressPlan.path("planId").asText(), pressInput));
            tc.setBeforeCleanupHookForTest(null);
            assertThat(prOp.path("state").asText()).isEqualTo("SUCCEEDED");
            String prTaskId = prOp.path("taskId").asText();
            ObjectNode prTask = tc.getTask("S1", prTaskId);
            assertThat(validator.validate(catalog.schema("DS2Task"), prTask)).isEmpty();
            assertThat(prTask.path("cleanup").path("restored").asText()).isEqualTo("FAILED");
            assertThat(prTask.path("cleanup").path("remaining").size()).isGreaterThanOrEqualTo(1);
            assertThat(devices.getDevice("S1", targetDev).path("saved").path("name").asText()).isEqualTo("用户外部并发修改名");

            List<ObjectNode> cleanupPending = tc.listTaskItems("S1", prTaskId, null, null, null, null, null, false, true);
            assertThat(cleanupPending).hasSize(1);
            ObjectNode retryCleanBody = StrictJson.obj().put("mode", "CLEANUP");
            retryCleanBody.set("itemIds", StrictJson.arr().add(cleanupPending.get(0).path("itemId").asText()));
            ObjectNode rcPlan = tc.previewRetryItems("S1", prTaskId, retryCleanBody, "fp-rc1");
            await(ops, tc.executeRetryItems(ops, "rc-1", "fp-rc1", "S1", prTaskId, rcPlan.path("planId").asText(), retryCleanBody));
            assertThat(tc.getTask("S1", prTaskId).path("cleanup").path("restored").asText()).isEqualTo("RESTORED");

            // 5. Passive ONVIF_DEVICE pressure omits successRate when passed+failed==0 and omits firstPackets/firstFrames when UNAVAILABLE
            ObjectNode passivePress = StrictJson.obj()
                    .put("protocol", "ONVIF").put("role", "ONVIF_DEVICE").put("peerId", onvifPeerId);
            passivePress.set("profiles", StrictJson.arr().add("S"));
            ObjectNode pDevs2 = StrictJson.obj().put("source", "EXISTING");
            pDevs2.set("selection", StrictJson.obj().set("deviceIds", StrictJson.arr().add(targetDev)));
            passivePress.set("devices", pDevs2);
            passivePress.set("load", StrictJson.obj().put("mode", "PASSIVE").put("durationSeconds", 1));
            ObjectNode passIn = StrictJson.obj();
            passIn.set("pressure", passivePress);
            ObjectNode passPlan = tc.previewPressure("S1", passIn, "fp-pass1");
            ObjectNode passOp = await(ops, tc.executePressure(ops, "pass-1", "fp-pass1", "S1", passPlan.path("planId").asText(), passIn));
            String passTaskId = passOp.path("taskId").asText();
            ObjectNode passTask = tc.getTask("S1", passTaskId);
            assertThat(validator.validate(catalog.schema("DS2Task"), passTask)).isEmpty();
            ObjectNode latestMetrics = (ObjectNode) passTask.path("latest");
            assertThat(validator.validate(catalog.schema("DS2Metrics"), latestMetrics)).isEmpty();
            assertThat(latestMetrics.path("receiverObservation").asText()).isEqualTo("UNAVAILABLE");
            assertThat(latestMetrics.has("successRate")).isFalse();
            assertThat(latestMetrics.has("firstPackets")).isFalse();
            assertThat(latestMetrics.has("firstFrames")).isFalse();

            // 6. Compatibility check
            ObjectNode compatBody = StrictJson.obj().put("peerId", peerId).put("role", "GB_DEVICE");
            compatBody.set("targets", StrictJson.arr().add(StrictJson.obj().put("kind", "DEVICE").put("id", targetDev).put("sceneId", "S1")));
            compatBody.set("standard", StrictJson.obj().put("protocol", "GB28181").put("version", "2022"));
            compatBody.set("actions", StrictJson.arr().add("REGISTER").add("CATALOG").add("LIVE"));
            ObjectNode compatPlan = tc.previewCompatibility("S1", compatBody, "fp-comp1");
            assertThat(validator.validate(catalog.schema("DS2Plan"), compatPlan)).isEmpty();
            ObjectNode compatOp = await(ops, tc.executeCompatibility(ops, "comp-1", "fp-comp1", "S1", compatPlan.path("planId").asText(), compatBody));
            ObjectNode compatTask = tc.getTask("S1", compatOp.path("taskId").asText());
            assertThat(validator.validate(catalog.schema("DS2Task"), compatTask)).isEmpty();
            assertThat(compatTask.path("type").asText()).isEqualTo("COMPATIBILITY");

            // 7. Delete recipe with preview + confirm
            ObjectNode delRecPlan = recipes.previewDelete("S1", recipeId, 2L, StrictJson.obj().put("confirm", "DELETE"), "fp-drec");
            await(ops, recipes.executeDelete(ops, "drec-1", "fp-drec", "S1", recipeId, 2L, delRecPlan.path("planId").asText(), true, StrictJson.obj().put("confirm", "DELETE")));
            assertThat(recipes.listRecipes("S1")).isEmpty();
        }
    }

    private static ObjectNode await(OperationEngine ops, ObjectNode receipt) {
        try {
            return ops.awaitTerminal(receipt.path("operationId").asText(), 3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
