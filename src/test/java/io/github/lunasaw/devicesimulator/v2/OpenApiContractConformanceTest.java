package io.github.lunasaw.devicesimulator.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** M8 Conformance Gate: proves 138/138 OpenAPI routes registered, byte-identical bundled spec, and live HTTP schema conformance across M1-M7. */
class OpenApiContractConformanceTest {

    @Test
    void all138OpenApiOperationsAreRegisteredAndBundledSpecMatchesFrozenContract(@TempDir Path dir) throws Exception {
        byte[] frozenBytes = Files.readAllBytes(Path.of("docs/contracts/product-v1/openapi.json"));
        byte[] bundledBytes = Files.readAllBytes(Path.of("src/main/resources/v2/openapi.json"));
        assertThat(StrictJson.sha256Hex(bundledBytes)).isEqualTo(StrictJson.sha256Hex(frozenBytes));

        try (V2Application app = new V2Application(dir, "run-conf", "tok-conf", "page-conf", false, new Properties())) {
            Set<String> specOps = new LinkedHashSet<>(app.catalog().operations().keySet());
            Set<String> registeredOps = new LinkedHashSet<>(app.router().registered().keySet());

            assertThat(specOps).hasSize(138);
            assertThat(registeredOps).containsExactlyInAnyOrderElementsOf(specOps);
        }
    }

    @Test
    void realLoopbackHttpResponsesAcrossAllSevenMilestonesConformStrictlyToOpenApiSchemas(@TempDir Path dir) throws Exception {
        String runId = "run-http-1";
        String token = "tok-http-1";
        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        try (V2Application app = new V2Application(dir, runId, token, "pg-1", false, new Properties())) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> app.httpHandler().handle(ex, port));
            server.start();
            try {
                HttpClient http = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + port;

                // M1: instance (no X-DS-Run required), capabilities, settings, runtime
                ObjectNode inst = assertJsonResponse(http, validator, catalog, "DS2Instance", 200,
                        req(base + "/sim/v2/instance", token, null).GET().build());
                assertThat(inst.path("runId").asText()).isEqualTo(runId);

                assertJsonResponse(http, validator, catalog, "DS2CapabilitiesPage", 200,
                        req(base + "/sim/v2/capabilities?limit=10", token, runId).GET().build());

                ObjectNode settings = assertJsonResponse(http, validator, catalog, "DS2SettingsState", 200,
                        req(base + "/sim/v2/settings", token, runId).GET().build());
                assertThat(settings.path("revision").asLong()).isGreaterThanOrEqualTo(1L);

                // M2: scenes, templates, workspace, resolve, demo
                assertJsonResponse(http, validator, catalog, "DS2ScenesPage", 200,
                        req(base + "/sim/v2/scenes", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2TemplatesPage", 200,
                        req(base + "/sim/v2/templates", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2Workspace", 200,
                        req(base + "/sim/v2/scenes/S1/workspace", token, runId).GET().build());

                // M3: createDevice (fast built-in template), get device, ptz, openPreview, previewContent, snapshot
                ObjectNode createDevReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/devices", token, runId)
                                .header("Idempotency-Key", "k-dev-1")
                                .header("X-DS-Mode", "EXECUTE")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"templateId\":\"ptz\",\"overrides\":{\"name\":\"南门球机\"},\"startNow\":true}")).build());
                ObjectNode createDevOp = awaitHttpOp(http, base, token, runId, createDevReceipt.path("operationId").asText(), validator, catalog);
                String devId = createDevOp.path("deviceId").asText();

