package io.github.lunasaw.devicesimulator.v2.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OperationEngineTest {

    @Test
    void enforcesIdempotencyReplayMismatchAnd4xxNonConsumption(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        try (OperationEngine engine = new OperationEngine(store, "inst-1", "run-1")) {
            AtomicInteger executions = new AtomicInteger();

            // 1. Pre-202 validation failure does NOT consume key
            assertThatThrownBy(() -> engine.submit("req-1", "fp-bad", "createScene", List.of(),
                    () -> { throw V2Exception.invalidInput("bad", "/name"); },
                    h -> OperationEngine.Outcome.succeeded("SAVED", List.of())))
                    .isInstanceOf(V2Exception.class);

            // 2. Same key succeeds after fixing input
            ObjectNode receipt1 = engine.submit("req-1", "fp-good", "createScene",
                    List.of(StrictJson.obj().put("kind", "SCENE").put("id", "S1")),
                    () -> {},
                    h -> {
                        executions.incrementAndGet();
                        ObjectNode r = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                        r.set("target", StrictJson.obj().put("kind", "SCENE").put("id", "S1"));
                        return OperationEngine.Outcome.succeeded("SAVED", List.of(r));
                    });
            assertThat(receipt1.path("replayed").asBoolean()).isFalse();
            String opId = receipt1.path("operationId").asText();

            // Wait for completion
            ObjectNode done = engine.awaitTerminal(opId, 5000);
            assertThat(done.path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(executions.get()).isEqualTo(1);

            // 3. Replay with identical fingerprint returns same operationId & replayed=true
            ObjectNode replay = engine.submit("req-1", "fp-good", "createScene", List.of(),
                    () -> {}, h -> { executions.incrementAndGet(); return OperationEngine.Outcome.succeeded("SAVED", List.of()); });
            assertThat(replay.path("operationId").asText()).isEqualTo(opId);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            assertThat(executions.get()).isEqualTo(1);

            // 4. Same key with different fingerprint -> 409 IDEMPOTENCY_CONFLICT
            assertThatThrownBy(() -> engine.submit("req-1", "fp-other", "createScene", List.of(),
                    () -> {}, h -> OperationEngine.Outcome.succeeded("SAVED", List.of())))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "IDEMPOTENCY_CONFLICT");

            // 5. Reusing an EXECUTE key for PREVIEW -> 409 IDEMPOTENCY_CONFLICT
            assertThatThrownBy(() -> engine.assertNotConsumedForPreview("req-1"))
                    .isInstanceOf(V2Exception.class)
                    .extracting("httpStatus", "code").containsExactly(409, "IDEMPOTENCY_CONFLICT");

            // 6. byRequest recovers original operation
            assertThat(engine.getByRequest("req-1").path("operationId").asText()).isEqualTo(opId);
        }
    }

    @Test
    void convergesPendingOperationsToInterruptedOnRestart(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch block = new CountDownLatch(1);
        String opId;
        OperationEngine first = new OperationEngine(store, "inst-1", "run-1");
        ObjectNode receipt = first.submit("req-crash", "fp-crash", "play", List.of(), () -> {}, h -> {
            started.countDown();
            try { block.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return OperationEngine.Outcome.succeeded("APPLIED", List.of());
        });
        opId = receipt.path("operationId").asText();
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        // Simulate abrupt crash without letting task finish
        first.closeNowForCrashTest();

        // Review Focus #1: Restart with new runId converges pending op to UNCONFIRMED + INTERRUPTED
        try (OperationEngine restarted = new OperationEngine(store, "inst-1", "run-2")) {
            ObjectNode recovered = restarted.getByRequest("req-crash");
            assertThat(recovered.path("operationId").asText()).isEqualTo(opId);
            assertThat(recovered.path("state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(recovered.path("issue").path("code").asText()).isEqualTo("INTERRUPTED");

            // Replaying same key+fingerprint after restart returns original opId, never re-executes
            AtomicInteger rerun = new AtomicInteger();
            ObjectNode replay = restarted.submit("req-crash", "fp-crash", "play", List.of(), () -> {},
                    h -> { rerun.incrementAndGet(); return OperationEngine.Outcome.succeeded("APPLIED", List.of()); });
            assertThat(replay.path("operationId").asText()).isEqualTo(opId);
            assertThat(replay.path("replayed").asBoolean()).isTrue();
            assertThat(rerun.get()).isZero();
        }
    }

    @Test
    void revisionGuardReturns412WithSanitizedDiff() {
        ObjectNode oldObj = StrictJson.obj().put("name", "Old").put("port", 5060);
        ObjectNode curObj = StrictJson.obj().put("name", "New").put("port", 5060);
        assertThatThrownBy(() -> RevisionGuard.requireMatch(7L, 8L, () -> RevisionGuard.diff(oldObj, curObj)))
                .isInstanceOf(V2Exception.class)
                .satisfies(ex -> {
                    V2Exception v2 = (V2Exception) ex;
                    assertThat(v2.httpStatus).isEqualTo(412);
                    assertThat(v2.code).isEqualTo("STALE_REVISION");
                    assertThat(v2.currentRevision).isEqualTo(8L);
                    assertThat(v2.changes).hasSize(1);
                    assertThat(v2.changes.get(0).path("path").asText()).isEqualTo("/name");
                });
    }
}
