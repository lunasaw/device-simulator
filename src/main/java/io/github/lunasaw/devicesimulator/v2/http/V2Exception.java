package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** Structured DS2 control-plane error mapped directly to DS2Error + DS2Issue. */
public final class V2Exception extends RuntimeException {
    public final int httpStatus;
    public final String code;
    public final String phase;
    public final boolean retryable;
    public final String next;
    public final String effect;
    public final String field;
    public final ObjectNode target;
    public final List<String> evidenceIds;
    public final ArrayNode changes;
    public final Long currentRevision;
    public final String operationId;

    public V2Exception(int httpStatus, String code, String message, String phase,
                       boolean retryable, String next, String effect, String field,
                       ObjectNode target, List<String> evidenceIds, ArrayNode changes,
                       Long currentRevision, String operationId) {
        super(Redaction.text(message));
        this.httpStatus = httpStatus;
        this.code = code;
        this.phase = phase;
        this.retryable = retryable;
        this.next = next;
        this.effect = effect;
        this.field = field;
        this.target = target;
        this.evidenceIds = evidenceIds;
        this.changes = changes;
        this.currentRevision = currentRevision;
        this.operationId = operationId;
    }

    public static V2Exception of(int status, String code, String message, String phase,
                                 boolean retryable, String next) {
        return new V2Exception(status, code, message, phase, retryable, next, "NONE",
                null, null, null, null, null, null);
    }

    public static V2Exception invalidInput(String message, String field) {
        return new V2Exception(400, "INVALID_INPUT", message, "VALIDATE", false,
                "按 field 修正输入后重试", "NONE", field, null, null, null, null, null);
    }

    public static V2Exception originDenied(String message) {
        return of(403, "ORIGIN_DENIED", message, "AUTH", false, "仅允许通过本机受保护同源控制通道访问");
    }

    public static V2Exception instanceMismatch(String message) {
        return of(403, "INSTANCE_MISMATCH", message, "AUTH", false, "重新调用 instance 获取当前运行代后再试");
    }

    public static V2Exception targetDenied(String message) {
        return of(403, "TARGET_DENIED", message, "AUTH", false, "核对目标归属、viewId 或部署允许范围");
    }

    public static V2Exception notShared(String message) {
        return of(403, "NOT_SHARED", message, "AUTH", false, "检查上级通道共享授权范围");
    }

    public static V2Exception notFound(String message) {
        return of(404, "NOT_FOUND", message, "VALIDATE", false, "核对对象标识与所属父级范围");
    }

    public static V2Exception invalidMethod(String message) {
        return of(405, "INVALID_METHOD", message, "VALIDATE", false, "核对接口 HTTP 方法");
    }

    public static V2Exception tooLarge(String message) {
        return of(413, "TOO_LARGE", message, "VALIDATE", false, "缩小请求或文件大小至限制范围内");
    }

    public static V2Exception unsupportedMedia(String message) {
        return of(415, "UNSUPPORTED_MEDIA", message, "VALIDATE", false, "使用 application/json 请求体");
    }

    public static V2Exception conflict(String code, String message, String next) {
        return of(409, code, message, "VALIDATE", false, next);
    }

    public static V2Exception busy(String message, String operationId, ObjectNode target) {
        return new V2Exception(409, "BUSY", message, "VALIDATE", true, "先恢复或等待当前阻塞项后再试",
                "NONE", null, target, null, null, null, operationId);
    }

    public static V2Exception idempotencyConflict(String message, String operationId) {
        return new V2Exception(409, "IDEMPOTENCY_CONFLICT", message, "VALIDATE", false,
                "回读原请求或更换新的 Idempotency-Key", "NONE", null, null, null, null, null, operationId);
    }

    public static V2Exception stalePlan(String message) {
        return of(409, "STALE_PLAN", message, "VALIDATE", false, "重新预览生成最新计划后再执行");
    }

    public static V2Exception resourceConflict(String message, String field, ObjectNode target) {
        return new V2Exception(409, "RESOURCE_CONFLICT", message, "VALIDATE", false,
                "核对端口或身份占用归属并调整后重新预览", "NONE", field, target, null, null, null, null);
    }

    public static V2Exception expired(String message) {
        return of(410, "EXPIRED", message, "VALIDATE", false, "刷新游标、重新开预览或按最新范围重查");
    }

    public static V2Exception staleRevision(String message, long currentRevision, ArrayNode changes) {
        return new V2Exception(412, "STALE_REVISION", message, "VALIDATE", false,
                "重新读取最新配置、合并差异后换新键提交", "NONE", null, null, null, changes, currentRevision, null);
    }

    public static V2Exception planRequired(String message) {
        return of(428, "PLAN_REQUIRED", message, "VALIDATE", false, "先预览生成有效计划并附确认后执行");
    }

    public static V2Exception unprocessable(String code, String message, String next) {
        return of(422, code, message, "VALIDATE", false, next);
    }

    public static V2Exception limitReached(String message) {
        return of(429, "LIMIT_REACHED", message, "VALIDATE", true, "释放空闲资源或调整系统限额后重试");
    }

    public static V2Exception persistFailed(String message) {
        return of(500, "PERSIST_FAILED", message, "SAVE", true, "检查本地状态目录权限与磁盘空间后重试");
    }

    public static V2Exception internal(String message) {
        return of(500, "INTERNAL", message, "APPLY", true, "回读当前对象状态与原请求后再决定是否重试");
    }

    public ObjectNode toErrorBody(String runId, String requestId, String at) {
        ObjectNode root = StrictJson.obj()
                .put("runId", runId)
                .put("requestId", requestId)
                .put("at", at)
                .put("effect", effect);
        ObjectNode err = root.putObject("error")
                .put("code", code)
                .put("message", getMessage())
                .put("phase", phase)
                .put("retryable", retryable)
                .put("next", next);
        if (field != null && !field.isEmpty()) err.put("field", field);
        if (target != null) err.set("target", target.deepCopy());
        if (evidenceIds != null && !evidenceIds.isEmpty()) {
            ArrayNode arr = err.putArray("evidenceIds");
            evidenceIds.forEach(arr::add);
        }
        if (changes != null) err.set("changes", changes.deepCopy());
        if (currentRevision != null) err.put("currentRevision", currentRevision);
        if (operationId != null && !operationId.isEmpty()) err.put("operationId", operationId);
        return Redaction.clean(root);
    }

    public ObjectNode toIssueNode() {
        ObjectNode err = StrictJson.obj()
                .put("code", code)
                .put("message", getMessage())
                .put("phase", phase)
                .put("retryable", retryable)
                .put("next", next);
        if (field != null && !field.isEmpty()) err.put("field", field);
        if (target != null) err.set("target", target.deepCopy());
        if (evidenceIds != null && !evidenceIds.isEmpty()) {
            ArrayNode arr = err.putArray("evidenceIds");
            evidenceIds.forEach(arr::add);
        }
        if (changes != null) err.set("changes", changes.deepCopy());
        if (currentRevision != null) err.put("currentRevision", currentRevision);
        if (operationId != null && !operationId.isEmpty()) err.put("operationId", operationId);
        return Redaction.clean(err);
    }
}
