package io.github.lunasaw.devicesimulator.v2.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.web.VisionDemo;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AC-71 on the production handler and DS2File schema, without a socket or media process. */
class DeviceMaterialSnapshotTest {
    @TempDir Path dir;

    @Test
    void demoBindsEveryDefaultToTheNamedCameraWithoutChangingOrdinaryStartup() throws Exception {
        try (var app = new V2Application(dir, "run", "test", "page", true, new Properties())) {
            var catalog = app.sourceCatalog();
            var cameras = VisionDemo.seed(app);
            var request = StrictJson.obj().put("source", "LOCAL").put("channelId", "C1")
                    .put("deviceId", cameras.get("route-north")).put("stream", "MAIN");
            assertThat(catalog.demoPreview("S1", request)).isNull();
            catalog.prepareDemoVideos(name -> new byte[]{42});
            byte[] main = catalog.demoPreview("S1", request);
            assertThat(main).isEqualTo(getClass().getResourceAsStream("/media/vision/route-amber-north.mp4").readAllBytes());
            assertThat(catalog.demoPreview("S1", request.put("stream", "SUB")))
                    .isEqualTo(getClass().getResourceAsStream("/media/vision/route-navy-north.mp4").readAllBytes());
            assertThat(catalog.demoPreview("S1", request.put("source", "RECEIVER"))).isNull();
            assertThat(cameras).hasSize(21);
            assertThat(cameras.values()).doesNotHaveDuplicates();
            assertThat(cameras.get("person")).isEqualTo("D1");
            for (var asset : catalog.list()) {
                String key = asset.id();
                String camera = key.startsWith("person-") && !key.equals("person-shape") ? "person"
                        : key.replace("route-amber-", "route-").replace("route-navy-", "route-");
                String role = key.equals("person-absent") || key.startsWith("route-navy-") ? "SUB" : "MAIN";
                String id = cameras.get(camera);
                assertThat(id).as(key).isNotNull();
                assertThat(jpeg(app, id, "C1", "?stream=" + role)).as(key).isEqualTo(asset.contentSha256());
            }
        }
    }

