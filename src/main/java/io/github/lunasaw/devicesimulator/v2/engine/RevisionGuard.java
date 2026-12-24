package io.github.lunasaw.devicesimulator.v2.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Optimistic concurrency revision guard returning 412 STALE_REVISION with sanitized JSON Pointer diffs. */
public final class RevisionGuard {
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "secret", "token", "authorization", "credential", "contentBase64");

    private RevisionGuard() {}

    public static void requireMatch(Long expectedRevision, long currentRevision, Supplier<ArrayNode> diffSupplier) {
        if (expectedRevision == null) {
            throw V2Exception.invalidInput("缺少必填请求头 If-Match", "/If-Match");
        }
        if (expectedRevision != currentRevision) {
            ArrayNode changes = diffSupplier == null ? StrictJson.arr() : diffSupplier.get();
            throw V2Exception.staleRevision("配置已被其他入口修改", currentRevision, changes);
        }
    }

    public static void requireHeaderBodyRevisionMatch(Long headerRevision, long bodyRevision) {
        if (headerRevision == null || headerRevision != bodyRevision) {
            throw V2Exception.invalidInput("If-Match 与正文 revision 必须一致", "/revision");
        }
    }

    public static ArrayNode diff(JsonNode before, JsonNode after) {
        ArrayNode out = StrictJson.arr();
        collectDiff("", before, after, out);
        return out;
    }

    private static void collectDiff(String pointer, JsonNode before, JsonNode after, ArrayNode out) {
        if (before == null && after == null) return;
        if (before != null && before.equals(after)) return;
        if (before != null && before.isObject() && after != null && after.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = before.fields();
            while (it.hasNext()) {
                var e = it.next();
                String k = e.getKey();
                String childPtr = pointer + "/" + StrictJson.escapePointer(k);
                if (!after.has(k)) {
                    out.add(changeNode(childPtr, sanitize(k, e.getValue()), null));
                } else {
                    collectDiff(childPtr, e.getValue(), after.get(k), out);
                }
            }
            Iterator<Map.Entry<String, JsonNode>> ait = after.fields();
            while (ait.hasNext()) {
                var e = ait.next();
                String k = e.getKey();
                if (!before.has(k)) {
                    out.add(changeNode(pointer + "/" + StrictJson.escapePointer(k), null, sanitize(k, e.getValue())));
                }
            }
            return;
        }
        out.add(changeNode(pointer.isEmpty() ? "/" : pointer, sanitize("", before), sanitize("", after)));
    }

    private static ObjectNode changeNode(String path, String before, String after) {
        ObjectNode node = StrictJson.obj().put("path", path);
        if (before != null) node.put("before", before);
        if (after != null) node.put("after", after);
        return node;
    }

    private static String sanitize(String key, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        String lower = key.toLowerCase();
        for (String s : SENSITIVE_KEYS) {
            if (lower.contains(s)) return "***";
        }
        if (value.isValueNode()) return value.asText();
        String compact = StrictJson.canonical(value);
        return compact.length() > 120 ? compact.substring(0, 120) + "..." : compact;
    }
}
