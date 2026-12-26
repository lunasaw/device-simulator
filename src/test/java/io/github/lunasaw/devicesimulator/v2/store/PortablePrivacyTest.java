package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.task.ReportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Uses the local file codec, production plan/operation engines and isolated in-process Mock gateways. */
class PortablePrivacyTest {
    private static final String MARK = "synthetic-private";
    @TempDir Path dir;
    private V2FileStore store;
    private InstanceRuntime runtime;
    private PlanEngine plans;
    private StagedFileStore files;
    private SceneService scenes;
    private SettingsService settings;

    @BeforeEach
    void setUp() {
        var props = new Properties();
        props.setProperty("v2.adapters", "mock");
        props.setProperty("v2.endpoint.lab.role", "GB_UPPER");
        store = new V2FileStore(dir);
        runtime = new InstanceRuntime(store, "run", props);
        plans = new PlanEngine("run");
        files = new StagedFileStore(store);
        settings = new SettingsService(store, runtime, plans, null);
        scenes = new SceneService(store, runtime, plans, settings, files);
    }

    private static ObjectNode scene() {
        var doc = StrictJson.obj().put("formatVersion", "2").put("name", "import");
        doc.putArray("devices");
        doc.putArray("groups");
        doc.putArray("recipes");
        doc.putArray("peers").addObject().put("peerId", "P8").putObject("config")
                .put("name", "upper").put("source", "EXTERNAL").put("role", "GB_UPPER").put("targetRef", "lab");
        return doc;
    }

    private ObjectNode staged(String purpose, ObjectNode doc) {
        var bytes = StrictJson.toBytes(doc);
        String id = files.stage(purpose, "JSON", StrictJson.sha256Hex(bytes), Base64.getEncoder().encodeToString(bytes));
        return StrictJson.obj().put("fileId", id).put("name", "import");
    }

