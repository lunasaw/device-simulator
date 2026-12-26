package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.*;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Manages local/external peers (GB_UPPER, GB_LOWER, GB_DEVICE, ONVIF_CLIENT, ONVIF_DEVICE), discovery, registrations, and relations. */
public final class PeerService {
    static final class PeerRecord {
        final String sceneId;
        final String peerId;
        ObjectNode saved;
        ObjectNode active;
        long revision;
        long activeRevision;
        String applyState = "ACTIVE";
        long generation;
        String state;
        final Map<String, ObjectNode> bindingsByUpper = new LinkedHashMap<>();
        final Map<String, String> bindingIdByUpper = new LinkedHashMap<>();
        int discoveredCount;
        int visitedCount;

        PeerRecord(String sceneId, String peerId, ObjectNode config) {
            this.sceneId = sceneId;
            this.peerId = peerId;
            this.saved = config.deepCopy();
            this.active = config.deepCopy();
            this.revision = 1L;
            this.activeRevision = 1L;
            this.state = "EXTERNAL".equals(config.path("source").asText()) ? "EXTERNAL" : "STOPPED";
        }
    }

    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final DeploymentPolicy policy;
    private final SceneService scenes;
    private final DeviceService devices;
    private final ResourceRegistry ports;
    private final PeerProtocolGateway gateway;
    private final Map<String, Map<String, PeerRecord>> byScene = new LinkedHashMap<>();
    private final AtomicLong peerSeq = new AtomicLong();
    private final AtomicLong bindSeq = new AtomicLong();

