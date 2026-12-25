package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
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
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

/** Device lifecycle, saved/active split + rollback, multi-upper bindings, NVR hybrid channels, and template apply. */
public final class DeviceService {
    static final class DeviceRecord {
        final String sceneId;
        final String deviceId;
        ObjectNode saved;
        ObjectNode active;
        long revision;
        long activeRevision;
        String applyState;
        long generation;
        String power = "OFF";
        String networkState = "UP";
        long startedAtMillis;
        String gbState = "STOPPED";
        String onvifState = "STOPPED";
        final Map<String, ObjectNode> bindingsByPeer = new LinkedHashMap<>();
        final Map<String, String> bindingIdByPeer = new LinkedHashMap<>();
        final Map<String, ObjectNode> channels = new LinkedHashMap<>();
        final List<String> activeFaultIds = new ArrayList<>();
        final Set<String> activeSessionIds = new LinkedHashSet<>();
        final Map<String, List<ObjectNode>> alarmsByChannel = new LinkedHashMap<>();
        ObjectNode position;
        ObjectNode trajectory;
        ObjectNode lastIssue;

        DeviceRecord(String sceneId, String deviceId, ObjectNode config) {
            this.sceneId = sceneId;
            this.deviceId = deviceId;
            this.saved = config.deepCopy();
            this.active = config.deepCopy();
            this.revision = 1L;
            this.activeRevision = 1L;
            this.applyState = "ACTIVE";
            initRuntimeChannelsFromActive();
        }

        void initRuntimeChannelsFromActive() {
            Map<String, ObjectNode> oldChannels = new LinkedHashMap<>(channels);
            channels.clear();
            for (JsonNode ch : active.path("channels")) {
                String cid = ch.path("channelId").asText();
                ObjectNode existing = oldChannels.get(cid);
                ObjectNode st = StrictJson.obj()
                        .put("channelId", cid)
                        .put("online", "ON".equals(power) && ch.path("enabled").asBoolean(true))
                        .put("activeStreams", existing == null ? 0 : existing.path("activeStreams").asInt(0))
                        .put("recording", false);
                st.set("source", ch.path("source").deepCopy());
                ArrayNode caps = st.putArray("capabilities");
                ch.path("capabilities").forEach(caps::add);
                boolean hasPtz = false;
                for (JsonNode c : caps) if ("PTZ".equals(c.asText())) hasPtz = true;
                if (hasPtz) {
                    if (existing != null && existing.has("ptz")) {
                        st.set("ptz", existing.get("ptz").deepCopy());
                    } else {
                        ObjectNode ptz = StrictJson.obj().put("moving", false).put("direction", "STOP").put("speed", 0.0);
                        ptz.set("pose", StrictJson.obj().put("panDeg", 0.0).put("tiltDeg", 0.0).put("zoom", 1.0));
                        ptz.putArray("presets");
                        st.set("ptz", ptz);
                    }
                }
                channels.put(cid, st);
            }
            if (active.has("track") && active.path("track").path("points").size() > 0) {
                JsonNode p0 = active.path("track").path("points").get(0);
                if (position == null) position = (ObjectNode) p0.deepCopy();
                if (trajectory == null) {
                    trajectory = StrictJson.obj().put("state", "IDLE").put("pointIndex", 0)
                            .put("progress", 0.0);
                }
            }
        }
    }

    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final TemplateService templates;
    private final SceneService scenes;
    private final GroupService groups;
    private final IdentityAllocator ids;
    private final ResourceRegistry ports;
    private final DeviceProtocolGateway gateway;
    private final Map<String, Map<String, DeviceRecord>> byScene = new LinkedHashMap<>();
    private final AtomicLong devSeq = new AtomicLong();
    private final AtomicLong bindSeq = new AtomicLong();
    private volatile BiFunction<String, String, String> activePowerLossFaultFinder = (sceneId, deviceId) -> null;
    private volatile Function<String, List<String>> externalSessionsByDevice = deviceId -> List.of();

