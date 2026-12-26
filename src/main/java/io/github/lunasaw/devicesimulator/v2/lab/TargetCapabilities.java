package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static io.github.lunasaw.devicesimulator.v2.lab.LabPairPolicy.*;

/** Evaluates the same write guards for a capability lookup. Never starts a protocol exchange. */
final class TargetCapabilities {
    private static final Set<String> CONTROL = Set.of("query", "remotePtz", "play", "remoteDevice",
            "subscribe", "playbackControl", "subscriptionControl");
    private static final Set<String> PEER_ACTIONS = Set.of("peerPower", "registrations", "discover", "lowerRegistration",
            "peer", "configurePeer", "deletePeer", "applyPeer");
    private final LabService labs;
    private final LabPairPolicy policy;
    private final DeviceService devices;
    private final PeerService peers;

    TargetCapabilities(LabService labs, LabPairPolicy policy, DeviceService devices, PeerService peers) {
        this.labs = labs;
        this.policy = policy;
        this.devices = devices;
        this.peers = peers;
    }

    void check(Map<String, String> q, ObjectNode result) {
        String action = result.path("action").asText();
        boolean selected = q.containsKey("labId") || q.containsKey("deviceId") || q.containsKey("peerId")
                || q.containsKey("managedPeerId") || q.containsKey("channelId") || q.containsKey("leaseId");
        if (!selected) return;
        String scene = q.get("sceneId");
        if (scene == null) throw prerequisite("指定目标时请提供所属场景");
        if (PEER_ACTIONS.contains(action) && !q.containsKey("labId")) {
            checkPeer(scene, q, action, result);
            return;
        }
        if (!CONTROL.contains(action) && !Set.of("registration", "stopSession", "openLab", "quickPair").contains(action)) {
            if (result.path("path").asText().contains("{deviceId}")) {
                if (!q.containsKey("deviceId")) throw prerequisite("请选择本实例设备");
                ObjectNode device = devices.deviceSnapshot(scene, q.get("deviceId"));
                if (result.path("path").asText().contains("{channelId}")) {
                    if (!q.containsKey("channelId")) throw prerequisite("请选择设备通道");
                    deviceChannel(device, q.get("channelId"));
                }
            }
            if (PEER_ACTIONS.contains(action)) checkPeer(scene, q, action, result);
            return;
        }
        String labId = q.get("labId");
        ObjectNode lab = labId == null ? null : labs.getLab(scene, labId);
        if (lab != null && lab.has("closedAt") && !"stopSession".equals(action)) throw V2Exception.expired("实验室视图已关闭");
        Pair pair;
        if ("quickPair".equals(action)) {
            pair = quickSelection(scene, q, lab, result);
            if (pair == null) return; // The write can prepare the missing local controller.
        } else {
            pair = policy.resolve(scene, lab == null ? selectedPair(scene, q) : (ObjectNode) lab.get("pair"));
        }
        ObjectNode spec = pair.spec();
        Endpoint actor = "registration".equals(action) ? pair.managed() : pair.controller();
        result.put("role", actor.role()).put("source", actor.source()).put("protocol", pair.protocol());
        result.set("target", pair.managed().target().deepCopy());
        checkFilter(q, "protocol", pair.protocol());
        checkFilter(q, "role", actor.role());
        checkFilter(q, "source", actor.source());
        checkFilter(q, "peerId", pair.controller().id());
        checkFilter(q, "deviceId", pair.managed().device() ? pair.managed().id() : null);
        checkFilter(q, "managedPeerId", pair.managed().device() ? null : pair.managed().id());
        checkFilter(q, "channelId", pair.channel());
        checkFilter(q, "leaseId", pair.registration() == null ? null : pair.registration().path("leaseId").asText());
        checkFilter(q, "profileToken", spec.has("profileToken") ? spec.path("profileToken").asText() : q.get("profileToken"));
        if (q.containsKey("networkMode")) {
            String mode = pair.managed().active().at("/network/mode").asText(
                    pair.controller().active().at("/network/mode").asText(null));
            checkFilter(q, "networkMode", mode);
        }
        if (q.containsKey("sipTransport")) {
            if (!pair.gb()) throw unsupported("ONVIF 不使用 SIP 传输");
            String effectiveSip = resolveSipTransport(pair);
            if (!effectiveSip.equals(q.get("sipTransport"))) throw unsupported("所选传输与当前 SIP 端点不匹配");
        }
        if (q.containsKey("profile") || q.containsKey("profileToken")) {
            if (pair.gb()) throw mismatch("国标不使用 ONVIF Profile");
            if (q.containsKey("profile")) {
                checkProfile(q.get("profile"), pair.managed().active(), pair.controller().active(), result);
            }
        }
        if (q.containsKey("version")) {
            if (!pair.gb()) throw mismatch("ONVIF 不使用国标版本");
            String version = pair.controller().active().path("version").asText(null);
            if (version != null) checkFilter(q, "version", version);
        }
        if ("registration".equals(action)) {
            if (!pair.gb() || !pair.managed().device()) throw mismatch("仅本地国标设备可对上级执行注册");
            resolveSipTransport(pair);
            pair.managed().requireReady(true);
            for (JsonNode b : pair.managed().status().path("bindings")) {
                if (pair.controller().id().equals(b.path("peerId").asText())) return;
            }
            throw prerequisite("请先配置该上级的绑定");
        }
        if ("stopSession".equals(action)) {
            if (lab == null || labs.listSessions(scene, null, labId, null).stream()
                    .noneMatch(s -> !"RELEASED".equals(s.path("state").asText()))) throw prerequisite("没有可释放的会话");
            return;
        }
        if (!CONTROL.contains(action)) return;
        ObjectNode body = StrictJson.obj();
        if (q.containsKey("mediaTransport")) body.put("transport", q.get("mediaTransport"));
        if (q.containsKey("mediaEngine")) body.put("mediaEngine", q.get("mediaEngine"));
        if (q.containsKey("profileToken")) body.put("profileToken", q.get("profileToken"));
        Route route = lab == null ? policy.authorize(pair, action, body) : labs.authorize(scene, labId, action, body);
        if (route.channel() != null) result.set("target", route.channelTarget());
        if ("playbackControl".equals(action) && (lab == null || labs.listSessions(scene, null, labId, null).stream()
                .noneMatch(s -> "REPLAY".equals(s.path("type").asText())
                        && Set.of("ACTIVE", "PAUSED").contains(s.path("state").asText())))) {
            throw prerequisite("没有可控制的回放会话");
        }
        if ("subscriptionControl".equals(action) && (lab == null || labs.listSubscriptions(scene, labId, "ACTIVE").isEmpty())) {
            throw prerequisite("没有活动订阅");
        }
    }