    @ParameterizedTest
    @ValueSource(strings = {"address", "password", "leaseId", "registrationRef", "clearPassword", "passive",
            "foreign", "wrongRole", "flat", "sibling", "device", "state", "nestedAddress"})
    void scenePreviewAndExecuteRejectUnsafePortableObjectsWithoutSideEffects(String kind) {
        ObjectNode doc = scene();
        var config = doc.withObject("/peers/0/config");
        switch (kind) {
            case "address" -> {
                config.remove("targetRef");
                config.putObject("address").put("ip", "127.0.0.1").put("port", 5060);
            }
            case "passive" -> {
                config.remove("targetRef");
                config.put("role", "GB_DEVICE").put("upperPeerId", "P1").put("gbId", "34020000001310000001");
            }
            case "foreign" -> config.put("targetRef", "unknown");
            case "wrongRole" -> config.put("role", "ONVIF_DEVICE");
            case "clearPassword" -> config.put("clearPassword", true);
            case "registrationRef" -> config.putObject("registrationRef").put("leaseId", MARK);
            case "flat" -> doc.withArray("peers").set(0, config.deepCopy().put("PaSsWoRd", MARK));
            case "sibling" -> doc.withObject("/peers/0").putObject("address").put("ip", "127.0.0.1");
            case "nestedAddress" -> doc.withArray("devices").addObject().putObject("overrides")
                    .putArray("uppers").addObject().putObject("address").put("ip", "127.0.0.1").put("port", 5060);
            case "device" -> doc.withArray("devices").addObject().putObject("overrides").put("password", MARK);
            case "state" -> doc.putArray("registrations").addObject().put("leaseId", MARK);
            default -> config.put(kind, MARK);
        }
        var body = staged("SCENE", doc);
        var preview = scenes.previewImport(body, "fp");
        assertThat(preview.required("executable").asBoolean()).isFalse();
        assertThat(preview.path("issues")).isNotEmpty();
        assertThat(preview.toString()).doesNotContain(MARK);
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            assertThrows(V2Exception.class, () -> scenes.executeImport(ops, "req", "fp",
                    preview.required("planId").asText(), body));
            assertThat(assertThrows(V2Exception.class, () -> ops.getByRequest("req")).code).isEqualTo("NOT_FOUND");
            assertThat(scenes.listScenes(null, null, null)).hasSize(1);
        }
    }

    @Test
    void rechecksAliasPolicyBeforeAcceptingAnOtherwiseCurrentPlan() {
        var body = staged("SCENE", scene());
        var plan = scenes.previewImport(body, "fp");
        assertThat(plan.required("executable").asBoolean()).isTrue();
        runtime.deploymentProps().remove("v2.endpoint.lab.role");
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var denied = assertThrows(V2Exception.class, () -> scenes.executeImport(ops, "req", "fp",
                    plan.required("planId").asText(), body));
            assertThat(denied.code).isEqualTo("TARGET_DENIED");
            assertThat(scenes.listScenes(null, null, null)).hasSize(1);
        }
    }

    @Test
    void portableAliasReachesCreationHookAsAStoppedReference() throws Exception {
        try (var app = new V2Application(dir, "run", "mock", "mock-page", false, runtime.deploymentProps())) {
            var raw = StrictJson.toBytes(scene());
            var input = StrictJson.obj().put("purpose", "SCENE").put("format", "JSON")
                    .put("sha256", StrictJson.sha256Hex(raw)).put("contentBase64", Base64.getEncoder().encodeToString(raw));
            var body = StrictJson.obj().put("fileId", stageInApp(app, input)).put("name", "copy");
            var plan = app.scenes().previewImport(body, "fp");
            var submitted = app.scenes().executeImport(app.operations(), "req", "fp", plan.required("planId").asText(), body);
            var result = app.operations().awaitTerminal(submitted.required("operationId").asText(), 3000);
            assertThat(result.path("state").asText()).isEqualTo("SUCCEEDED");
            String sid = result.required("sceneId").asText();
            assertThat(app.scenes().getScene(sid).path("state").asText()).isEqualTo("STOPPED");
            var peers = app.peers().listPeers(sid, "EXTERNAL", "GB_UPPER", null, null);
            assertThat(peers).hasSize(1);
            assertThat(peers.get(0).at("/saved/targetRef").asText()).isEqualTo("lab");
        }
    }

    @Test
    void jsonHistoryExportIsScrubbedBeforeHashingAndDownload() throws Exception {
        var history = StrictJson.obj().put("labId", "lab");
        history.putArray("parameters").addObject().put("key", "/config/password").put("value", MARK);
        history.putArray("evidence").addObject().put("raw", "Cookie: " + MARK);
        String id = files.createExport("JSON", StrictJson.toBytes(history), Duration.ofMinutes(1));
        var file = StrictJson.MAPPER.readTree(V2Router.Response.ok(files.readExport(id)).body());
        byte[] data = Base64.getDecoder().decode(file.required("contentBase64").asText());
        assertThat(StrictJson.sha256Hex(data)).isEqualTo(file.required("sha256").asText());
        assertThat(new String(data, StandardCharsets.UTF_8)).contains("labId", "***").doesNotContain(MARK);
        assertThat(Files.readAllBytes(store.resolve("files", "exports", id + ".bin"))).isEqualTo(data);
    }

    private static ObjectNode report() {
        var doc = StrictJson.obj().put("formatVersion", "2");
        doc.putObject("report").put("reportId", "R1").put("sceneId", "S1").put("name", "example secret=" + MARK);
        doc.putArray("findings").addObject().put("itemId", "A").put("action", "query password=" + MARK)
                .put("verdict", "FAILED");
        doc.putArray("evidence").addObject().put("evidenceId", "E1").put("leaseId", "old-history")
                .put("raw", "Proxy-Authorization: " + MARK).put("ZLM_SECRET", MARK);
        return doc;
    }

    @Test
    void importedReportUsesASafeHistoricalSnapshotInMemoryAndOnDisk() throws Exception {
        var reports = new ReportService(store, runtime, plans, settings, files, scenes, null, null, null, null);
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var receipt = reports.importReport(ops, "report", "fp", "S1", staged("REPORT", report()));
            String id = ops.awaitTerminal(receipt.required("operationId").asText(), 3000).required("reportId").asText();
            assertThat(reports.getReport(id).toString()).contains("example").doesNotContain(MARK);
            assertThat(reports.listEvidence(id, null, null).toString()).contains("old-history").doesNotContain(MARK);
            assertThat(Files.readString(store.resolve("reports", id + ".json"))).doesNotContain(MARK);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"JSON", "HTML", "XLSX", "PDF"})
    void everyReportFormatScrubsBeforeEncoding(String format) throws Exception {
        var input = report();
        var encoded = ReportExporter.export(format, input);
        String text = "XLSX".equals(format) ? unzip(encoded) : new String(encoded, StandardCharsets.UTF_8);
        assertThat(text).contains("query").doesNotContain(MARK);
        assertThat(input.toString()).contains(MARK);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "XLSX"})
    void inventoryDoesNotReExportCredentialsInDisplayNames(String format) throws Exception {
        try (var app = new V2Application(dir, "run", "mock", "mock-page", false, runtime.deploymentProps())) {
            String id = app.devices().createDeviceDirectly("S1", StrictJson.obj()
                    .put("name", "camera password=" + MARK).put("templateId", "fixed").put("startNow", false), null);
            var request = StrictJson.obj().put("format", format);
            request.putObject("selection").putArray("deviceIds").add(id);
            var receipt = app.testCenter().exportInventory(app.operations(), "req", "fp", "S1", request);
            var op = app.operations().awaitTerminal(receipt.required("operationId").asText(), 3000);
            var data = Files.readAllBytes(store.resolve("files", "exports", op.required("fileId").asText() + ".bin"));
            var rows = TabularCodec.parseAuto(format, format, data).rows();
            assertThat(rows.get(0).get("name")).contains("camera").doesNotContain(MARK);
            assertThat(app.devices().getDevice("S1", id).at("/active/name").asText()).contains(MARK);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOW", "LATER"})
    void settingsRollbackDoesNotRepublishAnUnlabelledRuntimeSecret(String apply) throws Exception {
        settings.setRuntimeApplier(next -> { throw new IllegalArgumentException(MARK); });
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var body = StrictJson.obj().put("apply", apply);
            body.set("config", settings.activeSettings().put("maxDevices", 51));
            var plan = settings.previewConfigure(1L, body, "fp");
            var receipt = settings.executeConfigure(ops, "configure", "fp", 1L, plan.required("planId").asText(), body);
            var result = ops.awaitTerminal(receipt.required("operationId").asText(), 3000);
            if ("LATER".equals(apply)) {
                var pending = StrictJson.obj().put("revision", 2).put("action", "APPLY");
                var pendingPlan = settings.previewApply(2L, pending, "next");
                var submitted = settings.executeApply(ops, "apply", "next", 2L, pendingPlan.required("planId").asText(), pending);
                result = ops.awaitTerminal(submitted.required("operationId").asText(), 3000);
            }
            assertThat(result.toString()).contains("ROLLED_BACK", "APPLY_FAILED").doesNotContain(MARK);
            assertThat(Files.readString(store.resolve("ledger", "idempotency.json"))).doesNotContain(MARK);
        }
    }

    @Test
    void stagingForAnotherPurposeCannotBeUsedAsInventory() throws Exception {
        try (var app = new V2Application(dir, "run", "mock", "mock-page", false, runtime.deploymentProps())) {
            var bytes = "rowId,name,templateId\nr1,lab,fixed\n".getBytes(StandardCharsets.UTF_8);
            var input = StrictJson.obj().put("purpose", "TRACK").put("format", "CSV")
                    .put("sha256", StrictJson.sha256Hex(bytes)).put("contentBase64", Base64.getEncoder().encodeToString(bytes));
            var body = StrictJson.obj().put("action", "IMPORT").put("fileId", stageInApp(app, input));
            assertThat(assertThrows(V2Exception.class, () -> app.testCenter().previewBatch("S1", body, "fp")).code)
                    .isEqualTo("INVALID_INPUT");
        }
    }

    private static String stageInApp(V2Application app, ObjectNode input) throws Exception {
        var ctx = new V2Router.RequestContext(null, "POST", "/files", "/files", Map.of(), Map.of(), Map.of(),
                input, "run", "stage", null, null, null, false);
        var receipt = StrictJson.MAPPER.readTree(app.router().handler("stageFile").handle(ctx).body());
        var op = app.operations().awaitTerminal(receipt.required("operationId").asText(), 3000);
        return op.required("fileId").asText();
    }

    @Test
    void inventoryTaskStorageDoesNotRetainSensitiveFieldsFromRows() throws Exception {
        try (var app = new V2Application(dir, "run", "mock", "mock-page", false, runtime.deploymentProps())) {
            var bytes = ("rowId,name,templateId\npassword=" + MARK + ",camera,fixed\n").getBytes(StandardCharsets.UTF_8);
            var input = StrictJson.obj().put("format", "CSV").put("purpose", "INVENTORY")
                    .put("sha256", StrictJson.sha256Hex(bytes)).put("contentBase64", Base64.getEncoder().encodeToString(bytes));
            var body = StrictJson.obj().put("action", "IMPORT").put("fileId", stageInApp(app, input));
            var plan = app.testCenter().previewBatch("S1", body, "fp");
            var receipt = app.testCenter().executeBatch(app.operations(), "batch", "fp", "S1",
                    plan.required("planId").asText(), false, body);
            var result = app.operations().awaitTerminal(receipt.required("operationId").asText(), 3000);
            assertThat(result.path("state").asText()).isEqualTo("SUCCEEDED");
            var file = store.resolve("scenes", "S1", "tasks", result.required("taskId").asText() + ".json");
            assertThat(Files.readString(file)).contains("rowId").doesNotContain(MARK);
            var items = app.testCenter().listTaskItems("S1", result.required("taskId").asText(),
                    null, null, null, null, null, null, null);
            assertThat(items.toString()).contains("rowId").doesNotContain(MARK);
        }
    }

    @Test
    void restoreFailurePreservesRollbackEvidenceWithoutTheOriginalExceptionBody() throws Exception {
        var failOnce = new AtomicBoolean(true);
        var backups = new BackupManager(store, runtime, plans, () -> {
            if (failOnce.getAndSet(false)) throw new IllegalStateException(MARK);
        });
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var bk = backups.createBackup(ops, "backup", "fp", "test");
            var backup = ops.awaitTerminal(bk.required("operationId").asText(), 3000);
            String id = backup.at("/results/0/target/id").asText();
            var body = StrictJson.obj().put("confirm", "RESTORE").put("sha256", backups.getBackup(id).required("sha256").asText());
            var plan = backups.previewRestore(id, body, "restore");
            var submitted = backups.executeRestore(ops, "r", "restore", id, plan.required("planId").asText(), true, body);
            var op = ops.awaitTerminal(submitted.required("operationId").asText(), 3000);
            assertThat(op.toString()).contains("RESTORE_FAILED", "ROLLED_BACK").doesNotContain(MARK);
            assertThat(Files.readString(store.resolve("ledger", "idempotency.json"))).doesNotContain(MARK);
        }
    }

    @Test
    void privatePeerSidecarsAreNotPortableState() throws Exception {
        var local = store.resolve("scenes", "S1", "peers", "P1.secret.json");
        store.writeAtomic(local, StrictJson.obj().put("value", MARK));
        var backups = new BackupManager(store, runtime, plans, null);
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var receipt = backups.createBackup(ops, "backup", "fp", "test");
            assertThat(ops.awaitTerminal(receipt.required("operationId").asText(), 3000).path("state").asText())
                    .isEqualTo("SUCCEEDED");
            var bytes = Files.readAllBytes(store.resolve("backups", "BK1", "archive.zip"));
            assertThat(unzip(bytes)).contains("defaultSceneId").doesNotContain(MARK);
        }
    }

    @Test
    void backupMetadataAndArchiveOmitCredentialsAndLiveRegistrationButKeepLocalConfig() throws Exception {
        var config = StrictJson.obj().put("credentialRef", "lab-alias").put("password", MARK);
        config.putObject("registrationRef").put("leaseId", "live-lease");
        var local = store.resolve("scenes", "S1", "peers", "P1.json");
        store.writeAtomic(local, StrictJson.obj().put("peerId", "P1").set("saved", config));
        var backups = new BackupManager(store, runtime, plans, null);
        backups.setHooks(null, () -> List.of(StrictJson.obj().put("id", "P1").put("password", MARK)), null);
        try (var ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            var receipt = backups.createBackup(ops, "backup", "fp", "before secret=" + MARK);
            assertThat(ops.awaitTerminal(receipt.required("operationId").asText(), 3000).path("state").asText())
                    .isEqualTo("SUCCEEDED");
            var meta = backups.listBackups().get(0);
            String id = meta.required("backupId").asText();
            assertThat(meta.toString()).contains("before", "P1").doesNotContain(MARK);
            assertThat(Files.readString(store.resolve("backups", id, "meta.json"))).doesNotContain(MARK);
            var bytes = Files.readAllBytes(store.resolve("backups", id, "archive.zip"));
            assertThat(StrictJson.sha256Hex(bytes)).isEqualTo(meta.required("sha256").asText());
            assertThat(unzip(bytes)).contains("lab-alias").doesNotContain(MARK, "live-lease", "registrationRef");
            assertThat(Files.readString(local)).contains(MARK);
        }
    }

    private static String unzip(byte[] data) throws IOException {
        StringBuilder text = new StringBuilder();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            while (zip.getNextEntry() != null) text.append(new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        }
        return text.toString();
    }
}
