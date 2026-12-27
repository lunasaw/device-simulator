package io.github.lunasaw.devicesimulator.v2.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** Persisted idempotency ledger + async operation executor with crash-restart INTERRUPTED convergence. */
public final class OperationEngine implements AutoCloseable {
    public record Outcome(
            String state,
            String effect,
            List<ObjectNode> results,
            List<ObjectNode> stages,
            ObjectNode issue,
            ObjectNode cleanup,
            Map<String, String> namedIds
    ) {
        public static Outcome succeeded(String effect, List<ObjectNode> results) {
            return new Outcome("SUCCEEDED", effect, results, List.of(), null, null, Map.of());
        }
        public static Outcome succeeded(String effect, List<ObjectNode> results, Map<String, String> namedIds) {
            return new Outcome("SUCCEEDED", effect, results, List.of(), null, null, namedIds);
        }
        public static Outcome of(String state, String effect, List<ObjectNode> results, List<ObjectNode> stages,
                                 ObjectNode issue, ObjectNode cleanup, Map<String, String> namedIds) {
            return new Outcome(state, effect, results == null ? List.of() : results,
                    stages == null ? List.of() : stages, issue, cleanup,
                    namedIds == null ? Map.of() : namedIds);
        }
    }

    public static final class OpHandle {
        private final String operationId;
        private final OperationEngine owner;
        OpHandle(String operationId, OperationEngine owner) {
            this.operationId = operationId;
            this.owner = owner;
        }
        public String operationId() { return operationId; }
        public void updateNamedId(String key, String value) { owner.updateNamedId(operationId, key, value); }
    }

    private static final class LedgerEntry {
        final String requestId;
        final String fingerprint;
        final String operationId;
        ObjectNode operation;
        final CountDownLatch terminal = new CountDownLatch(1);
        LedgerEntry(String requestId, String fingerprint, String operationId, ObjectNode operation) {
            this.requestId = requestId;
            this.fingerprint = fingerprint;
            this.operationId = operationId;
            this.operation = operation;
        }
    }

    private final V2FileStore store;
    private final Path ledgerFile;
    private final String instanceId;
    private final String runId;
    private final AtomicLong seq = new AtomicLong();
    private volatile boolean closed;
    private final Map<String, LedgerEntry> byRequest = new ConcurrentHashMap<>();
    private final Map<String, LedgerEntry> byOpId = new ConcurrentHashMap<>();
    private final Object ledgerLock = new Object();
    private final ThreadLocal<List<Runnable>> completion = new ThreadLocal<>();

    /** Run cleanup outside service monitors and before a worker publishes its terminal receipt. */
    public void afterWork(Runnable cleanup) {
        List<Runnable> pending = completion.get();
        if (pending != null) pending.add(cleanup);
        else if (!workers.isShutdown()) workers.execute(cleanup);
    }

