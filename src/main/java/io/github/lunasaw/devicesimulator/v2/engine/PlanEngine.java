package io.github.lunasaw.devicesimulator.v2.engine;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Run-scoped DS2Plan cache validating TTL, action, request body fingerprint, impact snapshot, and confirmation. */
public final class PlanEngine {
    public record StoredPlan(
            String planId,
            String runId,
            String action,
            String bodyFingerprint,
            String impactSignature,
            boolean executable,
            boolean requiresConfirmation,
            Instant expiresAt,
            ObjectNode planNode,
            List<ObjectNode> allocations,
            ObjectNode metadata
    ) {}

    private final String runId;
    private final Duration ttl;
    private final AtomicLong seq = new AtomicLong();
    private final Map<String, StoredPlan> plans = new ConcurrentHashMap<>();

    public PlanEngine(String runId) {
        this(runId, Duration.ofMinutes(5));
    }

    public PlanEngine(String runId, Duration ttl) {
        this.runId = runId;
        this.ttl = ttl;
    }

    public ObjectNode create(String action, String bodyFingerprint, String impactSignature,
                             boolean executable, boolean requiresRestart, boolean requiresConfirmation,
                             List<ObjectNode> targets, List<String> sessions, ArrayNode changes,
                             List<ObjectNode> issues, List<String> warnings,
                             List<ObjectNode> allocations, List<ObjectNode> revisions,
                             String applies, Boolean requiresStop, ObjectNode metadata) {
        Instant now = Instant.now();
        Instant expires = now.plus(ttl);
        String planId = "plan-" + action + "-" + seq.incrementAndGet();

        ObjectNode node = StrictJson.obj()
                .put("runId", runId)
                .put("planId", planId)
                .put("expiresAt", StrictJson.formatUtc(expires))
                .put("executable", executable)
                .put("action", action)
                .put("requiresRestart", requiresRestart)
                .put("requiresConfirmation", requiresConfirmation);

        ArrayNode tArr = node.putArray("targets");
        if (targets != null) targets.forEach(t -> tArr.add(t.deepCopy()));
        ArrayNode sArr = node.putArray("sessions");
        if (sessions != null) sessions.forEach(sArr::add);
        node.set("changes", changes == null ? StrictJson.arr() : changes.deepCopy());
        ArrayNode iArr = node.putArray("issues");
        if (issues != null) issues.forEach(i -> iArr.add(i.deepCopy()));
        ArrayNode wArr = node.putArray("warnings");
        if (warnings != null) warnings.forEach(wArr::add);
        if (revisions != null && !revisions.isEmpty()) {
            ArrayNode rArr = node.putArray("revisions");
            revisions.forEach(r -> rArr.add(r.deepCopy()));
        }
        if (applies != null) node.put("applies", applies);
        if (requiresStop != null) node.put("requiresStop", requiresStop);

        List<ObjectNode> allocList = allocations == null ? List.of() : allocations.stream().map(Redaction::clean).toList();
        if (!allocList.isEmpty()) {
            ArrayNode aArr = node.putArray("allocations");
            int previewLimit = Math.min(allocList.size(), 50);
            for (int i = 0; i < previewLimit; i++) aArr.add(allocList.get(i).deepCopy());
            node.put("totalAllocations", allocList.size());
        }

        ObjectNode preview = Redaction.clean(node);
        plans.put(planId, new StoredPlan(planId, runId, action, bodyFingerprint, impactSignature,
                executable, requiresConfirmation, expires, preview, allocList,
                metadata == null ? StrictJson.obj() : metadata.deepCopy()));
        return preview.deepCopy();
    }

    private static final ThreadLocal<String> HTTP_BODY_FP = new ThreadLocal<>();

    public static void setHttpBodyFingerprint(String bodyFp) {
        if (bodyFp == null) HTTP_BODY_FP.remove();
        else HTTP_BODY_FP.set(bodyFp);
    }

    public static void clearHttpBodyFingerprint() {
        HTTP_BODY_FP.remove();
    }

    public static String resolveBodyFp(String fallback) {
        String scoped = HTTP_BODY_FP.get();
        return scoped != null ? scoped : fallback;
    }

    public StoredPlan verify(String planId, String action, String bodyFingerprint,
                             String currentImpactSignature, boolean confirmed) {
        if (planId == null || planId.isBlank()) {
            throw V2Exception.planRequired("执行前必须先预览并携带 X-DS-Plan");
        }
        StoredPlan stored = plans.get(planId);
        if (stored == null || !runId.equals(stored.runId()) || !action.equals(stored.action())) {
            throw V2Exception.stalePlan("预览计划不存在或已失效，请重新预览");
        }
        if (Instant.now().isAfter(stored.expiresAt())) {
            plans.remove(planId);
            throw V2Exception.stalePlan("预览计划已过期，请重新预览");
        }
        if (!stored.executable()) {
            throw V2Exception.stalePlan("该预览计划不可执行，请先解决冲突并重新预览");
        }
        if (stored.requiresConfirmation() && !confirmed) {
            throw V2Exception.planRequired("破坏性操作必须显式携带 X-DS-Confirm: YES");
        }
        String effectiveBodyFp = resolveBodyFp(bodyFingerprint);
        if (effectiveBodyFp != null && !stored.bodyFingerprint().equals(effectiveBodyFp)) {
            throw V2Exception.stalePlan("执行请求内容与预览计划不一致");
        }
        if (currentImpactSignature != null && !stored.impactSignature().equals(currentImpactSignature)) {
            throw V2Exception.stalePlan("受影响对象、版本或活动会话已变化，原计划已失效");
        }
        return stored;
    }

    public ObjectNode listAllocations(String planId, CursorCodec cursors, String filterHash, int limit, String cursor) {
        StoredPlan stored = plans.get(planId);
        if (stored == null) throw V2Exception.notFound("未找到预览计划: " + planId);
        if (Instant.now().isAfter(stored.expiresAt())) {
            plans.remove(planId);
            throw V2Exception.expired("预览计划已过期，请重新预览");
        }
        var slice = cursors.paginate("allocations:" + planId, filterHash, stored.allocations(), limit, cursor);
        ObjectNode out = StrictJson.obj();
        ArrayNode items = out.putArray("items");
        slice.items().forEach(a -> items.add(a.deepCopy()));
        out.put("total", slice.total());
        out.put("asOf", slice.asOf());
        if (slice.nextCursor() != null) out.put("nextCursor", slice.nextCursor());
        return out;
    }

    public void clearAll() { plans.clear(); }
}
