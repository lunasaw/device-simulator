package io.github.lunasaw.devicesimulator.v2.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.Iterator;
import java.util.Map;
import java.util.function.Supplier;

/** Optimistic concurrency revision guard returning 412 STALE_REVISION with sanitized JSON Pointer diffs. */
public final class RevisionGuard {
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
                    out.add(changeNode(childPtr, sanitize(childPtr, e.getValue()), null));
                } else {
                    collectDiff(childPtr, e.getValue(), after.get(k), out);
                }
            }
            Iterator<Map.Entry<String, JsonNode>> ait = after.fields();
            while (ait.hasNext()) {
                var e = ait.next();
                String k = e.getKey();
                if (!before.has(k)) {
                    String childPtr = pointer + "/" + StrictJson.escapePointer(k);
                    out.add(changeNode(childPtr, null, sanitize(childPtr, e.getValue())));
                }
            }
            return;
        }
        out.add(changeNode(pointer.isEmpty() ? "/" : pointer, sanitize(pointer, before), sanitize(pointer, after)));
    }

    private static ObjectNode changeNode(String path, String before, String after) {
        ObjectNode node = StrictJson.obj().put("path", path);
        if (before != null) node.put("before", before);
        if (after != null) node.put("after", after);
        return node;
    }

    private static String sanitize(String key, JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) return null;
        if (Redaction.privatePath(key)) return "***";
        if (value.isValueNode()) return Redaction.text(value.asText());
        String compact = StrictJson.canonical(Redaction.clean(value));
        return compact.length() > 120 ? compact.substring(0, 120) + "..." : compact;
    }
}