    private Outcome runWithCleanup(OpHandle handle, Function<OpHandle, Outcome> work) {
        var pending = new ArrayList<Runnable>();
        completion.set(pending);
        try {
            return work.apply(handle);
        } finally {
            completion.remove();
            for (var cleanup : pending) cleanup.run();
        }
    }
    private final ExecutorService workers = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "ds2-op-worker");
        t.setDaemon(true);
        return t;
    });

    public OperationEngine(V2FileStore store, String instanceId, String runId) {
        this.store = store;
        this.ledgerFile = store.resolve("ledger", "idempotency.json");
        this.instanceId = instanceId;
        this.runId = runId;
        loadAndConverge();
    }

    private void loadAndConverge() {
        ObjectNode persisted = store.readObject(ledgerFile);
        if (persisted == null) return;
        boolean changed = false;
        long maxSeq = 0;
        for (JsonNode item : persisted.path("entries")) {
            String reqId = item.path("requestId").asText();
            String fp = item.path("fingerprint").asText();
            String opId = item.path("operationId").asText();
            ObjectNode op = Redaction.clean((ObjectNode) item.path("operation"));
            if (!op.equals(item.path("operation"))) changed = true;
            String state = op.path("state").asText();
            if ("ACCEPTED".equals(state) || "RUNNING".equals(state)) {
                op.put("state", "UNCONFIRMED");
                if ("NONE".equals(op.path("effect").asText("NONE"))) op.put("effect", "UNKNOWN");
                op.put("finishedAt", StrictJson.nowUtc());
                op.set("issue", V2Exception.of(200, "INTERRUPTED", "进程重启，原进行中操作已中断，未自动重发",
                        "APPLY", false, "检查目标对象实际状态后再决定是否换键重发").toIssueNode());
                changed = true;
            }
            LedgerEntry entry = new LedgerEntry(reqId, fp, opId, op);
            entry.terminal.countDown();
            byRequest.put(reqId, entry);
            byOpId.put(opId, entry);
            if (opId.startsWith("op-in-")) {
                try {
                    maxSeq = Math.max(maxSeq, Long.parseLong(opId.substring(6)));
                } catch (NumberFormatException ignored) {}
            } else if (opId.startsWith("op-")) {
                try {
                    maxSeq = Math.max(maxSeq, Long.parseLong(opId.substring(3)));
                } catch (NumberFormatException ignored) {}
            }
        }
        seq.set(maxSeq);
        if (changed) persistLocked();
    }

    public void assertNotConsumedForPreview(String requestId) {
        if (requestId == null || requestId.isEmpty()) return;
        LedgerEntry existing = byRequest.get(requestId);
        if (existing != null) {
            throw V2Exception.idempotencyConflict("该 Idempotency-Key 已被 EXECUTE 占用，不能用于 PREVIEW", existing.operationId);
        }
    }

    /**
     * Records a system-generated inbound protocol operation (e.g. external SIP INVITE) with a distinct
     * internal requestId so it is retrievable via operation/byRequest without colliding with HTTP Idempotency-Key.
     */
    public ObjectNode recordInboundOperation(String action, String initiatedBy, String mediaEngine,
                                             String state, String effect, List<ObjectNode> targets,
                                             List<ObjectNode> stages, List<ObjectNode> results,
                                             ObjectNode issue, ObjectNode cleanup, Map<String, String> namedIds) {
        synchronized (ledgerLock) {
            long n = seq.incrementAndGet();
            String opId = "op-in-" + n;
            String reqId = "in-req-" + n;
            while (byRequest.containsKey(reqId)) {
                reqId = "in-req-" + seq.incrementAndGet();
            }
            String now = StrictJson.nowUtc();
            ObjectNode op = StrictJson.obj()
                    .put("runId", runId)
                    .put("operationId", opId)
                    .put("requestId", reqId)
                    .put("action", action)
                    .put("state", state)
                    .put("effect", effect)
                    .put("acceptedAt", now);
            if (initiatedBy != null && !initiatedBy.isBlank()) op.put("initiatedBy", initiatedBy);
            if (mediaEngine != null && !mediaEngine.isBlank()) op.put("mediaEngine", mediaEngine);
            if (!"ACCEPTED".equals(state) && !"RUNNING".equals(state)) {
                op.put("finishedAt", now);
            }
            ArrayNode targetArr = op.putArray("targets");
            if (targets != null) for (ObjectNode t : targets) targetArr.add(Redaction.clean(t));
            ArrayNode stageArr = op.putArray("stages");
            if (stages != null) for (ObjectNode s : stages) stageArr.add(Redaction.clean(s));
            ArrayNode resultArr = op.putArray("results");
            if (results != null) for (ObjectNode r : results) resultArr.add(Redaction.clean(r));
            if (issue != null) op.set("issue", Redaction.clean(issue));
            if (cleanup != null) op.set("cleanup", Redaction.clean(cleanup));
            if (namedIds != null) {
                for (var kv : namedIds.entrySet()) {
                    if (kv.getValue() != null) op.put(kv.getKey(), kv.getValue());
                }
            }
            op = Redaction.clean(op);
            LedgerEntry entry = new LedgerEntry(reqId, "inbound:" + opId, opId, op);
            if (!"ACCEPTED".equals(state) && !"RUNNING".equals(state)) {
                entry.terminal.countDown();
            }
            byRequest.put(reqId, entry);
            byOpId.put(opId, entry);
            persistLocked();
            return op.deepCopy();
        }
    }

    /** Updates an existing inbound operation as dialog state, sender evidence, or cleanup progresses. */
    public ObjectNode updateInboundOperation(String operationId, String state, String effect,
                                             List<ObjectNode> stages, List<ObjectNode> results,
                                             ObjectNode issue, boolean clearIssue, ObjectNode cleanup,
                                             Map<String, String> namedIds) {
        LedgerEntry entry = byOpId.get(operationId);
        if (entry == null) return null;
        synchronized (ledgerLock) {
            ObjectNode op = entry.operation.deepCopy();
            if (state != null) op.put("state", state);
            if (effect != null) op.put("effect", effect);
            if (stages != null) {
                ArrayNode sArr = op.putArray("stages");
                for (ObjectNode s : stages) sArr.add(Redaction.clean(s));
            }
            if (results != null) {
                ArrayNode rArr = op.putArray("results");
                for (ObjectNode r : results) rArr.add(Redaction.clean(r));
            }
            if (clearIssue) op.remove("issue");
            if (issue != null) op.set("issue", Redaction.clean(issue));
            if (cleanup != null) op.set("cleanup", Redaction.clean(cleanup));
            if (namedIds != null) {
                for (var kv : namedIds.entrySet()) {
                    if (kv.getValue() != null) op.put(kv.getKey(), kv.getValue());
                }
            }
            String curState = op.path("state").asText();
            if (!"ACCEPTED".equals(curState) && !"RUNNING".equals(curState)) {
                if (!op.has("finishedAt")) op.put("finishedAt", StrictJson.nowUtc());
                entry.terminal.countDown();
            }
            entry.operation = Redaction.clean(op);
            persistLocked();
            return entry.operation.deepCopy();
        }
    }

    public ObjectNode submit(String requestId, String fingerprint, String action,
                             List<ObjectNode> targets, Runnable preValidate,
                             Function<OpHandle, Outcome> work) {
        LedgerEntry entry;
        synchronized (ledgerLock) {
            LedgerEntry existing = byRequest.get(requestId);
            if (existing != null) {
                if (!existing.fingerprint.equals(fingerprint)) {
                    throw V2Exception.idempotencyConflict("同一 Idempotency-Key 携带了不同请求内容", existing.operationId);
                }
                return receipt(existing.operation, true);
            }
            // Run synchronous pre-202 checks BEFORE claiming the Idempotency-Key
            if (preValidate != null) preValidate.run();

            String opId = "op-" + seq.incrementAndGet();
            String now = StrictJson.nowUtc();
            ObjectNode op = StrictJson.obj()
                    .put("runId", runId)
                    .put("operationId", opId)
                    .put("requestId", requestId)
                    .put("action", action)
                    .put("state", "ACCEPTED")
                    .put("effect", "NONE")
                    .put("acceptedAt", now);
            ArrayNode targetArr = op.putArray("targets");
            for (ObjectNode t : targets) targetArr.add(Redaction.clean(t));
            op.putArray("stages");
            op.putArray("results");

            entry = new LedgerEntry(requestId, fingerprint, opId, op);
            byRequest.put(requestId, entry);
            byOpId.put(opId, entry);
            persistLocked();
        }

        ObjectNode initialReceipt = receipt(entry.operation, false);
        LedgerEntry finalEntry = entry;
        workers.submit(() -> executeEntry(finalEntry, work));
        return initialReceipt;
    }

    private void executeEntry(LedgerEntry entry, Function<OpHandle, Outcome> work) {
        synchronized (ledgerLock) {
            entry.operation.put("state", "RUNNING");
        }
        try {
            Outcome out = runWithCleanup(new OpHandle(entry.operationId, this), work);
            synchronized (ledgerLock) {
                ObjectNode op = entry.operation.deepCopy();
                op.put("state", out.state());
                op.put("effect", out.effect());
                op.put("finishedAt", StrictJson.nowUtc());
                ArrayNode rArr = op.putArray("results");
                out.results().forEach(rArr::add);
                ArrayNode sArr = op.putArray("stages");
                out.stages().forEach(sArr::add);
                if (out.issue() != null) op.set("issue", out.issue());
                if (out.cleanup() != null) op.set("cleanup", out.cleanup());
                if (op.path("targets").isEmpty() && !out.results().isEmpty()) {
                    ArrayNode tArr = op.putArray("targets");
                    for (ObjectNode r : out.results()) {
                        if (r.has("target")) tArr.add(r.get("target").deepCopy());
                    }
                }
                for (var kv : out.namedIds().entrySet()) {
                    if (kv.getValue() != null) op.put(kv.getKey(), kv.getValue());
                }
                entry.operation = Redaction.clean(op);
                persistLocked();
            }
        } catch (V2Exception ex) {
            synchronized (ledgerLock) {
                ObjectNode op = entry.operation;
                op.put("state", "FAILED");
                op.put("effect", ex.effect);
                op.put("finishedAt", StrictJson.nowUtc());
                op.set("issue", ex.toIssueNode());
                persistLocked();
            }
        } catch (RuntimeException ex) {
            synchronized (ledgerLock) {
                ObjectNode op = entry.operation;
                op.put("state", "FAILED");
                op.put("effect", "UNKNOWN");
                op.put("finishedAt", StrictJson.nowUtc());
                op.set("issue", V2Exception.internal("内部处理错误: " + ex.getClass().getSimpleName()).toIssueNode());
                persistLocked();
            }
        } finally {
            entry.terminal.countDown();
        }
    }

    private void updateNamedId(String opId, String key, String value) {
        LedgerEntry entry = byOpId.get(opId);
        if (entry == null || value == null) return;
        synchronized (ledgerLock) {
            entry.operation.setAll(Redaction.clean(StrictJson.obj().put(key, value)));
        }
    }

    private ObjectNode receipt(ObjectNode op, boolean replayed) {
        return StrictJson.obj()
                .put("runId", runId)
                .put("operationId", op.path("operationId").asText())
                .put("requestId", op.path("requestId").asText())
                .put("action", op.path("action").asText())
                .put("state", op.path("state").asText())
                .put("replayed", replayed)
                .put("acceptedAt", op.path("acceptedAt").asText());
    }

    public ObjectNode getOperation(String operationId) {
        LedgerEntry entry = byOpId.get(operationId);
        if (entry == null) throw V2Exception.notFound("未找到操作记录: " + operationId);
        synchronized (ledgerLock) {
            return entry.operation.deepCopy();
        }
    }

    public ObjectNode getByRequest(String requestId) {
        LedgerEntry entry = byRequest.get(requestId);
        if (entry == null) throw V2Exception.notFound("未找到该请求键对应的操作: " + requestId);
        synchronized (ledgerLock) {
            return entry.operation.deepCopy();
        }
    }

    public ObjectNode awaitTerminal(String operationId, long timeoutMs) throws InterruptedException {
        LedgerEntry entry = byOpId.get(operationId);
        if (entry == null) throw V2Exception.notFound("未找到操作记录: " + operationId);
        entry.terminal.await(timeoutMs, TimeUnit.MILLISECONDS);
        return getOperation(operationId);
    }

    public ObjectNode listOperations(CursorCodec cursors, String filterHash, String sceneId, String deviceId,
                                     String action, String state, String since, int limit, String cursor) {
        List<ObjectNode> matching = new ArrayList<>();
        synchronized (ledgerLock) {
            for (LedgerEntry e : byOpId.values()) {
                ObjectNode op = e.operation;
                if (action != null && !action.equals(op.path("action").asText())) continue;
                if (state != null && !state.equals(op.path("state").asText())) continue;
                if (since != null && op.path("acceptedAt").asText().compareTo(since) < 0) continue;
                if (sceneId != null && !matchesScene(op, sceneId)) continue;
                if (deviceId != null && !matchesDevice(op, deviceId)) continue;
                matching.add(op.deepCopy());
            }
        }
        matching.sort(Comparator.comparing((ObjectNode n) -> n.path("acceptedAt").asText())
                .thenComparing(n -> n.path("operationId").asText()));
        var slice = cursors.paginate("operations", filterHash, matching, limit, cursor);
        ObjectNode page = StrictJson.obj();
        ArrayNode items = page.putArray("items");
        slice.items().forEach(items::add);
        page.put("total", slice.total());
        page.put("asOf", slice.asOf());
        if (slice.nextCursor() != null) page.put("nextCursor", slice.nextCursor());
        return page;
    }

    private static boolean matchesScene(ObjectNode op, String sceneId) {
        if (sceneId.equals(op.path("sceneId").asText())) return true;
        for (JsonNode t : op.path("targets")) {
            if (sceneId.equals(t.path("sceneId").asText())) return true;
            if ("SCENE".equals(t.path("kind").asText()) && sceneId.equals(t.path("id").asText())) return true;
        }
        return false;
    }

    private static boolean matchesDevice(ObjectNode op, String deviceId) {
        if (deviceId.equals(op.path("deviceId").asText())) return true;
        for (JsonNode t : op.path("targets")) {
            if (deviceId.equals(t.path("deviceId").asText())) return true;
            if ("DEVICE".equals(t.path("kind").asText()) && deviceId.equals(t.path("id").asText())) return true;
        }
        return false;
    }

    private void persistLocked() {
        if (closed) return;
        ObjectNode root = StrictJson.obj().put("instanceId", instanceId).put("savedAt", StrictJson.nowUtc());
        ArrayNode arr = root.putArray("entries");
        for (LedgerEntry e : byOpId.values()) {
            arr.addObject()
                    .put("requestId", e.requestId)
                    .put("fingerprint", e.fingerprint)
                    .put("operationId", e.operationId)
                    .set("operation", e.operation);
        }
        store.writeAtomic(ledgerFile, root);
    }

    /** Test helper simulating abrupt JVM termination before pending ops complete. */
    void closeNowForCrashTest() {
        close();
    }

    @Override
    public void close() {
        synchronized (ledgerLock) {
            closed = true;
        }
        workers.shutdownNow();
        try {
            workers.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