    public DeviceService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SettingsService settings,
                         TemplateService templates, SceneService scenes, GroupService groups,
                         IdentityAllocator ids, ResourceRegistry ports, DeviceProtocolGateway gateway) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.templates = templates;
        this.scenes = scenes;
        this.groups = groups;
        this.ids = ids;
        this.ports = ports;
        this.gateway = gateway == null ? DeviceProtocolGateway.defaultLocalGateway() : gateway;
        groups.setHooks(this::existsInScene, null);
        reloadFromDisk();
    }

    public void setFaultAndSessionHooks(BiFunction<String, String, String> powerLossFaultFinder,
                                        Function<String, List<String>> sessionsByDevice) {
        if (powerLossFaultFinder != null) this.activePowerLossFaultFinder = powerLossFaultFinder;
        if (sessionsByDevice != null) this.externalSessionsByDevice = sessionsByDevice;
    }

    public synchronized void reloadFromDisk() {
        byScene.clear();
        ids.clearAll();
        long maxD = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path devDir = store.resolve("scenes", sid, "devices");
            Map<String, DeviceRecord> map = new LinkedHashMap<>();
            if (Files.isDirectory(devDir)) {
                try (var files = Files.list(devDir)) {
                    for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                        ObjectNode doc = store.readObject(f);
                        if (doc == null) continue;
                        String did = doc.path("deviceId").asText();
                        DeviceRecord rec = new DeviceRecord(sid, did, (ObjectNode) doc.path("active"));
                        rec.saved = (ObjectNode) doc.path("saved").deepCopy();
                        rec.active = (ObjectNode) doc.path("active").deepCopy();
                        rec.revision = doc.path("revision").asLong(1L);
                        rec.activeRevision = doc.path("activeRevision").asLong(1L);
                        rec.applyState = doc.path("applyState").asText("ACTIVE");
                        rec.initRuntimeChannelsFromActive();
                        map.put(did, rec);
                        claimDeviceIdentities(rec);
                        if (did.startsWith("D")) {
                            try { maxD = Math.max(maxD, Long.parseLong(did.substring(1))); } catch (NumberFormatException ignored) {}
                        }
                    }
                } catch (IOException e) {
                    throw V2Exception.persistFailed("加载设备配置失败: " + sid);
                }
            }
            byScene.put(sid, map);
        }
        devSeq.set(maxD);
    }

    public synchronized boolean existsInScene(String sceneId, String deviceId) {
        return byScene.getOrDefault(sceneId, Map.of()).containsKey(deviceId);
    }

    public synchronized int countDevices(String sceneId) {
        return byScene.getOrDefault(sceneId, Map.of()).size();
    }

    public synchronized int countRunningDevices(String sceneId) {
        int c = 0;
        for (DeviceRecord r : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("ON".equals(r.power)) c++;
        }
        return c;
    }

    synchronized DeviceRecord requireRecord(String sceneId, String deviceId) {
        scenes.requireExists(sceneId);
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(deviceId);
        if (rec == null) throw V2Exception.notFound("场景 " + sceneId + " 中未找到设备: " + deviceId);
        return rec;
    }

    public synchronized ObjectNode getDevice(String sceneId, String deviceId) {
        return toDeviceView(requireRecord(sceneId, deviceId));
    }

    public synchronized List<ObjectNode> listDevices(String sceneId, String kind, String power,
                                                     String groupId, String search) {
        scenes.requireExists(sceneId);
        Set<String> groupMembers = null;
        if (groupId != null) {
            groupMembers = new HashSet<>();
            ObjectNode g = groups.getGroup(sceneId, groupId);
            for (JsonNode id : g.path("deviceIds")) groupMembers.add(id.asText());
        }
        List<ObjectNode> out = new ArrayList<>();
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (kind != null && !kind.equals(rec.active.path("kind").asText())) continue;
            if (power != null && !power.equals(rec.power)) continue;
            if (groupMembers != null && !groupMembers.contains(rec.deviceId)) continue;
            if (search != null && !rec.active.path("name").asText().contains(search) && !rec.deviceId.equals(search)) continue;
            out.add(toDeviceView(rec));
        }
        out.sort(Comparator.comparing(n -> n.path("status").path("deviceId").asText()));
        return out;
    }

    public synchronized ObjectNode getChannel(String sceneId, String deviceId, String channelId) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode ch = rec.channels.get(channelId);
        if (ch == null) throw V2Exception.notFound("设备 " + deviceId + " 中未找到通道: " + channelId);
        refreshHybridChannelState(rec, ch);
        return ch.deepCopy();
    }

    private void refreshHybridChannelState(DeviceRecord rec, ObjectNode chState) {
        JsonNode src = chState.path("source");
        if (!"IPC".equals(src.path("type").asText())) return;
        String ipcId = src.path("ipcId").asText();
        String access = src.path("access").asText("DIRECT");
        DeviceRecord ipc = byScene.getOrDefault(rec.sceneId, Map.of()).get(ipcId);
        chState.set("sourceTarget", StrictJson.obj().put("kind", "DEVICE").put("id", ipcId).put("sceneId", rec.sceneId));
        if (ipc == null || !"ON".equals(ipc.power) || !"ON".equals(rec.power)) {
            chState.put("online", false);
            return;
        }
        if ("DIRECT".equals(access)) {
            ObjectNode srcCh = ipc.channels.values().stream().findFirst().orElse(null);
            chState.put("online", srcCh != null && srcCh.path("online").asBoolean(false));
            if (srcCh != null && srcCh.has("ptz")) chState.set("ptz", srcCh.get("ptz").deepCopy());
        } else if ("ONVIF_RTSP".equals(access)) {
            List<ObjectNode> stages = gateway.probeOnvifRtspSource(rec.deviceId, chState.path("channelId").asText(), ipcId, rec.generation);
            ArrayNode arr = chState.putArray("sourceStages");
            boolean ok = true;
            for (ObjectNode st : stages) {
                arr.add(st.deepCopy());
                if (!"SUCCEEDED".equals(st.path("state").asText())) ok = false;
            }
            chState.put("online", ok);
            chState.put("generation", rec.generation);
            if (ok) chState.put("lastFrameAt", StrictJson.nowUtc());
            else chState.set("issue", V2Exception.of(200, "UNREACHABLE", "NVR 通道 ONVIF/RTSP 拉流失败（不回退直连或内置素材）",
                    "SETUP", true, "检查源 IPC ONVIF 服务与 RTSP 地址").toIssueNode());
        }
    }

    public boolean requiresPreviewForCreate(ObjectNode body) {
        String tplId = body.path("templateId").asText();
        if (!templates.isBuiltIn(tplId)) return true;
        JsonNode ov = body.path("overrides");
        if (ov.isMissingNode()) return false;
        if (ov.has("identity") || ov.has("network") || ov.has("uppers") || ov.has("channels")) return true;
        return false;
    }

    public synchronized ObjectNode previewCreate(String sceneId, ObjectNode body, String bodyFp) {
        scenes.requireExists(sceneId);
        List<ObjectNode> issues = new ArrayList<>();
        try {
            buildNewDeviceConfig(sceneId, body, "preview-tmp", true);
        } catch (V2Exception ex) {
            issues.add(ex.toIssueNode());
        }
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", "new").put("sceneId", sceneId);
        return plans.create("createDevice", bodyFp, "createDev:" + sceneId + ":" + bodyFp,
                issues.isEmpty(), false, false, List.of(target), List.of(), StrictJson.arr(), issues, List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeCreate(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "createDevice", List.of(target), () -> {
            scenes.requireExists(sceneId);
            if (requiresPreviewForCreate(body)) {
                plans.verify(planId, "createDevice", fingerprint, "createDev:" + sceneId + ":" + PlanEngine.resolveBodyFp(fingerprint), false);
            }
            // Dry-run validation
            synchronized (this) {
                buildNewDeviceConfig(sceneId, body, "validate-tmp", true);
            }
        }, handle -> createDeviceInternal(sceneId, body, null));
    }

    /** Direct helper for demo/batch/scene-copy creation. */
    public synchronized String createDeviceDirectly(String sceneId, ObjectNode body, ObjectNode explicitIdentity) {
        var out = createDeviceInternal(sceneId, body, explicitIdentity);
        return out.namedIds().get("deviceId");
    }

    private OperationEngine.Outcome createDeviceInternal(String sceneId, ObjectNode body, ObjectNode explicitIdentity) {
        String deviceId;
        DeviceRecord rec;
        boolean startNow = body.path("startNow").asBoolean(true);
        synchronized (this) {
            deviceId = "D" + devSeq.incrementAndGet();
            ObjectNode cfg = buildNewDeviceConfig(sceneId, body, deviceId, false);
            if (explicitIdentity != null) {
                ObjectNode targetId = (ObjectNode) cfg.path("identity");
                explicitIdentity.fields().forEachRemaining(e -> targetId.set(e.getKey(), e.getValue().deepCopy()));
                ids.releaseOwner(deviceId);
                List<String> chCodes = new ArrayList<>();
                for (JsonNode c : cfg.path("channels")) {
                    if (c.has("gbId")) chCodes.add(c.path("gbId").asText());
                }
                ids.claimExisting(targetId, chCodes, deviceId);
            }
            rec = new DeviceRecord(sceneId, deviceId, cfg);
            byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(deviceId, rec);
            persistDeviceLocked(rec);
            for (JsonNode g : cfg.path("groupIds")) groups.addDeviceToGroup(sceneId, g.asText(), deviceId);
            runtime.bumpInstanceRevision();
        }
        List<ObjectNode> stages = new ArrayList<>();
        stages.add(StrictJson.obj().put("phase", "SAVE").put("state", "SUCCEEDED"));
        if (startNow) {
            try {
                startDeviceLocked(rec);
                stages.add(StrictJson.obj().put("phase", "START").put("state", "SUCCEEDED"));
            } catch (RuntimeException ex) {
                stages.add(StrictJson.obj().put("phase", "START").put("state", "FAILED"));
                ObjectNode issue = V2Exception.of(200, "APPLY_FAILED", "设备已保存但开机失败: " + ex.getMessage(),
                        "START", true, "保留设备 ID 并调用 power START 重试").toIssueNode();
                ObjectNode res = StrictJson.obj().put("state", "PARTIAL").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                return OperationEngine.Outcome.of("PARTIAL", "SAVED", List.of(res), stages, issue, null,
                        Map.of("deviceId", deviceId, "sceneId", sceneId));
            }
        }
        ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", startNow ? "APPLIED" : "SAVED");
        res.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
        return OperationEngine.Outcome.of("SUCCEEDED", startNow ? "APPLIED" : "SAVED",
                List.of(res), stages, null, null, Map.of("deviceId", deviceId, "sceneId", sceneId));
    }

    private ObjectNode buildNewDeviceConfig(String sceneId, ObjectNode body, String ownerId, boolean dryRun) {
        ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
        if (!"DEVICE".equals(tpl.path("value").path("type").asText())) {
            throw V2Exception.invalidInput("createDevice 必须引用 DEVICE 类型模板", "/templateId");
        }
        JsonNode val = tpl.path("value");
        JsonNode defs = val.path("defaults");
        JsonNode ov = body.path("overrides");

        String kind = ov.has("kind") ? ov.path("kind").asText() : val.path("kind").asText("IPC");
        String name = ov.has("name") ? ov.path("name").asText()
                : (body.has("name") ? body.path("name").asText() : defs.path("name").asText(kind) + "-" + ownerId);
        if (name.isBlank()) throw V2Exception.invalidInput("设备名称不能为空白", "/overrides/name");

        ArrayNode protocols = (ArrayNode) (ov.has("protocols") ? ov.path("protocols").deepCopy() : defs.path("protocols").deepCopy());
        if (protocols.isEmpty()) throw V2Exception.invalidInput("至少启用一个协议", "/overrides/protocols");
        boolean hasGb = containsText(protocols, "GB28181");
        boolean hasOnvif = containsText(protocols, "ONVIF");

        ArrayNode profiles = (ArrayNode) (ov.has("profiles") ? ov.path("profiles").deepCopy() : defs.path("profiles").deepCopy());
        if (hasOnvif && profiles.isEmpty()) throw V2Exception.invalidInput("启用 ONVIF 时 profiles 不能为空", "/overrides/profiles");

        ArrayNode uppers = StrictJson.arr();
        if (ov.has("uppers")) {
            uppers = (ArrayNode) ov.path("uppers").deepCopy();
            if (!hasGb && !uppers.isEmpty()) throw V2Exception.invalidInput("禁用国标时 uppers 必须为空", "/overrides/uppers");
            validateUniqueUpperPeers(uppers, "/overrides/uppers");
        }

        ObjectNode network = ov.has("network") ? (ObjectNode) ov.path("network").deepCopy()
                : (ObjectNode) settings.activeSettings().path("network").deepCopy();
        ports.validateNetworkConfig(network, "/overrides/network");

        ObjectNode identity;
        if (dryRun) {
            if (ov.has("identity")) {
                List<String> conflicts = ids.findConflicts(ov.path("identity"), List.of(), ownerId);
                if (!conflicts.isEmpty()) throw V2Exception.resourceConflict("身份冲突: " + conflicts.get(0), "/overrides/identity", null);
            }
            identity = StrictJson.obj().put("manufacturer", "DeviceSimulator").put("model", kind)
                    .put("serial", "DRY-" + ownerId).put("mac", "02:00:00:00:00:01")
                    .put("hardware", "V2").put("firmware", "2.0.0");
            if (hasGb) identity.put("gbId", "34020000001320000001");
            if (hasOnvif) identity.put("onvifUuid", "urn:uuid:" + UUID.randomUUID());
        } else {
            identity = ids.allocate(kind, hasGb, hasOnvif, ov.has("identity") ? ov.path("identity") : null, ownerId);
        }

        ArrayNode channels = StrictJson.arr();
        JsonNode srcChannels = ov.has("channels") ? ov.path("channels") : defs.path("channels");
        int requestedCount = body.has("channelCount") ? body.path("channelCount").asInt() : srcChannels.size();
        if (ov.has("channels") && body.has("channelCount") && ov.path("channels").size() != requestedCount) {
            throw V2Exception.invalidInput("显式 channels 数量必须与 channelCount 一致", "/channelCount");
        }
        for (int i = 0; i < Math.max(1, requestedCount); i++) {
            ObjectNode ch = i < srcChannels.size()
                    ? (ObjectNode) srcChannels.get(i).deepCopy()
                    : StrictJson.obj().put("channelId", "C" + (i + 1)).put("name", "通道 " + (i + 1)).put("enabled", true)
                    .set("source", StrictJson.obj().put("type", "BUILTIN"));
            if (!ch.has("capabilities")) ch.putArray("capabilities").add("AUDIO").add("EVENTS").add("REPLAY");
            // Validate NVR IPC source reference belongs to same scene
            if ("IPC".equals(ch.path("source").path("type").asText())) {
                String ipcId = ch.path("source").path("ipcId").asText();
                if (!existsInScene(sceneId, ipcId)) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE", "通道引用的同场景模拟 IPC 不存在: " + ipcId, "先创建同场景 IPC");
                }
            }
            if (hasGb && !dryRun) {
                String chGb = ids.allocateChannelGbId(ch.has("gbId") ? ch.path("gbId").asText() : null, ownerId);
                ch.put("gbId", chGb);
            }
            channels.add(ch);
        }

        ObjectNode media = mergePatch((ObjectNode) defs.path("media").deepCopy(), ov.path("media"));
        ObjectNode archive = mergePatch((ObjectNode) defs.path("archive").deepCopy(), ov.path("archive"));
        ObjectNode clock = mergePatch((ObjectNode) defs.path("clock").deepCopy(), ov.path("clock"));

        ObjectNode cfg = StrictJson.obj()
                .put("name", name)
                .put("kind", kind)
                .put("autoStart", ov.has("autoStart") ? ov.path("autoStart").asBoolean() : defs.path("autoStart").asBoolean(false));
        cfg.set("identity", identity);
        cfg.set("network", network);
        cfg.set("protocols", protocols);
        cfg.set("uppers", uppers);
        cfg.set("profiles", profiles);
        cfg.set("channels", channels);
        cfg.set("media", media);
        cfg.set("archive", archive);
        cfg.set("clock", clock);
        cfg.set("alarmRules", ov.has("alarmRules") ? ov.path("alarmRules").deepCopy() : defs.path("alarmRules").deepCopy());
        cfg.set("faultRules", ov.has("faultRules") ? ov.path("faultRules").deepCopy() : StrictJson.arr());
        if (ov.has("track")) cfg.set("track", ov.path("track").deepCopy());
        else if (defs.has("track")) cfg.set("track", defs.path("track").deepCopy());
        ArrayNode gIds;
        if (ov.has("groupIds")) {
            gIds = (ArrayNode) ov.path("groupIds").deepCopy();
        } else {
            gIds = StrictJson.arr();
            if (body.has("groupId") && !body.path("groupId").asText().isBlank()) gIds.add(body.path("groupId").asText());
        }
        cfg.set("groupIds", gIds);
        if (ov.has("onvifCredentialRef")) cfg.put("onvifCredentialRef", ov.path("onvifCredentialRef").asText());
        return cfg;
    }

    public synchronized ObjectNode previewConfigure(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
        ObjectNode merged = applyDevicePatch(rec.saved, (ObjectNode) body.path("patch"));
        ArrayNode changes = RevisionGuard.diff(rec.saved, merged);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        String applies = "NOW".equals(body.path("apply").asText()) ? "IMMEDIATE" : "DEFERRED";
        return plans.create("configureDevice", bodyFp, "cfgdev:" + sceneId + ":" + deviceId + ":" + rec.revision,
                true, false, false, List.of(target), List.copyOf(rec.activeSessionIds), changes, List.of(), List.of(),
                List.of(), List.of(rev), applies, false, null);
    }

    public ObjectNode executeConfigure(OperationEngine ops, String requestId, String fingerprint,
                                       String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "configureDevice", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
                plans.verify(planId, "configureDevice", fingerprint, "cfgdev:" + sceneId + ":" + deviceId + ":" + rec.revision, false);
                applyDevicePatch(rec.saved, (ObjectNode) body.path("patch"));
            }
        }, handle -> applyDeviceConfigureInternal(sceneId, deviceId, (ObjectNode) body.path("patch"),
                body.path("apply").asText("LATER"), target));
    }

    private synchronized OperationEngine.Outcome applyDeviceConfigureInternal(String sceneId, String deviceId,
                                                                              ObjectNode patch, String applyMode, ObjectNode target) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode next = applyDevicePatch(rec.saved, patch);
        ObjectNode previousActive = rec.active.deepCopy();
        rec.saved = next.deepCopy();
        rec.revision++;
        if ("LATER".equals(applyMode)) {
            rec.applyState = "PENDING";
            persistDeviceLocked(rec);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "PENDING");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("PENDING", List.of(res), Map.of("deviceId", deviceId));
        }
        return applyActiveConfigOrRollback(rec, previousActive, target);
    }

    public synchronized ObjectNode previewApply(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("applyDevice", bodyFp, "applydev:" + sceneId + ":" + deviceId + ":" + rec.revision,
                true, false, false, List.of(target), List.copyOf(rec.activeSessionIds),
                RevisionGuard.diff(rec.active, rec.saved), List.of(), List.of(), List.of(), List.of(rev), "IMMEDIATE", false, null);
    }

    public ObjectNode executeApply(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "applyDevice", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
                plans.verify(planId, "applyDevice", fingerprint, "applydev:" + sceneId + ":" + deviceId + ":" + rec.revision, false);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if ("DISCARD".equals(body.path("action").asText())) {
                    rec.saved = rec.active.deepCopy();
                    rec.revision++;
                    rec.activeRevision = rec.revision;
                    rec.applyState = "ACTIVE";
                    persistDeviceLocked(rec);
                    ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                    res.set("target", target.deepCopy());
                    return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
                }
                return applyActiveConfigOrRollback(rec, rec.active.deepCopy(), target);
            }
        });
    }

    private OperationEngine.Outcome applyActiveConfigOrRollback(DeviceRecord rec, ObjectNode previousActive, ObjectNode target) {
        try {
            rec.active = rec.saved.deepCopy();
            rec.initRuntimeChannelsFromActive();
            syncBindingsWithUppersLocked(rec);
            if ("ON".equals(rec.power)) {
                boolean wantGb = containsText(rec.active.path("protocols"), "GB28181");
                boolean wantOnvif = containsText(rec.active.path("protocols"), "ONVIF");
                if (wantGb) {
                    gateway.startProtocol(rec.deviceId, "GB28181", rec.active.deepCopy(), rec.generation);
                    rec.gbState = "READY";
                } else if ("READY".equals(rec.gbState)) {
                    gateway.stopProtocol(rec.deviceId, "GB28181", rec.generation);
                    rec.gbState = "STOPPED";
                }
                if (wantOnvif) {
                    gateway.startProtocol(rec.deviceId, "ONVIF", rec.active.deepCopy(), rec.generation);
                    rec.onvifState = "READY";
                } else if ("READY".equals(rec.onvifState)) {
                    gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
                    rec.onvifState = "STOPPED";
                }
                registerAutoBindingsLocked(rec);
            }
            rec.activeRevision = rec.revision;
            rec.applyState = "ACTIVE";
            persistDeviceLocked(rec);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", rec.deviceId));
        } catch (RuntimeException ex) {
            // Rollback active & saved with bumped revision (Review Focus #3)
            rec.active = previousActive.deepCopy();
            rec.saved = previousActive.deepCopy();
            rec.revision++;
            rec.activeRevision = rec.revision;
            rec.applyState = "ROLLED_BACK";
            rec.initRuntimeChannelsFromActive();
            syncBindingsWithUppersLocked(rec);
            persistDeviceLocked(rec);
            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED", "设备配置应用失败，已回退原有效值: " + ex.getMessage(),
                    "APPLY", true, "读取最新 revision 后修正并重试").toIssueNode();
            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
            res.set("target", target.deepCopy());
            res.set("issue", issue.deepCopy());
            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of("deviceId", rec.deviceId));
        }
    }

    public synchronized ObjectNode previewCopy(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("copyDevice", bodyFp, "copydev:" + sceneId + ":" + deviceId + ":" + rec.revision,
                true, false, false, List.of(target), List.of(), StrictJson.arr(), List.of(),
                List.of("副本将分配全新身份与端口，并保持关机状态"), List.of(), List.of(rev), "STOPPED", false, null);
    }

    public ObjectNode executeCopy(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "copyDevice", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                plans.verify(planId, "copyDevice", fingerprint, "copydev:" + sceneId + ":" + deviceId + ":" + rec.revision, false);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord src = requireRecord(sceneId, deviceId);
                String newId = "D" + devSeq.incrementAndGet();
                ObjectNode copyCfg = src.saved.deepCopy();
                if (body.has("name") && !body.path("name").asText().isBlank()) copyCfg.put("name", body.path("name").asText());
                else copyCfg.put("name", src.saved.path("name").asText() + "-副本");
                boolean hasGb = containsText(copyCfg.path("protocols"), "GB28181");
                boolean hasOnvif = containsText(copyCfg.path("protocols"), "ONVIF");
                copyCfg.set("identity", ids.allocate(copyCfg.path("kind").asText(), hasGb, hasOnvif, null, newId));
                for (JsonNode ch : copyCfg.path("channels")) {
                    if (hasGb) ((ObjectNode) ch).put("gbId", ids.allocateChannelGbId(null, newId));
                }
                copyCfg.put("autoStart", false);
                DeviceRecord rec = new DeviceRecord(sceneId, newId, copyCfg);
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(newId, rec);
                persistDeviceLocked(rec);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", newId).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("deviceId", newId));
            }
        });
    }

    public ObjectNode power(OperationEngine ops, String requestId, String fingerprint,
                            String sceneId, String deviceId, String action) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "power", List.of(target), () -> {
            synchronized (this) {
                requireRecord(sceneId, deviceId);
                if ("START".equals(action) || "RESTART".equals(action)) {
                    String plFault = activePowerLossFaultFinder.apply(sceneId, deviceId);
                    if (plFault != null) {
                        throw V2Exception.busy("设备存在生效中的 POWER_LOSS 故障，请先调用 recoverFault 恢复",
                                plFault, StrictJson.obj().put("kind", "FAULT").put("id", plFault).put("sceneId", sceneId).put("deviceId", deviceId));
                    }
                }
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                switch (action) {
                    case "START" -> startDeviceLocked(rec);
                    case "STOP" -> stopDeviceLocked(rec);
                    case "RESTART" -> { stopDeviceLocked(rec); startDeviceLocked(rec); }
                    default -> throw V2Exception.invalidInput("无效 power 动作: " + action, "/action");
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public ObjectNode protocolPower(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String deviceId, String protocol, String action) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "protocolPower", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if (!containsText(rec.active.path("protocols"), protocol)) {
                    throw V2Exception.unprocessable("UNSUPPORTED", "设备未启用协议 " + protocol, "请先在设备配置中启用该协议");
                }
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                boolean start = "START".equals(action);
                if ("GB28181".equals(protocol)) {
                    if (start) {
                        gateway.startProtocol(deviceId, "GB28181", rec.active.deepCopy(), rec.generation);
                        rec.gbState = "READY";
                        registerAutoBindingsLocked(rec);
                    } else {
                        gateway.stopProtocol(deviceId, "GB28181", rec.generation);
                        rec.gbState = "STOPPED";
                    }
                } else {
                    if (start) {
                        gateway.startProtocol(deviceId, "ONVIF", rec.active.deepCopy(), rec.generation);
                        rec.onvifState = "READY";
                    } else {
                        gateway.stopProtocol(deviceId, "ONVIF", rec.generation);
                        rec.onvifState = "STOPPED";
                    }
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public ObjectNode registration(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String deviceId, String bindingId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "BINDING").put("id", bindingId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "registration", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if (!containsText(rec.active.path("protocols"), "GB28181")) {
                    throw V2Exception.unprocessable("ROLE_MISMATCH", "ONVIF 设备不支持国标注册操作", "仅国标设备支持 registration");
                }
                findBindingLocked(rec, bindingId);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode b = findBindingLocked(rec, bindingId);
                String action = body.path("action").asText();
                switch (action) {
                    case "REGISTER", "RENEW" -> {
                        ObjectNode upper = findUpperByPeer(rec.active, b.path("peerId").asText());
                        var reg = gateway.registerBinding(deviceId, bindingId, upper, rec.generation);
                        b.put("state", reg.state()).put("heartbeat", reg.heartbeat()).put("lastAckAt", StrictJson.nowUtc());
                        if (reg.issue() != null) b.set("issue", reg.issue().deepCopy()); else b.remove("issue");
                    }
                    case "UNREGISTER" -> {
                        gateway.unregisterBinding(deviceId, bindingId, rec.generation);
                        b.put("state", "MANUAL_OFF").put("heartbeat", "NONE");
                    }
                    case "PAUSE_HEARTBEAT" -> {
                        gateway.setBindingHeartbeatPaused(deviceId, bindingId, true, rec.generation);
                        b.put("heartbeat", "PAUSED");
                    }
                    case "RESUME_HEARTBEAT" -> {
                        gateway.setBindingHeartbeatPaused(deviceId, bindingId, false, rec.generation);
                        b.put("heartbeat", "REGISTERED".equals(b.path("state").asText()) ? "FRESH" : "NONE");
                    }
                    default -> throw V2Exception.invalidInput("无效 registration 动作: " + action, "/action");
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public ObjectNode clock(OperationEngine ops, String requestId, String fingerprint,
                            String sceneId, String deviceId, Long ifMatch, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "clock", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode nextClock = mergePatch((ObjectNode) rec.active.path("clock").deepCopy(), body);
                rec.active.set("clock", nextClock.deepCopy());
                rec.saved.set("clock", nextClock.deepCopy());
                rec.revision++;
                rec.activeRevision = rec.revision;
                persistDeviceLocked(rec);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public synchronized ObjectNode previewFactoryReset(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
        List<String> sessions = allSessionsForDevice(rec);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("factoryReset", bodyFp, "freset:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + sessions,
                true, true, true, List.of(target), sessions, StrictJson.arr(), List.of(),
                List.of("恢复出厂将停机、撤销自定义绑定与预置位，并保留设备 ID 与固有身份"), List.of(), List.of(rev), "IMMEDIATE", true, null);
    }

    public ObjectNode executeFactoryReset(OperationEngine ops, String requestId, String fingerprint,
                                          String sceneId, String deviceId, Long ifMatch, String planId,
                                          boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "factoryReset", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                plans.verify(planId, "factoryReset", fingerprint,
                        "freset:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + allSessionsForDevice(rec), confirmed);
                if (!"RESET".equals(body.path("confirm").asText())) throw V2Exception.planRequired("恢复出厂必须 confirm=RESET");
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                stopDeviceLocked(rec);
                rec.saved.putArray("uppers");
                rec.saved.putArray("alarmRules");
                rec.saved.putArray("faultRules");
                rec.saved.set("clock", StrictJson.obj().put("timeZone", "UTC").put("offsetMs", 0));
                rec.active = rec.saved.deepCopy();
                rec.revision++;
                rec.activeRevision = rec.revision;
                rec.applyState = "ACTIVE";
                rec.bindingsByPeer.clear();
                rec.channels.clear();
                rec.initRuntimeChannelsFromActive();
                persistDeviceLocked(rec);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public synchronized ObjectNode previewDelete(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
        List<ObjectNode> issues = new ArrayList<>();
        List<ObjectNode> refs = findReferencingNvrsLocked(sceneId, deviceId);
        if (!refs.isEmpty()) {
            issues.add(V2Exception.of(409, "RESOURCE_CONFLICT",
                    "设备仍被同场景 NVR 引用，请先解除通道引用后再删除", "VALIDATE", false, "编辑 NVR 通道来源后重试")
                    .toIssueNode());
        }
        List<String> sessions = allSessionsForDevice(rec);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("deleteDevice", bodyFp, "deldev:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + sessions,
                issues.isEmpty(), false, true, List.of(target), sessions, StrictJson.arr(), issues, List.of(),
                List.of(), List.of(rev), "IMMEDIATE", true, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String deviceId, Long ifMatch, String planId,
                                    boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "deleteDevice", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                plans.verify(planId, "deleteDevice", fingerprint,
                        "deldev:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + allSessionsForDevice(rec), confirmed);
                if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除设备必须 confirm=DELETE");
                if (!findReferencingNvrsLocked(sceneId, deviceId).isEmpty()) {
                    throw V2Exception.resourceConflict("设备仍被 NVR 引用，禁止删除", "/deviceId", target);
                }
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                stopDeviceLocked(rec);
                byScene.get(sceneId).remove(deviceId);
                groups.removeDeviceFromAllGroups(sceneId, deviceId);
                ids.releaseOwner(deviceId);
                ports.releaseOwner(deviceId);
                store.deleteIfExists(deviceFile(sceneId, deviceId));
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
            }
        });
    }

    public synchronized ObjectNode previewApplyTemplate(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
        ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
        String tplType = tpl.path("value").path("type").asText();
        validateApplyTemplateScope(tplType, body);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        return plans.create("applyTemplate", bodyFp, "applytpl:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + body.path("templateId").asText(),
                true, false, false, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(rev), "NOW".equals(body.path("apply").asText()) ? "IMMEDIATE" : "DEFERRED", false, null);
    }

    public ObjectNode executeApplyTemplate(OperationEngine ops, String requestId, String fingerprint,
                                           String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "applyTemplate", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, StrictJson::arr);
                ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
                validateApplyTemplateScope(tpl.path("value").path("type").asText(), body);
                plans.verify(planId, "applyTemplate", fingerprint,
                        "applytpl:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + body.path("templateId").asText(), false);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
                String tplType = tpl.path("value").path("type").asText();
                ObjectNode patch = StrictJson.obj();
                if ("TRACK".equals(tplType)) {
                    patch.set("track", tpl.path("value").path("track").deepCopy());
                } else if ("FAULT".equals(tplType)) {
                    ArrayNode rules = (ArrayNode) rec.saved.path("faultRules").deepCopy();
                    ObjectNode fc = StrictJson.obj();
                    fc.set("target", body.path("faultScope").deepCopy());
                    fc.set("rule", tpl.path("value").path("fault").deepCopy());
                    rules.add(fc);
                    patch.set("faultRules", rules);
                } else {
                    JsonNode defs = tpl.path("value").path("defaults");
                    if (defs.has("media")) patch.set("media", defs.path("media").deepCopy());
                    if (defs.has("archive")) patch.set("archive", defs.path("archive").deepCopy());
                    if (defs.has("clock")) patch.set("clock", defs.path("clock").deepCopy());
                }
                return applyDeviceConfigureInternal(sceneId, deviceId, patch, body.path("apply").asText("LATER"), target);
            }
        });
    }

    public ObjectNode channelPower(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String deviceId, String channelId, boolean online) {
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", channelId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "channelPower", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if (!rec.channels.containsKey(channelId)) throw V2Exception.notFound("未找到通道: " + channelId);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode ch = rec.channels.get(channelId);
                if (online && "IPC".equals(ch.path("source").path("type").asText())) {
                    DeviceRecord ipc = byScene.getOrDefault(sceneId, Map.of()).get(ch.path("source").path("ipcId").asText());
                    if (ipc == null || !"ON".equals(ipc.power)) {
                        throw V2Exception.unprocessable("PRECONDITION", "关联 IPC 处于离线状态，不能强制置为在线", "先启动源 IPC");
                    }
                }
                ch.put("online", online);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
        });
    }

    public synchronized List<ObjectNode> previewStartConflicts(String sceneId) {
        List<ObjectNode> issues = new ArrayList<>();
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            List<String> chCodes = new ArrayList<>();
            for (JsonNode c : rec.active.path("channels")) {
                if (c.has("gbId")) chCodes.add(c.path("gbId").asText());
            }
            List<String> conflicts = ids.findConflicts(rec.active.path("identity"), chCodes, rec.deviceId);
            for (String msg : conflicts) {
                issues.add(V2Exception.resourceConflict("启动场景前发现身份冲突: " + msg,
                        "/identity", StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", sceneId)).toIssueNode());
            }
        }
        return issues;
    }

    public synchronized void startSceneDevices(String sceneId) {
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("IPC".equals(rec.active.path("kind").asText())) startDeviceLocked(rec);
        }
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if ("NVR".equals(rec.active.path("kind").asText())) startDeviceLocked(rec);
        }
    }

    public synchronized void stopSceneDevices(String sceneId) {
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            stopDeviceLocked(rec);
        }
    }

    public synchronized void deleteSceneDevices(String sceneId) {
        Map<String, DeviceRecord> map = byScene.remove(sceneId);
        if (map != null) {
            for (DeviceRecord rec : map.values()) {
                stopDeviceLocked(rec);
                ids.releaseOwner(rec.deviceId);
                ports.releaseOwner(rec.deviceId);
            }
        }
        groups.deleteSceneGroups(sceneId);
    }

    public synchronized Map<String, String> copySceneDevices(String srcSceneId, String dstSceneId, String identityMode, Map<String, String> peerIdMap) {
        Map<String, String> devMap = new LinkedHashMap<>();
        List<DeviceRecord> srcList = new ArrayList<>(byScene.getOrDefault(srcSceneId, Map.of()).values());
        for (DeviceRecord src : srcList) {
            String newId = "D" + devSeq.incrementAndGet();
            devMap.put(src.deviceId, newId);
        }
        Map<String, String> groupIdMap = groups.copyGroups(srcSceneId, dstSceneId, devMap);
        for (DeviceRecord src : srcList) {
            String newId = devMap.get(src.deviceId);
            ObjectNode cfg = src.saved.deepCopy();
            cfg.put("autoStart", false);
            if ("REALLOCATE".equals(identityMode)) {
                boolean hasGb = containsText(cfg.path("protocols"), "GB28181");
                boolean hasOnvif = containsText(cfg.path("protocols"), "ONVIF");
                cfg.set("identity", ids.allocate(cfg.path("kind").asText(), hasGb, hasOnvif, null, newId));
                for (JsonNode ch : cfg.path("channels")) {
                    if (hasGb) ((ObjectNode) ch).put("gbId", ids.allocateChannelGbId(null, newId));
                }
            }
            for (JsonNode ch : cfg.path("channels")) {
                JsonNode s = ch.path("source");
                if ("IPC".equals(s.path("type").asText()) && devMap.containsKey(s.path("ipcId").asText())) {
                    ((ObjectNode) s).put("ipcId", devMap.get(s.path("ipcId").asText()));
                }
            }
            if (peerIdMap != null) {
                for (JsonNode up : cfg.path("uppers")) {
                    String mapped = peerIdMap.get(up.path("peerId").asText());
                    if (mapped != null) ((ObjectNode) up).put("peerId", mapped);
                }
            }
            ArrayNode remappedGroups = StrictJson.arr();
            for (JsonNode g : cfg.path("groupIds")) {
                String mappedG = groupIdMap.get(g.asText());
                if (mappedG != null) remappedGroups.add(mappedG);
            }
            cfg.set("groupIds", remappedGroups);
            DeviceRecord copy = new DeviceRecord(dstSceneId, newId, cfg);
            byScene.computeIfAbsent(dstSceneId, k -> new LinkedHashMap<>()).put(newId, copy);
            persistDeviceLocked(copy);
        }
        return devMap;
    }

    public synchronized boolean isChannelGrantedToPeer(String sceneId, String deviceId, String peerId, String channelId) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(deviceId);
        if (rec == null) return false;
        ObjectNode upper = findUpperByPeer(rec.active, peerId);
        if (upper == null) return rec.channels.containsKey(channelId);
        if (!upper.has("grants")) return rec.channels.containsKey(channelId);
        for (JsonNode g : upper.path("grants")) {
            if (channelId.equals(g.path("channelId").asText())) return true;
        }
        return false;
    }

    public synchronized List<ObjectNode> grantedChannelsForPeer(String sceneId, String deviceId, String peerId) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode upper = findUpperByPeer(rec.active, peerId);
        List<ObjectNode> out = new ArrayList<>();
        if (upper != null && upper.has("grants")) {
            for (JsonNode g : upper.path("grants")) {
                String cid = g.path("channelId").asText();
                ObjectNode ch = rec.channels.get(cid);
                if (ch != null) {
                    ObjectNode entry = StrictJson.obj()
                            .put("channelId", cid)
                            .put("gbId", g.has("gbId") ? g.path("gbId").asText() : findConfigChannelGbId(rec.active, cid))
                            .put("online", ch.path("online").asBoolean());
                    out.add(entry);
                }
            }
        } else {
            for (JsonNode chCfg : rec.active.path("channels")) {
                String cid = chCfg.path("channelId").asText();
                ObjectNode st = rec.channels.get(cid);
                out.add(StrictJson.obj()
                        .put("channelId", cid)
                        .put("gbId", chCfg.path("gbId").asText(cid))
                        .put("online", st != null && st.path("online").asBoolean()));
            }
        }
        return out;
    }

    public synchronized List<ObjectNode> resolveDevices(String name, String sceneId) {
        List<ObjectNode> out = new ArrayList<>();
        for (var e : byScene.entrySet()) {
            if (sceneId != null && !sceneId.equals(e.getKey())) continue;
            String scName = scenes.exists(e.getKey()) ? scenes.getScene(e.getKey()).path("name").asText() : e.getKey();
            for (DeviceRecord rec : e.getValue().values()) {
                String nm = rec.active.path("name").asText();
                if (name != null && !nm.contains(name) && !rec.deviceId.equals(name)) continue;
                ObjectNode c = StrictJson.obj().put("name", nm).put("sceneName", scName).put("state", rec.power);
                c.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", rec.sceneId));
                out.add(c);
            }
        }
        return out;
    }

    public synchronized List<ObjectNode> allDeviceTargets() {
        List<ObjectNode> out = new ArrayList<>();
        for (var e : byScene.entrySet()) {
            for (DeviceRecord rec : e.getValue().values()) {
                out.add(StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", rec.sceneId));
            }
        }
        return out;
    }

    public synchronized long deviceRevision(String sceneId, String deviceId) {
        return requireRecord(sceneId, deviceId).revision;
    }

    public synchronized List<String> activeSessionsForDevice(String sceneId, String deviceId) {
        return allSessionsForDevice(requireRecord(sceneId, deviceId));
    }

    public synchronized boolean isDeviceOnline(String sceneId, String deviceId) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(deviceId);
        return rec != null && "ON".equals(rec.power);
    }

    public record DeviceBaseline(String deviceId, long revision, String power, ObjectNode savedCopy,
                                 Map<String, String> bindingStates, List<String> activeSessions) {}

    public synchronized DeviceBaseline captureBaseline(String sceneId, String deviceId) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        Map<String, String> bStates = new LinkedHashMap<>();
        rec.bindingsByPeer.forEach((peerId, b) -> bStates.put(peerId, b.path("state").asText("IDLE")));
        return new DeviceBaseline(deviceId, rec.revision, rec.power, rec.saved.deepCopy(),
                Map.copyOf(bStates), allSessionsForDevice(rec));
    }

    /** Restores baseline only if revision, binding states (e.g. MANUAL_OFF), and external sessions have not drifted. */
    public synchronized boolean restoreBaseline(String sceneId, DeviceBaseline baseline, boolean force) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(baseline.deviceId());
        if (rec == null) return true;
        if (!force) {
            if (rec.revision != baseline.revision()) {
                return false;
            }
            for (var e : rec.bindingsByPeer.entrySet()) {
                String curState = e.getValue().path("state").asText("IDLE");
                String prevState = baseline.bindingStates().get(e.getKey());
                if ("MANUAL_OFF".equals(curState) && !"MANUAL_OFF".equals(prevState)) {
                    return false;
                }
                if (prevState != null && !prevState.equals(curState) && !"IDLE".equals(prevState)) {
                    return false;
                }
            }
            Set<String> baseSessions = new HashSet<>(baseline.activeSessions());
            for (String s : allSessionsForDevice(rec)) {
                if (!baseSessions.contains(s)) return false;
            }
        }
        if ("ON".equals(baseline.power())) startDeviceLocked(rec);
        else stopDeviceLocked(rec);
        persistDeviceLocked(rec);
        return true;
    }

    public synchronized ObjectNode deviceStateSnapshot(String sceneId, String deviceId) {
        return (ObjectNode) toDeviceView(requireRecord(sceneId, deviceId)).path("status").deepCopy();
    }

    public synchronized void setPowerDirectly(String sceneId, String deviceId, String action) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        switch (action) {
            case "START" -> startDeviceLocked(rec);
            case "STOP" -> stopDeviceLocked(rec);
            case "RESTART" -> { stopDeviceLocked(rec); startDeviceLocked(rec); }
            default -> throw V2Exception.invalidInput("不支持的电源动作: " + action, "/action");
        }
        persistDeviceLocked(rec);
    }

    public synchronized void patchDeviceDirectly(String sceneId, String deviceId, ObjectNode patch, String apply) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode next = applyDevicePatch(rec.saved, patch);
        rec.saved = next;
        rec.revision++;
        if (!"LATER".equals(apply)) {
            rec.active = next.deepCopy();
            rec.activeRevision = rec.revision;
            rec.applyState = "ACTIVE";
            rec.initRuntimeChannelsFromActive();
        } else {
            rec.applyState = "PENDING";
        }
        persistDeviceLocked(rec);
        runtime.bumpInstanceRevision();
    }

    public synchronized void deleteDeviceDirectly(String sceneId, String deviceId) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).remove(deviceId);
        if (rec == null) return;
        stopDeviceLocked(rec);
        ids.releaseOwner(deviceId);
        ports.releaseOwner(deviceId);
        groups.removeDeviceFromAllGroups(sceneId, deviceId);
        store.deleteIfExists(store.resolve("scenes", sceneId, "devices", deviceId + ".json"));
        runtime.bumpInstanceRevision();
    }

    public synchronized void linkNvrChannelDirectly(String sceneId, String nvrDeviceId, String channelId, String ipcDeviceId, String access) {
        DeviceRecord nvr = requireRecord(sceneId, nvrDeviceId);
        requireRecord(sceneId, ipcDeviceId);
        ObjectNode src = StrictJson.obj().put("type", "IPC").put("ipcId", ipcDeviceId).put("access", access == null ? "DIRECT" : access);
        for (JsonNode ch : nvr.saved.path("channels")) {
            if (channelId.equals(ch.path("channelId").asText())) ((ObjectNode) ch).set("source", src.deepCopy());
        }
        for (JsonNode ch : nvr.active.path("channels")) {
            if (channelId.equals(ch.path("channelId").asText())) ((ObjectNode) ch).set("source", src.deepCopy());
        }
        ObjectNode chState = nvr.channels.get(channelId);
        if (chState != null) chState.set("source", src.deepCopy());
        persistDeviceLocked(nvr);
    }

    private void startDeviceLocked(DeviceRecord rec) {
        if ("ON".equals(rec.power)) return;
        rec.generation++;
        rec.startedAtMillis = System.currentTimeMillis();
        ObjectNode owner = StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", rec.sceneId);
        ObjectNode net = (ObjectNode) rec.active.path("network");
        String mode = net.path("mode").asText("SHARED_IP");
        boolean shared = "SHARED_LISTENER".equals(mode);
        String listenerId = shared ? net.path("listenerId").asText() : null;
        String bindIp = net.path("bindIp").asText("127.0.0.1");

        if (containsText(rec.active.path("protocols"), "GB28181")) {
            Integer sipPort = net.has("sipPort") ? net.path("sipPort").asInt() : null;
            ports.reserve(bindIp, sipPort, "UDP", "SIP", shared, listenerId, owner);
            gateway.startProtocol(rec.deviceId, "GB28181", rec.active.deepCopy(), rec.generation);
            rec.gbState = "READY";
        }
        if (containsText(rec.active.path("protocols"), "ONVIF")) {
            Integer httpPort = net.has("onvifPort") ? net.path("onvifPort").asInt() : null;
            ports.reserve(bindIp, httpPort, "TCP", "ONVIF_SOAP", shared, listenerId, owner);
            gateway.startProtocol(rec.deviceId, "ONVIF", rec.active.deepCopy(), rec.generation);
            rec.onvifState = "READY";
        }
        rec.power = "ON";
        syncBindingsWithUppersLocked(rec);
        registerAutoBindingsLocked(rec);
        for (JsonNode ch : rec.active.path("channels")) {
            String cid = ch.path("channelId").asText();
            ObjectNode st = rec.channels.get(cid);
            if (st != null) {
                st.put("online", ch.path("enabled").asBoolean(true));
                refreshHybridChannelState(rec, st);
            }
        }
    }

    private void stopDeviceLocked(DeviceRecord rec) {
        if ("OFF".equals(rec.power)) return;
        if ("READY".equals(rec.gbState)) {
            for (ObjectNode b : rec.bindingsByPeer.values()) {
                if ("REGISTERED".equals(b.path("state").asText())) {
                    gateway.unregisterBinding(rec.deviceId, b.path("bindingId").asText(), rec.generation);
                    b.put("state", "IDLE").put("heartbeat", "NONE");
                }
            }
            gateway.stopProtocol(rec.deviceId, "GB28181", rec.generation);
            rec.gbState = "STOPPED";
        }
        if ("READY".equals(rec.onvifState)) {
            gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
            rec.onvifState = "STOPPED";
        }
        rec.power = "OFF";
        for (ObjectNode st : rec.channels.values()) st.put("online", false);
        ports.releaseOwner(rec.deviceId);
    }

    private void syncBindingsWithUppersLocked(DeviceRecord rec) {
        Set<String> keepPeers = new LinkedHashSet<>();
        for (JsonNode up : rec.active.path("uppers")) {
            String peerId = up.path("peerId").asText();
            keepPeers.add(peerId);
            String bindingId = rec.bindingIdByPeer.computeIfAbsent(peerId, k -> "B" + bindSeq.incrementAndGet());
            ObjectNode b = rec.bindingsByPeer.get(peerId);
            if (b == null) {
                b = StrictJson.obj()
                        .put("bindingId", bindingId)
                        .put("peerId", peerId)
                        .put("generation", rec.generation)
                        .put("gbId", up.has("gbId") ? up.path("gbId").asText() : rec.active.path("identity").path("gbId").asText("34020000001320000001"))
                        .put("state", "IDLE")
                        .put("heartbeat", "NONE");
                rec.bindingsByPeer.put(peerId, b);
            }
            ArrayNode shared = b.putArray("sharedChannels");
            if (up.has("grants")) {
                up.path("grants").forEach(g -> shared.add(g.deepCopy()));
            } else {
                for (JsonNode ch : rec.active.path("channels")) {
                    ObjectNode g = StrictJson.obj().put("channelId", ch.path("channelId").asText());
                    if (ch.has("gbId")) g.put("gbId", ch.path("gbId").asText());
                    shared.add(g);
                }
            }
        }
        rec.bindingsByPeer.keySet().retainAll(keepPeers);
        rec.bindingIdByPeer.keySet().retainAll(keepPeers);
    }

    private void registerAutoBindingsLocked(DeviceRecord rec) {
        if (!"READY".equals(rec.gbState)) return;
        for (JsonNode up : rec.active.path("uppers")) {
            String peerId = up.path("peerId").asText();
            ObjectNode b = rec.bindingsByPeer.get(peerId);
            if (b == null || "MANUAL_OFF".equals(b.path("state").asText())) continue;
            b.put("generation", rec.generation);
            var reg = gateway.registerBinding(rec.deviceId, b.path("bindingId").asText(), (ObjectNode) up, rec.generation);
            b.put("state", reg.state()).put("heartbeat", reg.heartbeat()).put("lastAckAt", StrictJson.nowUtc());
            if (reg.issue() != null) b.set("issue", reg.issue().deepCopy()); else b.remove("issue");
        }
    }

    private ObjectNode toDeviceView(DeviceRecord rec) {
        ObjectNode out = StrictJson.obj();
        out.set("saved", rec.saved.deepCopy());
        out.set("active", rec.active.deepCopy());
        out.put("revision", rec.revision);
        out.put("activeRevision", rec.activeRevision);
        out.put("applyState", rec.applyState);

        ObjectNode st = StrictJson.obj()
                .put("deviceId", rec.deviceId)
                .put("sceneId", rec.sceneId)
                .put("generation", rec.generation)
                .put("name", rec.active.path("name").asText())
                .put("kind", rec.active.path("kind").asText())
                .put("power", rec.power)
                .put("network", rec.networkState)
                .put("uptimeMs", "ON".equals(rec.power) ? Math.max(0, System.currentTimeMillis() - rec.startedAtMillis) : 0L)
                .put("gb", rec.gbState)
                .put("onvif", rec.onvifState);

        ArrayNode bArr = st.putArray("bindings");
        rec.bindingsByPeer.values().forEach(b -> bArr.add(b.deepCopy()));
        ArrayNode cArr = st.putArray("channels");
        for (ObjectNode ch : rec.channels.values()) {
            refreshHybridChannelState(rec, ch);
            cArr.add(ch.deepCopy());
        }
        ArrayNode fArr = st.putArray("faultIds");
        rec.activeFaultIds.forEach(fArr::add);
        ArrayNode sArr = st.putArray("sessionIds");
        allSessionsForDevice(rec).forEach(sArr::add);
        if (rec.position != null) st.set("position", rec.position.deepCopy());
        if (rec.trajectory != null) st.set("trajectory", rec.trajectory.deepCopy());
        long offsetMs = rec.active.path("clock").path("offsetMs").asLong(0);
        st.put("deviceTime", StrictJson.formatUtc(Instant.now().plusMillis(offsetMs)));
        st.set("storage", rec.active.path("archive").deepCopy());
        if (rec.lastIssue != null) st.set("issue", rec.lastIssue.deepCopy());
        out.set("status", st);
        return out;
    }

    private List<String> allSessionsForDevice(DeviceRecord rec) {
        LinkedHashSet<String> all = new LinkedHashSet<>(rec.activeSessionIds);
        all.addAll(externalSessionsByDevice.apply(rec.deviceId));
        return List.copyOf(all);
    }

    private ObjectNode applyDevicePatch(ObjectNode base, ObjectNode patch) {
        ObjectNode next = base.deepCopy();
        if (patch.has("name")) {
            if (patch.path("name").asText("").isBlank()) throw V2Exception.invalidInput("设备名称不能为空白", "/patch/name");
            next.put("name", patch.path("name").asText());
        }
        if (patch.has("network")) {
            ports.validateNetworkConfig((ObjectNode) patch.path("network"), "/patch/network");
            next.set("network", patch.path("network").deepCopy());
        }
        if (patch.has("protocols")) next.set("protocols", patch.path("protocols").deepCopy());
        if (patch.has("profiles")) next.set("profiles", patch.path("profiles").deepCopy());
        if (patch.has("uppers")) {
            validateUniqueUpperPeers(patch.path("uppers"), "/patch/uppers");
            next.set("uppers", patch.path("uppers").deepCopy());
        }
        if (patch.has("channels")) next.set("channels", patch.path("channels").deepCopy());
        if (patch.has("media")) next.set("media", mergePatch((ObjectNode) next.path("media").deepCopy(), patch.path("media")));
        if (patch.has("archive")) next.set("archive", mergePatch((ObjectNode) next.path("archive").deepCopy(), patch.path("archive")));
        if (patch.has("clock")) next.set("clock", mergePatch((ObjectNode) next.path("clock").deepCopy(), patch.path("clock")));
        if (patch.has("alarmRules")) next.set("alarmRules", patch.path("alarmRules").deepCopy());
        if (patch.has("faultRules")) next.set("faultRules", patch.path("faultRules").deepCopy());
        if (patch.has("track")) next.set("track", patch.path("track").deepCopy());
        if (patch.has("groupIds")) next.set("groupIds", patch.path("groupIds").deepCopy());
        if (patch.has("autoStart")) next.put("autoStart", patch.path("autoStart").asBoolean());
        if (patch.has("onvifCredentialRef")) next.put("onvifCredentialRef", patch.path("onvifCredentialRef").asText());
        if (!containsText(next.path("protocols"), "GB28181") && !next.path("uppers").isEmpty()) {
            throw V2Exception.invalidInput("禁用国标时 uppers 必须为空", "/patch/uppers");
        }
        return next;
    }

    private static void validateUniqueUpperPeers(JsonNode uppers, String field) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < uppers.size(); i++) {
            String peerId = uppers.get(i).path("peerId").asText();
            if (!seen.add(peerId)) {
                throw V2Exception.invalidInput("同一设备内 uppers[].peerId 不能重复: " + peerId, field + "/" + i + "/peerId");
            }
        }
    }

    private static void validateApplyTemplateScope(String tplType, ObjectNode body) {
        if ("FAULT".equals(tplType)) {
            if (!body.has("faultScope")) {
                throw V2Exception.invalidInput("应用故障模板必须指定 faultScope", "/faultScope");
            }
            if ("SESSION".equals(body.path("faultScope").path("scope").asText())) {
                throw V2Exception.invalidInput("持久故障模板禁止使用 SESSION 作用域", "/faultScope/scope");
            }
        } else if (body.has("faultScope")) {
            throw V2Exception.invalidInput("非故障模板禁止传入 faultScope", "/faultScope");
        }
    }

    private List<ObjectNode> findReferencingNvrsLocked(String sceneId, String ipcId) {
        List<ObjectNode> refs = new ArrayList<>();
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (rec.deviceId.equals(ipcId)) continue;
            for (JsonNode ch : rec.saved.path("channels")) {
                if ("IPC".equals(ch.path("source").path("type").asText())
                        && ipcId.equals(ch.path("source").path("ipcId").asText())) {
                    refs.add(StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", sceneId));
                }
            }
        }
        return refs;
    }

    private static ObjectNode findBindingLocked(DeviceRecord rec, String bindingId) {
        for (ObjectNode b : rec.bindingsByPeer.values()) {
            if (bindingId.equals(b.path("bindingId").asText())) return b;
        }
        throw V2Exception.notFound("设备 " + rec.deviceId + " 中未找到绑定: " + bindingId);
    }

    private static ObjectNode findUpperByPeer(ObjectNode cfg, String peerId) {
        for (JsonNode u : cfg.path("uppers")) {
            if (peerId.equals(u.path("peerId").asText())) return (ObjectNode) u;
        }
        return null;
    }

    private static String findConfigChannelGbId(ObjectNode cfg, String channelId) {
        for (JsonNode c : cfg.path("channels")) {
            if (channelId.equals(c.path("channelId").asText())) return c.path("gbId").asText(channelId);
        }
        return channelId;
    }

    private static boolean containsText(JsonNode arr, String val) {
        for (JsonNode n : arr) if (val.equals(n.asText())) return true;
        return false;
    }

    private static ObjectNode mergePatch(ObjectNode base, JsonNode patch) {
        if (patch == null || !patch.isObject()) return base;
        patch.fields().forEachRemaining(e -> base.set(e.getKey(), e.getValue().deepCopy()));
        return base;
    }

    private void claimDeviceIdentities(DeviceRecord rec) {
        List<String> chCodes = new ArrayList<>();
        for (JsonNode c : rec.saved.path("channels")) {
            if (c.has("gbId")) chCodes.add(c.path("gbId").asText());
        }
        ids.claimExisting(rec.saved.path("identity"), chCodes, rec.deviceId);
    }

    private Path deviceFile(String sceneId, String deviceId) {
        return store.resolve("scenes", sceneId, "devices", deviceId + ".json");
    }

    void persistDeviceLocked(DeviceRecord rec) {
        ObjectNode doc = StrictJson.obj()
                .put("deviceId", rec.deviceId)
                .put("sceneId", rec.sceneId)
                .put("revision", rec.revision)
                .put("activeRevision", rec.activeRevision)
                .put("applyState", rec.applyState);
        doc.set("saved", rec.saved);
        doc.set("active", rec.active);
        store.writeAtomic(deviceFile(rec.sceneId, rec.deviceId), doc);
    }

    /** Direct physical mutation helpers used by PhysicalStateService & PressureRunner. */
    synchronized void setPowerAndNetwork(String sceneId, String deviceId, String power, String netState) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        if (power != null) rec.power = power;
        if (netState != null) rec.networkState = netState;
    }

    synchronized void setStorageHealth(String sceneId, String deviceId, String health) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ((ObjectNode) rec.active.path("archive")).put("health", health);
    }

    synchronized void setBindingHeartbeat(String sceneId, String deviceId, String bindingId, String hb) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode b = findBindingLocked(rec, bindingId);
        b.put("heartbeat", hb);
        gateway.setBindingHeartbeatPaused(deviceId, bindingId, "PAUSED".equals(hb), rec.generation);
    }

    public DeviceProtocolGateway deviceGateway() {
        return gateway;
    }

    public synchronized String findSceneIdForDevice(String deviceId) {
        for (var e : byScene.entrySet()) {
            if (e.getValue().containsKey(deviceId)) return e.getKey();
        }
        return null;
    }

    public synchronized ObjectNode deviceViewById(String deviceId) {
        String sid = findSceneIdForDevice(deviceId);
        return sid == null ? null : toDeviceView(byScene.get(sid).get(deviceId));
    }

    public synchronized List<ObjectNode> grantedChannelsByDeviceId(String deviceId, String peerId) {
        String sid = findSceneIdForDevice(deviceId);
        return sid == null ? List.of() : grantedChannelsForPeer(sid, deviceId, peerId);
    }

    public synchronized boolean isChannelGrantedByDeviceId(String deviceId, String peerId, String channelId) {
        String sid = findSceneIdForDevice(deviceId);
        return sid != null && isChannelGrantedToPeer(sid, deviceId, peerId, channelId);
    }
}
