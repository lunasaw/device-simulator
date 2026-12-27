package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** DS2 CLI -> HTTP handler -> mock adapters, with no HTTP listener or protocol sockets. */
class PeerLabCliContractTest {
    private static final String MARKER = "synthetic-do-not-echo";
    private static final String TOKEN = "test-cli-instance-only";
    private static final String PUBLIC_VIEW = "https://127.0.0.1/overview";
    private static final int PORT = 18081;

    private Path instance;
    private V2Application app;
    private HttpClient.Builder builder;
    private int httpStatus;

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        instance = Files.createFile(dir.resolve("test.instance"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(instance, "port=" + PORT + "\nrunId=run-cli\ntoken=" + TOKEN + "\n");
        Properties config = new Properties();
        config.setProperty("v2.adapters", "mock");
        config.setProperty("gb.upper.host", "127.0.0.1");
        config.setProperty("gb.upper.diagnosticViewUrl", PUBLIC_VIEW);
        config.setProperty("gb.diagnostic.diagnosticViewUrl", "https://observer:" + MARKER + "@127.0.0.1/view");
        app = new V2Application(dir.resolve("state"), "run-cli", TOKEN, "test-page", false, config);

        HttpClient client = mock(HttpClient.class);
        builder = mock(HttpClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(client);
        when(client.send(any(HttpRequest.class), any())).thenAnswer(call -> dispatch(call.getArgument(0)));
    }

    @AfterEach
    void close() {
        if (app != null) app.close();
    }

    @ParameterizedTest
    @CsvSource({"GB28181, GB_UPPER, --version, 2011", "ONVIF, ONVIF_CLIENT, --profile, M"})
    void unverifiedStandardsAreUnavailable(String protocol, String role, String option, String value) throws Exception {
        JsonNode capability = capability("query", "--protocol", protocol, "--role", role, option, value);
        assertThat(capability.path("support").asText()).isEqualTo("UNVERIFIED");
        assertUnavailable(capability);
    }

    @Test
    void playbackAvailabilityIsScopedToTheRegisteredUpperAndChannel() throws Exception {
        String first = localUpper("first");
        String second = localUpper("second");
        ObjectNode create = StrictJson.obj().put("templateId", "nvr-4").put("startNow", true);
        var uppers = create.putObject("overrides").putArray("uppers");
        uppers.addObject().put("peerId", first).putArray("grants").addObject().put("channelId", "C1");
        var secondGrants = uppers.addObject().put("peerId", second).putArray("grants");
        secondGrants.addObject().put("channelId", "C1");
        secondGrants.addObject().put("channelId", "C2");
        String device = app.devices().createDeviceDirectly("S1", create, null);
        JsonNode bindings = command(0, "device", "--sceneId", "S1", "--deviceId", device).at("/status/bindings");
        assertThat(bindings).hasSize(2).allSatisfy(b -> assertThat(b.path("state").asText()).isEqualTo("REGISTERED"));

        assertThat(playback(device, first, "C1").required("available").booleanValue()).isTrue();
        assertThat(playback(device, second, "C2").required("available").booleanValue()).isTrue();
        assertUnavailable(playback(device, first, "C2"));
    }

    @Test
    void manualUnregistrationInvalidatesAnAvailablePlaybackTarget() throws Exception {
        String upper = localUpper("local");
        String device = createBoundDevice(upper);
        JsonNode binding = command(0, "device", "--sceneId", "S1", "--deviceId", device).at("/status/bindings/0");
        assertThat(binding.path("state").asText()).isEqualTo("REGISTERED");
        assertThat(playback(device, upper, "C1").required("available").booleanValue()).isTrue();

        command(0, "registration", "--sceneId", "S1", "--deviceId", device, "--bindingId",
                binding.required("bindingId").asText(), "--requestId", "unregister", "--body", "{\"action\":\"UNREGISTER\"}");
        JsonNode current = command(0, "device", "--sceneId", "S1", "--deviceId", device);
        assertThat(current.at("/status/bindings/0/state").asText()).isEqualTo("MANUAL_OFF");
        assertUnavailable(playback(device, upper, "C1"));
    }

    @Test
    void externalUpperCannotBeAdvertisedAsALocalPlaybackController() throws Exception {
        ExternalLab lab = openExternalLab("upper");
        JsonNode capability = capability("play", "--sceneId", "S1", "--deviceId", lab.device(), "--channelId", "C1",
                "--peerId", lab.upper(), "--labId", lab.id(), "--role", "GB_UPPER", "--protocol", "GB28181");
        assertUnavailable(capability);
    }

    @Test
    void externalUpperCannotIssueQueriesFromTheCliEvenWhenTheDeviceIsBound() throws Exception {
        ExternalLab lab = openExternalLab("upper");
        String cursor = command(0, "timeline", "--sceneId", "S1", "--labId", lab.id(), "--after", "0")
                .required("nextAfter").asText();
        JsonNode error = command(2, "query", "--sceneId", "S1", "--labId", lab.id(),
                "--requestId", "external-query", "--body", "{\"type\":\"CATALOG\"}");
        assertRoleMismatch(error);
        assertThat(command(0, "operations", "--action", "query").required("items")).isEmpty();
        JsonNode events = command(0, "timeline", "--sceneId", "S1", "--labId", lab.id(), "--after", cursor);
        for (JsonNode event : events.required("items")) {
            if ("SIP".equals(event.path("protocol").asText())) {
                assertThat(event.path("observation").asText()).isNotIn("SENT", "RECEIVED", "CONFIRMED");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openLab", "quickPair"})
    void deviceToLowerPairFailsBeforeCreatingAViewOrPeer(String entry) throws Exception {
        String device = app.devices().createDeviceDirectly("S1",
                StrictJson.obj().put("templateId", "ptz").put("startNow", false), null);
        String lower = localPeer("GB_LOWER");
        ObjectNode quick = StrictJson.obj().put("protocol", "GB28181").put("role", "GB_LOWER").put("viewId", "test");
        quick.set("target", target("DEVICE", device));

        JsonNode error = command(2, entry, "--sceneId", "S1", "--requestId", "wrong-role",
                "--body", entry.equals("openLab") ? gbPair("DEVICE", device, lower) : quick.toString());
        assertRoleMismatch(error);
        assertThat(command(0, "labs", "--sceneId", "S1").required("items")).isEmpty();
        assertThat(app.peers().countPeers("S1")).isOne();
        assertThat(command(0, "operations", "--action", entry).required("items")).isEmpty();
    }

    @Test
    void byRequestRecoversTheOriginalLowerToUpperLabWithoutOpeningAnotherView() throws Exception {
        String lower = localPeer("GB_LOWER");
        String upper = localPeer("GB_UPPER");
        JsonNode opened = command(0, "openLab", "--sceneId", "S1", "--requestId", "pair-recovery",
                "--body", gbPair("PEER", lower, upper));
        String labId = opened.required("labId").asText();
        JsonNode view = command(0, "labView", "--sceneId", "S1", "--labId", labId);
        assertThat(view.at("/pair/initiator/id").asText()).isEqualTo(lower);
        assertThat(view.at("/pair/responder/id").asText()).isEqualTo(upper);
        assertThat(app.operations().getByRequest("pair-recovery").required("operationId"))
                .isEqualTo(opened.required("operationId"));

        JsonNode recovered = command(0, "byRequest", "--requestId", "pair-recovery");
        assertThat(recovered.required("operationId")).isEqualTo(opened.required("operationId"));
        assertThat(recovered.required("labId").asText()).isEqualTo(labId);
        assertThat(command(0, "labs", "--sceneId", "S1").required("items")).hasSize(1);
    }

    @Test
    void endpointListingDoesNotExposeDiagnosticUrlCredentials() throws Exception {
        JsonNode page = command(0, "endpoints", "--role", "GB_UPPER");
        assertThat(page.required("items")).anySatisfy(item -> {
            assertThat(item.path("targetRef").asText()).isEqualTo("upper");
            assertThat(item.path("diagnosticViewUrl").asText()).isEqualTo(PUBLIC_VIEW);
        });
    }

    @Test
    void labReadbackDoesNotExposeDiagnosticUrlCredentials() throws Exception {
        ExternalLab lab = openExternalLab("diagnostic");
        JsonNode view = command(0, "labView", "--sceneId", "S1", "--labId", lab.id());
        assertThat(view.at("/pair/responder/id").asText()).isEqualTo(lab.upper());
    }

    @Test
    void malformedInlineBodyIsNotCopiedIntoCliDiagnostics() throws Exception {
        JsonNode error = command(2, "createPeer", "--sceneId", "S1", "--requestId", "invalid-body",
                "--body={\"password\":\"" + MARKER + "\"}");
        assertThat(error.path("exitCode").asInt()).isEqualTo(2);
        assertThat(error.path("message").asText()).isNotBlank();
    }

    private void assertRoleMismatch(JsonNode error) {
        assertThat(httpStatus).isEqualTo(422);
        assertThat(error.at("/error/code").asText()).isEqualTo("ROLE_MISMATCH");
        assertThat(error.path("effect").asText()).isEqualTo("NONE");
    }

    private JsonNode capability(String action, String... options) throws Exception {
        List<String> args = new ArrayList<>(List.of("--action", action));
        args.addAll(List.of(options));
        JsonNode items = command(0, "capabilities", args.toArray(String[]::new)).required("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("action").asText()).isEqualTo(action);
        return items.get(0);
    }

    private JsonNode playback(String device, String upper, String channel) throws Exception {
        return capability("play", "--sceneId", "S1", "--deviceId", device, "--channelId", channel, "--peerId", upper,
                "--protocol", "GB28181", "--role", "GB_UPPER");
    }

    private static void assertUnavailable(JsonNode item) {
        assertThat(item.required("available").isBoolean()).isTrue();
        assertThat(item.path("available").booleanValue()).isFalse();
        assertThat(item.path("reason").asText("")).isNotBlank();
        assertThat(item.required("prerequisites")).isNotEmpty();
    }

    private String localUpper(String name) {
        return app.peers().createPeerDirectly("S1",
                StrictJson.obj().put("name", name).put("source", "LOCAL").put("role", "GB_UPPER"), true);
    }

    private String createBoundDevice(String upper) {
        ObjectNode create = StrictJson.obj().put("templateId", "ptz").put("startNow", true);
        create.putObject("overrides").putArray("uppers").addObject().put("peerId", upper);
        return app.devices().createDeviceDirectly("S1", create, null);
    }

    private record ExternalLab(String device, String upper, String id) {}

    private ExternalLab openExternalLab(String targetRef) throws Exception {
        String upper = app.peers().createPeerDirectly("S1", StrictJson.obj().put("name", "external")
                .put("source", "EXTERNAL").put("role", "GB_UPPER").put("targetRef", targetRef), false);
        String device = createBoundDevice(upper);
        String labId = command(0, "openLab", "--sceneId", "S1", "--requestId", "open-external",
                "--body", gbPair("DEVICE", device, upper)).required("labId").asText();
        return new ExternalLab(device, upper, labId);
    }

    private String localPeer(String role) {
        return app.peers().createPeerDirectly("S1",
                StrictJson.obj().put("name", role).put("source", "LOCAL").put("role", role), false);
    }

    private static ObjectNode target(String kind, String id) {
        return StrictJson.obj().put("kind", kind).put("id", id).put("sceneId", "S1");
    }

    private static String gbPair(String kind, String id, String responder) {
        ObjectNode body = StrictJson.obj().put("viewId", "test");
        ObjectNode pair = body.putObject("pair").put("protocol", "GB28181");
        if ("DEVICE".equals(kind)) pair.put("channelId", "C1");
        pair.set("initiator", target(kind, id));
        pair.set("responder", target("PEER", responder));
        return body.toString();
    }

    private JsonNode command(int expectedExit, String action, String... options) throws Exception {
        List<String> args = new ArrayList<>(List.of(action, "--instance", instance.toString(), "--json"));
        args.addAll(List.of(options));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        httpStatus = 0;
        try (var clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenReturn(builder);
            int exit = V2Cli.execute(args.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                    new PrintStream(err, true, UTF_8), new ByteArrayInputStream(new byte[0]));
            assertThat(exit).as("%s CLI exit, HTTP %d (0 if local)", action, httpStatus).isEqualTo(expectedExit);
        }
        String output = out.toString(UTF_8) + err.toString(UTF_8);
        assertThat(output.contains(MARKER) || output.contains(TOKEN)).as("%s leaked credentials", action).isFalse();
        return StrictJson.MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(out.toByteArray());
    }

    // Replace only the transport. Pass the request bytes, headers and URI through the production handler.
    private HttpResponse<String> dispatch(HttpRequest request) throws Exception {
        HttpExchange exchange = mock(HttpExchange.class);
        Headers headers = new Headers();
        request.headers().map().forEach(headers::put);
        headers.set("Host", request.uri().getRawAuthority());
        when(exchange.getRemoteAddress()).thenReturn(new InetSocketAddress(InetAddress.getLoopbackAddress(), PORT));
        when(exchange.getRequestHeaders()).thenReturn(headers);
        when(exchange.getRequestMethod()).thenReturn(request.method());
        when(exchange.getRequestURI()).thenReturn(request.uri());
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body(request)));
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        var bytes = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(bytes);
        doAnswer(call -> {
            httpStatus = call.getArgument(0);
            return null;
        }).when(exchange).sendResponseHeaders(anyInt(), anyLong());
        app.httpHandler().handle(exchange, PORT);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(httpStatus);
        when(response.body()).thenReturn(bytes.toString(UTF_8));
        return response;
    }

    private static byte[] body(HttpRequest request) throws Exception {
        if (request.bodyPublisher().isEmpty()) return new byte[0];
        var sink = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription subscription) { sink.onSubscribe(subscription); }
            public void onNext(ByteBuffer buffer) { sink.onNext(List.of(buffer)); }
            public void onError(Throwable error) { sink.onError(error); }
            public void onComplete() { sink.onComplete(); }
        });
        return sink.getBody().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }
}
