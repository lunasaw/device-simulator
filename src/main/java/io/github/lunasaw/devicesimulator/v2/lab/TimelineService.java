package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Scene-scoped monotonic timeline ring buffer supporting incremental `after` reads and bounded long-polling. */
public final class TimelineService {
    private static final int MAX_EVENTS_PER_SCENE = 10_000;

    private static final class SceneLog {
        final ReentrantLock lock = new ReentrantLock();
        final Condition added = lock.newCondition();
        final ArrayDeque<ObjectNode> ring = new ArrayDeque<>();
        long lastSeq = 0;
        long earliestSeq = 0;
        boolean trimmed = false;
    }

    private final String runId;
    private final SceneService scenes;
    private final Map<String, SceneLog> byScene = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> byEvidenceId = new ConcurrentHashMap<>();
    private final AtomicLong evSeq = new AtomicLong();

    public TimelineService(String runId, SceneService scenes) {
        this.runId = runId;
        this.scenes = scenes;
    }

    public void clearAll() {
        byScene.clear();
        byEvidenceId.clear();
    }

    public String append(String sceneId, ObjectNode actor, ObjectNode recipient, String observation,
                         String protocol, String message, String phase, String operationId,
                         String labId, String sessionId, String bindingId, String subscriptionId,
                         String taskId, String correlation, String raw) {
        return append(sceneId, actor, recipient, observation, protocol, message, phase, operationId,
                labId, sessionId, bindingId, subscriptionId, taskId, correlation, raw, 1L, List.of());
    }

    public String append(String sceneId, ObjectNode actor, ObjectNode recipient, String observation,
                         String protocol, String message, String phase, String operationId,
                         String labId, String sessionId, String bindingId, String subscriptionId,
                         String taskId, String correlation, String raw, long elapsedMs, List<ObjectNode> fields) {
        SceneLog log = byScene.computeIfAbsent(sceneId, k -> new SceneLog());
        String evidenceId = "E" + evSeq.incrementAndGet();
        ObjectNode ev;
        log.lock.lock();
        try {
            long seq = ++log.lastSeq;
            if (log.earliestSeq == 0) log.earliestSeq = seq;
            ev = StrictJson.obj()
                    .put("evidenceId", evidenceId)
                    .put("seq", seq)
                    .put("runId", runId)
                    .put("sceneId", sceneId)
                    .put("at", StrictJson.nowUtc())
                    .put("elapsedMs", Math.max(0L, elapsedMs))
                    .put("observation", observation)
                    .put("protocol", protocol)
                    .put("message", message);
            ev.set("actor", actor.deepCopy());
            ev.set("recipient", recipient.deepCopy());
            ArrayNode fieldArr = ev.putArray("fields");
            if (fields != null) {
                for (ObjectNode f : fields) {
                    if (f != null && f.hasNonNull("key") && f.hasNonNull("value")
                            && !f.path("key").asText().isBlank() && !f.path("value").asText().isBlank()) {
                        fieldArr.add(f.deepCopy());
                    }
                }
            }
            if (phase != null) ev.put("phase", phase);
            if (operationId != null) ev.put("operationId", operationId);
            if (labId != null) ev.put("labId", labId);
            if (sessionId != null) ev.put("sessionId", sessionId);
            if (bindingId != null) ev.put("bindingId", bindingId);
            if (subscriptionId != null) ev.put("subscriptionId", subscriptionId);
            if (taskId != null) ev.put("taskId", taskId);
            if (correlation != null) ev.put("correlation", correlation);
            if (raw != null) ev.put("raw", raw);

            ev = Redaction.clean(ev);
            log.ring.addLast(ev);
            while (log.ring.size() > MAX_EVENTS_PER_SCENE) {
                ObjectNode dropped = log.ring.removeFirst();
                byEvidenceId.remove(dropped.path("evidenceId").asText());
                log.trimmed = true;
            }
            if (!log.ring.isEmpty()) log.earliestSeq = log.ring.peekFirst().path("seq").asLong();
            byEvidenceId.put(evidenceId, ev);
            log.added.signalAll();
        } finally {
            log.lock.unlock();
        }
        return evidenceId;
    }

