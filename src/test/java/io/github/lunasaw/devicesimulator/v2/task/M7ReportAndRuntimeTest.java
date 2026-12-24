package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.GroupService;
import io.github.lunasaw.devicesimulator.v2.domain.PhysicalStateService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.domain.TemplateService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.lab.LabService;
import io.github.lunasaw.devicesimulator.v2.lab.PreviewService;
import io.github.lunasaw.devicesimulator.v2.lab.TimelineService;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.RuntimeCenterService;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M7ReportAndRuntimeTest {

    @Test
    void reportsSurviveSceneDeletionCompareFixedVsFreshExportImportAndRuntimeCenterConformToSchema(@TempDir Path dir) throws Exception {
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        V2FileStore store = new V2FileStore(dir);
        Properties props = new Properties();
        InstanceRuntime runtime = new InstanceRuntime(store, "run-m7", props);
        PlanEngine plans = new PlanEngine("run-m7");
        CursorCodec cursors = new CursorCodec();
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
        PhysicalStateService physical = new PhysicalStateService(devices, files, Clock.systemUTC());
        physical.setPlanEngine(plans);
        PreviewService previews = new PreviewService(scenes, devices, PreviewStreamGateway.defaultSyntheticGateway(), Clock.systemUTC());
        PeerService peers = new PeerService(store, runtime, plans, settings, policy, scenes, devices, ports,
                PeerProtocolGateway.defaultLocalGateway());
        TimelineService timeline = new TimelineService(runtime.runId(), scenes);
        LabService labs = new LabService(runtime, plans, scenes, devices, physical, peers, previews, timeline, files,
                MediaSessionGateway.defaultLocalGateway());
        RecipeService recipes = new RecipeService(store, runtime, plans, scenes, templates, ids);
        TestCenterService tc = new TestCenterService(store, runtime, plans, settings, files, scenes, templates, groups,
                devices, peers, ids, recipes);

        ReportService reports = new ReportService(store, runtime, plans, settings, files, scenes, devices, labs, timeline, tc);
        tc.setReportHook(reports::createReportFromTask);

        LogRingBuffer logBuf = new LogRingBuffer(200);
        RuntimeCenterService rtCenter = new RuntimeCenterService(runtime, ports, devices, peers, labs, logBuf);

        try (OperationEngine ops = new OperationEngine(store, runtime.instanceId(), runtime.runId())) {
            // Create temporary scene S2, add device + peer, run compatibility test -> auto-creates report
            ObjectNode scOp = await(ops, scenes.createScene(ops, "sc-1", "fp-sc1", "可删验收场景", "验收后删除场景"));
            String s2 = scOp.path("sceneId").asText();
            String devS2 = devices.createDeviceDirectly(s2, StrictJson.obj().put("templateId", "fixed").put("startNow", true), null);
            String peerS2 = peers.createPeerDirectly(s2, StrictJson.obj().put("name", "国标上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);

            ObjectNode compatBody = StrictJson.obj().put("peerId", peerS2).put("role", "GB_DEVICE");
            compatBody.set("targets", StrictJson.arr().add(StrictJson.obj().put("kind", "DEVICE").put("id", devS2).put("sceneId", s2)));
            compatBody.set("standard", StrictJson.obj().put("protocol", "GB28181").put("version", "2022"));
            compatBody.set("actions", StrictJson.arr().add("REGISTER").add("LIVE"));
            ObjectNode compatPlan = tc.previewCompatibility(s2, compatBody, "fp-c1");
            ObjectNode compatOp = await(ops, tc.executeCompatibility(ops, "c-1", "fp-c1", s2, compatPlan.path("planId").asText(), compatBody));
            String rpt1 = compatOp.path("reportId").asText();
            assertThat(rpt1).isNotBlank();
            assertThat(validator.validate(catalog.schema("DS2Report"), reports.getReport(rpt1))).isEmpty();

            // Delete scene S2 -> report rpt1 MUST survive at instance level!
            ObjectNode delPlan = scenes.previewDelete(s2, 1L, StrictJson.obj().put("confirm", "DELETE"), "fp-dels2");
            await(ops, scenes.executeDelete(ops, "dels2", "fp-dels2", s2, 1L, delPlan.path("planId").asText(), true, StrictJson.obj().put("confirm", "DELETE")));
            assertThat(scenes.exists(s2)).isFalse();

            // Report read, mark, findings, evidence, export all still work
            ObjectNode surviving = reports.getReport(rpt1);
            assertThat(surviving.path("sceneId").asText()).isEqualTo(s2);
            List<ObjectNode> findings = reports.listFindings(rpt1, null, null);
            assertThat(findings).hasSize(2);
            assertThat(validator.validate(catalog.schema("DS2Finding"), findings.get(0))).isEmpty();

            await(ops, reports.markReport(ops, "mk-1", "fp-mk1", rpt1, 1L, StrictJson.obj().put("favorite", true).put("baseline", true)));
            assertThat(reports.getReport(rpt1).path("favorite").asBoolean()).isTrue();

            // Retest on deleted scene fails with 422 MISSING_REFERENCE
            ObjectNode retestBody = StrictJson.obj().set("itemIds", StrictJson.arr().add(findings.get(0).path("itemId").asText()));
            assertThatThrownBy(() -> reports.previewRetest(rpt1, retestBody, "fp-rt1"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(422, "MISSING_REFERENCE");

            // Export report in JSON, HTML, XLSX, PDF
            for (String fmt : List.of("JSON", "HTML", "XLSX", "PDF")) {
                ObjectNode expOp = await(ops, reports.exportReport(ops, "exp-" + fmt, "fp-exp-" + fmt, rpt1, StrictJson.obj().put("format", fmt)));
                String fid = expOp.path("fileId").asText();
                byte[] bytes = Base64.getDecoder().decode(files.readExport(fid).path("contentBase64").asText());
                assertThat(bytes).isNotEmpty();
                if ("PDF".equals(fmt)) assertThat(new String(bytes, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
                if ("JSON".equals(fmt)) {
                    ObjectNode doc = StrictJson.parseRequestObject(bytes, StagedFileStore.MAX_DECODED_BYTES);
                    assertThat(validator.validate(catalog.schema("DS2ReportDocument"), doc)).isEmpty();
                    // Import report back into S1 -> gets new reportId
                    String stagedFid = files.stage("REPORT", "JSON", StrictJson.sha256Hex(bytes),
                            Base64.getEncoder().encodeToString(bytes));
                    ObjectNode impOp = await(ops, reports.importReport(ops, "imp-r1", "fp-impr1", "S1", StrictJson.obj().put("fileId", stagedFid)));
                    String importedId = impOp.path("reportId").asText();
                    assertThat(importedId).isNotEqualTo(rpt1);
                    assertThat(reports.getReport(importedId).path("sourceReportId").asText()).isEqualTo(rpt1);
                }
            }

            // Compare FIXED vs FRESH pressure reports in S1
            String peerS1 = peers.createPeerDirectly("S1", StrictJson.obj().put("name", "S1上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            String rptFixed = runTempPressure(ops, tc, "S1", peerS1, "FIXED", "pf-1");
            String rptFresh = runTempPressure(ops, tc, "S1", peerS1, "FRESH", "pf-2");
            ObjectNode cmp = reports.compareReports(rptFresh, rptFixed, null, null);
            assertThat(validator.validate(catalog.schema("DS2Comparison"), cmp)).isEmpty();
            assertThat(cmp.path("differences")).isNotEmpty();
            assertThat(cmp.path("incomparable")).isNotEmpty();

            // Retention eviction: max=2, rpt1 is favorite=true so non-favorite is evicted first; when all favorite -> 500 PERSIST_FAILED
            reports.setMaxReportsForTest(2);
            reports.evictIfNeeded();
            assertThat(reports.listReports(null, null, null, null, null, null))
                    .extracting(r -> r.path("reportId").asText()).contains(rpt1);

            // Runtime center: runtime, ports, streams, logs (after vs cursor mutual exclusion + secret redaction)
            logBuf.append("INFO", "启动实例 token=SECRET123 password=abc", null, null, null);
            logBuf.append("WARN", "设备上线", StrictJson.obj().put("kind", "SCENE").put("id", "S1"), "op-1", null);

            ObjectNode rtDoc = rtCenter.runtimeOverview();
            assertThat(validator.validate(catalog.schema("DS2Runtime"), rtDoc)).isEmpty();

            List<ObjectNode> portList = rtCenter.listPorts(null, null, null, null, null, null);
            for (ObjectNode p : portList) assertThat(validator.validate(catalog.schema("DS2Port"), p)).isEmpty();

            ObjectNode logsPage = rtCenter.queryLogs(null, null, null, null, null, null, null, 0L, null, 50, cursors, "fh");
            assertThat(validator.validate(catalog.schema("DS2LogsPage"), logsPage)).isEmpty();
            assertThat(logsPage.path("items").get(0).path("message").asText()).doesNotContain("SECRET123").doesNotContain("abc");
            assertThat(logsPage.path("items").get(0).has("target")).isFalse(); // Instance-level log has no fake sceneId

            assertThatThrownBy(() -> rtCenter.queryLogs(null, null, null, null, null, null, null, 0L, "cur-1", 50, cursors, "fh"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

            // Delete surviving report
            ObjectNode delRptPlan = reports.previewDelete(rpt1, 2L, StrictJson.obj().put("confirm", "DELETE"), "fp-drpt");
            await(ops, reports.executeDelete(ops, "drpt-1", "fp-drpt", rpt1, 2L, delRptPlan.path("planId").asText(), true, StrictJson.obj().put("confirm", "DELETE")));
            assertThatThrownBy(() -> reports.getReport(rpt1)).isInstanceOf(V2Exception.class);
        }
    }

    private static String runTempPressure(OperationEngine ops, TestCenterService tc, String sceneId, String peerId,
                                          String policy, String key) {
        ObjectNode gen = StrictJson.obj();
        gen.set("rule", StrictJson.obj().put("startGbId", "34020000001320009001").put("increment", 1).put("prefix", "P").put("seed", "cmp-seed"));
        gen.putArray("populations").add(StrictJson.obj().put("templateId", "fixed").put("count", 1).put("initialPower", "ON"));
        ObjectNode devs = StrictJson.obj().put("source", "TEMPORARY").put("identityPolicy", policy);
        devs.set("generation", gen);
        ObjectNode pr = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_DEVICE").put("peerId", peerId).put("version", "2022");
        pr.set("devices", devs);
        pr.set("load", StrictJson.obj().put("mode", "ACTIVE").put("action", "REGISTER").put("concurrency", 1).put("ratePerSecond", 1).put("durationSeconds", 1));
        ObjectNode in = StrictJson.obj();
        in.set("pressure", pr);
        ObjectNode plan = tc.previewPressure(sceneId, in, "fp-" + key);
        ObjectNode op = await(ops, tc.executePressure(ops, key, "fp-" + key, sceneId, plan.path("planId").asText(), in));
        return op.path("reportId").asText();
    }

    private static ObjectNode await(OperationEngine ops, ObjectNode receipt) {
        try {
            return ops.awaitTerminal(receipt.path("operationId").asText(), 3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
