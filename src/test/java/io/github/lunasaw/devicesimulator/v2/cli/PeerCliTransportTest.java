package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2HttpHandler;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** CLI wire contract only. The real router, validation and security checks precede each frozen response. */
class PeerCliTransportTest {
    private static final String TOKEN = "synthetic-test-access";
    private static final String MARKER = "private-input-sentinel";
    private static final String PEER = """
            {"name":"upper","source":"LOCAL","role":"GB_UPPER","authMode":"DIGEST","password":"%s"}
            """.formatted(MARKER);
    private static JsonNode cases;
    private final OpenApiCatalog catalog = OpenApiCatalog.load();
    private final V2Router router = new V2Router(catalog);
    private final List<V2Router.RequestContext> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private Path instance;
    private String stdin = "";

    @BeforeAll
    static void loadContract() throws Exception {
        JsonNode snapshot = StrictJson.MAPPER.readTree(Files.readAllBytes(Path.of("docs/contracts/product-v1/mock.json")));
        assertThat(snapshot.required("version").textValue()).isEqualTo(OpenApiCatalog.load().contractVersion());
        cases = snapshot.required("cases");
    }

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        var handler = new V2HttpHandler(router, catalog, "run1", TOKEN, "test-page", false);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> handler.handle(exchange, port));
        server.start();
        instance = privateFile(dir.resolve("cli.instance"), "port=" + port + "\nrunId=run1\ntoken=" + TOKEN + "\n");
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    void requestAndPlanIdsUseReadPathsWithoutWriteHeaders() throws Exception {
        respond("byRequest.inbound");
        JsonNode op = command(0, "byRequest", "--requestId", "in-req-1");
        assertThat(op.required("initiatedBy").asText()).isEqualTo("EXTERNAL_INBOUND");
        assertThat(op.required("state").asText()).isEqualTo("UNCONFIRMED");
        assertThat(requests.get(0).rawPath()).isEqualTo("/sim/v2/requests/in-req-1");
        assertThat(requests.get(0).headers()).doesNotContainKey("Idempotency-Key");
        respond("allocations.ok");
        command(0, "allocations", "--planId", "plan-7", "--conflictsOnly", "false");
        assertThat(requests.get(1).rawPath()).isEqualTo("/sim/v2/plans/plan-7/allocations");
        assertThat(requests.get(1).headers()).doesNotContainKey("X-DS-Plan");
    }

    @Test
    void inlinePasswordEvenWithEscapedKeyNeverReachesTheEndpoint() throws Exception {
        respond("createPeer.ok");
        for (String body : List.of(PEER, PEER.replace("password", "pass\\u0077ord"))) {
            JsonNode error = command(2, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer",
                    "--async", "--body", body);
            assertThat(error.required("message").asText()).contains("--body -");
        }
        assertThat(requests).isEmpty();
    }

    @Test
    void onlyPrivateRegularFilesAndStdinDeliverPasswordWithoutEcho() throws Exception {
        respond("createPeer.ok");
        Path file = privateFile(instance.resolveSibling("input"), PEER);
        stdin = PEER;
        for (String input : List.of("-", "@" + file)) {
            command(7, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", input);
        }
        Path link = Files.createSymbolicLink(instance.resolveSibling("link"), file);
        command(2, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", "@" + link);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        command(2, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", "@" + file);
        assertThat(requests).hasSize(2);
        for (var request : requests) {
            assertThat(MARKER.equals(request.body().required("password").asText())).isTrue();
            assertThat(request.requestId()).isEqualTo("req-createPeer");
            assertThat(request.normalizedPathAndQuery()).isEqualTo("/sim/v2/scenes/S1/peers");
        }
    }

    @Test
    void previewAndExecuteKeepWireBodyAndHeadersButRedactDiffAndEcho() throws Exception {
        stdin = "{\"config\":" + PEER + ",\"apply\":\"LATER\"}";
        ObjectNode preview = respond("configurePeer.plan");
        preview.withArray("changes").addObject().put("path", "/config/password").put("before", MARKER + "-old")
                .put("after", MARKER);
        preview.withArray("warnings").add("echo " + MARKER).add("instance " + TOKEN);
        JsonNode plan = command(0, "configurePeer", "--sceneId", "S1", "--peerId", "P1",
                "--requestId", "req-configurePeer", "--revision", "7", "--preview", "--body", "-");
        assertThat(plan.at("/changes/0/path").asText()).isEqualTo("/config/password");
        respond("configurePeer.ok");
        command(7, "configurePeer", "--sceneId", "S1", "--peerId", "P1", "--requestId", "req-configurePeer",
                "--revision", "7", "--execute", "--planId", plan.required("planId").asText(), "--async", "--body", "-");
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).isPreview()).isTrue();
        assertThat(requests.get(1).isExecute()).isTrue();
        assertThat(requests.get(1).planId()).isEqualTo("plan-configurePeer");
        for (var request : requests) {
            assertThat(request.ifMatchRevision()).isEqualTo(7L);
            assertThat(MARKER.equals(request.body().at("/config/password").asText())).isTrue();
            assertThat(request.method()).isEqualTo("PUT");
        }
    }

    @Test
    void readbackOmitsWriteOnlySecretsButKeepsAliasesAndReadiness() throws Exception {
        ObjectNode peer = respond("peer.pendingCredential");
        peer.withObject("/active").put("password", MARKER);
        peer.withObject("/saved").put("zlmSecret", MARKER);
        JsonNode result = command(0, "peer", "--sceneId", "S1", "--peerId", "P1");
        assertThat(result.at("/active/password").isMissingNode()).isTrue();
        assertThat(result.at("/active/passwordConfigured").booleanValue()).isTrue();
        assertThat(result.at("/saved/credentialReady").booleanValue()).isTrue();
        assertThat(result.at("/saved/credentialRef").asText()).isEqualTo("owner");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Authorization: Digest username=x, response=", "X-DS-Token: ", "Cookie: sid=",
            "rtsp://observer:pass@127.0.0.1/", "https://127.0.0.1/view?secret=", "https://local/?access_token=",
            "https://local/?%74oken=", "sip:user:pass@127.0.0.1;", "<wsse:Password>", "Bearer "})
    void evidenceProtectsCredentialsAndRetainsNonSensitiveDirection(String prefix) throws Exception {
        ObjectNode evidence = respond("evidence.ok");
        evidence.put("raw", "line\r\n" + prefix + MARKER + "\r\n");
        evidence.withArray("fields").addObject().put("key", "Proxy-Authorization").put("value", MARKER);
        evidence.withArray("fields").addObject().put("key", "/config/password").put("value", MARKER);
        JsonNode result = command(0, "evidence", "--sceneId", "S1", "--evidenceId", "E1");
        assertThat(result.at("/actor/id").asText()).isEqualTo("D7");
        assertThat(result.at("/recipient/id").asText()).isEqualTo("P1");
        assertThat(result.at("/fields/0/value").asText()).isEqualTo("0100000001");
    }

    @Test
    void localDiagnosticsNeverEchoUnknownArgumentsOrInvalidHeaderValues() throws Exception {
        command(2, "unknown-" + MARKER);
        command(2, "instance", MARKER);
        command(2, "instance", "--token=" + MARKER);
        command(2, "wait", "--for", "terminal", "--bad-" + MARKER, "abc");
        command(2, "instance", "--timeout", MARKER);
        command(2, "createPeer", "--sceneId", "S1", "--requestId", "id\n" + MARKER, "--body", "{}");
        command(2, "peers", "--sceneId", "S1", "--name", "https://localhost/?token=" + MARKER);
    }

    @Test
    void malformedDescriptorAndInvalidResponseFailClosed() throws Exception {
        respond("instance.ok").put("debug", TOKEN);
        command(0, "instance");
        router.registerRaw("instance", request -> V2Router.Response.binary(200, "application/json",
                ("[] " + MARKER).getBytes(UTF_8), null));
        command(3, "instance");
        Files.writeString(instance, "port=80@localhost\nrunId=run1\ntoken=" + TOKEN + "\n");
        command(3, "instance");
    }

    @Test
    void passwordDoesNotBreakUnrelatedOperationIdsOrReceiptFields() throws Exception {
        respond("createPeer.ok");
        stdin = PEER.replace(MARKER, "a");
        JsonNode result = command(7, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", "-");
        assertThat(result.path("operationId").asText()).isEqualTo("op-createPeer");
        assertThat(result.path("state").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    void evidenceAndRecordedParametersKeepProfileIdentityButProtectStructuredHeaders() throws Exception {
        ObjectNode e = respond("evidence.ok");
        e.withArray("fields").addObject().put("key", "/media/profileToken").put("value", "hall-main");
        e.putArray("headers").addObject().put("name", "Authorization").put("value", MARKER);
        JsonNode result = command(0, "evidence", "--sceneId", "S1", "--evidenceId", "E1");
        assertThat(result.at("/fields/1/value").asText()).isEqualTo("hall-main");
    }

    @Test
    void credentialBearingInputIsRejectedBeforeItCanReachNotesOrUrlHistory() throws Exception {
        respond("peers.ok");
        respond("noteManualStep.ok");
        command(2, "peers", "--sceneId", "S1", "--name", "https://localhost/?token=" + MARKER);
        String body = StrictJson.obj().put("viewId", "V1").put("intent", "VERIFY_RESULT")
                .put("note", "Authorization: Bearer " + MARKER).toString();
        command(2, "noteManualStep", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-noteManualStep",
                "--async", "--body", body);
        assertThat(requests).isEmpty();
    }

    @Test
    void replayedTerminalReceiptDoesNotClaimStillPendingOrRepeatAWrittenAction() throws Exception {
        respond("query.ok").put("state", "SUCCEEDED").put("replayed", true);
        JsonNode receipt = command(0, "query", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-query",
                "--body", "{\"type\":\"CATALOG\"}", "--async");
        assertThat(receipt.required("replayed").booleanValue()).isTrue();
        assertThat(receipt.required("operationId").asText()).isEqualTo("op-query");
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrongAction", "missingReceipt", "pollAction", "pollRequest"})
    void writesCannotSucceedFromADifferentActionRequestOrStatus(String kind) throws Exception {
        var receipt = respond("createPeer.ok");
        switch (kind) {
            case "wrongAction" -> receipt.put("action", "deletePeer").put("state", "SUCCEEDED");
            case "missingReceipt" -> router.registerRaw("createPeer", request -> {
                requests.add(request);
                return V2Router.Response.json(200, StrictJson.obj());
            });
            default -> respond("operation.ok")
                    .put("operationId", receipt.path("operationId").asText()).put("runId", receipt.path("runId").asText())
                    .put("state", "SUCCEEDED").put("action", kind.equals("pollAction") ? "deletePeer" : "createPeer")
                    .put("requestId", kind.equals("pollRequest") ? "req-other" : "req-createPeer");
        }
        stdin = PEER;
        if (kind.startsWith("poll")) {
            command(3, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--body", "-");
            assertThat(requests).hasSize(2);
        } else {
            command(3, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", "-");
            assertThat(requests).hasSize(1);
        }
    }

    @Test
    void mismatchedReceiptsAndWaitTargetsNeverLeadToAFalseSuccessOrPollingAnUnrelatedOperation() throws Exception {
        respond("query.ok").put("runId", "previous");
        respond("operation.ok");
        command(3, "query", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-query",
                "--body", "{\"type\":\"CATALOG\"}");
        assertThat(requests).hasSize(1);
        command(3, "wait", "--operationId", "op-query", "--for", "terminal");
        respond("byRequest.created");
        command(3, "byRequest", "--requestId", "req-query");
        command(2, "wait", "--operationId", "op-play", "--for", "terminal", "--sceneId", "S1", "--sessionId", "M1");
        assertThat(requests).hasSize(3);
    }

    @Test
    void dynamicPeerSelectionPreservesLeaseAndGenerationWithoutGuessingRoleOrChannel() throws Exception {
        respond("registrations.unresolved");
        JsonNode row = command(0, "registrations", "--sceneId", "S1", "--peerId", "P1",
                "--gbId", "34020000001320000007", "--bindingId", "B3").at("/items/0");
        assertThat(requests.get(0).rawPath()).isEqualTo("/sim/v2/scenes/S1/peers/P1/registrations");
        assertThat(requests.get(0).query("gbId")).isEqualTo("34020000001320000007");
        assertThat(requests.get(0).query("bindingId")).isEqualTo("B3");
        assertThat(row.required("origin").textValue()).isEqualTo("DYNAMIC_EXTERNAL");
        assertThat(row.has("resolvedRole")).isFalse();
        assertThat(row.required("authenticated").booleanValue()).isFalse();

        ObjectNode input = StrictJson.obj().put("viewId", "view-C3");
        ObjectNode pair = input.putObject("pair").put("protocol", "GB28181").put("managedRole", "GB_DEVICE")
                .put("leaseId", row.required("leaseId").asText());
        pair.set("initiator", row.required("target"));
        pair.putObject("responder").put("kind", "PEER").put("id", row.required("upperPeerId").asText()).put("sceneId", "S1");
        respond("openLab.ok");
        command(7, "openLab", "--sceneId", "S1", "--requestId", "req-openLab", "--async", "--body", input.toString());
        assertThat(requests.get(1).body().at("/pair")).isEqualTo(cases.at("/ds.v2.labView.C3/body/pair"));
        assertThat(requests.get(1).body().at("/pair/channelId").isMissingNode()).isTrue();

        ObjectNode save = StrictJson.obj().put("name", "camera").put("role", "GB_DEVICE").put("source", "EXTERNAL")
                .put("upperPeerId", "P1").put("gbId", row.required("deviceGbId").asText());
        ObjectNode ref = save.putObject("registrationRef");
        for (String key : List.of("runId", "upperGeneration", "leaseId", "target")) ref.set(key, row.required(key));
        respond("createPeer.ok");
        command(7, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer", "--async", "--body", save.toString());
        assertThat(requests.get(2).body().at("/registrationRef/upperGeneration").intValue()).isEqualTo(3);
        assertThat(requests.get(2).body().at("/registrationRef/target/id").textValue()).isEqualTo("temp3");
        respond("registrations.saved");
        JsonNode saved = command(0, "registrations", "--sceneId", "S1", "--peerId", "P1").at("/items/0");
        assertThat(saved.required("origin").textValue()).isEqualTo("EXTERNAL_PEER");
        assertThat(saved.required("leaseId")).isEqualTo(row.required("leaseId"));
        assertThat(saved.at("/catalogChannels/0/target/peerId").textValue()).isEqualTo("P7");
        assertThat(saved.at("/catalogChannels/0/target/channelId").textValue()).isEqualTo("hall");
        respond("openLab.staleLease");
        JsonNode failure = command(4, "openLab", "--sceneId", "S1", "--requestId", "req-openLab",
                "--body", input.toString());
        assertThat(failure.at("/error/code").textValue()).isEqualTo("EXPIRED");
        assertThat(failure.required("effect").textValue()).isEqualTo("NONE");
        assertThat(requests).hasSize(5);
    }

    @ParameterizedTest
    @CsvSource({"C4,GB28181,Lower,P1", "C6,GB28181,RemoteLower,P1", "C7b,ONVIF,Client,Camera"})
    void twoPeerDirectionsAreNeverReorderedOrReplacedByDemoDevice(String route, String protocol,
                                                                String initiator, String responder) throws Exception {
        respond("labView." + route);
        JsonNode view = command(0, "labView", "--sceneId", "S1", "--labId", "lab-" + route);
        ObjectNode body = StrictJson.obj().put("viewId", view.required("viewId").asText());
        body.set("pair", view.required("pair"));
        respond("openLab.ok");
        command(7, "openLab", "--sceneId", "S1", "--requestId", "req-openLab", "--body", body.toString(), "--async");
        JsonNode pair = requests.get(1).body().required("pair");
        assertThat(pair.required("protocol").textValue()).isEqualTo(protocol);
        assertThat(pair.at("/initiator/kind").textValue()).isEqualTo("PEER");
        assertThat(pair.at("/responder/kind").textValue()).isEqualTo("PEER");
        assertThat(pair.at("/initiator/id").textValue()).isEqualTo(initiator);
        assertThat(pair.at("/responder/id").textValue()).isEqualTo(responder);
        if ("ONVIF".equals(protocol)) {
            assertThat(pair.required("profileToken").textValue()).isEqualTo("hall-main");
            assertThat(pair.required("channelId").textValue()).isEqualTo("video");
        }
    }

    @Test
    void exactCapabilityFiltersReachServerWithoutLocalAvailabilityInference() throws Exception {
        respond("capabilities.unverified");
        JsonNode item = command(0, "capabilities", "--sceneId", "S1", "--protocol", "GB28181", "--version", "2011",
                "--role", "GB_UPPER", "--source", "LOCAL", "--action", "play", "--labId", "L3", "--peerId", "P1",
                "--managedPeerId", "P7", "--channelId", "hall", "--leaseId", "lease3", "--sipTransport", "UDP",
                "--mediaTransport", "TCP_ACTIVE", "--mediaEngine", "ZLM").at("/items/0");
        assertThat(requests.get(0).queryParams()).containsEntry("sceneId", "S1").containsEntry("role", "GB_UPPER")
                .containsEntry("managedPeerId", "P7").containsEntry("peerId", "P1").containsEntry("source", "LOCAL")
                .containsEntry("channelId", "hall").containsEntry("leaseId", "lease3").containsEntry("labId", "L3")
                .containsEntry("protocol", "GB28181").containsEntry("sipTransport", "UDP")
                .containsEntry("mediaTransport", "TCP_ACTIVE").containsEntry("mediaEngine", "ZLM")
                .containsEntry("action", "play").containsEntry("version", "2011");
        assertThat(item.required("available").booleanValue()).isFalse();
        assertThat(item.required("reason").textValue()).isNotBlank();
        assertThat(item.required("prerequisites")).isNotEmpty();
        command(0, "capabilities", "--sceneId", "S1", "--protocol", "ONVIF", "--role", "ONVIF_CLIENT",
                "--managedPeerId", "Camera", "--peerId", "Client", "--profile", "M", "--profileToken", "hall-main");
        assertThat(requests.get(1).queryParams()).containsEntry("profile", "M").containsEntry("profileToken", "hall-main")
                .containsEntry("role", "ONVIF_CLIENT").containsEntry("protocol", "ONVIF");
    }

    @Test
    void partialCatalogIsDistinctFromConfirmedEmptyAndExternalControlRejection() throws Exception {
        respond("queryResult.missingBatch");
        JsonNode partial = command(0, "queryResult", "--sceneId", "S1", "--labId", "L3",
                "--operationId", "op-partial", "--limit", "1");
        assertThat(requests.get(0).rawPath()).isEqualTo("/sim/v2/scenes/S1/labs/L3/queries/op-partial");
        assertThat(partial.required("complete").booleanValue()).isFalse();
        assertThat(partial.at("/entries/0/target/peerId").textValue()).isEqualTo("P7");
        assertThat(partial.at("/entries/0/sharedCode").textValue()).isEqualTo("34020000001310000007");
        assertThat(partial.at("/issue/code").textValue()).isEqualTo("TIMEOUT");
        assertThat(partial.required("upperGeneration").intValue()).isEqualTo(3);
        respond("queryResult.confirmedEmpty");
        JsonNode empty = command(0, "queryResult", "--sceneId", "S1", "--labId", "L3", "--operationId", "op-zero");
        assertThat(empty.required("complete").booleanValue()).isTrue();
        assertThat(empty.required("entries")).isEmpty();
        assertThat(empty.required("leaseId").asText()).isEqualTo("lease3");
        respond("query.externalControl");
        JsonNode denied = command(2, "query", "--sceneId", "S1", "--labId", "L2", "--requestId", "req-query",
                "--body", "{\"type\":\"CATALOG\"}");
        assertThat(denied.at("/error/code").textValue()).isEqualTo("ROLE_MISMATCH");
        assertThat(denied.required("effect").textValue()).isEqualTo("NONE");
        assertThat(requests).hasSize(3);
    }

    @ParameterizedTest
    @CsvSource({"role,ROLE_MISMATCH,2", "denied,NOT_SHARED,4", "noChannel,PRECONDITION,2", "oldRun,INSTANCE_MISMATCH,3"})
    void rejectedCommandsPreserveServerIssueAndDoNotRetry(String scenario, String code, int exit) throws Exception {
        respond("play." + scenario).withObject("/error").put("message", "Proxy-Authorization: Basic " + MARKER);
        JsonNode denied = command(exit, "play", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-play",
                "--body", "{\"media\":{\"type\":\"LIVE\"}}");
        assertThat(denied.at("/error/code").textValue()).isEqualTo(code);
        assertThat(denied.required("effect").textValue()).isEqualTo("NONE");
        assertThat(requests).hasSize(1);
    }

    @Test
    void invalidReceiptCannotTurnIntoAnOperationUrl() throws Exception {
        respond("query.ok").put("operationId", "https://localhost/?token=" + MARKER);
        command(3, "query", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-query",
                "--body", "{\"type\":\"CATALOG\"}", "--async");
        assertThat(requests).hasSize(1);
    }

    @Test
    void jsonFromPreviewContentIsNeverWrittenAsMedia() throws Exception {
        router.registerRaw("previewContent", request -> V2Router.Response.ok(StrictJson.obj().put("password", MARKER)));
        Path output = instance.resolveSibling("preview.mp4");
        command(3, "previewContent", "--sceneId", "S1", "--previewId", "V7", "--viewId", "v1", "--output", output.toString());
        assertThat(output).doesNotExist();
    }

    @Test
    void caseFiltersAndCursorReachTimelineAndEvidenceByExactId() throws Exception {
        respond("timeline.onvif");
        JsonNode page = command(0, "timeline", "--sceneId", "S1", "--peerId", "P3", "--operationId", "op-info",
                "--after", "81", "--limit", "2", "--includeHeartbeat", "false");
        assertThat(requests.get(0).queryParams()).containsEntry("after", "81").containsEntry("peerId", "P3")
                .containsEntry("includeHeartbeat", "false").containsEntry("operationId", "op-info");
        assertThat(page.at("/items/0/actor/id").textValue()).isEqualTo("P3");
        assertThat(page.at("/items/1/relatedId").textValue()).isEqualTo("SOAP1");
        respond("evidence.onvif");
        command(0, "evidence", "--sceneId", "S1", "--evidenceId", page.at("/items/0/evidenceId").asText());
        assertThat(requests.get(1).rawPath()).isEqualTo("/sim/v2/scenes/S1/events/SOAP1");
        command(0, "timeline", "--sceneId", "S1", "--peerId", "P3", "--operationId", "op-info",
                "--after", page.required("nextAfter").asText(), "--limit", "2", "--includeHeartbeat", "false");
        assertThat(requests.get(2).query("after")).isEqualTo("83");
    }

    @Test
    void timeoutAndUnconfirmedWaitPreserveObservationRatherThanClaimingSuccess() throws Exception {
        respond("operation.timeout");
        JsonNode timedOut = command(5, "wait", "--operationId", "op-play", "--for", "terminal");
        assertThat(timedOut.at("/issue/code").textValue()).isEqualTo("TIMEOUT");
        respond("operation.inbound");
        JsonNode inbound = command(5, "wait", "--operationId", "op-in-1", "--for", "terminal");
        assertThat(inbound.required("initiatedBy").textValue()).isEqualTo("EXTERNAL_INBOUND");
        assertThat(inbound.required("effect").textValue()).isEqualTo("APPLIED");
        assertThat(inbound.required("state").textValue()).isEqualTo("UNCONFIRMED");
        assertThat(requests).hasSize(2);
    }

    @Test
    void passwordEqualToASchemaKeyCannotEraseReceiptState() throws Exception {
        respond("createPeer.ok");
        stdin = PEER.replace(MARKER, "state");
        JsonNode receipt = command(7, "createPeer", "--sceneId", "S1", "--requestId", "req-createPeer",
                "--async", "--body", "-");
        assertThat(receipt.path("state").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    void encodedUrlAndCaseInsensitiveHeaderValuesAreNotPrintedInReadErrors() throws Exception {
        ObjectNode issue = respond("query.externalControl").withObject("/error");
        issue.put("message", "https%3A%2F%2Fobserver%3A" + MARKER + "%40127.0.0.1%2Fview");
        issue.put("next", "pRoXy-aUtHoRiZaTiOn: " + MARKER);
        JsonNode denied = command(2, "query", "--sceneId", "S1", "--labId", "L1", "--requestId", "req-query",
                "--body", "{\"type\":\"CATALOG\"}");
        assertThat(denied.at("/error/code").textValue()).isEqualTo("ROLE_MISMATCH");
    }

    private ObjectNode respond(String example) {
        JsonNode fixture = cases.required("ds.v2." + example);
        ObjectNode body = (ObjectNode) fixture.required("body").deepCopy();
        router.registerRaw(fixture.required("action").asText(), request -> {
            requests.add(request);
            return V2Router.Response.json(fixture.required("status").intValue(), body);
        });
        return body;
    }

    private Path privateFile(Path file, String content) throws Exception {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.writeString(file, content);
    }

    private JsonNode command(int expectedExit, String action, String... options) throws Exception {
        var args = new ArrayList<>(List.of(action, "--instance", instance.toString(), "--json"));
        args.addAll(List.of(options));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int exit = V2Cli.execute(args.toArray(String[]::new), new PrintStream(out, true, UTF_8),
                new PrintStream(err, true, UTF_8), new ByteArrayInputStream(stdin.getBytes(UTF_8)));
        String output = out.toString(UTF_8) + err.toString(UTF_8);
        assertThat(output.contains(MARKER) || output.contains(TOKEN)).as("%s leaked credentials", action.equals("instance")
                ? "instance" : "CLI").isFalse();
        assertThat(exit).as("CLI exit code").isEqualTo(expectedExit);
        return StrictJson.MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(out.toByteArray());
    }
}