    public PeerService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SettingsService settings,
                       DeploymentPolicy policy, SceneService scenes, DeviceService devices,
                       ResourceRegistry ports, PeerProtocolGateway gateway) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.policy = policy;
        this.scenes = scenes;
        this.devices = devices;
        this.ports = ports;
        this.gateway = gateway == null ? PeerProtocolGateway.defaultLocalGateway() : gateway;
        reloadFromDisk();
    }

    public synchronized void reloadFromDisk() {
        byScene.clear();
        long max = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path pDir = store.resolveScene(sid, "peers");
            Map<String, PeerRecord> map = new LinkedHashMap<>();
            if (Files.isDirectory(pDir)) {
                try (var files = Files.list(pDir)) {
                    for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                        ObjectNode doc = store.readObject(f);
                        if (doc == null) continue;
                        String pid = doc.path("peerId").asText();
                        PeerRecord rec = new PeerRecord(sid, pid, (ObjectNode) doc.path("active"));
                        rec.saved = (ObjectNode) doc.path("saved").deepCopy();
                        rec.active = (ObjectNode) doc.path("active").deepCopy();
                        rec.revision = doc.path("revision").asLong(1L);
                        rec.activeRevision = doc.path("activeRevision").asLong(1L);
                        rec.applyState = doc.path("applyState").asText("ACTIVE");
                        syncLowerBindingsLocked(rec);
                        map.put(pid, rec);
                        if (pid.startsWith("P")) {
                            try { max = Math.max(max, Long.parseLong(pid.substring(1))); } catch (NumberFormatException ignored) {}
                        }
                    }
                } catch (IOException e) {
                    throw V2Exception.persistFailed("加载测试端配置失败: " + sid);
                }
            }
            byScene.put(sid, map);
        }
        peerSeq.set(max);
    }

    public synchronized int countPeers(String sceneId) {
        return byScene.getOrDefault(sceneId, Map.of()).size();
    }

    private PeerRecord requireRecord(String sceneId, String peerId) {
        scenes.requireExists(sceneId);
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null) throw V2Exception.notFound("场景 " + sceneId + " 中未找到测试端: " + peerId);
        return rec;
    }

    public synchronized ObjectNode getPeer(String sceneId, String peerId) {
        return toPeerView(requireRecord(sceneId, peerId));
    }

    public synchronized List<ObjectNode> listPeers(String sceneId, String source, String role, String state, String search) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (source != null && !source.equals(rec.active.path("source").asText())) continue;
            if (role != null && !role.equals(rec.active.path("role").asText())) continue;
            if (state != null && !state.equals(rec.state)) continue;
            if (search != null && !rec.active.path("name").asText().contains(search) && !rec.peerId.equals(search)) continue;
            out.add(toPeerView(rec));
        }
        out.sort(Comparator.comparing(n -> n.path("status").path("peerId").asText()));
        return out;
    }

    public synchronized String createPeerDirectly(String sceneId, ObjectNode cfg, boolean startNow) {
        validatePeerConfig(cfg);
        String id = "P" + peerSeq.incrementAndGet();
        PeerRecord rec = new PeerRecord(sceneId, id, cfg);
        syncLowerBindingsLocked(rec);
        byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(id, rec);
        persistPeerLocked(rec);
        if (startNow && "LOCAL".equals(cfg.path("source").asText())) startPeerLocked(rec);
        return id;
    }

    public ObjectNode createPeer(OperationEngine ops, String requestId, String fingerprint,
                                 String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "createPeer", List.of(target), () -> {
            scenes.requireExists(sceneId);
            validatePeerConfig(body);
        }, handle -> {
            synchronized (this) {
                String id = "P" + peerSeq.incrementAndGet();
                PeerRecord rec = new PeerRecord(sceneId, id, body);
                syncLowerBindingsLocked(rec);
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(id, rec);
                persistPeerLocked(rec);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "PEER").put("id", id).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("peerId", id, "sceneId", sceneId));
            }
        });
    }

    public synchronized ObjectNode previewConfigure(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        PeerRecord rec = requireRecord(sceneId, peerId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
        ObjectNode nextCfg = (ObjectNode) body.path("config");
        if (!rec.saved.path("source").asText().equals(nextCfg.path("source").asText())
                || !rec.saved.path("role").asText().equals(nextCfg.path("role").asText())) {
            throw V2Exception.invalidInput("测试端不可更换 source 或 role", "/config/role");
        }
        validatePeerConfig(nextCfg);
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("configurePeer", bodyFp, "cfgpeer:" + sceneId + ":" + peerId + ":" + rec.revision,
                true, false, false, List.of(target), List.of(), RevisionGuard.diff(rec.saved, nextCfg),
                List.of(), List.of(), List.of(), List.of(rev),
                "NOW".equals(body.path("apply").asText()) ? "IMMEDIATE" : "DEFERRED", false, null);
    }

    public ObjectNode executeConfigure(OperationEngine ops, String requestId, String fingerprint,
                                       String sceneId, String peerId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "configurePeer", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
                plans.verify(planId, "configurePeer", fingerprint, "cfgpeer:" + sceneId + ":" + peerId + ":" + rec.revision, false);
                validatePeerConfig((ObjectNode) body.path("config"));
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                ObjectNode nextCfg = (ObjectNode) body.path("config").deepCopy();
                rec.saved = nextCfg.deepCopy();
                rec.revision++;
                if ("LATER".equals(body.path("apply").asText())) {
                    rec.applyState = "PENDING";
                    persistPeerLocked(rec);
                    ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "PENDING");
                    res.set("target", target.deepCopy());
                    return OperationEngine.Outcome.succeeded("PENDING", List.of(res), Map.of("peerId", peerId));
                }
                ObjectNode prevActive = rec.active.deepCopy();
                rec.active = nextCfg.deepCopy();
                rec.activeRevision = rec.revision;
                rec.applyState = "ACTIVE";
                syncLowerBindingsLocked(rec);
                if ("LOCAL".equals(rec.active.path("source").asText())
                        && "READY".equals(rec.state)
                        && peerBindConfigChanged(prevActive, rec.active)) {
                    try {
                        rebindPeerLocked(rec, prevActive);
                    } catch (RuntimeException ex) {
                        rec.active = prevActive.deepCopy();
                        rec.saved = prevActive.deepCopy();
                        rec.revision++;
                        rec.activeRevision = rec.revision;
                        rec.applyState = "ROLLED_BACK";
                        syncLowerBindingsLocked(rec);
                        persistPeerLocked(rec);
                        ObjectNode issue = V2Exception.of(200, "APPLY_FAILED",
                                "重新绑定测试端失败，已回退原有效配置: " + ex.getMessage(),
                                "APPLY", true, "检查绑定地址、端口占用与 v2.allowPrivate 配置").toIssueNode();
                        ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
                        res.set("target", target.deepCopy());
                        res.set("issue", issue.deepCopy());
                        return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
                    }
                }
                persistPeerLocked(rec);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
            }
        });
    }

    public synchronized ObjectNode previewApply(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        PeerRecord rec = requireRecord(sceneId, peerId);
        RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("applyPeer", bodyFp, "applypeer:" + sceneId + ":" + peerId + ":" + rec.revision,
                true, false, false, List.of(target), List.of(), RevisionGuard.diff(rec.active, rec.saved),
                List.of(), List.of(), List.of(), List.of(rev), "IMMEDIATE", false, null);
    }

    public ObjectNode executeApply(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String peerId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "applyPeer", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
                plans.verify(planId, "applyPeer", fingerprint, "applypeer:" + sceneId + ":" + peerId + ":" + rec.revision, false);
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if ("DISCARD".equals(body.path("action").asText())) {
                    rec.saved = rec.active.deepCopy();
                    rec.revision++;
                    rec.activeRevision = rec.revision;
                } else {
                    ObjectNode prevActive = rec.active.deepCopy();
                    rec.active = rec.saved.deepCopy();
                    rec.activeRevision = rec.revision;
                    syncLowerBindingsLocked(rec);
                    if ("LOCAL".equals(rec.active.path("source").asText())
                            && "READY".equals(rec.state)
                            && peerBindConfigChanged(prevActive, rec.active)) {
                        try {
                            rebindPeerLocked(rec, prevActive);
                        } catch (RuntimeException ex) {
                            rec.active = prevActive.deepCopy();
                            rec.saved = prevActive.deepCopy();
                            rec.revision++;
                            rec.activeRevision = rec.revision;
                            rec.applyState = "ROLLED_BACK";
                            syncLowerBindingsLocked(rec);
                            persistPeerLocked(rec);
                            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED",
                                    "应用待生效测试端配置失败，已回退原有效配置: " + ex.getMessage(),
                                    "APPLY", true, "检查绑定地址、端口占用与 v2.allowPrivate 配置").toIssueNode();
                            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
                            res.set("target", target.deepCopy());
                            res.set("issue", issue.deepCopy());
                            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
                        }
                    }
                }
                rec.applyState = "ACTIVE";
                persistPeerLocked(rec);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
            }
        });
    }

    public ObjectNode peerPower(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String peerId, String action) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "peerPower", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if ("EXTERNAL".equals(rec.active.path("source").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "外部目标不支持本地启停", "仅本地测试端可执行 peerPower");
                }
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if ("START".equals(action)) startPeerLocked(rec);
                else if ("STOP".equals(action)) stopPeerLocked(rec);
                else { stopPeerLocked(rec); startPeerLocked(rec); }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
            }
        });
    }

    public ObjectNode lowerRegistration(OperationEngine ops, String requestId, String fingerprint,
                                        String sceneId, String peerId, String bindingId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "BINDING").put("id", bindingId).put("sceneId", sceneId).put("peerId", peerId);
        return ops.submit(requestId, fingerprint, "lowerRegistration", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if (!"LOCAL".equals(rec.active.path("source").asText()) || !"GB_LOWER".equals(rec.active.path("role").asText())) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "仅本地模拟下级支持 lowerRegistration", "请选择本地 GB_LOWER");
                }
                findLowerBindingLocked(rec, bindingId);
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                ObjectNode b = findLowerBindingLocked(rec, bindingId);
                String action = body.path("action").asText();
                switch (action) {
                    case "REGISTER", "RENEW" -> {
                        ObjectNode upperCfg = null;
                        String targetPeerId = b.path("peerId").asText();
                        for (JsonNode up : rec.active.path("uppers")) {
                            if (targetPeerId.equals(up.path("peerId").asText())) {
                                upperCfg = (ObjectNode) up;
                                break;
                            }
                        }
                        var reg = gateway.registerLowerBinding(peerId, bindingId, upperCfg, rec.generation);
                        b.put("state", reg.state()).put("heartbeat", reg.heartbeat());
                        if (reg.issue() == null && "REGISTERED".equals(reg.state())) {
                            b.put("lastAckAt", StrictJson.nowUtc());
                            b.remove("issue");
                        } else if (reg.issue() != null) {
                            b.set("issue", reg.issue().deepCopy());
                        } else {
                            b.remove("issue");
                        }
                    }
                    case "UNREGISTER" -> {
                        gateway.unregisterLowerBinding(peerId, bindingId, rec.generation);
                        b.put("state", "MANUAL_OFF").put("heartbeat", "NONE");
                    }
                    case "PAUSE_HEARTBEAT" -> {
                        gateway.setLowerHeartbeatPaused(peerId, bindingId, true, rec.generation);
                        b.put("heartbeat", "PAUSED");
                    }
                    case "RESUME_HEARTBEAT" -> {
                        gateway.setLowerHeartbeatPaused(peerId, bindingId, false, rec.generation);
                        b.put("heartbeat", "REGISTERED".equals(b.path("state").asText()) ? "FRESH" : "NONE");
                    }
                    default -> throw V2Exception.invalidInput("无效动作: " + action, "/action");
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
            }
        });
    }

    private List<String> referencingDeviceIdsLocked(String sceneId, String peerId) {
        List<String> ids = new ArrayList<>();
        for (ObjectNode dev : devices.listDevices(sceneId, null, null, null, null)) {
            for (JsonNode u : dev.path("saved").path("uppers")) {
                if (peerId.equals(u.path("peerId").asText())) {
                    ids.add(dev.path("status").path("deviceId").asText());
                    break;
                }
            }
        }
        return ids;
    }

    public synchronized ObjectNode previewDelete(String sceneId, String peerId, Long ifMatch, ObjectNode body, String bodyFp) {
        PeerRecord rec = requireRecord(sceneId, peerId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
        List<ObjectNode> issues = new ArrayList<>();
        List<String> refIds = referencingDeviceIdsLocked(sceneId, peerId);
        for (String did : refIds) {
            issues.add(V2Exception.resourceConflict("测试端仍被设备引用，请先解除绑定", "/peerId",
                    StrictJson.obj().put("kind", "DEVICE").put("id", did).put("sceneId", sceneId)).toIssueNode());
        }
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("deletePeer", bodyFp, "delpeer:" + sceneId + ":" + peerId + ":" + rec.revision + ":" + refIds,
                issues.isEmpty(), false, true, List.of(target), List.of(), StrictJson.arr(), issues, List.of(),
                List.of(), List.of(rev), "IMMEDIATE", true, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String peerId, Long ifMatch, String planId,
                                    boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "deletePeer", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                List<String> refIds = referencingDeviceIdsLocked(sceneId, peerId);
                plans.verify(planId, "deletePeer", fingerprint, "delpeer:" + sceneId + ":" + peerId + ":" + rec.revision + ":" + refIds, confirmed);
                if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除测试端必须 confirm=DELETE");
                if (!refIds.isEmpty()) {
                    throw V2Exception.resourceConflict("测试端仍被设备引用，禁止删除", "/peerId", target);
                }
            }
        }, handle -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if ("LOCAL".equals(rec.active.path("source").asText())) stopPeerLocked(rec);
                byScene.get(sceneId).remove(peerId);
                ports.releaseOwner(peerId);
                store.deleteIfExists(peerFile(sceneId, peerId));
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
            }
        });
    }

    public synchronized List<ObjectNode> registrations(String sceneId, String peerId) {
        PeerRecord rec = requireRecord(sceneId, peerId);
        List<ObjectNode> out = new ArrayList<>();
        String role = rec.active.path("role").asText();
        if ("GB_LOWER".equals(role)) {
            for (ObjectNode b : rec.bindingsByUpper.values()) {
                ObjectNode r = StrictJson.obj().put("authenticated", "REGISTERED".equals(b.path("state").asText()))
                        .put("channelCount", b.path("sharedChannels").size());
                r.set("target", StrictJson.obj().put("kind", "PEER").put("id", b.path("peerId").asText()).put("sceneId", sceneId));
                r.set("state", b.deepCopy());
                out.add(r);
            }
        } else if ("GB_UPPER".equals(role)) {
            for (ObjectNode dev : devices.listDevices(sceneId, null, null, null, null)) {
                for (JsonNode b : dev.path("status").path("bindings")) {
                    if (peerId.equals(b.path("peerId").asText())) {
                        ObjectNode r = StrictJson.obj()
                                .put("authenticated", "REGISTERED".equals(b.path("state").asText()))
                                .put("channelCount", b.path("sharedChannels").size());
                        r.set("target", StrictJson.obj().put("kind", "DEVICE")
                                .put("id", dev.path("status").path("deviceId").asText()).put("sceneId", sceneId));
                        r.set("state", b.deepCopy());
                        out.add(r);
                    }
                }
            }
        }
        return out;
    }

    public ObjectNode discover(OperationEngine ops, String requestId, String fingerprint,
                               String sceneId, String peerId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "discover", List.of(target), () -> {
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                if (!"LOCAL".equals(rec.active.path("source").asText())
                        || !"ONVIF_CLIENT".equals(rec.active.path("role").asText())
                        || !"READY".equals(rec.state)) {
                    throw V2Exception.unprocessable("PRECONDITION", "discover 仅限已就绪的本地 ONVIF_CLIENT", "先启动本地 ONVIF 客户端");
                }
                if (body.has("targetRef")) policy.validateTargetRef(body.path("targetRef").asText());
            }
        }, handle -> {
            String targetRef = body.path("targetRef").asText("loopback");
            int timeoutMs = body.path("timeoutMs").asInt(2000);
            List<ObjectNode> found = gateway.discoverOnvif(peerId, targetRef, timeoutMs);
            synchronized (this) {
                PeerRecord rec = requireRecord(sceneId, peerId);
                rec.discoveredCount += found.size();
            }
            for (ObjectNode ep : found) {
                ep.put("peerId", peerId).put("sceneId", sceneId);
                policy.registerDiscoveredEndpoint(ep);
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("peerId", peerId));
        });
    }

    public synchronized List<ObjectNode> relations(String sceneId, String deviceIdFilter, String channelIdFilter,
                                                 String peerIdFilter, boolean includeCandidates) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        var devs = devices.listDevices(sceneId, null, null, null, null);
        var peerList = new ArrayList<>(byScene.getOrDefault(sceneId, Map.of()).values());

        for (ObjectNode dev : devs) {
            String did = dev.path("status").path("deviceId").asText();
            if (deviceIdFilter != null && !deviceIdFilter.equals(did)) continue;
            String firstCh = dev.path("status").path("channels").size() > 0
                    ? dev.path("status").path("channels").get(0).path("channelId").asText() : "C1";
            String chId = channelIdFilter != null ? channelIdFilter : firstCh;
            Set<String> boundPeers = new HashSet<>();

            // Actual GB bindings: device -> upper peer
            for (JsonNode b : dev.path("status").path("bindings")) {
                String pid = b.path("peerId").asText();
                if (peerIdFilter != null && !peerIdFilter.equals(pid)) continue;
                boundPeers.add(pid);
                PeerRecord pRec = byScene.getOrDefault(sceneId, Map.of()).get(pid);
                String src = pRec == null ? "LOCAL" : pRec.active.path("source").asText("LOCAL");
                String bState = b.path("state").asText("IDLE");
                String rState = switch (bState) {
                    case "REGISTERED" -> "READY";
                    case "REJECTED" -> "FAILED";
                    case "EXPIRED" -> "EXPIRED";
                    case "MANUAL_OFF" -> "OFFLINE";
                    default -> "UNTRIED";
                };
                out.add(buildRelation("REL-" + did + "-" + pid, "GB28181",
                        StrictJson.obj().put("kind", "DEVICE").put("id", did).put("sceneId", sceneId),
                        StrictJson.obj().put("kind", "PEER").put("id", pid).put("sceneId", sceneId),
                        chId, src, rState, "READY".equals(rState) || "LOCAL".equals(src)));
            }

            // Candidate pairs if requested
            if (includeCandidates) {
                for (PeerRecord pRec : peerList) {
                    if (peerIdFilter != null && !peerIdFilter.equals(pRec.peerId)) continue;
                    String role = pRec.active.path("role").asText();
                    String src = pRec.active.path("source").asText();
                    if ("GB_UPPER".equals(role) && !boundPeers.contains(pRec.peerId)) {
                        out.add(buildRelation("CAND-GB-" + did + "-" + pRec.peerId, "GB28181",
                                StrictJson.obj().put("kind", "DEVICE").put("id", did).put("sceneId", sceneId),
                                StrictJson.obj().put("kind", "PEER").put("id", pRec.peerId).put("sceneId", sceneId),
                                chId, src, "UNTRIED", true));
                    } else if ("ONVIF_CLIENT".equals(role)) {
                        out.add(buildRelation("CAND-ONVIF-" + pRec.peerId + "-" + did, "ONVIF",
                                StrictJson.obj().put("kind", "PEER").put("id", pRec.peerId).put("sceneId", sceneId),
                                StrictJson.obj().put("kind", "DEVICE").put("id", did).put("sceneId", sceneId),
                                chId, src, "READY".equals(pRec.state) && "ON".equals(dev.path("status").path("power").asText()) ? "READY" : "OFFLINE", true));
                    }
                }
            }
        }
        return out;
    }

    public synchronized void startScenePeers(String sceneId) {
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("LOCAL".equals(rec.active.path("source").asText())) startPeerLocked(rec);
        }
    }

    public synchronized void stopScenePeers(String sceneId) {
        for (PeerRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("LOCAL".equals(rec.active.path("source").asText())) stopPeerLocked(rec);
        }
    }

    public synchronized void deleteScenePeers(String sceneId) {
        Map<String, PeerRecord> map = byScene.remove(sceneId);
        if (map != null) {
            for (PeerRecord rec : map.values()) {
                if ("LOCAL".equals(rec.active.path("source").asText())) stopPeerLocked(rec);
                ports.releaseOwner(rec.peerId);
            }
        }
    }

    public synchronized Map<String, String> copyScenePeers(String srcSceneId, String dstSceneId) {
        Map<String, String> peerMap = new LinkedHashMap<>();
        for (PeerRecord src : byScene.getOrDefault(srcSceneId, Map.of()).values()) {
            String newId = "P" + peerSeq.incrementAndGet();
            peerMap.put(src.peerId, newId);
            ObjectNode cfg = src.saved.deepCopy();
            cfg.put("autoStart", false);
            PeerRecord copy = new PeerRecord(dstSceneId, newId, cfg);
            syncLowerBindingsLocked(copy);
            byScene.computeIfAbsent(dstSceneId, k -> new LinkedHashMap<>()).put(newId, copy);
            persistPeerLocked(copy);
        }
        return peerMap;
    }

    public synchronized void remapLowerPeerReferences(String dstSceneId, Map<String, String> peerIdMap, Map<String, String> deviceIdMap) {
        for (PeerRecord rec : byScene.getOrDefault(dstSceneId, Map.of()).values()) {
            if (!"GB_LOWER".equals(rec.saved.path("role").asText())) continue;
            boolean changed = false;
            if (peerIdMap != null) {
                for (JsonNode up : rec.saved.path("uppers")) {
                    String mapped = peerIdMap.get(up.path("peerId").asText());
                    if (mapped != null) { ((ObjectNode) up).put("peerId", mapped); changed = true; }
                }
            }
            if (deviceIdMap != null) {
                for (JsonNode ss : rec.saved.path("sharedSources")) {
                    String mapped = deviceIdMap.get(ss.path("deviceId").asText());
                    if (mapped != null) { ((ObjectNode) ss).put("deviceId", mapped); changed = true; }
                }
            }
            if (changed) {
                rec.active = rec.saved.deepCopy();
                syncLowerBindingsLocked(rec);
                persistPeerLocked(rec);
            }
        }
    }

    public List<ObjectNode> resolvePeers(String name, String sceneId) {
        record Snapshot(String sceneId, String peerId, String name, String role, String state) {}
        List<Snapshot> snaps = new ArrayList<>();
        synchronized (this) {
            for (var e : byScene.entrySet()) {
                if (sceneId != null && !sceneId.equals(e.getKey())) continue;
                for (PeerRecord rec : e.getValue().values()) {
                    String nm = rec.active.path("name").asText();
                    if (name != null && !nm.contains(name) && !rec.peerId.equals(name)) continue;
                    snaps.add(new Snapshot(rec.sceneId, rec.peerId, nm, rec.active.path("role").asText(), rec.state));
                }
            }
        }
        // Resolve scene names outside PeerService monitor to preserve strict lock ordering.
        Map<String, String> sceneNames = new HashMap<>();
        List<ObjectNode> out = new ArrayList<>();
        for (Snapshot s : snaps) {
            String scName = sceneNames.computeIfAbsent(s.sceneId(),
                    sid -> scenes.exists(sid) ? scenes.getScene(sid).path("name").asText() : sid);
            ObjectNode c = StrictJson.obj().put("name", s.name()).put("sceneName", scName)
                    .put("role", s.role()).put("state", s.state());
            c.set("target", StrictJson.obj().put("kind", "PEER").put("id", s.peerId()).put("sceneId", s.sceneId()));
            out.add(c);
        }
        return out;
    }

    public synchronized List<ObjectNode> allPeerTargets() {
        List<ObjectNode> out = new ArrayList<>();
        for (var e : byScene.entrySet()) {
            for (PeerRecord rec : e.getValue().values()) {
                out.add(StrictJson.obj().put("kind", "PEER").put("id", rec.peerId).put("sceneId", rec.sceneId));
            }
        }
        return out;
    }

    public PeerProtocolGateway peerGateway() {
        return gateway;
    }

    public synchronized ObjectNode peerActiveConfigById(String peerId) {
        for (var map : byScene.values()) {
            PeerRecord rec = map.get(peerId);
            if (rec != null) return rec.active.deepCopy();
        }
        return null;
    }

    public synchronized String externalDiagnosticUrl(String sceneId, String peerId) {
        PeerRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(peerId);
        if (rec == null || !"EXTERNAL".equals(rec.active.path("source").asText())) return null;
        String ref = rec.active.path("targetRef").asText(null);
        if (ref == null) return null;
        ObjectNode ep = policy.endpoint(ref);
        return ep != null && ep.has("diagnosticViewUrl") ? ep.path("diagnosticViewUrl").asText() : null;
    }

    public synchronized void rebindInheritingPeers(ObjectNode nextSettings) {
        String nextIp = resolveSettingsBindIp(nextSettings);
        policy.validateBindAddress(nextIp, "/config/network/bindIp");
        List<PeerRecord> candidates = new ArrayList<>();
        for (Map<String, PeerRecord> map : byScene.values()) {
            for (PeerRecord rec : map.values()) {
                if ("LOCAL".equals(rec.active.path("source").asText())
                        && "READY".equals(rec.state)
                        && isSipPeerRole(rec.active.path("role").asText())
                        && rec.active.path("network").path("bindIp").asText("").isBlank()) {
                    candidates.add(rec);
                }
            }
        }
        for (PeerRecord rec : candidates) {
            if (rec.active.path("network").has("sipPort")) {
                int port = rec.active.path("network").path("sipPort").asInt();
                var conflict = ports.findConflict(nextIp, port, "UDP", false, null, rec.peerId);
                if (conflict.isPresent()) {
                    throw V2Exception.resourceConflict("重绑默认地址端口冲突 " + nextIp + ":" + port, "/config/network/bindIp", null);
                }
            }
        }
        String prevIp = resolveSettingsBindIp(settings.activeSettings());
        List<PeerRecord> rebound = new ArrayList<>();
        try {
            for (PeerRecord rec : candidates) {
                rebindPeerWithDefaultIpLocked(rec, nextIp, prevIp);
                rebound.add(rec);
            }
        } catch (RuntimeException ex) {
            for (int i = rebound.size() - 1; i >= 0; i--) {
                PeerRecord rec = rebound.get(i);
                try { rebindPeerWithDefaultIpLocked(rec, prevIp, nextIp); } catch (RuntimeException ignored) {}
            }
            throw ex;
        }
    }

    private void startPeerLocked(PeerRecord rec) {
        if ("READY".equals(rec.state)) return;
        startPeerWithConfigLocked(rec, resolveEffectivePeerConfig(rec.active, resolveSettingsBindIp(settings.activeSettings())));
    }

    private void startPeerWithConfigLocked(PeerRecord rec, ObjectNode effective) {
        rec.generation++;
        String role = effective.path("role").asText();
        ObjectNode owner = StrictJson.obj().put("kind", "PEER").put("id", rec.peerId).put("sceneId", rec.sceneId);
        if (isSipPeerRole(role)) {
            String bindIp = effective.path("network").path("bindIp").asText("0.0.0.0");
            policy.validateBindAddress(bindIp, "/network/bindIp");
            policy.resolveAdvertisedIp(bindIp, effective.path("network"));
            Integer requestedPort = effective.path("network").has("sipPort")
                    ? effective.path("network").path("sipPort").asInt() : null;
            if (requestedPort != null) {
                ports.reserve(bindIp, requestedPort, "UDP", "SIP_PEER", false, null, owner);
                try {
                    gateway.startPeer(rec.peerId, role, effective, rec.generation);
                } catch (RuntimeException ex) {
                    ports.releaseOwner(rec.peerId);
                    throw ex;
                }
            } else {
                gateway.startPeer(rec.peerId, role, effective, rec.generation);
                Integer actualPort = gateway.boundSipPort(rec.peerId);
                try {
                    ports.reserve(bindIp, actualPort, "UDP", "SIP_PEER", false, null, owner);
                } catch (RuntimeException ex) {
                    gateway.stopPeer(rec.peerId, role, rec.generation);
                    throw ex;
                }
            }
        } else {
            gateway.startPeer(rec.peerId, role, effective, rec.generation);
        }
        rec.state = "READY";
        syncLowerBindingsLocked(rec);
    }

    private void rebindPeerLocked(PeerRecord rec, ObjectNode prevActive) {
        String defaultIp = resolveSettingsBindIp(settings.activeSettings());
        ObjectNode nextEffective = resolveEffectivePeerConfig(rec.active, defaultIp);
        if (isSipPeerRole(nextEffective.path("role").asText()) && nextEffective.path("network").has("sipPort")) {
            String nextIp = nextEffective.path("network").path("bindIp").asText("0.0.0.0");
            int nextPort = nextEffective.path("network").path("sipPort").asInt();
            policy.validateBindAddress(nextIp, "/network/bindIp");
            policy.resolveAdvertisedIp(nextIp, nextEffective.path("network"));
            var conflict = ports.findConflict(nextIp, nextPort, "UDP", false, null, rec.peerId);
            if (conflict.isPresent()) {
                throw V2Exception.resourceConflict("端口冲突 " + nextIp + ":" + nextPort + "/UDP", "/config/network/sipPort", null);
            }
        }
        stopPeerLocked(rec);
        try {
            startPeerWithConfigLocked(rec, nextEffective);
        } catch (RuntimeException ex) {
            ObjectNode prevEffective = resolveEffectivePeerConfig(prevActive, defaultIp);
            try { startPeerWithConfigLocked(rec, prevEffective); } catch (RuntimeException ignored) {}
            throw ex;
        }
    }

    private void rebindPeerWithDefaultIpLocked(PeerRecord rec, String nextDefaultIp, String prevDefaultIp) {
        ObjectNode nextEffective = resolveEffectivePeerConfig(rec.active, nextDefaultIp);
        stopPeerLocked(rec);
        try {
            startPeerWithConfigLocked(rec, nextEffective);
        } catch (RuntimeException ex) {
            ObjectNode prevEffective = resolveEffectivePeerConfig(rec.active, prevDefaultIp);
            try { startPeerWithConfigLocked(rec, prevEffective); } catch (RuntimeException ignored) {}
            throw ex;
        }
    }

    private static boolean isSipPeerRole(String role) {
        return "GB_UPPER".equals(role) || "GB_LOWER".equals(role);
    }

    private static boolean isGbPeerRole(String role) {
        return "GB_UPPER".equals(role) || "GB_LOWER".equals(role) || "GB_DEVICE".equals(role);
    }

    private static boolean peerBindConfigChanged(ObjectNode prev, ObjectNode next) {
        return !Objects.equals(prev.path("network"), next.path("network"))
                || !Objects.equals(prev.path("gbId"), next.path("gbId"))
                || !Objects.equals(prev.path("credentialRef"), next.path("credentialRef"));
    }

    private static String resolveSettingsBindIp(ObjectNode cfg) {
        if (cfg == null) return "0.0.0.0";
        String ip = cfg.path("network").path("bindIp").asText("").strip();
        return ip.isBlank() ? "0.0.0.0" : ip;
    }

    private static ObjectNode resolveEffectivePeerConfig(ObjectNode cfg, String defaultBindIp) {
        ObjectNode copy = cfg.deepCopy();
        if (isSipPeerRole(copy.path("role").asText())) {
            ObjectNode net = copy.has("network") && copy.get("network").isObject()
                    ? (ObjectNode) copy.get("network")
                    : copy.putObject("network");
            if (net.path("bindIp").asText("").isBlank()) {
                net.put("bindIp", (defaultBindIp == null || defaultBindIp.isBlank()) ? "0.0.0.0" : defaultBindIp);
            }
        }
        return copy;
    }

    private void stopPeerLocked(PeerRecord rec) {
        if ("STOPPED".equals(rec.state)) return;
        gateway.stopPeer(rec.peerId, rec.active.path("role").asText(), rec.generation);
        rec.state = "STOPPED";
        ports.releaseOwner(rec.peerId);
    }

    private void syncLowerBindingsLocked(PeerRecord rec) {
        if (!"GB_LOWER".equals(rec.active.path("role").asText())) return;
        Set<String> keep = new LinkedHashSet<>();
        for (JsonNode up : rec.active.path("uppers")) {
            String pid = up.path("peerId").asText();
            keep.add(pid);
            String bid = rec.bindingIdByUpper.computeIfAbsent(pid, k -> "LB" + bindSeq.incrementAndGet());
            ObjectNode b = rec.bindingsByUpper.computeIfAbsent(pid, k -> {
                ObjectNode n = StrictJson.obj()
                        .put("bindingId", bid)
                        .put("peerId", pid)
                        .put("generation", rec.generation)
                        .put("gbId", up.path("gbId").asText("34020000002000000099"))
                        .put("state", "IDLE")
                        .put("heartbeat", "NONE");
                n.putArray("sharedChannels");
                return n;
            });
            b.put("generation", rec.generation);
        }
        rec.bindingsByUpper.keySet().retainAll(keep);
        rec.bindingIdByUpper.keySet().retainAll(keep);
    }

    private static ObjectNode findLowerBindingLocked(PeerRecord rec, String bindingId) {
        for (ObjectNode b : rec.bindingsByUpper.values()) {
            if (bindingId.equals(b.path("bindingId").asText())) return b;
        }
        throw V2Exception.notFound("模拟下级未找到绑定: " + bindingId);
    }

    private void validatePeerConfig(ObjectNode cfg) {
        if (cfg.path("name").asText("").isBlank()) throw V2Exception.invalidInput("测试端名称不能为空白", "/name");
        String source = cfg.path("source").asText();
        if ("EXTERNAL".equals(source)) {
            if (cfg.has("targetRef")) {
                policy.validateTargetRef(cfg.path("targetRef").asText());
            } else if (cfg.has("address")) {
                JsonNode a = cfg.path("address");
                String role = cfg.path("role").asText();
                if (isGbPeerRole(role)) {
                    String ip = a.has("ip") ? a.path("ip").asText() : a.path("host").asText();
                    policy.validateGbAddress(ip, a.path("port").asInt(), a.path("transport").asText("UDP"));
                } else {
                    String host = a.has("host") ? a.path("host").asText() : a.path("ip").asText();
                    policy.validateOnvifAddress(host, a.path("port").asInt(),
                            a.path("scheme").asText("HTTP"), a.path("path").asText("/onvif/device_service"));
                }
            }
        } else if (isSipPeerRole(cfg.path("role").asText()) && cfg.has("network")) {
            ObjectNode net = (ObjectNode) cfg.path("network");
            ports.validateNetworkConfig(net, "/network");
        }
    }

    private ObjectNode toPeerView(PeerRecord rec) {
        ObjectNode out = StrictJson.obj();
        out.set("saved", rec.saved.deepCopy());
        out.set("active", rec.active.deepCopy());
        out.put("revision", rec.revision);
        out.put("activeRevision", rec.activeRevision);
        out.put("applyState", rec.applyState);

        String role = rec.active.path("role").asText();
        String source = rec.active.path("source").asText();
        ObjectNode st = StrictJson.obj()
                .put("peerId", rec.peerId)
                .put("sceneId", rec.sceneId)
                .put("name", rec.active.path("name").asText())
                .put("source", source)
                .put("role", role)
                .put("state", rec.state)
                .put("credentialReady", true);
        st.putArray("associations");
        if ("GB_LOWER".equals(role)) {
            ArrayNode bArr = st.putArray("bindings");
            rec.bindingsByUpper.values().forEach(b -> bArr.add(b.deepCopy()));
        } else if ("ONVIF_CLIENT".equals(role)) {
            st.put("discoveredCount", rec.discoveredCount).put("visitedCount", rec.visitedCount);
        }
        out.set("status", st);
        return out;
    }

    private static ObjectNode buildRelation(String id, String protocol, ObjectNode initiator, ObjectNode responder,
                                            String channelId, String source, String state, boolean eligible) {
        ObjectNode pair = StrictJson.obj().put("protocol", protocol);
        pair.set("initiator", initiator);
        pair.set("responder", responder);
        if (channelId != null) pair.put("channelId", channelId);
        ObjectNode r = StrictJson.obj()
                .put("relationId", id)
                .put("source", source)
                .put("state", state)
                .put("eligible", eligible);
        r.set("pair", pair);
        return r;
    }

    private Path peerFile(String sceneId, String peerId) {
        return store.resolveScene(sceneId, "peers", peerId + ".json");
    }

    private void persistPeerLocked(PeerRecord rec) {
        ObjectNode doc = StrictJson.obj()
                .put("peerId", rec.peerId)
                .put("sceneId", rec.sceneId)
                .put("revision", rec.revision)
                .put("activeRevision", rec.activeRevision)
                .put("applyState", rec.applyState);
        doc.set("saved", rec.saved);
        doc.set("active", rec.active);
        store.writeAtomic(peerFile(rec.sceneId, rec.peerId), doc);
    }
}
