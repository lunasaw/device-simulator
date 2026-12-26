package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService.PeerRecord;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** One projection of the same registration snapshot used by the upper detail and online counts. */
public final class RelationIndex {
    private RelationIndex() {}

    /** A view and a channel selection are not new relations. A temporary target is scoped to its lease. */
    public static String identity(JsonNode pair) {
        JsonNode from = pair.path("initiator");
        JsonNode to = pair.path("responder");
        return "REL-" + StrictJson.sha256Hex(String.join("\n", from.path("sceneId").asText(), pair.path("protocol").asText(),
                from.path("kind").asText(), from.path("id").asText(), to.path("kind").asText(), to.path("id").asText(),
                from.path("id").asText().startsWith("dyn-") ? pair.path("leaseId").asText() : "")).substring(0, 32);
    }

    static List<ObjectNode> list(String scene, List<ObjectNode> devices, Map<String, PeerRecord> peers,
                                 Function<PeerRecord, List<ObjectNode>> registrations,
                                 String deviceId, String channel, String peerId, boolean candidates) {
        Map<String, ObjectNode> rows = new LinkedHashMap<>();
        for (var control : peers.values()) {
            boolean gb = "GB_UPPER".equals(control.active.path("role").asText());
            if (!gb && !"ONVIF_CLIENT".equals(control.active.path("role").asText())) continue;
            String protocol = gb ? "GB28181" : "ONVIF";
            boolean external = external(control);
            boolean controllerReady = external || "READY".equals(control.state);
            ObjectNode controller = target(scene, "PEER", control.peerId);
            if (gb && !external) {
                for (var row : registrations.apply(control)) {
                    JsonNode managed = row.path("target");
                    String source = row.path("origin").asText().startsWith("LOCAL_") ? "LOCAL" : "EXTERNAL";
                    if (channel != null && !shared(row, channel)) continue;
                    add(rows, protocol, managed, controller, source, channel, row.path("state"), row, controllerReady);
                }
            }
            for (var device : devices) {
                if (!contains(device.at("/active/protocols"), protocol)) continue;
                String id = device.at("/status/deviceId").asText();
                var managed = target(scene, "DEVICE", id);
                JsonNode binding = gb ? find(device.at("/status/bindings"), "peerId", control.peerId) : null;
                if (binding != null) {
                    if (external && (channel == null || find(binding.path("sharedChannels"), "channelId", channel) != null)) {
                        add(rows, protocol, managed, controller, "EXTERNAL", channel, binding, null, controllerReady);
                    }
                } else if (candidates && (channel == null || find(device.at("/active/channels"), "channelId", channel) != null)) {
                    boolean ready = "READY".equals(device.path("status").path(gb ? "gb" : "onvif").asText());
                    add(rows, protocol, managed, controller, external ? "EXTERNAL" : "LOCAL", channel, null, null,
                            controllerReady && ready);
                }
            }
            for (var managed : peers.values()) {
                String role = managed.active.path("role").asText();
                if (external && external(managed)) continue;
                if (gb ? !("GB_LOWER".equals(role) || "GB_DEVICE".equals(role)) : !"ONVIF_DEVICE".equals(role)) continue;
                var subject = target(scene, "PEER", managed.peerId);
                var binding = managed.bindingsByUpper.get(control.peerId);
                if (binding != null) {
                    if (external && (channel == null || find(binding.path("sharedChannels"), "channelId", channel) != null)) {
                        add(rows, protocol, subject, controller, "EXTERNAL", channel, binding, null, controllerReady);
                    }
                } else if (candidates && channel == null) {
                    boolean ready = external(managed) || "READY".equals(managed.state);
                    add(rows, protocol, subject, controller, external || external(managed) ? "EXTERNAL" : "LOCAL",
                            null, null, null, controllerReady && ready);
                }
            }
        }
        return rows.values().stream().filter(r -> matches(r.path("pair"), "DEVICE", deviceId))
                .filter(r -> matches(r.path("pair"), "PEER", peerId)).toList();
    }

    private static boolean external(PeerRecord peer) {
        return "EXTERNAL".equals(peer.active.path("source").asText());
    }

    private static boolean shared(JsonNode registration, String channel) {
        if (find(registration.at("/state/sharedChannels"), "channelId", channel) != null) return true;
        for (JsonNode item : registration.path("catalogChannels")) {
            if (channel.equals(item.at("/target/id").asText())) return true;
        }
        return false;
    }

    private static boolean contains(JsonNode items, String value) {
        for (JsonNode item : items) if (value.equals(item.asText())) return true;
        return false;
    }

    private static JsonNode find(JsonNode items, String key, String id) {
        for (JsonNode item : items) if (id.equals(item.path(key).asText())) return item;
        return null;
    }

    public static boolean matches(JsonNode pair, String kind, String id) {
        if (id == null) return true;
        for (String side : List.of("initiator", "responder")) {
            var endpoint = pair.path(side);
            if (kind.equals(endpoint.path("kind").asText()) && id.equals(endpoint.path("id").asText())) return true;
        }
        return false;
    }

    private static ObjectNode target(String scene, String kind, String id) {
        return StrictJson.obj().put("sceneId", scene).put("kind", kind).put("id", id);
    }

    private static void add(Map<String, ObjectNode> result, String protocol, JsonNode managed, JsonNode control,
                            String source, String channel, JsonNode binding, JsonNode observed, boolean ready) {
        boolean gb = "GB28181".equals(protocol);
        var pair = StrictJson.obj().put("protocol", protocol);
        pair.set("initiator", (gb ? managed : control).deepCopy());
        pair.set("responder", (gb ? control : managed).deepCopy());
        if (channel != null) pair.put("channelId", channel);
        String state = binding == null ? (ready ? "UNTRIED" : "OFFLINE") : switch (binding.path("state").asText()) {
            case "REGISTERED" -> ready ? "READY" : "OFFLINE";
            case "REJECTED" -> "FAILED";
            case "EXPIRED" -> "EXPIRED";
            case "MANUAL_OFF" -> "OFFLINE";
            default -> "UNTRIED";
        };
        var row = StrictJson.obj().put("source", source).put("state", state)
                .put("eligible", ready && (binding == null || "READY".equals(state)));
        row.set("pair", pair);
        if (binding != null) {
            row.put("bindingId", binding.path("bindingId").asText());
            if (binding.has("issue")) row.set("issue", binding.get("issue").deepCopy());
            if (binding.has("lastAckAt")) row.put("lastAt", binding.path("lastAckAt").asText());
        }
        if (observed != null) {
            for (String key : List.of("runId", "upperGeneration", "leaseId", "origin", "resolvedRole")) {
                if (observed.hasNonNull(key)) row.set(key, observed.get(key).deepCopy());
            }
            if (observed.hasNonNull("leaseId") && "EXTERNAL".equals(source)) {
                pair.put("leaseId", observed.path("leaseId").asText());
                if (observed.hasNonNull("resolvedRole")) pair.put("managedRole", observed.path("resolvedRole").asText());
            }
        }
        String id = identity(pair);
        row.put("relationId", id);
        result.putIfAbsent(id, row);
    }
}
