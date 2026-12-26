package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService.PeerRecord;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects one upper generation. A configured identity alone is never evidence of a network registration. */
final class RegistrationIndex {
    private RegistrationIndex() {}

    static List<ObjectNode> rows(PeerRecord upper, List<ObjectNode> devices, Collection<PeerRecord> peers,
                                 String runId, PeerProtocolGateway gateway, java.util.function.Function<String, ObjectNode> endpoint) {
        String role = upper.active.path("role").asText();
        if (!"LOCAL".equals(upper.active.path("source").asText())) return List.of();
        if ("GB_LOWER".equals(role)) {
            return upper.bindingsByUpper.values().stream().map(binding -> {
                String id = binding.path("peerId").asText();
                var target = target(upper.sceneId, "PEER", id);
                return configured(target, binding, "LOCAL_LOWER", "GB_LOWER", id);
            }).toList();
        }
        if (!"GB_UPPER".equals(role)) return List.of();
        List<ObjectNode> result = new ArrayList<>();
        Map<String, ObjectNode> leases = new LinkedHashMap<>();
        if (upper.generation > 0) {
            for (ObjectNode row : gateway.registrations(upper.peerId, upper.generation)) {
                if (!upper.peerId.equals(row.path("upperPeerId").asText())
                        || !upper.sceneId.equals(row.at("/target/sceneId").asText())
                        || !runId.equals(row.path("runId").asText())
                        || row.path("upperGeneration").asLong() != upper.generation
                        || !row.hasNonNull("leaseId")) continue;
                leases.putIfAbsent(row.path("leaseId").asText(), row.deepCopy());
            }
        }
        for (ObjectNode device : devices) {
            ObjectNode target = target(upper.sceneId, "DEVICE", device.at("/status/deviceId").asText());
            for (JsonNode binding : device.at("/status/bindings")) {
                if (upper.peerId.equals(binding.path("peerId").asText())) {
                    result.add(local(upper, target, binding, "LOCAL_DEVICE", "GB_DEVICE", leases, gateway));
                }
            }
        }
        for (PeerRecord peer : peers) {
            JsonNode binding = peer.bindingsByUpper.get(upper.peerId);
            if (binding == null || !"GB_LOWER".equals(peer.active.path("role").asText())
                    || !"LOCAL".equals(peer.active.path("source").asText())) continue;
            result.add(local(upper, target(upper.sceneId, "PEER", peer.peerId), binding,
                    "LOCAL_LOWER", "GB_LOWER", leases, gateway));
        }
        for (var wire : leases.values()) {
            if ("DYNAMIC_EXTERNAL".equals(wire.path("origin").asText())) {
                var profile = uniqueExternal(wire, upper.peerId, peers, endpoint);
                if (profile != null) {
                    wire.put("origin", "EXTERNAL_PEER").put("resolvedRole", profile.active.path("role").asText());
                    wire.set("target", target(profile.sceneId, "PEER", profile.peerId));
                    if (wire.path("catalogChannels").isArray()) {
                        for (JsonNode item : wire.path("catalogChannels")) {
                            if (item instanceof ObjectNode entry && entry.path("target") instanceof ObjectNode t
                                    && "CHANNEL".equals(t.path("kind").asText())) {
                                t.remove("deviceId");
                                t.put("peerId", profile.peerId);
                            }
                        }
                    }
                }
            }
            result.add(wire);
        }
        return result;
    }

    /** Match exact configured wire identity across targetRef, direct address, and passive (upperPeerId, gbId) branches. */
    static List<PeerRecord> matchingExternalPeers(ObjectNode wire, String upperPeerId, Collection<PeerRecord> peers,
                                                  java.util.function.Function<String, ObjectNode> endpoint) {
        String source = wire.at("/remoteAddress/ip").asText() + ":" + wire.at("/remoteAddress/port").asInt(-1);
        String wireGbId = wire.path("deviceGbId").asText("");
        String wireTransport = wire.path("transport").asText("UDP");
        List<PeerRecord> matches = new ArrayList<>();
        for (var peer : peers) {
            var cfg = peer.active;
            String role = cfg.path("role").asText();
            if (!"EXTERNAL".equals(cfg.path("source").asText())
                    || !("GB_DEVICE".equals(role) || "GB_LOWER".equals(role))
                    || !cfg.hasNonNull("gbId") || !wireGbId.equals(cfg.path("gbId").asText())
                    || !wireTransport.equals(cfg.path("transport").asText("UDP"))) continue;
            if (cfg.hasNonNull("targetRef")) {
                var alias = endpoint.apply(cfg.path("targetRef").asText());
                if (alias != null && role.equals(alias.path("role").asText())
                        && source.equals(alias.path("address").asText())) {
                    matches.add(peer);
                }
            } else if (cfg.hasNonNull("address") && cfg.path("address").isObject()) {
                String addr = cfg.at("/address/ip").asText() + ":" + cfg.at("/address/port").asInt(-1);
                if (source.equals(addr)) {
                    matches.add(peer);
                }
            } else if (cfg.hasNonNull("upperPeerId")) {
                if (upperPeerId.equals(cfg.path("upperPeerId").asText())) {
                    matches.add(peer);
                }
            }
        }
        return matches;
    }