    public ObjectNode query(String sceneId, long after, int limit, String labId, String operationId,
                            String sessionId, String protocol, Boolean includeHeartbeat, int waitMs) {
        scenes.requireExists(sceneId);
        SceneLog log = byScene.computeIfAbsent(sceneId, k -> new SceneLog());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(Math.max(waitMs, 0), 30_000));

        log.lock.lock();
        try {
            while (true) {
                ObjectNode page = buildPageLocked(log, after, limit, labId, operationId, sessionId, protocol, includeHeartbeat);
                if (!page.path("items").isEmpty() || waitMs <= 0) return page;
                long remain = deadline - System.nanoTime();
                if (remain <= 0) return page;
                try {
                    log.added.awaitNanos(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return page;
                }
            }
        } finally {
            log.lock.unlock();
        }
    }

    private ObjectNode buildPageLocked(SceneLog log, long after, int limit, String labId, String operationId,
                                       String sessionId, String protocol, Boolean includeHeartbeat) {
        ObjectNode page = StrictJson.obj();
        ArrayNode items = page.putArray("items");
        long earliest = log.ring.isEmpty() ? 0L : log.earliestSeq;
        long last = log.lastSeq;
        String history = "COMPLETE";
        if (log.trimmed && after > 0 && after + 1 < earliest) {
            history = after < earliest - 1 ? "PARTIAL" : "COMPLETE";
        }
        long scannedUpTo = after;
        String fromTime = null, toTime = null;
        for (ObjectNode ev : log.ring) {
            long seq = ev.path("seq").asLong();
            if (seq <= after) continue;
            scannedUpTo = seq;
            if (labId != null && !labId.equals(ev.path("labId").asText())) continue;
            if (operationId != null && !operationId.equals(ev.path("operationId").asText())) continue;
            if (sessionId != null && !sessionId.equals(ev.path("sessionId").asText())) continue;
            if (protocol != null && !protocol.equals(ev.path("protocol").asText())) continue;
            if (Boolean.FALSE.equals(includeHeartbeat) && "HEARTBEAT".equals(ev.path("phase").asText())) continue;
            if (items.size() < limit) {
                items.add(ev.deepCopy());
                String at = ev.path("at").asText();
                if (fromTime == null) fromTime = at;
                toTime = at;
            } else {
                scannedUpTo = seq - 1;
                break;
            }
        }
        page.put("earliestSeq", earliest);
        page.put("lastSeq", last);
        page.put("nextAfter", Math.max(after, scannedUpTo));
        page.put("history", history);
        if (fromTime != null) page.put("fromTime", fromTime);
        if (toTime != null) page.put("toTime", toTime);
        return page;
    }

    public ObjectNode getEvidence(String sceneId, String evidenceId) {
        scenes.requireExists(sceneId);
        ObjectNode ev = byEvidenceId.get(evidenceId);
        if (ev == null || !sceneId.equals(ev.path("sceneId").asText())) {
            throw V2Exception.notFound("未找到证据记录: " + evidenceId);
        }
        return ev.deepCopy();
    }

    public List<ObjectNode> evidenceForOperationIds(String sceneId, Collection<String> opIds) {
        SceneLog log = byScene.get(sceneId);
        if (log == null) return List.of();
        Set<String> set = new HashSet<>(opIds);
        List<ObjectNode> out = new ArrayList<>();
        log.lock.lock();
        try {
            for (ObjectNode ev : log.ring) {
                if (set.contains(ev.path("operationId").asText())) out.add(ev.deepCopy());
            }
        } finally {
            log.lock.unlock();
        }
        return out;
    }

    public List<ObjectNode> recentSceneEvidence(String sceneId, int max) {
        SceneLog log = byScene.get(sceneId);
        if (log == null) return List.of();
        List<ObjectNode> out = new ArrayList<>();
        log.lock.lock();
        try {
            for (ObjectNode ev : log.ring) {
                out.add(ev.deepCopy());
                if (out.size() >= max) break;
            }
        } finally {
            log.lock.unlock();
        }
        return out;
    }
}
