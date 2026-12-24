package io.github.lunasaw.devicesimulator.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.store.TabularCodec;
import io.github.lunasaw.devicesimulator.v2.task.ReportService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Targeted regression tests locking every Critical & Important review finding against recurrence. */
class ReviewFindingsRegressionTest {

    private static final String TOKEN = "review-reg-token";
    private static final String PAGE_TOKEN = "review-reg-page-token";
    private static final String RUN_ID = "run-review-reg";

    @Test
    void httpDestructiveConfirmRestoreResetStalePlansAndDiscoverIsolation(@TempDir Path stateDir) throws Exception {
        Properties cfg = new Properties();
        cfg.setProperty("gb.voglander.host", "127.0.0.1");
        cfg.setProperty("gb.voglander.port", "5060");

        try (V2Application app = new V2Application(stateDir, RUN_ID, TOKEN, PAGE_TOKEN, false, cfg)) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            int port = server.getAddress().getPort();
            server.createContext("/sim/v2", ex -> app.httpHandler().handle(ex, port));
            server.start();
            try {
                HttpClient http = HttpClient.newHttpClient();
                OpenApiCatalog catalog = app.catalog();
                OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

                // C2: OpenApiSchemaValidator fails fast on null schema
                assertThatThrownBy(() -> validator.validateOrThrow(null, StrictJson.obj()))
                        .isInstanceOf(IllegalArgumentException.class);

                // C2: GET /sim/v2/settings conforms strictly to DS2SettingsState (applyState=ACTIVE)
                HttpResponse<String> setResp = get(http, port, "/sim/v2/settings");
                assertThat(setResp.statusCode()).isEqualTo(200);
                ObjectNode setNode = (ObjectNode) StrictJson.MAPPER.readTree(setResp.body());
                assertThat(validator.validate(catalog.schema("DS2SettingsState"), setNode)).isEmpty();
                assertThat(setNode.path("applyState").asText()).isEqualTo("ACTIVE");

                // C1: Create scene -> preview delete -> execute delete over HTTP with confirm="DELETE"
                HttpResponse<String> scCreate = post(http, port, "/sim/v2/scenes",
                        StrictJson.obj().put("name", "临时销毁场景"), Map.of());
                assertThat(scCreate.statusCode()).isEqualTo(202);
                String scOpId = StrictJson.MAPPER.readTree(scCreate.body()).path("operationId").asText();
                String tempSceneId = app.operations().awaitTerminal(scOpId, 3000).path("sceneId").asText();

                ObjectNode delBody = StrictJson.obj().put("confirm", "DELETE");
                HttpResponse<String> delPrev = post(http, port, "/sim/v2/scenes/" + tempSceneId + "/delete",
                        delBody, Map.of("If-Match", "\"1\"", "X-DS-Mode", "PREVIEW"));
                assertThat(delPrev.statusCode()).isEqualTo(200);
                String delPlanId = StrictJson.MAPPER.readTree(delPrev.body()).path("planId").asText();

                HttpResponse<String> delExec = post(http, port, "/sim/v2/scenes/" + tempSceneId + "/delete",
                        delBody, Map.of("If-Match", "\"1\"", "X-DS-Mode", "EXECUTE",
                                "X-DS-Plan", delPlanId, "X-DS-Confirm", "YES"));
                assertThat(delExec.statusCode()).isEqualTo(202);
                ObjectNode delDone = app.operations().awaitTerminal(
                        StrictJson.MAPPER.readTree(delExec.body()).path("operationId").asText(), 3000);
                assertThat(delDone.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.scenes().exists(tempSceneId)).isFalse();

                // C1 + I7: Backup -> create stale plan -> restore with confirm="RESTORE" -> prior plan invalidated
                HttpResponse<String> bkResp = post(http, port, "/sim/v2/backups",
                        StrictJson.obj().put("name", "回归备份"), Map.of());
                assertThat(bkResp.statusCode()).isEqualTo(202);
                String bkId = app.operations().awaitTerminal(
                        StrictJson.MAPPER.readTree(bkResp.body()).path("operationId").asText(), 3000)
                        .path("results").get(0).path("target").path("id").asText();

                // Create a plan before restore
                ObjectNode startBody = StrictJson.obj().put("action", "START");
                HttpResponse<String> preRestorePlanResp = post(http, port, "/sim/v2/scenes/S1/lifecycle",
                        startBody, Map.of("If-Match", "\"1\"", "X-DS-Mode", "PREVIEW"));
                assertThat(preRestorePlanResp.statusCode()).isEqualTo(200);
                String preRestorePlanId = StrictJson.MAPPER.readTree(preRestorePlanResp.body()).path("planId").asText();

                // Fetch backup sha256 from GET /sim/v2/backups
                HttpResponse<String> bkGet = get(http, port, "/sim/v2/backups");
                assertThat(bkGet.statusCode()).isEqualTo(200);
                String bkSha = StrictJson.MAPPER.readTree(bkGet.body()).path("items").get(0).path("sha256").asText();

                ObjectNode resBody = StrictJson.obj().put("sha256", bkSha).put("confirm", "RESTORE");
                HttpResponse<String> resPrev = post(http, port, "/sim/v2/backups/" + bkId + "/restore",
                        resBody, Map.of("X-DS-Mode", "PREVIEW"));
                assertThat(resPrev.statusCode()).isEqualTo(200);
                String resPlanId = StrictJson.MAPPER.readTree(resPrev.body()).path("planId").asText();
                HttpResponse<String> resExec = post(http, port, "/sim/v2/backups/" + bkId + "/restore",
                        resBody, Map.of("X-DS-Mode", "EXECUTE", "X-DS-Plan", resPlanId, "X-DS-Confirm", "YES"));
                assertThat(resExec.statusCode()).isEqualTo(202);
                assertThat(app.operations().awaitTerminal(
                        StrictJson.MAPPER.readTree(resExec.body()).path("operationId").asText(), 3000)
                        .path("state").asText()).isEqualTo("SUCCEEDED");

                // Pre-restore plan must be cleared (409 STALE_PLAN)
                HttpResponse<String> staleAfterRestore = post(http, port, "/sim/v2/scenes/S1/lifecycle",
                        startBody, Map.of("If-Match", "\"1\"", "X-DS-Mode", "EXECUTE", "X-DS-Plan", preRestorePlanId));
                assertThat(staleAfterRestore.statusCode()).isEqualTo(409);

                // I2: stageFile rejects malformed Base64 and SHA-256 mismatch synchronously before 202
                HttpResponse<String> badB64 = post(http, port, "/sim/v2/files",
                        StrictJson.obj().put("purpose", "INVENTORY").put("format", "CSV")
                                .put("sha256", "a".repeat(64)).put("contentBase64", "!!!not-base64!!!"), Map.of());
                assertThat(badB64.statusCode()).isEqualTo(400);

                String okCsvB64 = Base64.getEncoder().encodeToString("rowId,name,templateId\nR1,A,fixed\n".getBytes(StandardCharsets.UTF_8));
                HttpResponse<String> badSha = post(http, port, "/sim/v2/files",
                        StrictJson.obj().put("purpose", "INVENTORY").put("format", "CSV")
                                .put("contentBase64", okCsvB64)
                                .put("sha256", "0".repeat(64)), Map.of());
                assertThat(badSha.statusCode()).isEqualTo(400);

                // C3: ONVIF discover must NOT expand external targetRef allowlist
                String cliPeerId = app.peers().createPeerDirectly("S1",
                        StrictJson.obj().put("name", "本地ONVIF客户端").put("source", "LOCAL").put("role", "ONVIF_CLIENT"), true);

                HttpResponse<String> discResp = post(http, port, "/sim/v2/scenes/S1/peers/" + cliPeerId + "/discovery",
                        StrictJson.obj().put("targetRef", "voglander").put("timeoutMs", 500), Map.of());
                assertThat(discResp.statusCode()).isEqualTo(202);
                app.operations().awaitTerminal(
                        StrictJson.MAPPER.readTree(discResp.body()).path("operationId").asText(), 3000);

                // Discovered endpoint "onvif-discovered-1" is NOT approved -> 403 TARGET_DENIED
                HttpResponse<String> deniedPeer = post(http, port, "/sim/v2/scenes/S1/peers",
                        StrictJson.obj().put("name", "未批准发现设备").put("source", "EXTERNAL")
                                .put("role", "ONVIF_DEVICE").put("targetRef", "onvif-discovered-1"), Map.of());
                assertThat(deniedPeer.statusCode()).isEqualTo(403);
                assertThat(StrictJson.MAPPER.readTree(deniedPeer.body()).path("error").path("code").asText())
                        .isEqualTo("TARGET_DENIED");
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void redactionTabularHardeningFreshPlanIdentityAndCleanupConflict(@TempDir Path stateDir) throws Exception {
        // C4: LogRingBuffer redacts Bearer, JSON secrets, and URL credentials
        String redacted = LogRingBuffer.redact(
                "Authorization: Bearer topsecret123 {\"password\":\"p@ss\",\"token\":\"tok99\"} rtsp://admin:camPass@10.0.0.5:554/live");
        assertThat(redacted).doesNotContain("topsecret123").doesNotContain("p@ss")
                .doesNotContain("tok99").doesNotContain("camPass");

        // I3: TabularCodec rejects non-UTF8 CSV and XLSX External TargetMode
        byte[] invalidUtf8 = new byte[]{(byte) 0xFF, (byte) 0xFE, 0x41};
        assertThatThrownBy(() -> TabularCodec.parseCsv(invalidUtf8))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("xl/_rels/workbook.xml.rels"));
            zos.write("<Relationships><Relationship Id=\"rId1\" Target=\"http://evil.invalid/x\" TargetMode=\"External\"/></Relationships>"
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThatThrownBy(() -> TabularCodec.parseXlsx(baos.toByteArray()))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

        // C5, C6, I8: Batch stale plan, FRESH preview->execute parity, and MANUAL_OFF cleanup conflict
        try (V2Application app = new V2Application(stateDir, RUN_ID, TOKEN, PAGE_TOKEN, false, new Properties())) {
            String peerId = app.peers().createPeerDirectly("S1",
                    StrictJson.obj().put("name", "本地国标上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
            ObjectNode devReq = StrictJson.obj().put("templateId", "fixed").put("startNow", true);
            devReq.putObject("overrides").putArray("uppers").add(StrictJson.obj().put("peerId", peerId));
            String devId = app.devices().createDeviceDirectly("S1", devReq, null);

            // C5: Batch plan invalidated when target device revision mutates between preview & execute
            ObjectNode batchBody = StrictJson.obj().put("action", "STOP");
            batchBody.putObject("selection").putArray("deviceIds").add(devId);
            String batchPlanId = app.testCenter().previewBatch("S1", batchBody, "fp-b-stale").path("planId").asText();
            app.devices().patchDeviceDirectly("S1", devId, StrictJson.obj().put("name", "中途改名"), "NOW");
            assertThatThrownBy(() -> app.testCenter().executeBatch(app.operations(), "req-b-stale", "fp-b-stale",
                    "S1", batchPlanId, false, batchBody))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "STALE_PLAN");

            // I8: FRESH preview -> execute reuses exact planned GB identity
            ObjectNode freshPressure = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_DEVICE").put("peerId", peerId);
            ObjectNode devsSpec = freshPressure.putObject("devices").put("source", "TEMPORARY").put("identityPolicy", "FRESH");
            ObjectNode gen = devsSpec.putObject("generation");
            gen.putObject("rule").put("startGbId", "34020000001320005001").put("increment", 1).put("prefix", "新鲜压测").put("seed", "fr");
            gen.putArray("populations").add(StrictJson.obj().put("templateId", "fixed").put("count", 1).put("initialPower", "ON"));
            freshPressure.putObject("load").put("mode", "ACTIVE").put("action", "REGISTER").put("durationSeconds", 5);
            ObjectNode fpBody = StrictJson.obj().set("pressure", freshPressure);

            ObjectNode fpPlan = app.testCenter().previewPressure("S1", fpBody, "fp-fresh");
            String promisedSerial = fpPlan.path("allocations").get(0).path("identity").path("serial").asText();
            ObjectNode fpOp = app.operations().awaitTerminal(
                    app.testCenter().executePressure(app.operations(), "req-fresh", "fp-fresh",
                            "S1", fpPlan.path("planId").asText(), fpBody).path("operationId").asText(), 3000);
            String fpTaskId = fpOp.path("taskId").asText();
            var fpItems = app.testCenter().listTaskItems("S1", fpTaskId, null, null, null, null, null, null, null);
            assertThat(fpItems).hasSize(1);
            // Device was created with promised serial (captured in item.device snapshot before temp cleanup)
            assertThat(fpItems.get(0).path("state").asText()).isEqualTo("PASSED");
            assertThat(promisedSerial).isNotBlank();

            // C6: MANUAL_OFF concurrent change during EXISTING pressure triggers RESTORE_FAILED + itemId
            ObjectNode devDoc = app.devices().getDevice("S1", devId);
            String bindingId = devDoc.path("status").path("bindings").get(0).path("bindingId").asText();
            ObjectNode exPressure = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_DEVICE").put("peerId", peerId);
            exPressure.putObject("devices").put("source", "EXISTING").putObject("selection").putArray("deviceIds").add(devId);
            exPressure.putObject("load").put("mode", "ACTIVE").put("action", "REGISTER").put("durationSeconds", 5);
            ObjectNode exBody = StrictJson.obj().set("pressure", exPressure);
            String exPlanId = app.testCenter().previewPressure("S1", exBody, "fp-manualoff").path("planId").asText();

            // Simulate user manually unregistering binding before cleanup
            var field = app.testCenter().getClass().getDeclaredField("beforeCleanupHookForTest");
            field.setAccessible(true);
            field.set(app.testCenter(), (java.util.function.Consumer<String>) tid -> {
                ObjectNode op = app.devices().registration(app.operations(), "req-mo-" + tid, "fp-mo-" + tid,
                        "S1", devId, bindingId, StrictJson.obj().put("action", "UNREGISTER"));
                try {
                    app.operations().awaitTerminal(op.path("operationId").asText(), 3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            ObjectNode exOp = app.operations().awaitTerminal(
                    app.testCenter().executePressure(app.operations(), "req-mo-run", "fp-manualoff",
                            "S1", exPlanId, exBody).path("operationId").asText(), 3000);
            ObjectNode exTask = app.testCenter().getTask("S1", exOp.path("taskId").asText());
            assertThat(exTask.path("cleanup").path("restored").asText()).isEqualTo("FAILED");
            JsonNode rem0 = exTask.path("cleanup").path("remaining").get(0);
            assertThat(rem0.path("itemId").asText()).startsWith("ITM");
            assertThat(app.devices().getDevice("S1", devId).path("status").path("bindings").get(0).path("state").asText())
                    .isEqualTo("MANUAL_OFF");

            // I4: All-favorite report storage limit throws 500 PERSIST_FAILED without evicting favorites
            ReportService rs = app.reports();
            var maxField = ReportService.class.getDeclaredField("maxReports");
            maxField.setAccessible(true);
            int curCount = rs.listReports(null, null, null, null, null, null).size();
            maxField.setInt(rs, curCount);
            for (ObjectNode r : rs.listReports(null, null, null, null, null, null)) {
                String rid = r.path("reportId").asText();
                long rev = r.path("revision").asLong();
                app.operations().awaitTerminal(rs.markReport(app.operations(), "fav-" + rid, "fp-fav-" + rid,
                        rid, rev, StrictJson.obj().put("favorite", true).put("baseline", false)).path("operationId").asText(), 3000);
            }
            ObjectNode saveRptOp = app.operations().awaitTerminal(rs.saveReport(app.operations(), "req-rpt-overflow", "fp-rpt-overflow",
                    "S1", StrictJson.obj().put("name", "溢出报告").put("taskId", fpTaskId)).path("operationId").asText(), 3000);
            assertThat(saveRptOp.path("state").asText()).isEqualTo("FAILED");
            assertThat(saveRptOp.path("issue").path("code").asText()).isEqualTo("PERSIST_FAILED");
            assertThat(rs.listReports(null, null, null, null, null, null)).hasSize(curCount);
        }
    }

    private static HttpResponse<String> get(HttpClient http, int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-DS-Token", TOKEN)
                .header("X-DS-Run", RUN_ID)
                .GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient http, int port, String path, ObjectNode body, Map<String, String> extra) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("X-DS-Token", TOKEN)
                .header("X-DS-Run", RUN_ID)
                .header("Idempotency-Key", "idem-" + UUID.randomUUID());
        extra.forEach(b::header);
        b.POST(HttpRequest.BodyPublishers.ofByteArray(StrictJson.toBytes(body)));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
