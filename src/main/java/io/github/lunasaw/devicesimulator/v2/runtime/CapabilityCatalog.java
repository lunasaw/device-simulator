package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.*;

/** Honest protocol/profile/action capability catalog locked to Sip-Proxy 1.8.12 and Onvif-Proxy 0.1.4. */
public final class CapabilityCatalog {
    private static final Set<String> PROTOCOL_ACTIONS = Set.of(
            "registration", "lowerRegistration", "query", "remotePtz", "remoteDevice",
            "play", "playbackControl", "stopSession", "subscribe", "subscriptionControl", "discover",
            "startPressure", "checkCompatibility");

    private final OpenApiCatalog catalog;

    public CapabilityCatalog(OpenApiCatalog catalog) {
        this.catalog = catalog;
    }

    public List<ObjectNode> query(String sceneId, String deviceId, String peerId,
                                  String actionFilter, String versionFilter, String networkModeFilter) {
        List<ObjectNode> items = new ArrayList<>();
        for (OpenApiCatalog.OpDef op : catalog.operations().values()) {
            if (actionFilter != null && !actionFilter.equals(op.operationId())) continue;
            ObjectNode cap = StrictJson.obj();
            cap.put("action", op.operationId());
            cap.put("method", op.method());
            cap.put("path", op.pathTemplate());
            ArrayNode params = cap.putArray("parameters");
            op.pathParams().keySet().forEach(params::add);
            op.queryParams().keySet().forEach(params::add);
            if (op.writeOp()) params.add("Idempotency-Key");
            if (op.supportsIfMatch()) params.add("If-Match");
            if (op.supportsPreview()) { params.add("X-DS-Mode"); params.add("X-DS-Plan"); }
            if (op.requiresConfirmHeader()) params.add("X-DS-Confirm");
            if (op.requestBodySchema() != null) {
                var resolved = catalog.resolveRef(op.requestBodySchema());
                if (resolved != null && resolved.has("properties")) {
                    resolved.get("properties").fieldNames().forEachRemaining(params::add);
                }
            }
            ArrayNode prereqs = cap.putArray("prerequisites");
            String support;
            boolean available;
            String reason = null;
            if (PROTOCOL_ACTIONS.contains(op.operationId())) {
                if ("2011".equals(versionFilter) || "M".equals(versionFilter)) {
                    support = "UNVERIFIED";
                    available = false;
                    reason = "当前锁定 SDK 尚未验证 " + versionFilter + " 标准档位";
                } else {
                    support = "CONDITIONAL";
                    available = true;
                }
                prereqs.add("目标对象在线、角色方向匹配且处于已授权范围内");
            } else {
                support = "SUPPORTED";
                available = true;
                prereqs.add("携带有效 X-DS-Token 与当前代 X-DS-Run");
            }
            cap.put("example", "sim v2 " + op.operationId() + " --instance \"$INSTANCE\" --json");
            cap.put("support", support);
            cap.put("available", available);
            if (reason != null) cap.put("reason", reason);
            if (versionFilter != null) cap.put("version", versionFilter);
            if (networkModeFilter != null) cap.put("networkMode", networkModeFilter);
            items.add(cap);
        }
        return items;
    }
}
