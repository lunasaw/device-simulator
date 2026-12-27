package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import io.github.lunasaw.devicesimulator.web.ControlServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class V2HttpFoundationTest {

    @Test
    void bundlesByteIdenticalOpenApiAndValidatesAll374MockSamples() throws Exception {
        byte[] docBytes = Files.readAllBytes(Path.of("docs/contracts/product-v1/openapi.json"));
        try (var in = getClass().getResourceAsStream("/v2/openapi.json")) {
            assertThat(in).isNotNull();
            assertThat(in.readAllBytes()).isEqualTo(docBytes);
        }
        OpenApiCatalog catalog = OpenApiCatalog.load();
        assertThat(catalog.operations()).hasSize(138);
        assertThat(catalog.schema("DS2Error")).isNotNull();

        // Validate every 200/202/error mock in mock.json against OpenApiSchemaValidator
        JsonNode mockRoot = StrictJson.MAPPER.readTree(Path.of("docs/contracts/product-v1-rc.3/mock.json").toFile());
        var validator = new OpenApiSchemaValidator(catalog);
        int validated = 0;
        var cases = mockRoot.path("cases").fields();
        while (cases.hasNext()) {
            var entry = cases.next();
            JsonNode c = entry.getValue();
            String action = c.path("action").asText();
            int status = c.path("status").asInt();
            JsonNode schema = catalog.responseSchema(action, status);
            assertThat(schema).as("schema for %s (%s %d)", entry.getKey(), action, status).isNotNull();
            var errors = validator.validate(schema, c.path("body"));
            assertThat(errors).as("mock %s validation errors", entry.getKey()).isEmpty();
            validated++;
        }
        assertThat(validated).isEqualTo(374);
    }

    @Test
    void enforcesSecurityRunIdStrictJsonAndPreservesV1(@TempDir Path tempDir) throws Exception {
        var config = new Properties();
        String token = "11111111-1111-1111-1111-111111111111";
        OpenApiCatalog catalog = OpenApiCatalog.load();
        V2Router router = new V2Router(catalog);
        String[] runIdHolder = new String[1];
        router.register("instance", ctx -> StrictJson.obj()
                .put("instanceId", "inst-1")
                .put("runId", runIdHolder[0])
                .put("version", "0.1.0-SNAPSHOT")
                .put("contractVersion", "2.0.0-rc.3")
                .put("startedAt", "2026-12-24T00:00:00Z")
                .put("defaultSceneId", "S1")
                .put("historyFrom", "2026-12-24T00:00:00Z")
                .put("requestRetentionSeconds", 86400)
                .set("supportedActions", StrictJson.arr().add("instance")));
        router.register("createScene", ctx -> StrictJson.obj()
                .put("runId", runIdHolder[0])
                .put("operationId", "op-1")
                .put("requestId", ctx.requestId())
                .put("action", "createScene")
                .put("state", "ACCEPTED")
                .put("replayed", false)
                .put("acceptedAt", "2026-12-24T00:00:00Z"));

        try (var manager = new DeviceManager(config, tempDir.resolve("state"), false)) {
            runIdHolder[0] = manager.runId;
            var handler = new V2HttpHandler(router, catalog, manager.runId, token, "page-tok", false);
            try (var server = new ControlServer(manager, 0, token, false, handler)) {
                int port = server.port();
                HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
                String base = "http://127.0.0.1:" + port;

                // 1. /sim/v1/status still works untouched
                var v1Res = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v1/status"))
                        .header("X-DS-Token", token).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(v1Res.statusCode()).isEqualTo(200);
                assertThat(StrictJson.MAPPER.readTree(v1Res.body()).path("ok").asBoolean()).isTrue();

                // 2. GET /sim/v2/instance works without X-DS-Run
                var instRes = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/instance"))
                        .header("X-DS-Token", token).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(instRes.statusCode()).isEqualTo(200);
                assertThat(StrictJson.MAPPER.readTree(instRes.body()).path("runId").asText()).isEqualTo(manager.runId);

                // 3. Missing or wrong X-DS-Run on non-instance endpoint -> 403 INSTANCE_MISMATCH with current runId
                var badRun = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", "old-run-id")
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(badRun.statusCode()).isEqualTo(403);
                JsonNode badRunBody = StrictJson.MAPPER.readTree(badRun.body());
                assertThat(badRunBody.path("runId").asText()).isEqualTo(manager.runId);
                assertThat(badRunBody.path("error").path("code").asText()).isEqualTo("INSTANCE_MISMATCH");
                assertThat(badRunBody.path("requestId").asText()).isNotBlank();

                // 4. Cross-site Origin -> 403 ORIGIN_DENIED
                var crossSite = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/instance"))
                        .header("X-DS-Token", token)
                        .header("Sec-Fetch-Site", "cross-site")
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(crossSite.statusCode()).isEqualTo(403);
                assertThat(StrictJson.MAPPER.readTree(crossSite.body()).path("error").path("code").asText())
                        .isEqualTo("ORIGIN_DENIED");

                // 5. Duplicate JSON keys rejected with 400 INVALID_INPUT and echoed requestId
                var dupKey = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .header("Idempotency-Key", "req-dup-1")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"A\",\"name\":\"B\"}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(dupKey.statusCode()).isEqualTo(400);
                JsonNode dupBody = StrictJson.MAPPER.readTree(dupKey.body());
                assertThat(dupBody.path("requestId").asText()).isEqualTo("req-dup-1");
                assertThat(dupBody.path("error").path("code").asText()).isEqualTo("INVALID_INPUT");

                // 6. Explicit null rejected with 400 INVALID_INPUT
                var nullField = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .header("Idempotency-Key", "req-null-1")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"A\",\"description\":null}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(nullField.statusCode()).isEqualTo(400);

                // 7. Unknown field rejected with 400 INVALID_INPUT
                var unknownField = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .header("Idempotency-Key", "req-unk-1")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"A\",\"template\":\"EMPTY\",\"bogus\":1}"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(unknownField.statusCode()).isEqualTo(400);
                assertThat(StrictJson.MAPPER.readTree(unknownField.body()).path("error").path("field").asText())
                        .contains("bogus");

                // 8. Wrong Content-Type -> 415 UNSUPPORTED_MEDIA
                var badMime = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .header("Idempotency-Key", "req-mime-1")
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString("hello"))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(badMime.statusCode()).isEqualTo(415);

                // 9. Wrong HTTP method -> 405 INVALID_METHOD
                var badMethod = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/instance"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .DELETE().build(), HttpResponse.BodyHandlers.ofString());
                assertThat(badMethod.statusCode()).isEqualTo(405);

                // 10. Payload > 1 MiB -> 413 TOO_LARGE
                byte[] huge = ("{\"name\":\"" + "x".repeat(1024 * 1024 + 10) + "\"}").getBytes(StandardCharsets.UTF_8);
                var tooLarge = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/scenes"))
                        .header("X-DS-Token", token)
                        .header("X-DS-Run", manager.runId)
                        .header("Idempotency-Key", "req-big-1")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(huge))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertThat(tooLarge.statusCode()).isEqualTo(413);
            }
        }
    }
}