    private Pair quickSelection(String scene, Map<String, String> q, ObjectNode lab, ObjectNode result) {
        ObjectNode spec = lab == null ? null : (ObjectNode) lab.get("pair");
        if (spec == null && q.containsKey("peerId")) spec = selectedPair(scene, q);
        String protocol = spec == null ? q.get("protocol") : spec.path("protocol").asText();
        if (protocol == null) {
            if (!q.containsKey("role")) throw prerequisite("请选择快捷配对的协议或控制端角色");
            protocol = "ONVIF_CLIENT".equals(q.get("role")) ? "ONVIF" : "GB28181";
        }
        String role = q.getOrDefault("role", controllerRole(protocol));
        ObjectNode subject = spec == null ? selectedSubject(scene, q) : managedTarget(spec).deepCopy();
        String channel = spec == null ? q.get("channelId") : spec.path("channelId").asText(null);
        if (channel != null) subject.put("channelId", channel);
        Quick quick = policy.quick(scene, protocol, role, subject);
        if (spec != null) {
            if (!controllerTarget(spec).path("id").asText().equals(quick.controllerId())) {
                throw mismatch("快捷配对仅能使用对应的本地控制端");
            }
            return policy.resolve(scene, spec);
        }
        if (quick.selected() != null) return quick.selected();

        checkFilter(q, "source", "LOCAL");
        checkFilter(q, "leaseId", null);
        checkFilter(q, "networkMode", quick.subject().active().at("/network/mode").asText(null));
        if (q.containsKey("sipTransport")) {
            String requestedTr = q.get("sipTransport");
            String subjectTr = quick.subject().active().at("/network/transport").asText("UDP");
            if (!"GB28181".equals(protocol) || !Set.of("UDP", "TCP").contains(requestedTr)
                    || !subjectTr.equals(requestedTr)) {
                throw unsupported("所选传输与当前 SIP 端点不匹配");
            }
        }
        if (q.containsKey("profile")) {
            if (!"ONVIF".equals(protocol)) throw mismatch("国标不使用 ONVIF Profile");
            checkProfile(q.get("profile"), quick.subject().active(), StrictJson.obj(), result);
        }
        result.put("role", role).put("source", "LOCAL").put("protocol", protocol);
        result.set("target", quick.managed().deepCopy());
        return null;
    }