    /** Match exact configured wire identity and the observed source. Never classify by an ID prefix. */
    private static PeerRecord uniqueExternal(ObjectNode wire, String upperPeerId, Collection<PeerRecord> peers,
                                             java.util.function.Function<String, ObjectNode> endpoint) {
        List<PeerRecord> matches = matchingExternalPeers(wire, upperPeerId, peers, endpoint);
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static ObjectNode target(String scene, String kind, String id) {
        return StrictJson.obj().put("kind", kind).put("id", id).put("sceneId", scene);
    }

    private static ObjectNode configured(ObjectNode target, JsonNode binding, String origin, String role, String upper) {
        var row = StrictJson.obj().put("origin", origin).put("resolvedRole", role).put("upperPeerId", upper)
                .put("deviceGbId", binding.path("gbId").asText())
                .put("authenticated", false).put("channelCount", binding.path("sharedChannels").size());
        row.set("target", target);
        row.set("state", binding.deepCopy());
        return row;
    }

    private static ObjectNode local(PeerRecord upper, ObjectNode target, JsonNode binding, String origin,
                                     String role, Map<String, ObjectNode> leases, PeerProtocolGateway gateway) {
        ObjectNode row = configured(target, binding, origin, role, upper.peerId);
        ObjectNode state = (ObjectNode) row.get("state");
        String id = target.path("id").asText();
        String gbId = binding.path("gbId").asText();
        for (var it = leases.values().iterator(); it.hasNext();) {
            ObjectNode wire = it.next();
            if (!gbId.equals(wire.path("deviceGbId").asText())) continue;
            if (!gateway.matchesLocalRegistration(id, role, binding.path("generation").asLong(), wire)) continue;
            it.remove();
            for (String key : List.of("runId", "upperGeneration", "leaseId", "remoteAddress", "authenticated",
                    "expiresAt", "transport", "lastHeartbeatAt", "lastInteractionAt", "alarmCount",
                    "catalogComplete", "catalogChannels")) {
                if (wire.has(key)) row.set(key, wire.get(key).deepCopy());
            }
            JsonNode observed = wire.path("state");
            for (String key : List.of("leaseId", "upperGeneration", "expiresAt", "transport", "lastHeartbeatAt", "lastAckAt")) {
                if (observed.has(key)) state.set(key, observed.get(key).deepCopy());
            }
            if ("REGISTERED".equals(state.path("state").asText())) {
                state.put("state", observed.path("state").asText());
                if (!"PAUSED".equals(state.path("heartbeat").asText())) state.put("heartbeat", observed.path("heartbeat").asText());
            }
            return row;
        }
        if ("REGISTERED".equals(state.path("state").asText())
                && (gateway.authoritativeRegistrations() || !"READY".equals(upper.state))) {
            state.put("state", "EXPIRED").put("heartbeat", "STALE");
            state.set("issue", StrictJson.obj().put("code", "EXPIRED").put("phase", "REGISTER")
                    .put("message", "本代上级无有效租约").put("retryable", true).put("next", "请重新注册"));
        }
        return row;
    }

    static void projectStatus(ObjectNode status, List<ObjectNode> rows) {
        int online = 0;
        int channels = 0;
        int alarms = 0;
        for (var row : rows) {
            if ("REGISTERED".equals(row.at("/state/state").asText())) {
                online++;
                channels += row.path("channelCount").asInt();
            }
            alarms += row.path("alarmCount").asInt();
            for (String key : List.of("lastHeartbeatAt", "lastInteractionAt")) {
                if (!row.has(key)) continue;
                String time = row.path(key).asText();
                if (!status.has(key) || Instant.parse(time).isAfter(Instant.parse(status.path(key).asText()))) {
                    status.put(key, time);
                }
            }
        }
        status.put("registeredCount", online).put("channelCount", channels).put("alarmCount", alarms);
    }
}
