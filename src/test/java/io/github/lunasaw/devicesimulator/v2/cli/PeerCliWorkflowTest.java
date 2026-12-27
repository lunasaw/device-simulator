package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.InProcessCatalogGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Exercise the CLI against actual DS2 handlers and services with isolated, in-memory protocol adapters. */
class PeerCliWorkflowTest {
    private static final String TOKEN = "synthetic-workflow-access";
    private Path instance;
    private HttpServer server;
    private V2Application app;
    private String upper;

    @TempDir Path dir;

    private void start(PeerProtocolGateway gateway) throws Exception {
        var config = new Properties();
        config.setProperty("v2.adapters", "mock");
        app = new V2Application(dir.resolve("state"), "run-cli", TOKEN, "test-page", false, config,
                null, gateway, null, null, Clock.systemUTC());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> app.httpHandler().handle(exchange, port));
        server.start();
        instance = Files.createFile(dir.resolve("sim.instance"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(instance, "port=" + port + "\nrunId=run-cli\ntoken=" + TOKEN + "\n");
        upper = startPeer(StrictJson.obj().put("name", "upper").put("source", "LOCAL").put("role", "GB_UPPER"));
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
        if (app != null) app.close();
    }

    @Test
    void unsupportedPreviewNeverCreatesAPeerOrConsumesARequestKey() throws Exception {
        start(PeerProtocolGateway.defaultLocalGateway());
        command(2, "createPeer", "--sceneId", "S1", "--requestId", "must-not-write", "--preview",
                "--body", "{\"name\":\"unwanted\",\"source\":\"LOCAL\",\"role\":\"GB_UPPER\"}");
        assertThat(command(4, "byRequest", "--requestId", "must-not-write").at("/error/code").asText()).isEqualTo("NOT_FOUND");
        assertThat(command(0, "peers", "--sceneId", "S1").required("items")).hasSize(1);
    }

    @Test
    void registerThenQueryWithOppositeDirectionReadEvidenceAndResumeFromCursor() throws Exception {
        start(new InProcessCatalogGateway(() -> app.devices()));
        String device = createDevice(upper);
        JsonNode binding = command(0, "device", "--sceneId", "S1", "--deviceId", device).at("/status/bindings/0");
        String id = binding.required("bindingId").asText();
        JsonNode reg = command(0, "registration", "--sceneId", "S1", "--deviceId", device, "--bindingId", id,
                "--requestId", "reg-device", "--body", "{\"action\":\"REGISTER\"}");
        JsonNode registered = command(0, "registrations", "--sceneId", "S1", "--peerId", upper, "--bindingId", id);
        assertThat(registered.required("items")).anySatisfy(row -> {
            assertThat(row.at("/target/id").asText()).isEqualTo(device);
            assertThat(row.at("/state/bindingId").asText()).isEqualTo(id);
            assertThat(row.at("/state/state").asText()).isEqualTo("REGISTERED");
            assertThat(row.at("/state/generation")).isEqualTo(binding.required("generation"));
        });
        JsonNode page = command(0, "timeline", "--sceneId", "S1", "--peerId", upper, "--bindingId", id,
                "--operationId", reg.required("operationId").asText(), "--after", "0", "--includeHeartbeat", "false");
        assertThat(page.required("items")).anySatisfy(event -> {
            assertThat(event.at("/actor/id").asText()).isEqualTo(device);
            assertThat(event.at("/recipient/id").asText()).isEqualTo(upper);
            assertThat(event.required("bindingId").asText()).isEqualTo(id);
        });

        String lab = openLab(device, null);
        JsonNode accepted = command(7, "query", "--sceneId", "S1", "--labId", lab, "--requestId", "catalog",
                "--async", "--body", "{\"type\":\"CATALOG\"}");
        String op = accepted.required("operationId").asText();
        assertThat(command(0, "byRequest", "--requestId", "catalog").required("operationId").asText()).isEqualTo(op);
        command(0, "wait", "--for", "terminal", "--operationId", op, "--timeout", "3s");
        JsonNode result = command(0, "queryResult", "--sceneId", "S1", "--labId", lab, "--operationId", op);
        assertThat(result.required("complete").booleanValue()).isTrue();
        assertThat(result.at("/entries/0/target/deviceId").asText()).isEqualTo(device);
        assertThat(result.at("/entries/0/target/id").asText()).isEqualTo("C1");
        JsonNode next = command(0, "timeline", "--sceneId", "S1", "--peerId", upper,
                "--operationId", op, "--after", page.required("nextAfter").asText());
        assertThat(next.required("nextAfter").longValue()).isGreaterThan(page.required("nextAfter").longValue());
        assertThat(next.required("items")).anySatisfy(event -> {
            assertThat(event.at("/actor/id").asText()).isEqualTo(upper);
            assertThat(event.at("/recipient/id").asText()).isEqualTo(device);
        });
        JsonNode evidence = command(0, "evidence", "--sceneId", "S1", "--evidenceId", next.at("/items/0/evidenceId").asText());
        assertThat(evidence.required("operationId").asText()).isEqualTo(op);
        assertThat(evidence.required("runId").asText()).isEqualTo("run-cli");
        assertThat(evidence.required("seq")).isEqualTo(next.at("/items/0/seq"));
        command(0, "closeLab", "--sceneId", "S1", "--labId", lab, "--requestId", "close-device",
                "--body", "{\"viewId\":\"cli-view\"}");
        assertThat(command(0, "labView", "--sceneId", "S1", "--labId", lab).required("closedAt").asText()).isNotBlank();
    }

    @Test
    void silentGatewayFailsEvenWhenTheLocalDeviceIsRegistered() throws Exception {
        start(PeerProtocolGateway.defaultLocalGateway());
        String device = createDevice(upper);
        assertThat(command(0, "device", "--sceneId", "S1", "--deviceId", device)
                .at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
        String lab = openLab(device, null);
        JsonNode accepted = command(7, "query", "--sceneId", "S1", "--labId", lab, "--requestId", "silent",
                "--async", "--body", "{\"type\":\"CATALOG\"}");
        String op = accepted.required("operationId").asText();
        JsonNode failed = command(4, "wait", "--for", "terminal", "--operationId", op, "--timeout", "3s");
        assertThat(failed.required("state").asText()).isEqualTo("FAILED");
        assertThat(failed.required("effect").asText()).isEqualTo("NONE");
        assertThat(failed.at("/issue/code").asText()).isEqualTo("UNREACHABLE");
        JsonNode result = command(0, "queryResult", "--sceneId", "S1", "--labId", lab, "--operationId", op);
        assertThat(result.required("complete").booleanValue()).isFalse();
        assertThat(result.required("entries")).isEmpty();
        assertThat(result.at("/issue/code").asText()).isEqualTo("UNREACHABLE");
        JsonNode events = command(0, "timeline", "--sceneId", "S1", "--labId", lab,
                "--operationId", op, "--after", "0").required("items");
        assertThat(events).isNotEmpty().allSatisfy(event ->
                assertThat(event.required("observation").asText()).isEqualTo("LOCAL"));
    }

    @Test
    void unboundDeviceRejectsCatalogBeforeAcceptance() throws Exception {
        start(new InProcessCatalogGateway(() -> app.devices()));
        String device = createDevice();
        assertThat(command(0, "device", "--sceneId", "S1", "--deviceId", device)
                .at("/status/bindings")).isEmpty();
        assertCatalogDenied(openLab(device, null), 2, "PRECONDITION");
    }

    @ParameterizedTest
    @ValueSource(strings = {"STOP", "UNREGISTER"})
    void anOpenViewLosesCatalogAccessWhenEitherSideLeaves(String action) throws Exception {
        start(new InProcessCatalogGateway(() -> app.devices()));
        String device = createDevice(upper);
        String lab = openLab(device, null);
        assertThat(catalog(lab, "before-disconnect").required("entries")).hasSize(1);
        if ("STOP".equals(action)) {
            command(0, "peerPower", "--sceneId", "S1", "--peerId", upper, "--requestId", "stop-upper",
                    "--body", "{\"action\":\"STOP\"}");
        } else {
            String binding = command(0, "device", "--sceneId", "S1", "--deviceId", device)
                    .at("/status/bindings/0/bindingId").asText();
            command(0, "registration", "--sceneId", "S1", "--deviceId", device, "--bindingId", binding,
                    "--requestId", "unregister", "--body", "{\"action\":\"UNREGISTER\"}");
        }
        assertCatalogDenied(lab, 2, "PRECONDITION");
    }

    @Test
    void revocationHidesPreviouslyVisibleChannelsAndRejectsTheOldSelection() throws Exception {
        start(new InProcessCatalogGateway(() -> app.devices()));
        String device = createDevice(upper);
        String lab = openLab(device, null);
        String selected = openLab(device, "C1");
        JsonNode before = catalog(lab, "before-revocation");
        assertThat(before.at("/entries/0/target/id").asText()).isEqualTo("C1");

        String revision = command(0, "device", "--sceneId", "S1", "--deviceId", device).required("revision").asText();
        var body = StrictJson.obj().put("apply", "NOW");
        body.putObject("patch").putArray("uppers").addObject().put("peerId", upper).putArray("grants");
        JsonNode plan = command(0, "configureDevice", "--sceneId", "S1", "--deviceId", device, "--revision", revision,
                "--requestId", "revoke", "--preview", "--body", body.toString());
        command(0, "configureDevice", "--sceneId", "S1", "--deviceId", device, "--revision", revision,
                "--requestId", "revoke", "--execute", "--planId", plan.required("planId").asText(), "--body", body.toString());
        JsonNode after = catalog(lab, "after-revocation");
        assertThat(after.required("complete").booleanValue()).isTrue();
        assertThat(after.required("entries")).isEmpty();
        assertCatalogDenied(selected, 4, "NOT_SHARED");
    }

    @Test
    void lowerBindingLifecycleUsesPeerIdAndRejectsUpperAsLowerBeforeAcceptance() throws Exception {
        start(PeerProtocolGateway.defaultLocalGateway());
        var body = StrictJson.obj().put("name", "lower").put("source", "LOCAL").put("role", "GB_LOWER");
        body.putArray("uppers").addObject().put("peerId", upper);
        String lower = startPeer(body);
        String binding = command(0, "peer", "--sceneId", "S1", "--peerId", lower)
                .at("/status/bindings/0/bindingId").asText();
        JsonNode issue = command(2, "lowerRegistration", "--sceneId", "S1", "--peerId", upper, "--bindingId", binding,
                "--requestId", "wrong-side", "--body", "{\"action\":\"REGISTER\"}");
        assertThat(issue.at("/error/code").asText()).isEqualTo("ROLE_MISMATCH");
        assertThat(issue.required("effect").asText()).isEqualTo("NONE");
        assertThat(command(4, "byRequest", "--requestId", "wrong-side").at("/error/code").asText()).isEqualTo("NOT_FOUND");
        for (String action : List.of("REGISTER", "PAUSE_HEARTBEAT", "RESUME_HEARTBEAT", "UNREGISTER")) {
            command(0, "lowerRegistration", "--sceneId", "S1", "--peerId", lower, "--bindingId", binding,
                    "--requestId", "lower-" + action, "--body", StrictJson.obj().put("action", action).toString());
            JsonNode read = command(0, "peer", "--sceneId", "S1", "--peerId", lower).at("/status/bindings/0");
            assertThat(read.required("bindingId").asText()).isEqualTo(binding);
            assertThat(read.required("peerId").asText()).isEqualTo(upper);
            assertThat(read.required("state").asText()).isEqualTo("UNREGISTER".equals(action) ? "MANUAL_OFF" : "REGISTERED");
            if ("PAUSE_HEARTBEAT".equals(action)) assertThat(read.required("heartbeat").asText()).isEqualTo("PAUSED");
            if ("RESUME_HEARTBEAT".equals(action)) assertThat(read.required("heartbeat").asText()).isEqualTo("FRESH");
        }
    }

    private String createDevice(String... peerIds) throws Exception {
        var create = StrictJson.obj().put("templateId", "ptz").put("startNow", true);
        var uppers = create.putObject("overrides").putArray("uppers");
        for (String id : peerIds) uppers.addObject().put("peerId", id);
        JsonNode plan = command(0, "createDevice", "--sceneId", "S1", "--requestId", "new-device",
                "--preview", "--body", create.toString());
        return command(0, "createDevice", "--sceneId", "S1", "--requestId", "new-device",
                "--execute", "--planId", plan.required("planId").asText(), "--body", create.toString())
                .required("deviceId").asText();
    }

    private String openLab(String device, String channel) throws Exception {
        var input = StrictJson.obj().put("viewId", "cli-view");
        var pair = input.putObject("pair").put("protocol", "GB28181");
        pair.putObject("initiator").put("kind", "DEVICE").put("id", device).put("sceneId", "S1");
        pair.putObject("responder").put("kind", "PEER").put("id", upper).put("sceneId", "S1");
        if (channel != null) pair.put("channelId", channel);
        String request = channel == null ? "open-device" : "open-" + channel;
        return command(0, "openLab", "--sceneId", "S1", "--requestId", request, "--body",
                input.toString()).required("labId").asText();
    }

    private JsonNode catalog(String lab, String request) throws Exception {
        JsonNode op = command(0, "query", "--sceneId", "S1", "--labId", lab, "--requestId", request,
                "--body", "{\"type\":\"CATALOG\"}");
        return command(0, "queryResult", "--sceneId", "S1", "--labId", lab,
                "--operationId", op.required("operationId").asText());
    }

    private void assertCatalogDenied(String lab, int exit, String code) throws Exception {
        JsonNode denied = command(exit, "query", "--sceneId", "S1", "--labId", lab, "--requestId", "denied",
                "--body", "{\"type\":\"CATALOG\"}");
        assertThat(denied.at("/error/code").asText()).isEqualTo(code);
        assertThat(denied.required("effect").asText()).isEqualTo("NONE");
        assertThat(command(4, "byRequest", "--requestId", "denied").at("/error/code").asText()).isEqualTo("NOT_FOUND");
    }

    private String startPeer(ObjectNode config) throws Exception {
        JsonNode created = command(0, "createPeer", "--sceneId", "S1", "--requestId", "new-" + config.path("name").asText(),
                "--body", config.toString());
        String peer = created.at("/results/0/target/id").asText();
        command(0, "peerPower", "--sceneId", "S1", "--peerId", peer, "--requestId", "start-" + peer,
                "--body", "{\"action\":\"START\"}");
        return peer;
    }

    private JsonNode command(int expectedExit, String action, String... options) throws Exception {
        var args = new ArrayList<>(List.of(action, "--instance", instance.toString(), "--json"));
        args.addAll(List.of(options));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = V2Cli.execute(args.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8), InputStream.nullInputStream());
        assertThat((out.toString(UTF_8) + err.toString(UTF_8)).contains(TOKEN)).isFalse();
        JsonNode response = StrictJson.MAPPER.readTree(out.toByteArray());
        assertThat(exit).as("%s %s", action, response.at("/error/code").asText()).isEqualTo(expectedExit);
        return response;
    }
}
