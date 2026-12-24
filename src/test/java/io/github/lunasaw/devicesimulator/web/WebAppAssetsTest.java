package io.github.lunasaw.devicesimulator.web;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.core.DeviceManager;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class WebAppAssetsTest {
    private static final Set<String> DELETED_LEGACY_ASSETS = Set.of(
            "/device.html",
            "/device.js",
            "/device.css",
            "/index.html",
            "/console.css",
            "/single-gb.html",
            "/single-gb.js");

    @Test
    void legacyStaticPagesAreCompletelyRemovedFromClasspath() {
        for (String legacy : DELETED_LEGACY_ASSETS) {
            assertNull(WebAppAssetsTest.class.getResourceAsStream(legacy),
                    "Legacy static page must be deleted: " + legacy);
        }
    }

    @Test
    void controlServerServesVbenSpaWithPageTokenAndAuthorizesSameOriginV2Calls(@TempDir Path tempDir)
            throws Exception {
        String runId = "run-web-test-1";
        String token = "secret-instance-token";
        String pageToken = "ephemeral-page-token-42";
        var v2 = new V2Application(tempDir.resolve("v2"), runId, token, pageToken, true, new Properties());
        try (var manager = new DeviceManager(new Properties(), tempDir.resolve("v1"), false);
             var server = new ControlServer(manager, 0, token, pageToken, true, v2.httpHandler())) {
            var client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            // 1. Root serves Vben SPA HTML with PAGE_ACCESS and ENTRY_MODE=v2 injected
            var rootRes = client.send(HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rootRes.statusCode());
            assertTrue(rootRes.body().contains("Device Simulator"));
            assertTrue(rootRes.body().contains("content=\"" + pageToken + "\""));
            assertTrue(rootRes.body().contains("content=\"v2\""));
            assertFalse(rootRes.body().contains("PAGE_ACCESS"));
            assertEquals("nosniff", rootRes.headers().firstValue("X-Content-Type-Options").orElse(""));
            assertTrue(rootRes.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"));

            // 2. SPA history fallback works for deep-linked Vben routes (/workbench, /devices, /lab)
            var deepRes = client.send(HttpRequest.newBuilder(URI.create(base + "/lab")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, deepRes.statusCode());
            assertTrue(deepRes.body().contains("content=\"" + pageToken + "\""));

            // 3. Built JS asset referenced in index.html is served with 200 and JavaScript MIME
            Matcher m = Pattern.compile("src=\"(/assets/[^\"]+\\.js)\"").matcher(rootRes.body());
            if (m.find()) {
                var jsRes = client.send(HttpRequest.newBuilder(URI.create(base + m.group(1))).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, jsRes.statusCode());
                assertTrue(jsRes.headers().firstValue("Content-Type").orElse("").contains("javascript"));
            }

            // 4. Same-origin pageToken authorizes GET /sim/v2/instance without exposing CLI instance token
            var instRes = client.send(HttpRequest.newBuilder(URI.create(base + "/sim/v2/instance"))
                    .header("X-DS-Token", pageToken)
                    .header("Sec-Fetch-Site", "same-origin")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, instRes.statusCode());
            assertTrue(instRes.body().contains(runId));

            // 5. Legacy /device.js returns 403/404 (not served as static asset)
            var legacyRes = client.send(HttpRequest.newBuilder(URI.create(base + "/device.js")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertNotEquals(200, legacyRes.statusCode());
        }
    }

    @Test
    void consoleServerServesVbenSpaInConsoleModeWithoutLegacyIndexHtml(@TempDir Path tempDir) throws Exception {
        try (var c = new Coordinator(10, null, null, tempDir.resolve("active-run.fence"));
             var server = new ConsoleServer(0, c)) {
            server.start();
            var client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            var rootRes = client.send(HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rootRes.statusCode());
            assertTrue(rootRes.body().contains("content=\"console\""));

            var apiRes = client.send(HttpRequest.newBuilder(URI.create(base + "/api/status")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, apiRes.statusCode());
            assertTrue(apiRes.body().contains("\"state\""));
        }
    }
}
