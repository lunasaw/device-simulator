package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.lab.TimelineService;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PrivateOutputTest {
    private static final String MARK = "synthetic-private";
    private static final String URL = "rtsp://user:" + MARK + "@example.test/media?SeCrEt=" + MARK + "&stream=main";

    @Test
    void httpResponseNeverMutatesInputOrRemovesBusinessTokens() throws Exception {
        ObjectNode input = StrictJson.obj();
        var cfg = input.putArray("items").addObject().putObject("saved");
        cfg.put("password", MARK).put("clearPassword", true).put("passwordConfigured", true)
                .put("credentialReady", true).put("credentialRef", "lab").put("profileToken", "main")
                .put("token", "preset-1").put("sessionId", "S1").put("uri", URL)
                .put("externalViewUrl", "https://example.test/panel?tab=1").put("X-DS-Token", MARK);
        var response = StrictJson.MAPPER.readTree(V2Router.Response.ok(input).body()).at("/items/0/saved");
        assertThat(response.toString()).doesNotContain(MARK, "user:", "clearPassword", "\"password\"");
        assertThat(response.path("uri").asText()).contains("example.test/media", "stream=main");
        assertThat(response.path("externalViewUrl").asText()).isEqualTo("https://example.test/panel?tab=1");
        for (String key : List.of("credentialRef", "credentialReady", "passwordConfigured", "token", "profileToken", "sessionId")) {
            assertThat(response.get(key)).as(key).isEqualTo(cfg.get(key));
        }
        assertThat(cfg.path("password").asText()).isEqualTo(MARK);
        assertThat(cfg.path("uri").asText()).isEqualTo(URL);
    }

    @Test
    void approvedMockResponsesSurviveTheActualJsonWriter() throws Exception {
        var cases = StrictJson.MAPPER.readTree(Path.of("docs/contracts/product-v1/mock.json").toFile()).required("cases");
        assertThat(cases.size()).isEqualTo(404);
        for (var item : cases.properties()) {
            var body = item.getValue().required("body");
            assertThat(StrictJson.MAPPER.readTree(V2Router.Response.ok(body).body()).equals(body))
                    .as(item.getKey()).isTrue();
        }
    }

    @Test
    void replacementsAndWholeAddedArraysAreSafeBeforeDiffTruncation() {
        var existing = StrictJson.obj().put("Password", MARK).put("passwordConfigured", false);
        var candidate = existing.deepCopy().put("Password", MARK + "-2").put("passwordConfigured", true)
                .put("profileToken", "profile-2").put("credentialRef", "lab-alias");
        candidate.putArray("sources").addObject().put("nestedSecret", MARK + "x".repeat(300)).put("channel", "C1");
        var changes = RevisionGuard.diff(existing, candidate);
        assertThat(changes.toString()).doesNotContain(MARK).contains("lab-alias", "profile-2", "C1");
        assertThat(changes.at("/0/before").asText()).isEqualTo("***");
        assertThat(changes.at("/0/after").asText()).isEqualTo("***");
        assertThat(changes.at("/1/after").asText()).isEqualTo("true");
    }

    @Test
    void errorAndIssueHidePrivateDiffAndDiagnosticTextWhileKeepingPointers() {
        var changes = StrictJson.arr();
        changes.addObject().put("path", "/config/password").put("before", MARK).put("after", MARK);
        var ex = V2Exception.staleRevision("rejected " + URL, 7, changes);
        for (var doc : List.of(ex.toIssueNode(), ex.toErrorBody("run", "key", StrictJson.nowUtc()))) {
            assertThat(doc.toString()).contains("/config/password", "STALE_REVISION").doesNotContain(MARK);
        }
    }

    @Test
    void previewAndAllocationsAreSafeButPasswordStillBindsBothDigests(@TempDir Path dir) throws Exception {
        var body = StrictJson.obj().put("password", MARK);
        var request = new V2Router.RequestContext(null, "PUT", "/peer", "/peer", Map.of(), Map.of(), Map.of(),
                body, "run", "key", "\"1\"", "EXECUTE", "plan", true);
        var plans = new PlanEngine("run");
        var changes = StrictJson.arr();
        changes.addObject().put("path", "/config/password").put("after", MARK);
        var plan = plans.create("configurePeer", M1Routes.bodyFp(request), "impact", true, false, false,
                List.of(), List.of(), changes, List.of(), List.of("zlm.secret=" + MARK), List.of(body), List.of(),
                "IMMEDIATE", false, null);
        String id = plan.required("planId").asText();
        plans.verify(id, "configurePeer", M1Routes.bodyFp(request), "impact", true);
        assertThat(body.path("password").asText()).isEqualTo(MARK);
        try (var ops = new OperationEngine(new V2FileStore(dir), "instance", "run")) {
            var receipt = ops.submit("key", request.requestFingerprint(), "configurePeer", List.of(), null,
                    handle -> OperationEngine.Outcome.succeeded("APPLIED", List.of()));
            ops.awaitTerminal(receipt.required("operationId").asText(), 3000);
            body.put("password", MARK + "-different");
            assertThat(assertThrows(V2Exception.class, () -> plans.verify(id, "configurePeer",
                    M1Routes.bodyFp(request), "impact", true)).code).isEqualTo("STALE_PLAN");
            assertThat(assertThrows(V2Exception.class, () -> ops.submit("key", request.requestFingerprint(),
                    "configurePeer", List.of(), null, null)).code).isEqualTo("IDEMPOTENCY_CONFLICT");
        }
        assertThat(plan.toString()).doesNotContain(MARK);
        assertThat(plans.listAllocations(id, new CursorCodec(), "f", 10, null).toString()).doesNotContain(MARK);
    }

    @Test
    void noLeakBetweenAcceptanceAndCompletionOrOnReload(@TempDir Path dir) throws Exception {
        var store = new V2FileStore(dir);
        var ledger = store.resolve("ledger", "idempotency.json");
        var target = StrictJson.obj().put("id", "P1").put("password", MARK);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var ops = new OperationEngine(store, "instance", "run")) {
            var receipt = ops.submit("key", "fp", "configurePeer", List.of(target), null, handle -> {
                handle.updateNamedId("zlmSecret", MARK);
                started.countDown();
                try {
                    finish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return OperationEngine.Outcome.of("FAILED", "NONE", List.of(target), List.of(target),
                        StrictJson.obj().put("message", URL), target, Map.of("apiKey", MARK, "peerId", "P1"));
            });
            String id = receipt.required("operationId").asText();
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(ops.getOperation(id).toString()).contains("RUNNING").doesNotContain(MARK);
                assertThat(Files.readString(ledger)).doesNotContain(MARK);
            } finally {
                finish.countDown();
            }
            assertThat(ops.awaitTerminal(id, 3000).toString()).contains("FAILED", "P1").doesNotContain(MARK);
            assertThat(Files.readString(ledger)).doesNotContain(MARK);
            assertThat(target.required("password").asText()).isEqualTo(MARK);
        }
        var old = store.readObject(ledger);
        old.withObject("/entries/0/operation").put("secret", MARK);
        store.writeAtomic(ledger, old);
        try (var reloaded = new OperationEngine(store, "instance", "new-run")) {
            assertThat(reloaded.getByRequest("key").toString()).doesNotContain(MARK);
            assertThat(Files.readString(ledger)).doesNotContain(MARK);
        }
    }

    @Test
    void unstructuredExceptionDoesNotExposeTheRejectedValue(@TempDir Path dir) throws Exception {
        var store = new V2FileStore(dir);
        try (var ops = new OperationEngine(store, "instance", "run")) {
            var receipt = ops.submit("key", "fp", "configurePeer", List.of(), null, handle -> {
                throw new IllegalArgumentException("invalid value " + MARK);
            });
            var outcome = ops.awaitTerminal(receipt.required("operationId").asText(), 3000);
            assertThat(outcome.toString()).contains("FAILED", "INTERNAL").doesNotContain(MARK);
            assertThat(Files.readString(store.resolve("ledger", "idempotency.json"))).doesNotContain(MARK);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Proxy-Authorization: Digest username=\"synthetic-private\";\r\n response=\"synthetic-private\"",
            "WWW-Authenticate: Digest realm=\"lab\", nonce=\"synthetic-private\"",
            "Proxy-Authenticate: Digest nonce=\"synthetic-private\"",
            "Authentication-Info: nextnonce=\"synthetic-private\"",
            "sips:reader:synthetic-private@host;transport=tcp",
            "https://synthetic-private@example.test/live?%73ecret=synthetic-private&stream=1",
            "v2.zlm.secret=synthetic-private ws://reader:synthetic-private@host/a?access_token=synthetic-private",
            "CaSe {\"password\":\"part\\\"synthetic-private\"}",
            "<wsse:Password Type=\"txt\">synthetic-private</wsse:Password>"
    })
    void protocolTextIsSafeBeforeLogTruncation(String raw) {
        var log = new LogRingBuffer(20);
        var result = log.append("WARN", "deviceId=D1 " + raw + "\r\nCSeq: 10", null, null, null);
        assertThat(result.path("message").asText()).contains("deviceId=D1", "CSeq: 10").doesNotContain(MARK);
        assertThat(log.query(null, null, null, null, null, null, null, null).toString()).doesNotContain(MARK);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Authorization = Digest username=\"lab\", response=\"synthetic-private\"",
            "https://example.test/live?token=\"synthetic-private\"&stream=main",
            "https://example.test/live?auth_key=synthetic-private&stream=main",
            "sip response {\"credentials\":[{\"value\":\"synthetic-private\"}]}",
            "zlm.secretKey=synthetic-private",
            "X-DS-Token=synthetic-private",
            "https://example.test/live?secret=abc,synthetic-private&stream=main",
            "password=prefix&synthetic-private"
    })
    void freeTextHandlesAlternateCredentialEncodings(String line) {
        String safe = LogRingBuffer.redact(line);
        assertThat(safe).doesNotContain(MARK);
        assertThat(LogRingBuffer.redact(safe)).isEqualTo(safe);
    }

    @Test
    void protectsHeaderAndQueryValuesButPreservesProfileAndSessionIdentity() throws Exception {
        ObjectNode doc = StrictJson.obj().put("token", "token:preset").put("profileToken", "token:profile")
                .put("sessionId", "sessionId:123").put("credentialRef", "credential:lab");
        doc.putObject("headers").put("token", MARK);
        doc.putArray("parameters").addObject().put("key", "/token").put("location", "QUERY").put("value", MARK);
        var result = StrictJson.MAPPER.readTree(V2Router.Response.ok(doc).body());
        assertThat(result.toString()).doesNotContain(MARK).contains("token:preset", "token:profile", "sessionId:123", "credential:lab");
    }

    @Test
    void timelineAndCaptureDoNotTrustRawOrKeyValueFields(@TempDir Path dir) {
        var store = new V2FileStore(dir);
        var runtime = new InstanceRuntime(store, "run", new Properties());
        var plans = new PlanEngine("run");
        var scenes = new SceneService(store, runtime, plans, new SettingsService(store, runtime, plans, null),
                new StagedFileStore(store));
        var timeline = new TimelineService("run", scenes);
        var actor = StrictJson.obj().put("id", "P1").put("password", MARK);
        var fields = List.of(StrictJson.obj().put("key", "/config/password").put("value", MARK),
                StrictJson.obj().put("key", "Proxy-Authorization").put("value", MARK),
                StrictJson.obj().put("key", "profileToken").put("value", "main"));
        var id = timeline.append("S1", actor, StrictJson.obj().put("id", "P2"), "LOCAL", "GB28181",
                "REGISTER", "SIGNAL", "op", "lab", null, null, null, null, "call", URL, 3, fields);
        assertThat(timeline.getEvidence("S1", id).toString()).contains("main", "REGISTER").doesNotContain(MARK);
        assertThat(timeline.evidenceForOperationIds("S1", List.of("op")).toString()).doesNotContain(MARK);
        assertThat(timeline.query("S1", 0, 10, "lab", null, null, null, true, 0).toString()).doesNotContain(MARK);
        assertThat(fields.get(0).path("value").asText()).isEqualTo(MARK);
    }
}