                assertJsonResponse(http, validator, catalog, "DS2Device", 200,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId, token, runId).GET().build());

                ObjectNode openPrevReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/previews", token, runId)
                                .header("Idempotency-Key", "k-prev-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"viewId\":\"V1\",\"source\":{\"source\":\"LOCAL\",\"deviceId\":\"" + devId + "\",\"channelId\":\"C1\",\"stream\":\"MAIN\"}}")).build());
                String prevId = awaitHttpOp(http, base, token, runId, openPrevReceipt.path("operationId").asText(), validator, catalog)
                        .path("previewId").asText();

                HttpResponse<byte[]> mediaResp = http.send(
                        req(base + "/sim/v2/scenes/S1/previews/" + prevId + "/content?viewId=V1", token, runId).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertThat(mediaResp.statusCode()).isEqualTo(200);
                assertThat(mediaResp.headers().firstValue("Content-Type").orElse("")).contains("video/mp4");
                assertThat(mediaResp.headers().firstValue("X-DS-Media-Codec")).isPresent();
                assertThat(mediaResp.body().length).isGreaterThan(0);

                // M4: createPeer (LOCAL GB_UPPER), start peer, bind & register device, relations
                ObjectNode peerReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/peers", token, runId)
                                .header("Idempotency-Key", "k-peer-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"测试国标上级\",\"source\":\"LOCAL\",\"role\":\"GB_UPPER\",\"autoStart\":true}")).build());
                String peerId = awaitHttpOp(http, base, token, runId, peerReceipt.path("operationId").asText(), validator, catalog)
                        .path("peerId").asText();

                ObjectNode peerStartReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/peers/" + peerId + "/lifecycle", token, runId)
                                .header("Idempotency-Key", "k-peer-start-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"START\"}")).build());
                awaitHttpOp(http, base, token, runId, peerStartReceipt.path("operationId").asText(), validator, catalog);

                ObjectNode devBeforeBind = assertJsonResponse(http, validator, catalog, "DS2Device", 200,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId, token, runId).GET().build());
                long devRev = devBeforeBind.path("revision").asLong();
                String bindBody = "{\"apply\":\"NOW\",\"patch\":{\"uppers\":[{\"peerId\":\"" + peerId + "\"}]}}";
                ObjectNode bindPlan = assertJsonResponse(http, validator, catalog, "DS2Plan", 200,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId + "/config", token, runId)
                                .header("Idempotency-Key", "k-dev-bind-1")
                                .header("If-Match", "\"" + devRev + "\"")
                                .header("X-DS-Mode", "PREVIEW")
                                .header("Content-Type", "application/json")
                                .method("PATCH", HttpRequest.BodyPublishers.ofString(bindBody)).build());
                ObjectNode bindReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId + "/config", token, runId)
                                .header("Idempotency-Key", "k-dev-bind-1")
                                .header("If-Match", "\"" + devRev + "\"")
                                .header("X-DS-Mode", "EXECUTE")
                                .header("X-DS-Plan", bindPlan.path("planId").asText())
                                .header("Content-Type", "application/json")
                                .method("PATCH", HttpRequest.BodyPublishers.ofString(bindBody)).build());
                awaitHttpOp(http, base, token, runId, bindReceipt.path("operationId").asText(), validator, catalog);

                ObjectNode devAfterBind = assertJsonResponse(http, validator, catalog, "DS2Device", 200,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId, token, runId).GET().build());
                String bindingId = devAfterBind.at("/status/bindings/0/bindingId").asText();
                ObjectNode regReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/devices/" + devId + "/bindings/" + bindingId + "/registration", token, runId)
                                .header("Idempotency-Key", "k-dev-reg-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"REGISTER\"}")).build());
                awaitHttpOp(http, base, token, runId, regReceipt.path("operationId").asText(), validator, catalog);

                assertJsonResponse(http, validator, catalog, "DS2RelationsPage", 200,
                        req(base + "/sim/v2/scenes/S1/relations?deviceId=" + devId + "&includeCandidates=true", token, runId).GET().build());

                // M5: openLab, query, play, stopSession, events, extract
                String openLabBody = "{\"viewId\":\"V1\",\"pair\":{\"protocol\":\"GB28181\",\"channelId\":\"C1\","
                        + "\"initiator\":{\"kind\":\"DEVICE\",\"id\":\"" + devId + "\",\"sceneId\":\"S1\"},"
                        + "\"responder\":{\"kind\":\"PEER\",\"id\":\"" + peerId + "\",\"sceneId\":\"S1\"}}}";
                ObjectNode labReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/labs", token, runId)
                                .header("Idempotency-Key", "k-lab-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(openLabBody)).build());
                String labId = awaitHttpOp(http, base, token, runId, labReceipt.path("operationId").asText(), validator, catalog)
                        .path("labId").asText();

                ObjectNode playReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/labs/" + labId + "/sessions", token, runId)
                                .header("Idempotency-Key", "k-play-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"media\":{\"type\":\"LIVE\",\"stream\":\"MAIN\"},\"observationMs\":3000,\"transport\":\"UDP\"}")).build());
                String sessionId = awaitHttpOp(http, base, token, runId, playReceipt.path("operationId").asText(), validator, catalog)
                        .path("sessionId").asText();

                assertJsonResponse(http, validator, catalog, "DS2Session", 200,
                        req(base + "/sim/v2/scenes/S1/sessions/" + sessionId, token, runId).GET().build());

                assertJsonResponse(http, validator, catalog, "DS2EventPage", 200,
                        req(base + "/sim/v2/scenes/S1/events?labId=" + labId + "&after=0", token, runId).GET().build());

                assertJsonResponse(http, validator, catalog, "DS2Extract", 200,
                        req(base + "/sim/v2/scenes/S1/labs/" + labId + "/extract", token, runId)
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"scope\":\"SELECTION\",\"operationIds\":[\"" + playReceipt.path("operationId").asText() + "\"]}")).build());

                // M6: checkCompatibility preview + execute -> task + taskItems + metrics
                String compatJson = "{\"peerId\":\"" + peerId + "\",\"role\":\"GB_DEVICE\","
                        + "\"targets\":[{\"kind\":\"DEVICE\",\"id\":\"" + devId + "\",\"sceneId\":\"S1\"}],"
                        + "\"standard\":{\"protocol\":\"GB28181\",\"version\":\"2022\"},\"actions\":[\"REGISTER\",\"LIVE\"]}";
                ObjectNode compatPlan = assertJsonResponse(http, validator, catalog, "DS2Plan", 200,
                        req(base + "/sim/v2/scenes/S1/compatibility", token, runId)
                                .header("Idempotency-Key", "k-comp-1")
                                .header("X-DS-Mode", "PREVIEW")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(compatJson)).build());
                ObjectNode compatReceipt = assertJsonResponse(http, validator, catalog, "DS2Receipt", 202,
                        req(base + "/sim/v2/scenes/S1/compatibility", token, runId)
                                .header("Idempotency-Key", "k-comp-1")
                                .header("X-DS-Mode", "EXECUTE")
                                .header("X-DS-Plan", compatPlan.path("planId").asText())
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(compatJson)).build());
                ObjectNode compatOp = awaitHttpOp(http, base, token, runId, compatReceipt.path("operationId").asText(), validator, catalog);
                String taskId = compatOp.path("taskId").asText();
                String reportId = compatOp.path("reportId").asText();

                assertJsonResponse(http, validator, catalog, "DS2Task", 200,
                        req(base + "/sim/v2/scenes/S1/tasks/" + taskId, token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2TaskItemsPage", 200,
                        req(base + "/sim/v2/scenes/S1/tasks/" + taskId + "/items", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2MetricsPage", 200,
                        req(base + "/sim/v2/scenes/S1/tasks/" + taskId + "/metrics", token, runId).GET().build());

                // M7: reports, report, findings, runtime, ports, streams, logs
                assertJsonResponse(http, validator, catalog, "DS2ReportsPage", 200,
                        req(base + "/sim/v2/reports", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2Report", 200,
                        req(base + "/sim/v2/reports/" + reportId, token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2FindingsPage", 200,
                        req(base + "/sim/v2/reports/" + reportId + "/items", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2Runtime", 200,
                        req(base + "/sim/v2/runtime", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2PortsPage", 200,
                        req(base + "/sim/v2/runtime/ports", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2StreamsPage", 200,
                        req(base + "/sim/v2/runtime/sessions", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2LogsPage", 200,
                        req(base + "/sim/v2/runtime/logs?after=0", token, runId).GET().build());

                // Error envelopes conform strictly to DS2Error
                assertJsonResponse(http, validator, catalog, "DS2Error", 403,
                        req(base + "/sim/v2/scenes", token, "wrong-run-id").GET().build());
                assertJsonResponse(http, validator, catalog, "DS2Error", 404,
                        req(base + "/sim/v2/scenes/NO_SUCH_SCENE", token, runId).GET().build());
                assertJsonResponse(http, validator, catalog, "DS2Error", 400,
                        req(base + "/sim/v2/runtime/logs?after=0&cursor=abc", token, runId).GET().build());
            } finally {
                server.stop(0);
            }
        }
    }

    private static HttpRequest.Builder req(String url, String token, String runId) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("X-DS-Token", token);
        if (runId != null) b.header("X-DS-Run", runId);
        return b;
    }

    private static ObjectNode assertJsonResponse(HttpClient http, OpenApiSchemaValidator validator,
                                                 OpenApiCatalog catalog, String schemaName,
                                                 int expectedStatus, HttpRequest request) throws Exception {
        HttpResponse<byte[]> resp = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        String text = new String(resp.body(), StandardCharsets.UTF_8);
        assertThat(resp.statusCode())
                .as("HTTP %s %s body=%s", request.method(), request.uri(), text)
                .isEqualTo(expectedStatus);
        ObjectNode json = (ObjectNode) StrictJson.MAPPER.readTree(resp.body());
        assertThat(validator.validate(catalog.schema(schemaName), json))
                .as("Schema %s errors for %s %s body=%s", schemaName, request.method(), request.uri(), text)
                .isEmpty();
        return json;
    }

    private static ObjectNode awaitHttpOp(HttpClient http, String base, String token, String runId,
                                          String opId, OpenApiSchemaValidator validator, OpenApiCatalog catalog) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        ObjectNode op = null;
        while (System.currentTimeMillis() < deadline) {
            op = assertJsonResponse(http, validator, catalog, "DS2Operation", 200,
                    req(base + "/sim/v2/operations/" + opId, token, runId).GET().build());
            String st = op.path("state").asText();
            if (!"ACCEPTED".equals(st) && !"RUNNING".equals(st)) return op;
            Thread.sleep(20);
        }
        return op;
    }
}