    private static void checkProfile(String profile, JsonNode managed, JsonNode controller, ObjectNode result) {
        JsonNode selected = controller.path("profiles");
        if (!Set.of("S", "T", "G").contains(profile) || !hasProfile(managed.path("profiles"), profile)
                || (!selected.isEmpty() && !hasProfile(selected, profile))) {
            throw unsupported("所选 ONVIF Profile 不在设备与客户端共同支持的范围内");
        }
        result.putArray("profiles").add(profile);
    }

    private static boolean hasProfile(JsonNode profiles, String profile) {
        for (JsonNode item : profiles) if (profile.equals(item.asText())) return true;
        return false;
    }

    private static ObjectNode selectedSubject(String scene, Map<String, String> q) {
        if (q.containsKey("deviceId") == q.containsKey("managedPeerId")) throw prerequisite("请选择唯一的被管端");
        return q.containsKey("deviceId") ? target(scene, "DEVICE", q.get("deviceId"))
                : target(scene, "PEER", q.get("managedPeerId"));
    }

    private ObjectNode selectedPair(String scene, Map<String, String> q) {
        String peerId = q.get("peerId");
        if (peerId == null) throw prerequisite("请选择控制端");
        ObjectNode subject = selectedSubject(scene, q);
        String role = peers.getPeer(scene, peerId).at("/active/role").asText();
        String protocol = q.getOrDefault("protocol", "ONVIF_CLIENT".equals(role) ? "ONVIF" : "GB28181");
        ObjectNode spec = pair(protocol, subject, target(scene, "PEER", peerId), q.get("channelId"));
        if (q.containsKey("leaseId")) spec.put("leaseId", q.get("leaseId"));
        return spec;
    }

    private void checkPeer(String scene, Map<String, String> q, String action, ObjectNode result) {
        String peerId = q.get("peerId");
        if (peerId == null && q.containsKey("labId")) {
            peerId = controllerTarget((ObjectNode) labs.getLab(scene, q.get("labId")).get("pair")).path("id").asText();
        }
        if (peerId == null) throw prerequisite("请选择测试端");
        JsonNode peer = peers.getPeer(scene, peerId);
        String role = peer.at("/active/role").asText();
        String source = peer.at("/active/source").asText();
        String protocol = role.startsWith("ONVIF") ? "ONVIF" : "GB28181";
        result.set("target", target(scene, "PEER", peerId));
        result.put("role", role).put("source", source).put("protocol", protocol);
        checkFilter(q, "role", role);
        checkFilter(q, "source", source);
        checkFilter(q, "protocol", protocol);
        if (Set.of("peerPower", "registrations", "lowerRegistration", "discover").contains(action)
                && !"LOCAL".equals(source)) throw mismatch("外部引用仅允许维护本地档案");
        if ("discover".equals(action) && !"ONVIF_CLIENT".equals(role)) throw mismatch("仅 ONVIF 客户端可发现设备");
        if ("lowerRegistration".equals(action) && !"GB_LOWER".equals(role)) throw mismatch("仅国标下级可配置向上注册");
        if ("registrations".equals(action) && !"GB28181".equals(protocol)) throw mismatch("ONVIF 无国标注册表");
        if (Set.of("discover", "lowerRegistration").contains(action) && !"READY".equals(peer.at("/status/state").asText())) {
            throw prerequisite("本地测试端未启动");
        }
        if ("lowerRegistration".equals(action) && peer.at("/status/bindings").isEmpty()) throw prerequisite("请先关联上级");
    }

    private static void checkFilter(Map<String, String> q, String field, String actual) {
        if (q.containsKey(field) && !Objects.equals(q.get(field), actual)) {
            throw V2Exception.targetDenied(field + " 与所选目标不一致");
        }
    }
}
