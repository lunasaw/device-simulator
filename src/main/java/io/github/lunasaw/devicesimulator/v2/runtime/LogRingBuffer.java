package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/** Bounded in-memory log ring buffer with monotonic sequence numbers and automatic secret redaction. */
public final class LogRingBuffer {
    private static final Pattern DIGEST_AUTH_PATTERN = Pattern.compile(
            "(?i)(authorization\\s*:\\s*digest\\s+)[^;\\r\\n]+");
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "(?i)(authorization\\s*:\\s*[^\\s:=]+\\s+)[^\\r\\n,;]+");
    private static final Pattern COOKIE_HEADER_PATTERN = Pattern.compile(
            "(?i)((?:set-)?cookie\\s*[:=]\\s*)[^\\r\\n]+");
    private static final Pattern JSON_SECRET_PATTERN = Pattern.compile(
            "(?i)(\"[^\"]*(?:password|passwd|pwd|secret|token|authorization|credential|cookie|set-cookie|apikey|api_key|api-key|jsessionid|sessionid|密码|口令)[^\"]*\"\\s*:\\s*\")([^\"]*)(\")");
    private static final Pattern ESCAPED_JSON_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\\\\"(?:(?!\\\\\").)*(?:password|passwd|pwd|secret|token|authorization|credential|cookie|set-cookie|apikey|api_key|api-key|jsessionid|sessionid|密码|口令)(?:(?!\\\\\").)*\\\\\"\\s*:\\s*\\\\\")((?:(?!\\\\\").)*)(\\\\\")");
    private static final Pattern URL_CRED_PATTERN = Pattern.compile(
            "(?i)((?:https?|rtsp|sip|sips)://)([^:@/\\s]+):([^@/\\s]+)(@)");
    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)((?:password|passwd|pwd|secret|token|authorization|credential|set-cookie|cookie|apikey|api_key|api-key|jsessionid|sessionid|密码|口令)\\s*[=:：]\\s*)(\\\\\"(?:(?!\\\\\").)*\\\\\"|\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|[^\\s,;\"']+)");

    private final int maxEntries;
    private final Deque<ObjectNode> ring = new ArrayDeque<>();
    private final AtomicLong seq = new AtomicLong(0);

    public LogRingBuffer(int maxEntries) {
        this.maxEntries = Math.max(16, maxEntries);
    }

    public synchronized ObjectNode append(String level, String message, ObjectNode target,
                                          String operationId, String sessionId) {
        long s = seq.incrementAndGet();
        String safeMsg = redact(message == null || message.isBlank() ? "-" : message);
        if (safeMsg.length() > 500) safeMsg = safeMsg.substring(0, 500);
        ObjectNode entry = StrictJson.obj()
                .put("seq", s)
                .put("level", normalizeLevel(level))
                .put("at", StrictJson.nowUtc())
                .put("message", safeMsg);
        if (target != null) entry.set("target", target.deepCopy());
        if (operationId != null && !operationId.isBlank()) entry.put("operationId", operationId);
        if (sessionId != null && !sessionId.isBlank()) entry.put("sessionId", sessionId);
        ring.addLast(entry);
        while (ring.size() > maxEntries) ring.removeFirst();
        return entry.deepCopy();
    }

    public synchronized List<ObjectNode> query(String sceneId, String operationId, String sessionId, String deviceId,
                                               String since, String until, String level, Long after) {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode e : ring) {
            if (after != null && e.path("seq").asLong() <= after) continue;
            if (level != null && !level.equals(e.path("level").asText())) continue;
            if (operationId != null && !operationId.equals(e.path("operationId").asText())) continue;
            if (sessionId != null && !sessionId.equals(e.path("sessionId").asText())) continue;
            if (sceneId != null && !sceneId.equals(e.path("target").path("sceneId").asText())
                    && !("SCENE".equals(e.path("target").path("kind").asText()) && sceneId.equals(e.path("target").path("id").asText()))) {
                continue;
            }
            if (deviceId != null && !deviceId.equals(e.path("target").path("deviceId").asText())
                    && !("DEVICE".equals(e.path("target").path("kind").asText()) && deviceId.equals(e.path("target").path("id").asText()))) {
                continue;
            }
            String at = e.path("at").asText();
            if (since != null && at.compareTo(since) < 0) continue;
            if (until != null && at.compareTo(until) > 0) continue;
            out.add(e.deepCopy());
        }
        return out;
    }

    public static String redact(String raw) {
        if (raw == null) return "";
        String s = URL_CRED_PATTERN.matcher(raw).replaceAll("$1$2:***$4");
        s = DIGEST_AUTH_PATTERN.matcher(s).replaceAll("$1***");
        s = AUTH_HEADER_PATTERN.matcher(s).replaceAll("$1***");
        s = COOKIE_HEADER_PATTERN.matcher(s).replaceAll("$1***");
        s = JSON_SECRET_PATTERN.matcher(s).replaceAll("$1***$3");
        s = ESCAPED_JSON_SECRET_PATTERN.matcher(s).replaceAll("$1***$3");
        s = KV_SECRET_PATTERN.matcher(s).replaceAll("$1***");
        return s;
    }

    private static String normalizeLevel(String level) {
        if (level == null) return "INFO";
        return switch (level.toUpperCase()) {
            case "DEBUG", "INFO", "WARN", "ERROR" -> level.toUpperCase();
            default -> "INFO";
        };
    }
}
