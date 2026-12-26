package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.*;
import java.util.function.BiConsumer;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

/** Honest protocol/profile/action capability catalog locked to Sip-Proxy 1.8.12 and Onvif-Proxy 0.1.4. */
public final class CapabilityCatalog {
    private static final Set<String> PROTOCOL_ACTIONS = Set.of(
            "registration", "lowerRegistration", "query", "remotePtz", "remoteDevice",
            "play", "playbackControl", "stopSession", "subscribe", "subscriptionControl", "discover",
            "startPressure", "checkCompatibility");

    private final OpenApiCatalog catalog;

    private final BiConsumer<Map<String, String>, ObjectNode> check;

    public CapabilityCatalog(OpenApiCatalog catalog) {
        this(catalog, (filters, item) -> {
            if (filters.keySet().stream().anyMatch(k -> k.endsWith("Id"))) {
                throw V2Exception.unprocessable("PRECONDITION", "未连接目标状态服务", "请通过本实例查询");
            }
        });
    }

    public CapabilityCatalog(OpenApiCatalog catalog, BiConsumer<Map<String, String>, ObjectNode> check) {
        this.catalog = catalog;
        this.check = check;
    }

    public List<ObjectNode> query(String sceneId, String deviceId, String peerId,
                                  String actionFilter, String versionFilter, String networkModeFilter) {
        Map<String, String> filters = new HashMap<>();
        if (sceneId != null) filters.put("sceneId", sceneId);
        if (deviceId != null) filters.put("deviceId", deviceId);
        if (peerId != null) filters.put("peerId", peerId);
        if (actionFilter != null) filters.put("action", actionFilter);
        if (versionFilter != null) filters.put("version", versionFilter);
        if (networkModeFilter != null) filters.put("networkMode", networkModeFilter);
        return query(filters);
    }

    public List<ObjectNode> query(Map<String, String> filters) {
        String actionFilter = filters.get("action");
        String versionFilter = filters.get("version");
        String networkModeFilter = filters.get("networkMode");
        String profile = filters.get("profile");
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
                if ("2011".equals(versionFilter) || "M".equals(profile) || "M".equals(versionFilter)) {
                    support = "UNVERIFIED";
                    available = false;
                    reason = "当前锁定 SDK 尚未验证 " + ("M".equals(profile) ? "Profile M" : versionFilter) + " 标准档位";
                    cap.put("code", "UNSUPPORTED");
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
            if (available) {
                try {
                    check.accept(filters, cap);
                } catch (V2Exception unavailable) {
                    cap.put("available", false).put("code", unavailable.code).put("reason", unavailable.getMessage());
                    if ("UNSUPPORTED".equals(unavailable.code)) cap.put("support", "UNSUPPORTED");
                    if (unavailable.next != null && !unavailable.next.isBlank()) prereqs.add(unavailable.next);
                }
            }
            items.add(cap);
        }
        return items;
    }
}
