package io.github.lunasaw.devicesimulator.v2;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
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
import java.nio.file.Path;
import java.time.Clock;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** End-to-end HTTP acceptance flows matching docs/contracts/product-v1/flows.md. */
class AcceptanceFlowsContractTest {

    @Test
    void mediaTimeoutRecoveryIdempotencyConflictNonConsumption4xxAndBackupStalePlan(@TempDir Path dir) throws Exception {
        String runId = "run-flows";
        String token = "tok-flows";
        AtomicBoolean simulateTimeout = new AtomicBoolean(true);
        MediaSessionGateway mediaGw = (sid, proto, mediaIn, obsMs, recvObs) -> simulateTimeout.get()
                ? MediaSessionGateway.Observation.firstPacketTimeout(12, 16000, obsMs)
                : MediaSessionGateway.Observation.decoded(30, 42000, 30, 42000, 15);

        OpenApiCatalog catalog = OpenApiCatalog.load();
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(catalog);

        try (V2Application app = new V2Application(dir, runId, token, "pg-f", false, new Properties(),
                DeviceProtocolGateway.defaultLocalGateway(), PeerProtocolGateway.defaultLocalGateway(),
                PreviewStreamGateway.defaultSyntheticGateway(), mediaGw, Clock.systemUTC())) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            int port = server.getAddress().getPort();
            server.createContext("/", ex -> app.httpHandler().handle(ex, port));
            server.start();
            try {
                HttpClient http = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + port;

                // Flow E1: 4xx validation error does NOT consume Idempotency-Key
                HttpResponse<String> badReq = http.send(
                        req(base + "/sim/v2/scenes", token, runId)
                                .header("Idempotency-Key", "idem-reusable-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"   \"}")).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(badReq.statusCode()).isEqualTo(400);

                HttpResponse<String> fixedReq = http.send(
                        req(base + "/sim/v2/scenes", token, runId)
                                .header("Idempotency-Key", "idem-reusable-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"正常场景\"}")).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(fixedReq.statusCode()).isEqualTo(202);
                ObjectNode receipt1 = (ObjectNode) StrictJson.MAPPER.readTree(fixedReq.body());

                // Flow E2: Same key + same body -> identical receipt replay
                HttpResponse<String> replayReq = http.send(
                        req(base + "/sim/v2/scenes", token, runId)
                                .header("Idempotency-Key", "idem-reusable-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"正常场景\"}")).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(replayReq.statusCode()).isEqualTo(202);
                assertThat(StrictJson.MAPPER.readTree(replayReq.body()).path("operationId").asText())
                        .isEqualTo(receipt1.path("operationId").asText());

                // Flow E3: Same key + different body -> 409 IDEMPOTENCY_CONFLICT
                HttpResponse<String> conflictReq = http.send(
                        req(base + "/sim/v2/scenes", token, runId)
                                .header("Idempotency-Key", "idem-reusable-1")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"篡改场景名\"}")).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(conflictReq.statusCode()).isEqualTo(409);
                ObjectNode conflictErr = (ObjectNode) StrictJson.MAPPER.readTree(conflictReq.body());
                assertThat(conflictErr.path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
                assertThat(validator.validate(catalog.schema("DS2Error"), conflictErr)).isEmpty();

                // Flow A: Play timeout (FIRST_PACKET TIMEOUT) -> recover -> replay DECODE SUCCEEDED
                String peerId = app.peers().createPeerDirectly("S1", StrictJson.obj().put("name", "本地上级").put("source", "LOCAL").put("role", "GB_UPPER"), true);
                ObjectNode devReq = StrictJson.obj().put("templateId", "ptz").put("startNow", true);
                devReq.putObject("overrides").putArray("uppers").addObject().put("peerId", peerId);
                String devId = app.devices().createDeviceDirectly("S1", devReq, null);
                String bindingId = app.devices().getDevice("S1", devId).at("/status/bindings/0/bindingId").asText();
                awaitOp(app, app.devices().registration(app.operations(), "fl-reg", "fp-fl-reg", "S1", devId, bindingId,
                        StrictJson.obj().put("action", "REGISTER")).path("operationId").asText());
                String labBody = "{\"viewId\":\"V1\",\"pair\":{\"protocol\":\"GB28181\",\"channelId\":\"C1\","
                        + "\"initiator\":{\"kind\":\"DEVICE\",\"id\":\"" + devId + "\",\"sceneId\":\"S1\"},"
                        + "\"responder\":{\"kind\":\"PEER\",\"id\":\"" + peerId + "\",\"sceneId\":\"S1\"}}}";
                ObjectNode labRec = postJson(http, base + "/sim/v2/scenes/S1/labs", token, runId, "fl-lab", labBody);
                String labId = awaitOp(app, labRec.path("operationId").asText()).path("labId").asText();

                ObjectNode play1Rec = postJson(http, base + "/sim/v2/scenes/S1/labs/" + labId + "/sessions", token, runId, "fl-play1",
                        "{\"media\":{\"type\":\"LIVE\",\"stream\":\"MAIN\"},\"observationMs\":2000,\"transport\":\"UDP\"}");
                ObjectNode play1Op = awaitOp(app, play1Rec.path("operationId").asText());
                String s1Id = play1Op.path("sessionId").asText();
                ObjectNode s1 = getJson(http, base + "/sim/v2/scenes/S1/sessions/" + s1Id, token, runId);
                assertThat(s1.path("state").asText()).isEqualTo("INTERRUPTED");
                assertThat(s1.path("stages").get(2).path("phase").asText()).isEqualTo("FIRST_PACKET");
                assertThat(s1.path("stages").get(2).path("state").asText()).isEqualTo("TIMEOUT");

                // Recover media path and replay
                simulateTimeout.set(false);
                ObjectNode play2Rec = postJson(http, base + "/sim/v2/scenes/S1/labs/" + labId + "/sessions", token, runId, "fl-play2",
                        "{\"media\":{\"type\":\"LIVE\",\"stream\":\"MAIN\"},\"observationMs\":2000,\"transport\":\"UDP\"}");
                String s2Id = awaitOp(app, play2Rec.path("operationId").asText()).path("sessionId").asText();
                ObjectNode s2 = getJson(http, base + "/sim/v2/scenes/S1/sessions/" + s2Id, token, runId);
                assertThat(s2.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(s2.path("stages").get(3).path("phase").asText()).isEqualTo("DECODE");
                assertThat(s2.path("stages").get(3).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(s2.path("stages").get(4).path("state").asText()).isEqualTo("UNCONFIRMED");

                // Flow D: Backup -> preview restore -> mutate instance -> execute restore fails 409 STALE_PLAN
                ObjectNode bkpRec = postJson(http, base + "/sim/v2/backups", token, runId, "fl-bkp", "{\"name\":\"回退基线备份\"}");
                String backupId = awaitOp(app, bkpRec.path("operationId").asText()).path("results").get(0).path("target").path("id").asText();
                ObjectNode bkpList = getJson(http, base + "/sim/v2/backups", token, runId);
                ObjectNode bkMeta = (ObjectNode) bkpList.path("items").get(0);

                String restoreBody = "{\"sha256\":\"" + bkMeta.path("sha256").asText() + "\",\"confirm\":\"RESTORE\"}";
                HttpResponse<String> rPlanResp = http.send(
                        req(base + "/sim/v2/backups/" + backupId + "/restore", token, runId)
                                .header("Idempotency-Key", "fl-rest-1")
                                .header("X-DS-Mode", "PREVIEW")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(restoreBody)).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(rPlanResp.statusCode()).as("restore preview body=%s", rPlanResp.body()).isEqualTo(200);
                String stalePlanId = StrictJson.MAPPER.readTree(rPlanResp.body()).path("planId").asText();

                // Drift instance state between preview and execute
                ObjectNode driftRec = postJson(http, base + "/sim/v2/scenes", token, runId, "fl-drift", "{\"name\":\"漂移场景\"}");
                awaitOp(app, driftRec.path("operationId").asText());

                HttpResponse<String> staleExec = http.send(
                        req(base + "/sim/v2/backups/" + backupId + "/restore", token, runId)
                                .header("Idempotency-Key", "fl-rest-1")
                                .header("X-DS-Mode", "EXECUTE")
                                .header("X-DS-Plan", stalePlanId)
                                .header("X-DS-Confirm", "YES")
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(restoreBody)).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertThat(staleExec.statusCode()).as("stale restore body=%s", staleExec.body()).isEqualTo(409);
                assertThat(StrictJson.MAPPER.readTree(staleExec.body()).path("error").path("code").asText())
                        .isEqualTo("STALE_PLAN");
            } finally {
                server.stop(0);
            }
        }
    }

    private static HttpRequest.Builder req(String url, String token, String runId) {
        return HttpRequest.newBuilder(URI.create(url)).header("X-DS-Token", token).header("X-DS-Run", runId);
    }

    private static ObjectNode postJson(HttpClient http, String url, String token, String runId,
                                       String key, String body) throws Exception {
        HttpResponse<String> r = http.send(
                req(url, token, runId).header("Idempotency-Key", key).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(r.statusCode()).as("POST %s body=%s", url, r.body()).isEqualTo(202);
        return (ObjectNode) StrictJson.MAPPER.readTree(r.body());
    }

    private static ObjectNode getJson(HttpClient http, String url, String token, String runId) throws Exception {
        HttpResponse<String> r = http.send(req(url, token, runId).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(r.statusCode()).as("GET %s body=%s", url, r.body()).isEqualTo(200);
        return (ObjectNode) StrictJson.MAPPER.readTree(r.body());
    }

    private static ObjectNode awaitOp(V2Application app, String opId) throws InterruptedException {
        return app.operations().awaitTerminal(opId, 3000);
    }
}