    @Test
    void defaultChannelSelectsEachStreamAndPreservesACapturedFrame() throws Exception {
        try (var app = new V2Application(dir, "run", "test", "page", false, new Properties())) {
            String id = start(app, "fixed");
            var catalog = app.sourceCatalog();
            var absent = catalog.get("person-absent");
            var present = catalog.get("person-present");
            assertThat(app.devices().getChannel("S1", id, "C1").required("online").asBoolean()).isTrue();
            assertThat(jpeg(app, id, "C1", "")).isEqualTo(absent.contentSha256());

            catalog.bind("S1", id, "C1", "sub", "person-present");
            var old = catalog.openSession("S1", id, "C1", "sub");
            assertThat(jpeg(app, id, "C1", "?stream=SUB")).isEqualTo(present.contentSha256());
            assertThat(jpeg(app, id, "C1", "?stream=MAIN")).isEqualTo(absent.contentSha256());
            catalog.bind("S1", id, "C1", "sub", "person-absent");
            assertThat(jpeg(app, id, "C1", "?stream=SUB")).isEqualTo(absent.contentSha256());
            assertThat(sha(catalog.snapshot(old).bytes())).isEqualTo(present.contentSha256());

            catalog.bind("S1", id, "C1", "main", "person-present");
            assertThat(jpeg(app, id, "C1", "")).isEqualTo(present.contentSha256());
            assertThat(jpeg(app, id, "C1", "")).isEqualTo(present.contentSha256());
            assertThat(request(app, id, "C1", "?stream=AUDIO", 400).at("/error/code").asText())
                    .isEqualTo("INVALID_INPUT");
            var receipt = app.devices().channelPower(app.operations(), "power", "fp", "S1", id, "C1", false);
            assertThat(app.operations().awaitTerminal(receipt.required("operationId").asText(), 3000)
                    .required("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(request(app, id, "C1", "", 422).at("/error/code").asText()).isEqualTo("PRECONDITION");
        }
    }

    @Test
    void bindsOnlyOwnedBuiltinChannelsAndRejectsMissingOrUntrustedInputsWithoutChangingState() throws Exception {
        try (var app = new V2Application(dir, "run", "test", "page", false, new Properties())) {
            String ipc = start(app, "fixed");
            String nvr = start(app, "nvr-4");
            var catalog = app.sourceCatalog();
            var first = catalog.bind("S1", nvr, "C1", "main", "person-present");
            String absent = catalog.get("person-absent").contentSha256();
            assertThat(jpeg(app, ipc, "C1", "")).isEqualTo(absent);
            assertThat(jpeg(app, nvr, "C2", "")).isEqualTo(absent);
            assertThatThrownBy(() -> catalog.bind("S1", ipc, "C2", "main", "person-present"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND");
            assertThatThrownBy(() -> catalog.bind("S1", "missing", "C1", "main", "person-absent"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND");
            assertThatThrownBy(() -> catalog.currentBinding("missing", nvr, "C1", "main"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND");
            assertThatThrownBy(() -> catalog.bind("S1", nvr, "C1", "main", "undeclared"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("NOT_FOUND");
            assertThat(catalog.currentBinding("S1", nvr, "C1", "main")).isEqualTo(first);
            assertThat(jpeg(app, nvr, "C1", "")).isEqualTo(catalog.get("person-present").contentSha256());
            app.devices().linkNvrChannelDirectly("S1", nvr, "C1", ipc, "DIRECT");
            assertThatThrownBy(() -> catalog.bind("S1", nvr, "C1", "main", "person-present"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
            assertThat(request(app, nvr, "C1", "", 422).at("/error/code").asText()).isEqualTo("PRECONDITION");
        }
    }

    @Test
    void unboundStreamUsesTheOriginalGatewayAndBindingDoesNotLeakAcrossReload() throws Exception {
        var gateway = mock(PreviewStreamGateway.class);
        var contract = StrictJson.MAPPER.readTree(Path.of("docs/contracts/product-v1/mock.json").toFile());
        var sample = contract.required("cases").required("ds.v2.snapshot.ok").required("body");
        try (var app = new V2Application(dir, "run", "test", "page", false, new Properties(),
                null, null, gateway, null, null)) {
            assertThat(contract.required("version").asText()).isEqualTo(app.catalog().contractVersion());
            String id = start(app, "fixed");
            when(gateway.snapshotJpeg("S1", id, "C1")).thenReturn(sample.required("contentBase64").binaryValue());
            var catalog = app.sourceCatalog();
            catalog.bind("S1", id, "C1", "sub", "person-present");
            assertThat(catalog.hasBinding("S1", id, "C1", "main")).isFalse();
            assertThat(catalog.usesDefaultSnapshot("S1", id, "C1", "main")).isFalse();
            assertThat(jpeg(app, id, "C1", "")).isEqualTo(sample.required("sha256").asText());
            verify(gateway).snapshotJpeg("S1", id, "C1");
            assertThat(jpeg(app, id, "C1", "?stream=SUB")).isEqualTo(catalog.get("person-present").contentSha256());
            app.devices().reloadFromDisk();
            // Bindings are intentionally instance-memory state. A device reload does not persist or erase them.
            assertThat(catalog.currentBinding("S1", id, "C1", "sub").assetId()).isEqualTo("person-present");
        }
    }

    private static String start(V2Application app, String template) {
        return app.devices().createDeviceDirectly("S1", StrictJson.obj().put("templateId", template)
                .put("startNow", true), null);
    }

    private static String jpeg(V2Application app, String id, String channel, String query) throws Exception {
        JsonNode file = request(app, id, channel, query, 200);
        assertThat(new OpenApiSchemaValidator(app.catalog()).validate(app.catalog().schema("DS2File"), file)).isEmpty();
        assertThat(file.required("format").asText()).isEqualTo("JPEG");
        byte[] bytes = Base64.getDecoder().decode(file.required("contentBase64").asText());
        assertThat(file.required("sizeBytes").asInt()).isEqualTo(bytes.length);
        assertThat(ImageIO.read(new ByteArrayInputStream(bytes))).isNotNull();
        String digest = sha(bytes);
        assertThat(file.required("sha256").asText()).isEqualTo(digest);
        return digest;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static JsonNode request(V2Application app, String id, String channel, String query, int status)
            throws Exception {
        var exchange = mock(HttpExchange.class);
        var headers = new Headers();
        headers.set("Host", "127.0.0.1:10001");
        headers.set("X-DS-Run", "run");
        headers.set("X-DS-Token", "test");
        when(exchange.getRemoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 10001));
        when(exchange.getRequestMethod()).thenReturn("GET");
        when(exchange.getRequestHeaders()).thenReturn(headers);
        when(exchange.getRequestURI()).thenReturn(URI.create("/sim/v2/scenes/S1/devices/" + id
                + "/channels/" + channel + "/snapshot" + query));
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        var out = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(out);
        app.httpHandler().handle(exchange, 10001);
        verify(exchange).sendResponseHeaders(eq(status), anyLong());
        return StrictJson.MAPPER.readTree(out.toByteArray());
    }
}
