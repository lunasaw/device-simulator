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
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Device lifecycle, saved/active split + rollback, multi-upper bindings, NVR hybrid channels, and template apply. */
public final class DeviceService {
    static final class DeviceRecord {
        final String sceneId;
        final String deviceId;
        boolean temporary;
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
        // Runtime-only. A stopped listener gives up ownership but keeps its automatic preference.
        EnumMap<Listener, Integer> listenerPorts = new EnumMap<>(Listener.class);
        final EnumMap<Listener, Integer> lastAutoPorts = new EnumMap<>(Listener.class);

        final Map<String, ObjectNode> bindingsByPeer = new LinkedHashMap<>();
        final Map<String, String> bindingIdByPeer = new LinkedHashMap<>();
        final Map<String, ObjectNode> channels = new LinkedHashMap<>();
        final List<String> activeFaultIds = new ArrayList<>();
        final Set<String> activeSessionIds = new LinkedHashSet<>();
        final Map<String, List<ObjectNode>> alarmsByChannel = new LinkedHashMap<>();
        // Manual simulated footage is per physical channel, independent of archive template windows.
        final Map<String, Instant> recordingStarts = new LinkedHashMap<>();
        final Map<String, List<ManualClip>> recordings = new LinkedHashMap<>();
        record ManualClip(Instant start, Instant end) {}

        void finishRecording(String channelId, Instant now) {
            Instant start = recordingStarts.remove(channelId);
            if (start != null && now.isAfter(start)) {
                recordings.computeIfAbsent(channelId, key -> new ArrayList<>()).add(new ManualClip(start, now));
            }
            channels.get(channelId).put("recording", false);
        }

        ObjectNode position;
        ObjectNode trajectory;
        ObjectNode lastIssue;
        final Set<String> unclaimedIdentities = new LinkedHashSet<>();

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

        void rememberPorts(EnumMap<Listener, Integer> assigned) {
            listenerPorts = assigned;
            assigned.forEach((listener, port) -> {
                if (listener.requested(active.path("network")) == null) lastAutoPorts.put(listener, port);
            });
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
                        .put("recording", recordingStarts.containsKey(cid));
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
            recordingStarts.keySet().retainAll(channels.keySet());
            recordings.keySet().retainAll(channels.keySet());
            if (active.has("track") && active.path("track").path("points").size() > 0) {
                JsonNode p0 = active.path("track").path("points").get(0);
                if (position == null) position = (ObjectNode) p0.deepCopy();
                if (trajectory == null) {
                    String mode = active.path("track").path("mode").asText("FIXED");
                    trajectory = StrictJson.obj().put("state", "STOPPED").put("mode", mode).put("pointIndex", 0);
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
    /** Optional hook invoked after explicit registration/heartbeat actions to emit timeline & lab capture evidence. */
    @FunctionalInterface
    public interface RegistrationObserver {
        void onRegistration(String sceneId, String labId, String operationId, String deviceId, String peerId,
                            String bindingId, String action, String observation, String message, String phase,
                            long elapsedMs, List<ObjectNode> fields, String rawRedacted, String stageState, ObjectNode issue);
    }

    private volatile BiFunction<String, String, String> activePowerLossFaultFinder = (sceneId, deviceId) -> null;
    private volatile Function<String, List<String>> externalSessionsByDevice = deviceId -> List.of();
    private volatile RegistrationObserver registrationObserver;
    private volatile java.util.function.Consumer<AuthorityChange> authorityObserver = change -> {};
    private volatile RegistrationGuard registrationGuard = (scene, lab, device, peer) -> {};
    private volatile LocalChannelObserver localChannelObserver = (scene, device, channel) -> {};
    private volatile BiFunction<String, String, String> upperTransportLookup = (scene, peerId) -> null;

    @FunctionalInterface
    public interface RegistrationGuard {
        void check(String scene, String lab, String device, String peer);
    }

    @FunctionalInterface
    public interface LocalChannelObserver {
        void onChannelRetired(String sceneId, String deviceId, String channelId);
    }

    public void setAuthorityHooks(java.util.function.Consumer<AuthorityChange> observer, RegistrationGuard guard) {
        authorityObserver = observer;
        registrationGuard = guard;
    }

    public void setLocalChannelObserver(LocalChannelObserver observer) {
        localChannelObserver = observer == null ? (s, d, c) -> {} : observer;
    }

    public void setUpperTransportLookup(BiFunction<String, String, String> lookup) {
        upperTransportLookup = lookup == null ? (s, p) -> null : lookup;
    }

    private static List<String> retiredLocalChannels(JsonNode beforeActive, JsonNode afterActive) {
        if (beforeActive == null || afterActive == null) return List.of();
        Map<String, JsonNode> afterById = new HashMap<>();
        for (JsonNode ch : afterActive.path("channels")) {
            afterById.put(ch.path("channelId").asText(), ch);
        }
        List<String> retired = new ArrayList<>();
        for (JsonNode prev : beforeActive.path("channels")) {
            String chId = prev.path("channelId").asText();
            JsonNode cur = afterById.get(chId);
            if (cur == null || !cur.path("enabled").asBoolean(true)
                    || !Objects.equals(prev.path("source"), cur.path("source"))) {
                retired.add(chId);
            }
        }
        return retired;
    }

    private void notifyRetiredLocalChannels(String sceneId, String deviceId, List<String> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) return;
        LocalChannelObserver obs = this.localChannelObserver;
        for (String chId : channelIds) {
            try { obs.onChannelRetired(sceneId, deviceId, chId); } catch (RuntimeException ignored) {}
        }
    }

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

    public void setRegistrationObserver(RegistrationObserver observer) {
        this.registrationObserver = observer;
    }

    public synchronized void reloadFromDisk() {
        byScene.clear();
        ids.clearAll();
        long maxD = 0;
        List<DeviceRecord> loaded = new ArrayList<>();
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
                        if (doc.path("unclaimedIdentities").isArray()) {
                            for (JsonNode u : doc.path("unclaimedIdentities")) {
                                String key = u.asText("");
                                if (!key.isEmpty()) rec.unclaimedIdentities.add(key);
                            }
                        }
                        rec.initRuntimeChannelsFromActive();
                        map.put(did, rec);
                        loaded.add(rec);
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
        // Claim deterministically in numeric deviceId order (oldest/original device first, even when S10 sorts before S2).
        loaded.sort(Comparator.comparingLong((DeviceRecord r) -> parseNumericId(r.deviceId, "D"))
                .thenComparingLong(r -> parseNumericId(r.sceneId, "S"))
                .thenComparing(r -> r.deviceId));
        for (DeviceRecord rec : loaded) {
            Set<String> resolvedUnclaimed = claimDeviceIdentities(rec);
            if (!resolvedUnclaimed.equals(rec.unclaimedIdentities)) {
                rec.unclaimedIdentities.clear();
                rec.unclaimedIdentities.addAll(resolvedUnclaimed);
                persistDeviceLocked(rec);
            }
        }
        devSeq.set(maxD);
    }

    private static long parseNumericId(String id, String prefix) {
        if (id != null && id.startsWith(prefix)) {
            try { return Long.parseLong(id.substring(prefix.length())); } catch (NumberFormatException ignored) {}
        }
        return Long.MAX_VALUE;
    }

    public synchronized boolean existsInScene(String sceneId, String deviceId) {
        return byScene.getOrDefault(sceneId, Map.of()).containsKey(deviceId);
    }

    public synchronized int countDevices(String sceneId) {
        return (int) byScene.getOrDefault(sceneId, Map.of()).values().stream().filter(r -> !r.temporary).count();
    }

    public synchronized int countRunningDevices(String sceneId) {
        int c = 0;
        for (DeviceRecord r : byScene.getOrDefault(sceneId, Map.of()).values()) {
            if (!r.temporary && "ON".equals(r.power)) c++;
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

    /** Internal identity and authorization reads use the last observations, never an active source probe. */
    public synchronized ObjectNode deviceSnapshot(String sceneId, String deviceId) {
        return toDeviceSnapshot(requireRecord(sceneId, deviceId));
    }

    public synchronized List<ObjectNode> deviceSnapshots(String sceneId) {
        scenes.requireExists(sceneId);
        return byScene.getOrDefault(sceneId, Map.of()).values().stream()
                .sorted(Comparator.comparing(rec -> rec.deviceId))
                .map(this::toDeviceSnapshot).toList();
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
            if (rec.temporary) continue;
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
        if ("ONVIF_RTSP".equals(access)) {
            chState.remove(List.of("lastFrameAt", "sourceStages", "issue"));
        }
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
            Set<String> confirmed = new HashSet<>();
            ObjectNode firstProblem = null;
            if (stages != null) {
                for (ObjectNode stage : stages) {
                    arr.add(stage.deepCopy());
                    if ("SUCCEEDED".equals(stage.path("state").asText())) {
                        confirmed.add(stage.path("phase").asText());
                    } else if (firstProblem == null) {
                        firstProblem = stage;
                    }
                }
            }
            String missing = List.of("SETUP", "FIRST_PACKET", "DECODE").stream()
                    .filter(phase -> !confirmed.contains(phase)).findFirst().orElse(null);
            chState.put("generation", rec.generation).put("online", firstProblem == null && missing == null);
            if (firstProblem != null && firstProblem.hasNonNull("issue")) {
                chState.set("issue", firstProblem.path("issue").deepCopy());
            } else if (firstProblem != null || missing != null) {
                String phase = firstProblem == null ? missing : firstProblem.path("phase").asText();
                boolean failed = firstProblem != null && "FAILED".equals(firstProblem.path("state").asText());
                chState.set("issue", V2Exception.of(200, failed ? "UNREACHABLE" : "OBSERVATION_MISSING",
                        failed ? "NVR 通道拉流失败" : "缺少 NVR 通道拉流观测", phase,
                        true, "检查源 IPC ONVIF 服务、RTSP 链路及观测能力").toIssueNode());
            }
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
        }, handle -> createDeviceInternal(sceneId, body, null, false));
    }

    /** Direct helper for demo/batch/temp/scene-import(REALLOCATE) creation. Rejects conflicting explicit identities. */
    public synchronized String createDeviceDirectly(String sceneId, ObjectNode body, ObjectNode explicitIdentity) {
        var out = createDeviceInternal(sceneId, body, explicitIdentity, false);
        return out.namedIds().get("deviceId");
    }

    /**
     * Dedicated helper for PRESERVE scene import only. Always saves a STOPPED copy with the caller's preserved
     * identity and never hijacks or overwrites an existing owner's identity entries.
     */
    public synchronized String createDeviceForPreserveImport(String sceneId, ObjectNode body, ObjectNode explicitIdentity) {
        if (body.path("startNow").asBoolean(false)) {
            throw V2Exception.unprocessable("PRECONDITION", "PRESERVE 导入仅允许创建停止态副本", "请先保存停止副本，启动前重检身份冲突");
        }
        var out = createDeviceInternal(sceneId, body, explicitIdentity, true);
        return out.namedIds().get("deviceId");
    }

    private OperationEngine.Outcome createDeviceInternal(String sceneId, ObjectNode body, ObjectNode explicitIdentity,
                                                         boolean allowIdentityConflict) {
        return createDeviceInternal(sceneId, body, explicitIdentity, allowIdentityConflict, false);
    }

    /** Runtime-only devices share the normal identity and port registries, never the saved inventory. */
    public synchronized String createTemporary(String sceneId, ObjectNode body, ObjectNode identity) {
        if (byScene.values().stream().mapToInt(Map::size).sum() >= settings.activeSettings().path("maxDevices").asInt(50)) {
            throw V2Exception.unprocessable("PRECONDITION", "已达到设备容量上限", "减少临时设备数");
        }
        return createDeviceInternal(sceneId, body, identity, false, true).namedIds().get("deviceId");
    }

    private OperationEngine.Outcome createDeviceInternal(String sceneId, ObjectNode body, ObjectNode explicitIdentity,
                                                         boolean allowIdentityConflict, boolean temporary) {
        String deviceId;
        DeviceRecord rec;
        boolean startNow = body.path("startNow").asBoolean(true);
        synchronized (this) {
            deviceId = "D" + devSeq.incrementAndGet();
            try {
                ObjectNode cfg = buildNewDeviceConfig(sceneId, body, deviceId, false, allowIdentityConflict);
                Set<String> unclaimed = Set.of();
                if (explicitIdentity != null || allowIdentityConflict) {
                    ObjectNode targetId = ((ObjectNode) cfg.path("identity")).deepCopy();
                    if (explicitIdentity != null) {
                        explicitIdentity.fields().forEachRemaining(e -> targetId.set(e.getKey(), e.getValue().deepCopy()));
                    }
                    List<String> chCodes = collectChannelGbIds(cfg);
                    String targetDevGb = targetId.path("gbId").asText("");
                    Set<String> seenCh = new HashSet<>();
                    for (String ch : chCodes) {
                        if (!targetDevGb.isEmpty() && targetDevGb.equals(ch)) {
                            throw V2Exception.invalidInput("通道国标编码不能与设备国标编码相同: " + ch, "/channels");
                        }
                        if (!seenCh.add(ch)) {
                            throw V2Exception.invalidInput("同一设备内通道国标编码重复: " + ch, "/channels");
                        }
                    }
                    // Atomic check-and-claim under IdentityAllocator monitor (strict lock order: DeviceService -> ids).
                    synchronized (ids) {
                        List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(targetId, chCodes, deviceId);
                        if (!allowIdentityConflict && !conflicts.isEmpty()) {
                            IdentityAllocator.ConflictEntry first = conflicts.get(0);
                            ObjectNode ownerTarget = StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId());
                            throw V2Exception.resourceConflict(
                                    "身份冲突: " + first.field() + "=" + first.value() + " (归属 " + first.ownerId() + ")",
                                    "/overrides/identity", ownerTarget);
                        }
                        ids.releaseOwner(deviceId);
                        if (allowIdentityConflict) {
                            unclaimed = ids.claimAvailable(targetId, chCodes, deviceId);
                        } else {
                            ids.claimExisting(targetId, chCodes, deviceId);
                        }
                    }
                    cfg.set("identity", targetId);
                }
                rec = new DeviceRecord(sceneId, deviceId, cfg);
                rec.temporary = temporary;
                if (temporary && cfg.at("/identity/gbId").asText().matches("[0-9]{20}")) {
                    // Prefer the same automatic SIP port across runs for platforms that include
                    // the source endpoint in the registration identity. The registry still owns
                    // collision checks, fallback and deployment range enforcement.
                    var limits = settings.activeSettings();
                    int first = limits.path("portFirst").asInt();
                    int last = limits.path("portLast").asInt();
                    int number = Integer.parseInt(cfg.at("/identity/gbId").asText().substring(13));
                    rec.lastAutoPorts.put(Listener.SIP, first + Math.floorMod(number - first, last - first + 1));
                }
                rec.unclaimedIdentities.addAll(unclaimed);
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(deviceId, rec);
                persistDeviceLocked(rec);
                for (JsonNode g : cfg.path("groupIds")) groups.addDeviceToGroup(sceneId, g.asText(), deviceId);
                runtime.bumpInstanceRevision();
            } catch (RuntimeException ex) {
                Map<String, DeviceRecord> sceneMap = byScene.get(sceneId);
                if (sceneMap != null) sceneMap.remove(deviceId);
                ids.releaseOwner(deviceId);
                ports.releaseOwner(deviceId);
                try { store.deleteIfExists(deviceFile(sceneId, deviceId)); } catch (RuntimeException ignored) {}
                throw ex;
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
    }

    private ObjectNode buildNewDeviceConfig(String sceneId, ObjectNode body, String ownerId, boolean dryRun) {
        return buildNewDeviceConfig(sceneId, body, ownerId, dryRun, false);
    }

    private ObjectNode buildNewDeviceConfig(String sceneId, ObjectNode body, String ownerId, boolean dryRun,
                                            boolean allowIdentityConflict) {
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

        ArrayNode protocols;
        if (ov.has("protocols")) {
            protocols = (ArrayNode) ov.path("protocols").deepCopy();
        } else if (defs.path("protocols").isArray() && !defs.path("protocols").isEmpty()) {
            protocols = (ArrayNode) defs.path("protocols").deepCopy();
        } else {
            protocols = StrictJson.arr().add("GB28181").add("ONVIF");
        }
        if (protocols.isEmpty()) throw V2Exception.invalidInput("至少启用一个协议", "/overrides/protocols");
        boolean hasGb = containsText(protocols, "GB28181");
        boolean hasOnvif = containsText(protocols, "ONVIF");

        ArrayNode profiles;
        if (ov.has("profiles")) {
            profiles = (ArrayNode) ov.path("profiles").deepCopy();
        } else if (defs.path("profiles").isArray()) {
            profiles = (ArrayNode) defs.path("profiles").deepCopy();
        } else {
            profiles = hasOnvif ? StrictJson.arr().add("S") : StrictJson.arr();
        }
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
        if (hasGb) validateSipTransports(sceneId, network, uppers);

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
            // Validate NVR IPC source reference belongs to same scene local IPC (never external ONVIF_DEVICE)
            if ("IPC".equals(ch.path("source").path("type").asText())) {
                String ipcId = ch.path("source").path("ipcId").asText();
                validateIpcChannelSourceLocked(sceneId, ownerId, ipcId);
            }
            if (hasGb && !dryRun) {
                String explicitChGb = ch.has("gbId") ? ch.path("gbId").asText() : null;
                if (allowIdentityConflict && explicitChGb != null && !explicitChGb.isEmpty()) {
                    // PRESERVE import (AC-66): keep valid explicit channel gbId without claiming or failing on external owners;
                    // reject intra-device duplicates or collisions with device gbId.
                    if (!explicitChGb.matches("[0-9]{20}")) {
                        throw V2Exception.invalidInput("通道国标编码必须为 20 位数字", "/channels");
                    }
                    if (explicitChGb.equals(identity.path("gbId").asText(""))) {
                        throw V2Exception.invalidInput("通道国标编码不能与设备国标编码相同: " + explicitChGb, "/channels");
                    }
                    for (JsonNode prevCh : channels) {
                        if (explicitChGb.equals(prevCh.path("gbId").asText(""))) {
                            throw V2Exception.invalidInput("同一设备内通道国标编码重复: " + explicitChGb, "/channels");
                        }
                    }
                    ch.put("gbId", explicitChGb);
                } else {
                    String chGb = ids.allocateChannelGbId(explicitChGb, ownerId);
                    ch.put("gbId", chGb);
                }
            }
            channels.add(ch);
        }

        ObjectNode baseMedia = defs.path("media").isObject()
                ? (ObjectNode) defs.path("media").deepCopy()
                : (ObjectNode) SettingsService.defaultSettings().path("media").deepCopy();
        ObjectNode media = mergePatch(baseMedia, ov.path("media"));
        ObjectNode baseArchive = defs.path("archive").isObject()
                ? (ObjectNode) defs.path("archive").deepCopy()
                : defaultDeviceArchive();
        ObjectNode archive = mergePatch(baseArchive, ov.path("archive"));
        ObjectNode baseClock = defs.path("clock").isObject()
                ? (ObjectNode) defs.path("clock").deepCopy()
                : StrictJson.obj().put("offsetMs", 0).put("timeZone", "UTC");
        ObjectNode clock = mergePatch(baseClock, ov.path("clock"));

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
        JsonNode alarmRulesNode = ov.has("alarmRules") ? ov.path("alarmRules") : defs.path("alarmRules");
        cfg.set("alarmRules", alarmRulesNode.isArray() ? alarmRulesNode.deepCopy() : StrictJson.arr());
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
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> configureConflictDiff(rec, body));
        ObjectNode patch = (ObjectNode) body.path("patch");
        ObjectNode merged = applyDevicePatch(sceneId, rec.saved, patch);
        boolean checkChannels = patch.has("channels")
                || (!containsText(rec.saved.path("protocols"), "GB28181") && containsText(merged.path("protocols"), "GB28181"));
        if (checkChannels) {
            validateAndCheckChannelGbIdsLocked(rec, merged, "/patch/channels");
        }
        if (hasPowerOrListeners(rec) && "NOW".equals(body.path("apply").asText())) {
            checkActiveConflictsLocked(rec, merged, "/identity");
        }
        ArrayNode changes = RevisionGuard.diff(rec.saved, merged);
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        ObjectNode rev = StrictJson.obj().put("revision", rec.revision);
        rev.set("target", target.deepCopy());
        String applies = "NOW".equals(body.path("apply").asText()) ? "IMMEDIATE" : "DEFERRED";
        var sessions = allSessionsForDevice(rec).stream().sorted().toList();
        return plans.create("configureDevice", bodyFp, "cfgdev:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + sessions,
                true, false, false, List.of(target), sessions, changes, List.of(), List.of(),
                List.of(), List.of(rev), applies, false, null);
    }

    public ObjectNode executeConfigure(OperationEngine ops, String requestId, String fingerprint,
                                       String sceneId, String deviceId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "configureDevice", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> configureConflictDiff(rec, body));
                plans.verify(planId, "configureDevice", fingerprint, "cfgdev:" + sceneId + ":" + deviceId + ":"
                        + rec.revision + ":" + allSessionsForDevice(rec).stream().sorted().toList(), false);
                ObjectNode patch = (ObjectNode) body.path("patch");
                ObjectNode merged = applyDevicePatch(sceneId, rec.saved, patch);
                boolean checkChannels = patch.has("channels")
                        || (!containsText(rec.saved.path("protocols"), "GB28181") && containsText(merged.path("protocols"), "GB28181"));
                if (checkChannels) {
                    validateAndCheckChannelGbIdsLocked(rec, merged, "/patch/channels");
                }
                if (hasPowerOrListeners(rec) && "NOW".equals(body.path("apply").asText("LATER"))) {
                    checkActiveConflictsLocked(rec, merged, "/identity");
                }
            }
        }, handle -> {
            OperationEngine.Outcome outcome;
            List<String> retired = List.of();
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode before = rec.active.deepCopy();
                outcome = applyDeviceConfigureInternal(sceneId, deviceId, (ObjectNode) body.path("patch"),
                        body.path("apply").asText("LATER"), target);
                if ("SUCCEEDED".equals(outcome.state()) && "APPLIED".equals(outcome.effect())) {
                    retired = retiredLocalChannels(before, rec.active);
                }
            }
            notifyRetiredLocalChannels(sceneId, deviceId, retired);
            return outcome;
        });
    }

    private ArrayNode configureConflictDiff(DeviceRecord rec, ObjectNode body) {
        JsonNode patch = body == null ? null : body.path("patch");
        if (patch != null && patch.isObject()) {
            try {
                ObjectNode proposed = applyDevicePatch(rec.sceneId, rec.saved, (ObjectNode) patch);
                ArrayNode patchDiff = RevisionGuard.diff(rec.saved, proposed);
                if (!patchDiff.isEmpty()) return patchDiff;
            } catch (RuntimeException ignored) {
                // Keep STALE_REVISION (412) intact when a stale caller also carries an invalid patch.
            }
        }
        return RevisionGuard.diff(rec.active, rec.saved);
    }

    private synchronized OperationEngine.Outcome applyDeviceConfigureInternal(String sceneId, String deviceId,
                                                                              ObjectNode patch, String applyMode, ObjectNode target) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode next = applyDevicePatch(sceneId, rec.saved, patch);
        boolean channelsChanged = (patch != null && patch.has("channels"))
                || (!containsText(rec.saved.path("protocols"), "GB28181") && containsText(next.path("protocols"), "GB28181"));
        if (channelsChanged) {
            validateAndCheckChannelGbIdsLocked(rec, next, "/patch/channels");
        }
        if (hasPowerOrListeners(rec) && !"LATER".equals(applyMode)) {
            checkActiveConflictsLocked(rec, next, "/identity");
        }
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
        return applyActiveConfigOrRollback(rec, previousActive, target, channelsChanged);
    }

    public synchronized ObjectNode previewApply(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, body.path("revision").asLong(-1));
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> RevisionGuard.diff(rec.active, rec.saved));
        if (!"DISCARD".equals(body.path("action").asText())) {
            validateSipTransports(sceneId, rec.saved);
            boolean checkCh = !rec.saved.path("channels").equals(rec.active.path("channels"))
                    || (!containsText(rec.active.path("protocols"), "GB28181") && containsText(rec.saved.path("protocols"), "GB28181"));
            if (checkCh) {
                validateAndCheckChannelGbIdsLocked(rec, rec.saved, "/channels");
            }
            if (hasPowerOrListeners(rec)) {
                checkActiveConflictsLocked(rec, rec.saved, "/identity");
            }
        }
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
                if (!"DISCARD".equals(body.path("action").asText())) {
                    validateSipTransports(sceneId, rec.saved);
                    boolean checkCh = !rec.saved.path("channels").equals(rec.active.path("channels"))
                            || (!containsText(rec.active.path("protocols"), "GB28181") && containsText(rec.saved.path("protocols"), "GB28181"));
                    if (checkCh) {
                        validateAndCheckChannelGbIdsLocked(rec, rec.saved, "/channels");
                    }
                    if (hasPowerOrListeners(rec)) {
                        checkActiveConflictsLocked(rec, rec.saved, "/identity");
                    }
                }
            }
        }, handle -> {
            OperationEngine.Outcome outcome;
            List<String> retired = List.of();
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
                ObjectNode before = rec.active.deepCopy();
                boolean channelsChanged = !rec.saved.path("channels").equals(rec.active.path("channels"))
                        || (!containsText(rec.active.path("protocols"), "GB28181") && containsText(rec.saved.path("protocols"), "GB28181"));
                outcome = applyActiveConfigOrRollback(rec, before, target, channelsChanged);
                if ("SUCCEEDED".equals(outcome.state()) && "APPLIED".equals(outcome.effect())) {
                    retired = retiredLocalChannels(before, rec.active);
                }
            }
            notifyRetiredLocalChannels(sceneId, deviceId, retired);
            return outcome;
        });
    }

    private OperationEngine.Outcome applyActiveConfigOrRollback(DeviceRecord rec, ObjectNode previousActive,
                                                                ObjectNode target, boolean channelsChanged) {
        validateSipTransports(rec.sceneId, rec.saved);
        Set<String> previousUnclaimed = new LinkedHashSet<>(rec.unclaimedIdentities);
        Map<String, ObjectNode> previousBindings = new LinkedHashMap<>();
        rec.bindingsByPeer.forEach((k, v) -> previousBindings.put(k, v.deepCopy()));
        Map<String, String> previousBindingIds = new LinkedHashMap<>(rec.bindingIdByPeer);
        String previousGbState = rec.gbState;
        String previousOnvifState = rec.onvifState;
        List<String> claimedNow = List.of();
        boolean gatewayTouched = false;
        boolean running = hasPowerOrListeners(rec);
        EnumSet<Listener> wanted = listenersAfterApply(rec, rec.saved);
        EnumMap<Listener, Integer> nextPorts = new EnumMap<>(rec.listenerPorts);
        ResourceRegistry.Change change = null;
        ObjectNode unchangedGb = null;
        try {
            if (running && listenersChanged(rec, rec.saved)) {
                nextPorts.clear();
                change = ports.replace(rec.deviceId, networkReservation(rec, rec.saved, wanted, nextPorts));
            }
            if (running) {
                claimedNow = ensureIdentitiesClaimedLocked(rec, rec.saved, "/identity");
            } else if (channelsChanged) {
                claimedNow = claimChannelGbIdsLocked(rec, rec.saved, "/channels");
            }
            rec.active = rec.saved.deepCopy();
            rec.initRuntimeChannelsFromActive();
            syncBindingsWithUppersLocked(rec);
            if (running) {
                if ("READY".equals(previousGbState) && wanted.contains(Listener.SIP)
                        && Objects.equals(rec.listenerPorts.get(Listener.SIP), nextPorts.get(Listener.SIP))
                        && sameSipNetwork(previousActive.path("network"), rec.active.path("network"))) {
                    unchangedGb = previousActive;
                }
                gatewayTouched = true;
                if (wanted.contains(Listener.SIP)) {
                    startProtocol(rec, "GB28181", nextPorts, change);
                    rec.gbState = "READY";
                } else if ("READY".equals(rec.gbState)) {
                    stopGbLocked(rec);
                }
                if (wanted.contains(Listener.ONVIF_SOAP)) {
                    startProtocol(rec, "ONVIF", nextPorts, change);
                    rec.onvifState = "READY";
                } else if ("READY".equals(rec.onvifState)) {
                    gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
                    rec.onvifState = "STOPPED";
                }
                registerAutoBindingsLocked(rec, unchangedGb);
            }
            if (channelsChanged || running) {
                syncChannelOwnershipAfterCommitLocked(rec);
            }
            rec.activeRevision = rec.revision;
            rec.applyState = "ACTIVE";
            persistDeviceLocked(rec);
            if (change != null) {
                change.commit();
                rec.rememberPorts(nextPorts);
            }
            previousBindings.forEach((id, before) -> AuthorityChange.compare(rec.sceneId, rec.deviceId, before,
                    rec.bindingsByPeer.get(id), authorityObserver));
            if ("READY".equals(previousOnvifState) && !"READY".equals(rec.onvifState)) {
                authorityObserver.accept(AuthorityChange.protocol(rec.sceneId, "ONVIF", rec.deviceId));
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", rec.deviceId));
        } catch (RuntimeException ex) {
            if (change != null) change.restore();
            rollbackClaimedIdentitiesLocked(rec, claimedNow, previousUnclaimed, rec.saved.path("identity"));
            ObjectNode failedConfig = rec.saved;
            // Rollback active & saved with bumped revision (Review Focus #3)
            rec.active = previousActive.deepCopy();
            rec.saved = previousActive.deepCopy();
            rec.revision++;
            rec.activeRevision = rec.revision;
            rec.applyState = "ROLLED_BACK";
            rec.initRuntimeChannelsFromActive();
            rec.bindingsByPeer.clear();
            previousBindings.forEach((k, v) -> rec.bindingsByPeer.put(k, v.deepCopy()));
            rec.bindingIdByPeer.clear();
            rec.bindingIdByPeer.putAll(previousBindingIds);
            if (gatewayTouched) {
                try {
                    if ("READY".equals(previousGbState) && containsText(previousActive.path("protocols"), "GB28181")) {
                        startProtocol(rec, "GB28181", rec.listenerPorts, null);
                        rec.gbState = "READY";
                    } else if ("READY".equals(rec.gbState)) {
                        stopGbLocked(rec);
                    }
                } catch (RuntimeException ignored) {}
                try {
                    if ("READY".equals(previousOnvifState) && containsText(previousActive.path("protocols"), "ONVIF")) {
                        startProtocol(rec, "ONVIF", rec.listenerPorts, null);
                        rec.onvifState = "READY";
                    } else if ("READY".equals(rec.onvifState)) {
                        gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
                        rec.onvifState = "STOPPED";
                    }
                } catch (RuntimeException ignored) {}
                try {
                    registerAutoBindingsLocked(rec, unchangedGb == null ? null : failedConfig);
                } catch (RuntimeException ignored) {}
            }
            persistDeviceLocked(rec);
            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED", "设备配置应用失败，已回退原有效值: " + ex.getMessage(),
                    "APPLY", true, "读取最新 revision 后修正并重试").toIssueNode();
            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
            res.set("target", target.deepCopy());
            res.set("issue", issue.deepCopy());
            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of("deviceId", rec.deviceId));
        } finally {
            if (change != null) change.close();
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
                try {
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
                } catch (RuntimeException ex) {
                    Map<String, DeviceRecord> sceneMap = byScene.get(sceneId);
                    if (sceneMap != null) sceneMap.remove(newId);
                    ids.releaseOwner(newId);
                    ports.releaseOwner(newId);
                    try { store.deleteIfExists(deviceFile(sceneId, newId)); } catch (RuntimeException ignored) {}
                    throw ex;
                }
            }
        });
    }

    public ObjectNode power(OperationEngine ops, String requestId, String fingerprint,
                            String sceneId, String deviceId, String action) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "power", List.of(target), () -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if ("START".equals(action) || "RESTART".equals(action)) {
                    validateSipTransports(sceneId, rec.active);
                    String plFault = activePowerLossFaultFinder.apply(sceneId, deviceId);
                    if (plFault != null) {
                        throw V2Exception.busy("设备存在生效中的 POWER_LOSS 故障，请先调用 recoverFault 恢复",
                                plFault, StrictJson.obj().put("kind", "FAULT").put("id", plFault).put("sceneId", sceneId).put("deviceId", deviceId));
                    }
                    checkActiveConflictsLocked(rec, rec.active, "/identity");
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
                if (!"STOP".equals(action)) {
                    if ("GB28181".equals(protocol)) validateSipTransports(sceneId, rec.active);
                    checkActiveConflictsLocked(rec, rec.active, "/identity");
                }
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                if (!containsText(rec.active.path("protocols"), protocol)) {
                    throw V2Exception.unprocessable("UNSUPPORTED", "设备未启用协议 " + protocol, "请先在设备配置中启用该协议");
                }
                boolean gb = "GB28181".equals(protocol);
                boolean ready = "READY".equals(gb ? rec.gbState : rec.onvifState);
                if (ready && !"START".equals(action)) {
                    stopProtocolLocked(rec, gb);
                    ready = false;
                }
                if (!ready && !"STOP".equals(action)) {
                    startListenersLocked(rec, listeners(gb, !gb), false);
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
                ObjectNode binding = findBindingLocked(rec, bindingId);
                registrationGuard.check(sceneId, body.path("labId").asText(null), deviceId, binding.path("peerId").asText());
                if (Set.of("REGISTER", "RENEW").contains(body.path("action").asText())) {
                    validateSipBinding(sceneId, rec.active.path("network"), findUpperByPeer(rec.active, binding.path("peerId").asText()));
                }
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode b = findBindingLocked(rec, bindingId);
                registrationGuard.check(sceneId, body.path("labId").asText(null), deviceId, b.path("peerId").asText());
                String peerId = b.path("peerId").asText();
                String action = body.path("action").asText();
                String labId = body.hasNonNull("labId") && !body.path("labId").asText().isBlank()
                        ? body.path("labId").asText() : null;
                long startNs = System.nanoTime();
                String phase = "REGISTER";
                String observation = "LOCAL";
                String evMsg;
                String rawRedacted = null;
                String stageState = "SUCCEEDED";
                ObjectNode issue = null;
                List<ObjectNode> fields = new ArrayList<>();
                fields.add(StrictJson.obj().put("key", "action").put("value", action));

                switch (action) {
                    case "REGISTER", "RENEW" -> {
                        ObjectNode upper = findUpperByPeer(rec.active, peerId);
                        validateSipBinding(sceneId, rec.active.path("network"), upper);
                        var ev = gateway.registerBindingDetailed(deviceId, bindingId, upper, rec.generation);
                        b.put("state", ev.state()).put("heartbeat", ev.heartbeat());
                        if (ev.issue() == null && "REGISTERED".equals(ev.state())) {
                            b.put("lastAckAt", StrictJson.nowUtc());
                            b.remove("issue");
                        } else if (ev.issue() != null) {
                            b.set("issue", ev.issue().deepCopy());
                        }
                        observation = ev.observation();
                        rawRedacted = ev.rawRedacted();
                        issue = ev.issue();
                        fields.add(StrictJson.obj().put("key", "bindingState").put("value", ev.state()));
                        fields.add(StrictJson.obj().put("key", "heartbeat").put("value", ev.heartbeat()));
                        if (ev.sipStatus() != null) {
                            fields.add(StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(ev.sipStatus())));
                        }
                        if (ev.expiresSeconds() != null) {
                            fields.add(StrictJson.obj().put("key", "expiresSeconds").put("value", String.valueOf(ev.expiresSeconds())));
                        }
                        if (ev.upperObserved() != null) {
                            fields.add(StrictJson.obj().put("key", "upperRegistered").put("value", String.valueOf(ev.upperObserved())));
                        }
                        if (ev.issue() != null) {
                            String code = ev.issue().path("code").asText("FAILED");
                            stageState = "TIMEOUT".equals(code) ? "TIMEOUT" : "FAILED";
                            evMsg = action + ("TIMEOUT".equals(code) ? " timeout (no ACK)"
                                    : (ev.sipStatus() != null ? " rejected (SIP " + ev.sipStatus() + ")" : " failed (" + code + ")"));
                        } else if (ev.sipStatus() != null) {
                            evMsg = action + " " + ev.sipStatus() + " OK"
                                    + (ev.expiresSeconds() != null ? " (Expires=" + ev.expiresSeconds() + "s)" : "");
                        } else {
                            evMsg = action + " (local mock, no wire ACK)";
                        }
                    }
                    case "UNREGISTER" -> {
                        var ev = gateway.unregisterBindingDetailed(deviceId, bindingId, rec.generation);
                        b.put("state", "MANUAL_OFF").put("heartbeat", "NONE");
                        if (ev.issue() == null && ev.sipStatus() != null && ev.sipStatus() >= 200 && ev.sipStatus() < 300) {
                            b.put("lastAckAt", StrictJson.nowUtc());
                            b.remove("issue");
                        } else if (ev.issue() != null) {
                            b.set("issue", ev.issue().deepCopy());
                        }
                        observation = ev.observation();
                        rawRedacted = ev.rawRedacted();
                        issue = ev.issue();
                        fields.add(StrictJson.obj().put("key", "bindingState").put("value", "MANUAL_OFF"));
                        fields.add(StrictJson.obj().put("key", "heartbeat").put("value", "NONE"));
                        if (ev.sipStatus() != null) {
                            fields.add(StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(ev.sipStatus())));
                        }
                        if (ev.upperObserved() != null) {
                            fields.add(StrictJson.obj().put("key", "upperRegistered").put("value", String.valueOf(ev.upperObserved())));
                        }
                        if (ev.issue() != null) {
                            stageState = "TIMEOUT".equals(ev.issue().path("code").asText()) ? "TIMEOUT" : "FAILED";
                            evMsg = "UNREGISTER unconfirmed (" + ev.issue().path("code").asText("FAILED") + ")";
                        } else if (ev.sipStatus() != null) {
                            evMsg = "UNREGISTER (Expires=0) " + ev.sipStatus() + " OK";
                        } else {
                            evMsg = "UNREGISTER (local)";
                        }
                    }
                    case "PAUSE_HEARTBEAT" -> {
                        gateway.setBindingHeartbeatPaused(deviceId, bindingId, true, rec.generation);
                        b.put("heartbeat", "PAUSED");
                        phase = "APPLY";
                        fields.add(StrictJson.obj().put("key", "heartbeat").put("value", "PAUSED"));
                        evMsg = "Heartbeat PAUSED";
                    }
                    case "RESUME_HEARTBEAT" -> {
                        gateway.setBindingHeartbeatPaused(deviceId, bindingId, false, rec.generation);
                        String hb = "REGISTERED".equals(b.path("state").asText()) ? "FRESH" : "NONE";
                        b.put("heartbeat", hb);
                        phase = "APPLY";
                        fields.add(StrictJson.obj().put("key", "heartbeat").put("value", hb));
                        evMsg = "Heartbeat RESUMED (" + hb + ")";
                    }
                    default -> throw V2Exception.invalidInput("无效 registration 动作: " + action, "/action");
                }
                long elapsedMs = Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
                if (!"REGISTERED".equals(b.path("state").asText())) {
                    authorityObserver.accept(AuthorityChange.binding(sceneId, deviceId, peerId));
                }
                RegistrationObserver obs = this.registrationObserver;
                if (obs != null) {
                    String observed = observation, observedPhase = phase, trace = rawRedacted, result = stageState;
                    ObjectNode observedIssue = issue == null ? null : issue.deepCopy();
                    var evidence = List.copyOf(fields);
                    ops.afterWork(() -> obs.onRegistration(sceneId, labId, handle.operationId(), deviceId, peerId,
                            bindingId, action, observed, evMsg, observedPhase, elapsedMs, evidence, trace, result, observedIssue));
                }
                String opState = issue != null ? "FAILED" : "SUCCEEDED";
                ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                ObjectNode stage = StrictJson.obj().put("phase", phase).put("state", stageState).put("elapsedMs", elapsedMs);
                if (issue != null) stage.set("issue", issue.deepCopy());
                return OperationEngine.Outcome.of(opState, "APPLIED", List.of(res), List.of(stage), issue, null,
                        Map.of("deviceId", deviceId));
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
            OperationEngine.Outcome outcome;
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
                outcome = OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
            notifyRetiredLocalChannels(sceneId, deviceId, Collections.singletonList(null));
            return outcome;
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
            OperationEngine.Outcome outcome;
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
                outcome = OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
            }
            notifyRetiredLocalChannels(sceneId, deviceId, Collections.singletonList(null));
            return outcome;
        });
    }

    public synchronized ObjectNode previewApplyTemplate(String sceneId, String deviceId, Long ifMatch, ObjectNode body, String bodyFp) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        RevisionGuard.requireMatch(ifMatch, rec.revision, () -> applyTemplateConflictDiff(rec, body));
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
                RevisionGuard.requireMatch(ifMatch, rec.revision, () -> applyTemplateConflictDiff(rec, body));
                ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
                validateApplyTemplateScope(tpl.path("value").path("type").asText(), body);
                plans.verify(planId, "applyTemplate", fingerprint,
                        "applytpl:" + sceneId + ":" + deviceId + ":" + rec.revision + ":" + body.path("templateId").asText(), false);
            }
        }, handle -> {
            synchronized (this) {
                DeviceRecord rec = requireRecord(sceneId, deviceId);
                ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
                ObjectNode patch = buildApplyTemplatePatch(rec, tpl, body);
                return applyDeviceConfigureInternal(sceneId, deviceId, patch, body.path("apply").asText("LATER"), target);
            }
        });
    }

    private ObjectNode buildApplyTemplatePatch(DeviceRecord rec, ObjectNode tpl, ObjectNode body) {
        String tplType = tpl.path("value").path("type").asText();
        ObjectNode patch = StrictJson.obj();
        if ("TRACK".equals(tplType)) {
            patch.set("track", tpl.path("value").path("track").deepCopy());
        } else if ("FAULT".equals(tplType)) {
            ArrayNode rules = rec.saved.path("faultRules").isArray()
                    ? (ArrayNode) rec.saved.path("faultRules").deepCopy()
                    : StrictJson.arr();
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
        return patch;
    }

    private ArrayNode applyTemplateConflictDiff(DeviceRecord rec, ObjectNode body) {
        if (body != null && body.has("templateId")) {
            try {
                ObjectNode tpl = templates.getTemplate(body.path("templateId").asText());
                String tplType = tpl.path("value").path("type").asText();
                if (!"FAULT".equals(tplType) || body.has("faultScope")) {
                    ObjectNode patch = buildApplyTemplatePatch(rec, tpl, body);
                    ObjectNode proposed = applyDevicePatch(rec.sceneId, rec.saved, patch);
                    ArrayNode diff = RevisionGuard.diff(rec.saved, proposed);
                    if (!diff.isEmpty()) return diff;
                }
            } catch (RuntimeException ignored) {
                // Keep STALE_REVISION (412) intact when a stale caller also references an invalid/missing template.
            }
        }
        return RevisionGuard.diff(rec.active, rec.saved);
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
            OperationEngine.Outcome outcome;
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
                outcome = OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("deviceId", deviceId));
            }
            if (!online) notifyRetiredLocalChannels(sceneId, deviceId, List.of(channelId));
            return outcome;
        });
    }

    public synchronized List<ObjectNode> previewStartConflicts(String sceneId) {
        List<ObjectNode> issues = new ArrayList<>();
        Map<String, String> seenSerial = new HashMap<>();
        Map<String, String> seenMac = new HashMap<>();
        Map<String, String> seenGb = new HashMap<>();
        Map<String, String> seenOnvif = new HashMap<>();
        for (DeviceRecord rec : byScene.getOrDefault(sceneId, Map.of()).values()) {
            List<String> chCodes = collectChannelGbIds(rec.active);
            List<String> conflicts = ids.findConflicts(rec.active.path("identity"), chCodes, rec.deviceId);
            for (String msg : conflicts) {
                issues.add(V2Exception.resourceConflict("启动场景前发现身份冲突: " + msg,
                        "/identity", StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", sceneId)).toIssueNode());
            }
            recordIntraSceneConflict(seenSerial, rec.active.path("identity").path("serial").asText(null), "serial", rec, sceneId, issues);
            recordIntraSceneConflict(seenMac, rec.active.path("identity").path("mac").asText(null), "mac", rec, sceneId, issues);
            recordIntraSceneConflict(seenGb, rec.active.path("identity").path("gbId").asText(null), "gbId", rec, sceneId, issues);
            recordIntraSceneConflict(seenOnvif, rec.active.path("identity").path("onvifUuid").asText(null), "onvifUuid", rec, sceneId, issues);
            for (String ch : chCodes) {
                recordIntraSceneConflict(seenGb, ch, "channel.gbId", rec, sceneId, issues);
            }
        }
        return issues;
    }

    private List<DeviceRecord> sceneStartOrder(String sceneId) {
        // Source IPCs must be online before NVRs try to resolve them.
        return byScene.getOrDefault(sceneId, Map.of()).values().stream()
                .sorted(Comparator.comparing(rec -> "NVR".equals(rec.active.path("kind").asText()))).toList();
    }

    public synchronized void planScenePorts(String sceneId, SceneService.StartPorts preview) {
        for (DeviceRecord rec : sceneStartOrder(sceneId)) {
            if ("ON".equals(rec.power)) continue;
            var wanted = missingListeners(rec);
            if (!wanted.isEmpty()) {
                preview.add(rec.deviceId, networkReservation(rec, rec.active, wanted, new EnumMap<>(Listener.class)));
            }
        }
    }

    public synchronized void startSceneDevices(String sceneId) {
        List<DeviceRecord> sceneDevices = sceneStartOrder(sceneId);
        // Pre-check all devices in the scene against global ownership and against each other before starting any.
        synchronized (ids) {
            Map<String, String> seenSerial = new HashMap<>();
            Map<String, String> seenMac = new HashMap<>();
            Map<String, String> seenGb = new HashMap<>();
            Map<String, String> seenOnvif = new HashMap<>();
            for (DeviceRecord rec : sceneDevices) {
                List<String> chCodes = collectChannelGbIds(rec.active);
                List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(rec.active.path("identity"), chCodes, rec.deviceId);
                if (!conflicts.isEmpty()) {
                    IdentityAllocator.ConflictEntry first = conflicts.get(0);
                    throw V2Exception.resourceConflict(
                            "启动场景前发现身份冲突: " + first.field() + "=" + first.value() + " (归属 " + first.ownerId() + ")",
                            "/identity", StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId()));
                }
                checkIntraSceneStartConflict(seenSerial, rec.active.path("identity").path("serial").asText(null), "serial", rec.deviceId);
                checkIntraSceneStartConflict(seenMac, rec.active.path("identity").path("mac").asText(null), "mac", rec.deviceId);
                checkIntraSceneStartConflict(seenGb, rec.active.path("identity").path("gbId").asText(null), "gbId", rec.deviceId);
                checkIntraSceneStartConflict(seenOnvif, rec.active.path("identity").path("onvifUuid").asText(null), "onvifUuid", rec.deviceId);
                for (String ch : chCodes) {
                    checkIntraSceneStartConflict(seenGb, ch, "channel.gbId", rec.deviceId);
                }
            }
        }
        Deque<Runnable> undo = new ArrayDeque<>();
        try {
            for (DeviceRecord rec : sceneDevices) {
                if ("ON".equals(rec.power)) continue;
                var wanted = missingListeners(rec);
                var unclaimed = Set.copyOf(rec.unclaimedIdentities);
                var claimed = startListenersLocked(rec, wanted, true);
                undo.push(() -> {
                    // A protocol may already have been started independently while power was OFF.
                    if (wanted.contains(Listener.ONVIF_SOAP)) stopProtocolLocked(rec, false);
                    if (wanted.contains(Listener.SIP)) stopProtocolLocked(rec, true);
                    rec.power = "OFF";
                    for (var channel : rec.channels.values()) channel.put("online", false);
                    if (!claimed.isEmpty() || !unclaimed.equals(rec.unclaimedIdentities)) {
                        rollbackClaimedIdentitiesLocked(rec, claimed, unclaimed);
                        persistDeviceLocked(rec);
                    }
                });
            }
        } catch (RuntimeException failure) {
            for (var rollback : undo) {
                try {
                    rollback.run();
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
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
            if ("PRESERVE".equals(identityMode)) {
                List<String> chCodes = collectChannelGbIds(cfg);
                synchronized (ids) {
                    copy.unclaimedIdentities.addAll(ids.claimAvailable(cfg.path("identity"), chCodes, newId));
                }
            }
            byScene.computeIfAbsent(dstSceneId, k -> new LinkedHashMap<>()).put(newId, copy);
            persistDeviceLocked(copy);
        }
        return devMap;
    }

    private ObjectNode registeredUpper(DeviceRecord record, String peerId) {
        if (record == null || peerId == null || !"READY".equals(record.gbState)) return null;
        ObjectNode binding = record.bindingsByPeer.get(peerId);
        if (binding == null || !peerId.equals(binding.path("peerId").asText())
                || !"REGISTERED".equals(binding.path("state").asText())
                || binding.path("generation").asLong(-1) != record.generation) return null;
        return findUpperByPeer(record.active, peerId);
    }

    public synchronized boolean hasRegisteredUpper(String sceneId, String deviceId, String peerId) {
        return registeredUpper(byScene.getOrDefault(sceneId, Map.of()).get(deviceId), peerId) != null;
    }

    public synchronized boolean isChannelGrantedToPeer(String sceneId, String deviceId, String peerId, String channelId) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(deviceId);
        ObjectNode upper = registeredUpper(rec, peerId);
        if (upper == null || channelId == null || !rec.channels.containsKey(channelId)) return false;
        if (!upper.has("grants")) return true;
        for (JsonNode grant : upper.path("grants")) {
            if (channelId.equals(grant.path("channelId").asText())) return true;
        }
        return false;
    }

    public synchronized List<ObjectNode> grantedChannelsForPeer(String sceneId, String deviceId, String peerId) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        ObjectNode upper = registeredUpper(rec, peerId);
        if (upper == null) return List.of();
        List<ObjectNode> out = new ArrayList<>();
        if (upper.has("grants")) {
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

    public List<ObjectNode> resolveDevices(String name, String sceneId) {
        record Snapshot(String sceneId, String deviceId, String name, String state) {}
        List<Snapshot> snaps = new ArrayList<>();
        synchronized (this) {
            for (var e : byScene.entrySet()) {
                if (sceneId != null && !sceneId.equals(e.getKey())) continue;
                for (DeviceRecord rec : e.getValue().values()) {
                    String nm = rec.active.path("name").asText();
                    if (name != null && !nm.contains(name) && !rec.deviceId.equals(name)) continue;
                    snaps.add(new Snapshot(rec.sceneId, rec.deviceId, nm, rec.power));
                }
            }
        }
        // Resolve scene names outside DeviceService monitor to preserve strict lock ordering.
        Map<String, String> sceneNames = new HashMap<>();
        List<ObjectNode> out = new ArrayList<>();
        for (Snapshot s : snaps) {
            String scName = sceneNames.computeIfAbsent(s.sceneId(),
                    sid -> scenes.exists(sid) ? scenes.getScene(sid).path("name").asText() : sid);
            ObjectNode c = StrictJson.obj().put("name", s.name()).put("sceneName", scName).put("state", s.state());
            c.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", s.deviceId()).put("sceneId", s.sceneId()));
            out.add(c);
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

    public record DeviceBaseline(String deviceId, long revision, long generation, String power,
                                 Map<String, String> bindingStates, List<String> activeSessions) {}

    public synchronized DeviceBaseline captureBaseline(String sceneId, String deviceId) {
        DeviceRecord rec = requireRecord(sceneId, deviceId);
        Map<String, String> bStates = new LinkedHashMap<>();
        rec.bindingsByPeer.forEach((peerId, b) -> bStates.put(peerId, b.path("state").asText("IDLE")));
        return new DeviceBaseline(deviceId, rec.revision, rec.generation, rec.power,
                Map.copyOf(bStates), allSessionsForDevice(rec));
    }

    /** A reviewed cleanup retry tolerates an edited revision, never a new power cycle or unrelated sessions. */
    public synchronized boolean restoreBaseline(String sceneId, DeviceBaseline baseline, boolean reviewedRetry) {
        DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).get(baseline.deviceId());
        if (rec == null) return false;
        if (!reviewedRetry && rec.revision != baseline.revision()) return false;
        boolean startedHere = !"ON".equals(baseline.power()) && "ON".equals(rec.power);
        if (rec.generation != baseline.generation() + (startedHere ? 1 : 0)) return false;
        if (!startedHere && !rec.power.equals(baseline.power())) return false;
        for (var entry : rec.bindingsByPeer.entrySet()) {
            String current = entry.getValue().path("state").asText("IDLE");
            String original = baseline.bindingStates().getOrDefault(entry.getKey(), "IDLE");
            if (!original.equals(current)) return false;
        }
        if (!baseline.activeSessions().containsAll(allSessionsForDevice(rec))) return false;
        if (startedHere) {
            stopDeviceLocked(rec);
            persistDeviceLocked(rec);
        }
        return true;
    }

    public record PressureTarget(String deviceId, long generation, long revision, ObjectNode binding,
                                 ObjectNode upper, int portCount) {}

    /** Under the inventory lock only prepare listeners. SIP I/O must not serialize all devices. */
    public synchronized PressureTarget preparePressure(String scene, String id, String peer, String protocol,
                                                       DeviceBaseline expected) {
        DeviceRecord rec = requireRecord(scene, id);
        if (expected != null && !expected.equals(captureBaseline(scene, id))) {
            throw V2Exception.unprocessable("PRECONDITION", "压测开始后设备状态已变化", "核对设备后重新预览");
        }
        ObjectNode upper = peer == null ? null : findUpperByPeer(rec.active, peer);
        if (!containsText(rec.active.path("protocols"), protocol) || (peer != null && upper == null)) {
            throw V2Exception.unprocessable("PRECONDITION", "设备未启用目标协议或未绑定所选上级", "核对协议与上级绑定");
        }
        if (!"ON".equals(rec.power)) startListenersLocked(rec, missingListeners(rec), true, false);
        ObjectNode binding = peer == null ? null : rec.bindingsByPeer.get(peer);
        if (peer != null && (binding == null || !"READY".equals(rec.gbState)
                || "MANUAL_OFF".equals(binding.path("state").asText()))) {
            throw V2Exception.unprocessable("PRECONDITION", "绑定不可用或已手动注销", "显式恢复绑定后重试");
        }
        if (binding != null) binding.put("generation", rec.generation);
        return new PressureTarget(id, rec.generation, rec.revision, binding == null ? null : binding.deepCopy(),
                upper == null ? null : upper.deepCopy(), rec.listenerPorts.size());
    }

    private synchronized ObjectNode checkPressureBinding(String scene, PressureTarget target) {
        var rec = requireRecord(scene, target.deviceId());
        var binding = rec.bindingsByPeer.get(target.upper().path("peerId").asText());
        if (target.generation() != rec.generation || target.revision() != rec.revision
                || !"READY".equals(rec.gbState) || binding == null || "MANUAL_OFF".equals(binding.path("state").asText())
                || !target.binding().path("bindingId").equals(binding.path("bindingId"))) {
            throw V2Exception.unprocessable("PRECONDITION", "压测设备或绑定已变化", "重新预览设备");
        }
        return binding;
    }

    public DeviceProtocolGateway.RegistrationEvidence pressureRegister(String scene, PressureTarget target, boolean enable) {
        String bindingId = checkPressureBinding(scene, target).path("bindingId").asText();
        var evidence = enable
                ? gateway.registerBindingDetailed(target.deviceId(), bindingId, target.upper(), target.generation())
                : gateway.unregisterBindingDetailed(target.deviceId(), bindingId, target.generation());
        synchronized (this) {
            var binding = checkPressureBinding(scene, target);
            binding.put("state", enable ? evidence.state() : "IDLE").put("heartbeat", evidence.heartbeat());
            if (evidence.issue() != null) binding.set("issue", evidence.issue().deepCopy());
            else {
                binding.remove("issue");
                if (enable) binding.put("lastAckAt", StrictJson.nowUtc());
            }
        }
        return evidence;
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

    public void patchDeviceDirectly(String sceneId, String deviceId, ObjectNode patch, String apply) {
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
        List<String> retired = List.of();
        synchronized (this) {
            DeviceRecord rec = requireRecord(sceneId, deviceId);
            ObjectNode before = rec.active.deepCopy();
            var outcome = applyDeviceConfigureInternal(sceneId, deviceId, patch, apply, target);
            if (!"SUCCEEDED".equals(outcome.state())) {
                throw V2Exception.of(409, "APPLY_FAILED", "设备配置应用失败，已回退原有效值", "APPLY", true, "检查设备配置");
            }
            if ("APPLIED".equals(outcome.effect())) {
                retired = retiredLocalChannels(before, rec.active);
            }
            runtime.bumpInstanceRevision();
        }
        notifyRetiredLocalChannels(sceneId, deviceId, retired);
    }

    public void deleteDeviceDirectly(String sceneId, String deviceId) {
        synchronized (this) {
            DeviceRecord rec = byScene.getOrDefault(sceneId, Map.of()).remove(deviceId);
            if (rec == null) return;
            stopDeviceLocked(rec);
            ids.releaseOwner(deviceId);
            ports.releaseOwner(deviceId);
            groups.removeDeviceFromAllGroups(sceneId, deviceId);
            store.deleteIfExists(store.resolve("scenes", sceneId, "devices", deviceId + ".json"));
            runtime.bumpInstanceRevision();
        }
        notifyRetiredLocalChannels(sceneId, deviceId, Collections.singletonList(null));
    }

    public synchronized void linkNvrChannelDirectly(String sceneId, String nvrDeviceId, String channelId, String ipcDeviceId, String access) {
        DeviceRecord nvr = requireRecord(sceneId, nvrDeviceId);
        validateIpcChannelSourceLocked(sceneId, nvrDeviceId, ipcDeviceId);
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

    private static boolean listenersChanged(DeviceRecord rec, ObjectNode config) {
        return !rec.active.path("network").equals(config.path("network"))
                || !rec.active.path("protocols").equals(config.path("protocols"))
                || !listenerTransport(Listener.SIP, rec.active).equals(listenerTransport(Listener.SIP, config));
    }

    private enum Listener {
        SIP("sipPort", "UDP"), ONVIF_SOAP("soapPort", "TCP"),
        ONVIF_DISCOVERY("discoveryPort", "UDP"), RTSP("rtspPort", "TCP");

        final String field;
        final String transport;

        Listener(String field, String transport) {
            this.field = field;
            this.transport = transport;
        }

        Integer requested(JsonNode network) {
            if (this == ONVIF_SOAP) return ResourceRegistry.soapPort(network);
            return network.has(field) ? network.path(field).asInt() : null;
        }
    }

    private static String listenerTransport(Listener listener, JsonNode config) {
        if (listener != Listener.SIP || config == null) return listener.transport;
        JsonNode network = config.path("network");
        if (network.has("transport")) {
            return network.path("transport").asText("UDP");
        }
        JsonNode uppers = config.path("uppers");
        if (uppers.isArray() && !uppers.isEmpty()) {
            boolean allTcp = true;
            for (JsonNode up : uppers) {
                if (!"TCP".equals(up.path("transport").asText("UDP"))) {
                    allTcp = false;
                    break;
                }
            }
            if (allTcp) return "TCP";
        }
        return "UDP";
    }

    private static EnumSet<Listener> listeners(boolean gb, boolean onvif) {
        EnumSet<Listener> result = EnumSet.noneOf(Listener.class);
        if (gb) result.add(Listener.SIP);
        if (onvif) result.addAll(EnumSet.of(Listener.ONVIF_SOAP, Listener.ONVIF_DISCOVERY, Listener.RTSP));
        return result;
    }

    private static boolean hasPowerOrListeners(DeviceRecord rec) {
        return "ON".equals(rec.power) || "READY".equals(rec.gbState) || "READY".equals(rec.onvifState);
    }

    // A configuration edit enables new protocols but must not undo a manual protocol stop.
    private static EnumSet<Listener> listenersAfterApply(DeviceRecord rec, ObjectNode config) {
        JsonNode previous = rec.active.path("protocols");
        JsonNode next = config.path("protocols");
        boolean powered = "ON".equals(rec.power);
        return listeners(containsText(next, "GB28181") && ("READY".equals(rec.gbState)
                        || powered && !containsText(previous, "GB28181")),
                containsText(next, "ONVIF") && ("READY".equals(rec.onvifState)
                        || powered && !containsText(previous, "ONVIF")));
    }

    private boolean sameSipNetwork(JsonNode previous, JsonNode next) {
        return ports.sameEndpoints(previous, next)
                && previous.path("transport").asText("UDP").equals(next.path("transport").asText("UDP"))
                && previous.path("realm").equals(next.path("realm"));
    }

    private Runnable networkReservation(DeviceRecord rec, ObjectNode config, EnumSet<Listener> wanted,
                                        EnumMap<Listener, Integer> result) {
        ObjectNode defaults = settings.activeSettings();
        ObjectNode owner = StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId).put("sceneId", rec.sceneId);
        var preferred = new EnumMap<>(rec.lastAutoPorts);
        JsonNode net = config.path("network");
        String bindIp = net.path("bindIp").asText("127.0.0.1").strip();
        return () -> {
            // Fixed ports take precedence over automatic siblings on the same transport.
            for (boolean fixed : new boolean[] {true, false}) {
                for (Listener listener : wanted) {
                    Integer requested = listener.requested(net);
                    if (fixed != (requested != null)) continue;
                    boolean shared = "SHARED_LISTENER".equals(net.path("mode").asText())
                            && (listener == Listener.SIP || listener == Listener.ONVIF_SOAP);
                    int port = ports.reserve(bindIp, requested, listenerTransport(listener, config), listener.name(), shared,
                            shared ? net.path("listenerId").asText() : null, owner,
                            new ResourceRegistry.AutoPort(defaults, preferred.get(listener)));
                    result.put(listener, port);
                }
            }
        };
    }

    private void startProtocol(DeviceRecord rec, String protocol, Map<Listener, Integer> assigned,
                               ResourceRegistry.Change change) {
        JsonNode requested = rec.active.path("network");
        ObjectNode config = rec.active.deepCopy();
        ObjectNode network = (ObjectNode) config.path("network");
        assigned.forEach((listener, port) -> network.put(listener.field, port));
        while (true) {
            try {
                gateway.startProtocol(rec.deviceId, protocol, config, rec.generation);
                return;
            } catch (DeviceProtocolGateway.ListenerPortInUse busy) {
                // Rollback, explicit ports and unrelated errors must never be silently reassigned.
                if (change == null || busy.getSuppressed().length != 0) throw busy;
                Listener failed = assigned.keySet().stream()
                        .filter(listener -> listener.field.equals(busy.field) && assigned.get(listener) == busy.port
                                && listener.requested(requested) == null)
                        .findFirst().orElseThrow(() -> busy);
                String ip = requested.path("bindIp").asText("127.0.0.1").strip();
                int next = change.retryAutomatic(ip, busy.port, listenerTransport(failed, rec.active));
                assigned.put(failed, next);
                network.put(failed.field, next);
            }
        }
    }

    private void stopProtocolLocked(DeviceRecord rec, boolean gb) {
        if (gb) {
            stopGbLocked(rec);
        } else {
            gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
            rec.onvifState = "STOPPED";
            authorityObserver.accept(AuthorityChange.protocol(rec.sceneId, "ONVIF", rec.deviceId));
        }
        synchronized (ports) {
            for (Listener listener : listeners(gb, !gb)) {
                ports.releaseOwner(rec.deviceId, listener.name());
                rec.listenerPorts.remove(listener);
            }
        }
    }

    private static EnumSet<Listener> missingListeners(DeviceRecord rec) {
        JsonNode enabled = rec.active.path("protocols");
        return listeners(containsText(enabled, "GB28181") && !"READY".equals(rec.gbState),
                containsText(enabled, "ONVIF") && !"READY".equals(rec.onvifState));
    }

    private void startDeviceLocked(DeviceRecord rec) {
        if ("ON".equals(rec.power)) return;
        startListenersLocked(rec, missingListeners(rec), true);
    }

    private List<String> startListenersLocked(DeviceRecord rec, EnumSet<Listener> wanted, boolean powerOn) {
        return startListenersLocked(rec, wanted, powerOn, true);
    }

    private List<String> startListenersLocked(DeviceRecord rec, EnumSet<Listener> wanted, boolean powerOn, boolean autoRegister) {
        if (wanted.contains(Listener.SIP)) validateSipTransports(rec.sceneId, rec.active);
        Set<String> prevUnclaimed = new LinkedHashSet<>(rec.unclaimedIdentities);
        List<String> claimedNow = ensureIdentitiesClaimedLocked(rec, rec.active, "/identity");
        long prevGen = rec.generation;
        String prevGbState = rec.gbState;
        String prevOnvifState = rec.onvifState;
        String prevPower = rec.power;
        EnumMap<Listener, Integer> assigned = new EnumMap<>(rec.listenerPorts);
        ResourceRegistry.Change change = null;
        try {
            change = ports.extend(rec.deviceId, networkReservation(rec, rec.active, wanted, assigned));
            if (!hasPowerOrListeners(rec)) rec.generation++;
            if (wanted.contains(Listener.SIP)) {
                startProtocol(rec, "GB28181", assigned, change);
                rec.gbState = "READY";
            }
            if (wanted.contains(Listener.ONVIF_SOAP)) {
                startProtocol(rec, "ONVIF", assigned, change);
                rec.onvifState = "READY";
            }
            if (powerOn) {
                rec.startedAtMillis = System.currentTimeMillis();
                rec.power = "ON";
            }
            if (wanted.contains(Listener.SIP)) {
                syncBindingsWithUppersLocked(rec);
                if (autoRegister) registerAutoBindingsLocked(rec);
            }
            if (powerOn) {
                for (JsonNode ch : rec.active.path("channels")) {
                    ObjectNode st = rec.channels.get(ch.path("channelId").asText());
                    if (st != null) {
                        st.put("online", ch.path("enabled").asBoolean(true));
                        refreshHybridChannelState(rec, st);
                    }
                }
            }
            if (!claimedNow.isEmpty() || prevUnclaimed.size() != rec.unclaimedIdentities.size()) {
                persistDeviceLocked(rec);
            }
            change.commit();
            rec.rememberPorts(assigned);
            return claimedNow;
        } catch (RuntimeException ex) {
            if (wanted.contains(Listener.SIP) && "READY".equals(rec.gbState)) {
                try { gateway.stopProtocol(rec.deviceId, "GB28181", rec.generation); } catch (RuntimeException ignored) {}
            }
            if (wanted.contains(Listener.ONVIF_SOAP) && "READY".equals(rec.onvifState)) {
                try { gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation); } catch (RuntimeException ignored) {}
            }
            rec.generation = prevGen;
            rec.gbState = prevGbState;
            rec.onvifState = prevOnvifState;
            rec.power = prevPower;
            rollbackClaimedIdentitiesLocked(rec, claimedNow, prevUnclaimed);
            throw ex;
        } finally {
            if (change != null) change.close();
        }
    }

    private void stopDeviceLocked(DeviceRecord rec) {
        if (!hasPowerOrListeners(rec)) return;
        if ("READY".equals(rec.gbState)) {
            stopGbLocked(rec);
        }
        if ("READY".equals(rec.onvifState)) {
            gateway.stopProtocol(rec.deviceId, "ONVIF", rec.generation);
            rec.onvifState = "STOPPED";
            authorityObserver.accept(AuthorityChange.protocol(rec.sceneId, "ONVIF", rec.deviceId));
        }
        for (String id : List.copyOf(rec.recordingStarts.keySet())) rec.finishRecording(id, Instant.now());
        rec.power = "OFF";
        rec.listenerPorts.clear();
        for (ObjectNode st : rec.channels.values()) st.put("online", false);
        ports.releaseOwner(rec.deviceId);
    }

    private void stopGbLocked(DeviceRecord rec) {
        for (ObjectNode b : rec.bindingsByPeer.values()) {
            String state = b.path("state").asText("IDLE");
            if ("REGISTERED".equals(state)) {
                gateway.unregisterBinding(rec.deviceId, b.path("bindingId").asText(), rec.generation);
            }
            // Stopping GB28181 halts registration/reconnection attempts, so clear stale transient states and errors,
            // while preserving MANUAL_OFF so a later START/RESTART never silently overrides manual unregistration.
            if (!"MANUAL_OFF".equals(state)) {
                b.put("state", "IDLE").put("heartbeat", "NONE");
                b.remove("issue");
            }
        }
        gateway.stopProtocol(rec.deviceId, "GB28181", rec.generation);
        rec.gbState = "STOPPED";
        authorityObserver.accept(AuthorityChange.protocol(rec.sceneId, "GB28181", rec.deviceId));
    }

    private void syncBindingsWithUppersLocked(DeviceRecord rec) {
        Set<String> keepPeers = new LinkedHashSet<>();
        for (JsonNode up : rec.active.path("uppers")) {
            String peerId = up.path("peerId").asText();
            keepPeers.add(peerId);
            String bindingId = rec.bindingIdByPeer.computeIfAbsent(peerId, k -> "B" + bindSeq.incrementAndGet());
            String identity = up.has("gbId") ? up.path("gbId").asText() : rec.active.path("identity").path("gbId").asText();
            String transport = effectiveBindingTransport(rec.active.path("network"), up);
            ObjectNode b = rec.bindingsByPeer.get(peerId);
            if (b == null) {
                b = StrictJson.obj()
                        .put("bindingId", bindingId)
                        .put("peerId", peerId)
                        .put("generation", rec.generation)
                        .put("gbId", identity)
                        .put("transport", transport)
                        .put("state", "IDLE")
                        .put("heartbeat", "NONE");
                rec.bindingsByPeer.put(peerId, b);
            } else if (!identity.equals(b.path("gbId").asText())
                    || !transport.equals(b.path("transport").asText("UDP"))) {
                // Keep the binding handle. The prior identity or transport registration cannot follow it.
                b.put("gbId", identity).put("transport", transport).put("heartbeat", "NONE");
                if (!"MANUAL_OFF".equals(b.path("state").asText())) b.put("state", "IDLE");
                b.remove(List.of("issue", "lastAckAt", "upperGeneration", "leaseId"));
            } else if (!b.has("transport")) {
                b.put("transport", transport);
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
        registerAutoBindingsLocked(rec, null);
    }

    private void registerAutoBindingsLocked(DeviceRecord rec, ObjectNode previousConfig) {
        if (!"READY".equals(rec.gbState)) return;
        for (JsonNode up : rec.active.path("uppers")) {
            String peerId = up.path("peerId").asText();
            ObjectNode b = rec.bindingsByPeer.get(peerId);
            if (b == null || "MANUAL_OFF".equals(b.path("state").asText())) continue;
            if (previousConfig != null && up.equals(findUpperByPeer(previousConfig, peerId))) continue;
            registerAutoBindingLocked(rec, (ObjectNode) up, b);
        }
    }

    public synchronized void retryRegistration(String deviceId, String peerId, long generation, BooleanSupplier pending) {
        String scene = findSceneIdForDevice(deviceId);
        if (scene == null || !pending.getAsBoolean()) return;
        DeviceRecord rec = byScene.get(scene).get(deviceId);
        if (rec.generation != generation || !"READY".equals(rec.gbState)) return;
        ObjectNode binding = rec.bindingsByPeer.get(peerId);
        if (binding == null || "MANUAL_OFF".equals(binding.path("state").asText())) return;
        ObjectNode upper = findUpperByPeer(rec.active, peerId);
        if (upper == null) return;
        if (upper.path("reconnect").asBoolean(true)) {
            registerAutoBindingLocked(rec, upper, binding);
        } else {
            binding.put("state", "IDLE").put("heartbeat", "NONE");
        }
        if (!"REGISTERED".equals(binding.path("state").asText())) {
            authorityObserver.accept(AuthorityChange.binding(scene, deviceId, peerId));
        }
    }

    private void registerAutoBindingLocked(DeviceRecord rec, ObjectNode upper, ObjectNode binding) {
        binding.put("generation", rec.generation);
        String bindingId = binding.path("bindingId").asText();
        boolean paused = "PAUSED".equals(binding.path("heartbeat").asText());
        var reg = gateway.registerBinding(rec.deviceId, bindingId, upper, rec.generation);
        binding.put("state", reg.state()).put("heartbeat", reg.heartbeat());
        if (paused && "REGISTERED".equals(reg.state())) {
            gateway.setBindingHeartbeatPaused(rec.deviceId, bindingId, true, rec.generation);
            binding.put("heartbeat", "PAUSED");
        }
        if (reg.issue() != null) {
            binding.set("issue", reg.issue().deepCopy());
        } else {
            binding.remove("issue");
            if ("REGISTERED".equals(reg.state())) binding.put("lastAckAt", StrictJson.nowUtc());
        }
    }

    private ObjectNode toDeviceView(DeviceRecord rec) {
        rec.channels.values().forEach(ch -> refreshHybridChannelState(rec, ch));
        return toDeviceSnapshot(rec);
    }

    private ObjectNode toDeviceSnapshot(DeviceRecord rec) {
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
        rec.channels.values().forEach(ch -> cArr.add(channelSnapshot(rec, ch)));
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

    private ObjectNode channelSnapshot(DeviceRecord rec, ObjectNode channel) {
        ObjectNode copy = channel.deepCopy();
        JsonNode source = copy.path("source");
        if (!"IPC".equals(source.path("type").asText())) return copy;
        String ipcId = source.path("ipcId").asText();
        DeviceRecord ipc = byScene.getOrDefault(rec.sceneId, Map.of()).get(ipcId);
        // A newly linked source may still have the previous channel's online flag.
        boolean unobserved = "ONVIF_RTSP".equals(source.path("access").asText())
                && (!ipcId.equals(copy.at("/sourceTarget/id").asText()) || !copy.has("sourceStages")
                || copy.path("generation").asLong(-1) != rec.generation);
        if (unobserved || ipc == null || !"ON".equals(ipc.power)) copy.put("online", false);
        return copy;
    }

    private List<String> allSessionsForDevice(DeviceRecord rec) {
        LinkedHashSet<String> all = new LinkedHashSet<>(rec.activeSessionIds);
        all.addAll(externalSessionsByDevice.apply(rec.deviceId));
        return List.copyOf(all);
    }

    private ObjectNode applyDevicePatch(String sceneId, ObjectNode base, ObjectNode patch) {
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
        if (patch.has("media")) {
            ObjectNode baseMedia = next.path("media").isObject()
                    ? (ObjectNode) next.path("media").deepCopy()
                    : (ObjectNode) SettingsService.defaultSettings().path("media").deepCopy();
            next.set("media", mergePatch(baseMedia, patch.path("media")));
        }
        if (patch.has("archive")) {
            ObjectNode baseArchive = next.path("archive").isObject()
                    ? (ObjectNode) next.path("archive").deepCopy()
                    : defaultDeviceArchive();
            next.set("archive", mergePatch(baseArchive, patch.path("archive")));
        }
        if (patch.has("clock")) {
            ObjectNode baseClock = next.path("clock").isObject()
                    ? (ObjectNode) next.path("clock").deepCopy()
                    : StrictJson.obj().put("offsetMs", 0).put("timeZone", "UTC");
            next.set("clock", mergePatch(baseClock, patch.path("clock")));
        }
        if (patch.has("alarmRules")) next.set("alarmRules", patch.path("alarmRules").deepCopy());
        if (patch.has("faultRules")) next.set("faultRules", patch.path("faultRules").deepCopy());
        if (patch.has("track")) next.set("track", patch.path("track").deepCopy());
        if (patch.has("groupIds")) next.set("groupIds", patch.path("groupIds").deepCopy());
        if (patch.has("autoStart")) next.put("autoStart", patch.path("autoStart").asBoolean());
        if (patch.has("onvifCredentialRef")) next.put("onvifCredentialRef", patch.path("onvifCredentialRef").asText());
        if (!containsText(next.path("protocols"), "GB28181") && !next.path("uppers").isEmpty()) {
            throw V2Exception.invalidInput("禁用国标时 uppers 必须为空", "/patch/uppers");
        }
        validateSipTransports(sceneId, next);
        return next;
    }

    private static String effectiveBindingTransport(JsonNode network, JsonNode upper) {
        String netTr = network == null ? "UDP" : network.path("transport").asText("UDP");
        if (upper != null && upper.has("transport")) {
            return upper.path("transport").asText(netTr);
        }
        return netTr;
    }

    private void validateSipTransports(String sceneId, JsonNode config) {
        if (containsText(config.path("protocols"), "GB28181")) {
            validateSipTransports(sceneId, config.path("network"), config.path("uppers"));
        }
    }

    private void validateSipTransports(String sceneId, JsonNode network, JsonNode uppers) {
        if (uppers.isEmpty()) validateSipBinding(sceneId, network, null);
        for (JsonNode upper : uppers) validateSipBinding(sceneId, network, upper);
    }

    private void validateSipBinding(String sceneId, JsonNode network, JsonNode upper) {
        boolean netHas = network != null && network.has("transport");
        String netTr = network == null ? "UDP" : network.path("transport").asText("UDP");
        if (!Set.of("UDP", "TCP").contains(netTr)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "不支持的设备 SIP 传输: " + netTr, "请选择 UDP 或 TCP");
        }
        if (upper == null) return;
        boolean bindHas = upper.has("transport");
        String bindTr = upper.path("transport").asText(netTr);
        if (!Set.of("UDP", "TCP").contains(bindTr)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "不支持的上级绑定 SIP 传输: " + bindTr, "请选择 UDP 或 TCP");
        }
        if (netHas && bindHas && !netTr.equals(bindTr)) {
            throw V2Exception.unprocessable("UNSUPPORTED",
                    "设备监听传输 (" + netTr + ") 与上级绑定传输 (" + bindTr + ") 不一致，不会静默降级",
                    "请保持设备监听与上级绑定的 SIP 传输一致");
        }
        String effective = bindHas ? bindTr : netTr;
        String peerId = upper.path("peerId").asText("");
        String upperTr = peerId.isBlank() ? null : upperTransportLookup.apply(sceneId, peerId);
        if (upperTr != null && !effective.equals(upperTr)) {
            throw V2Exception.unprocessable("UNSUPPORTED",
                    "设备 SIP 传输 (" + effective + ") 与目标上级传输 (" + upperTr + ") 不匹配，不会静默降级",
                    "请将设备与目标上级的 SIP 传输配置为一致");
        }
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

    private static ObjectNode defaultDeviceArchive() {
        ObjectNode archive = StrictJson.obj().put("enabled", true).put("capacityBytes", 1073741824L).put("health", "HEALTHY");
        archive.putArray("windows").add(StrictJson.obj()
                .put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T12:00:00Z"));
        archive.putArray("gaps");
        return archive;
    }

    private static ObjectNode mergePatch(ObjectNode base, JsonNode patch) {
        if (patch == null || !patch.isObject()) return base;
        patch.fields().forEachRemaining(e -> base.set(e.getKey(), e.getValue().deepCopy()));
        return base;
    }

    private Set<String> claimDeviceIdentities(DeviceRecord rec) {
        // Claim active (running/effective) config, never un-applied saved LATER patches.
        List<String> chCodes = collectChannelGbIds(rec.active);
        return ids.claimAvailable(rec.active.path("identity"), chCodes, rec.deviceId, rec.unclaimedIdentities);
    }

    private static List<String> collectChannelGbIds(JsonNode cfg) {
        List<String> chCodes = new ArrayList<>();
        if (cfg == null) return chCodes;
        for (JsonNode c : cfg.path("channels")) {
            if (c.has("gbId")) {
                String code = c.path("gbId").asText("");
                if (!code.isEmpty()) chCodes.add(code);
            }
        }
        return chCodes;
    }

    private void checkActiveConflictsLocked(DeviceRecord rec, ObjectNode config, String fieldPath) {
        if (hasPowerOrListeners(rec) && listenersChanged(rec, config)) {
            ports.previewReplacement(rec.deviceId, networkReservation(rec, config,
                    listenersAfterApply(rec, config), new EnumMap<>(Listener.class)));
        }
        List<String> chCodes = collectChannelGbIds(config);
        synchronized (ids) {
            List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(config.path("identity"), chCodes, rec.deviceId);
            if (!conflicts.isEmpty()) {
                IdentityAllocator.ConflictEntry first = conflicts.get(0);
                ObjectNode ownerTarget = StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId());
                throw V2Exception.resourceConflict(
                        "身份冲突: " + first.field() + "=" + first.value() + " (归属 " + first.ownerId() + ")",
                        fieldPath, ownerTarget);
            }
        }
    }

    private List<String> ensureIdentitiesClaimedLocked(DeviceRecord rec, ObjectNode config, String fieldPath) {
        List<String> chCodes = collectChannelGbIds(config);
        synchronized (ids) {
            List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(config.path("identity"), chCodes, rec.deviceId);
            if (!conflicts.isEmpty()) {
                IdentityAllocator.ConflictEntry first = conflicts.get(0);
                ObjectNode ownerTarget = StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId());
                throw V2Exception.resourceConflict(
                        "身份冲突: " + first.field() + "=" + first.value() + " (归属 " + first.ownerId() + ")",
                        fieldPath, ownerTarget);
            }
            List<String> claimed = ids.claimMissing(config.path("identity"), chCodes, rec.deviceId);
            rec.unclaimedIdentities.removeAll(claimed);
            rec.unclaimedIdentities.remove("serial");
            rec.unclaimedIdentities.remove("mac");
            rec.unclaimedIdentities.remove("gbId");
            rec.unclaimedIdentities.remove("onvifUuid");
            for (String ch : chCodes) rec.unclaimedIdentities.remove("channel:" + ch);
            return claimed;
        }
    }

    private void validateIpcChannelSourceLocked(String sceneId, String ownerDeviceId, String ipcId) {
        DeviceRecord ipc = byScene.getOrDefault(sceneId, Map.of()).get(ipcId);
        if (ipc == null) {
            throw V2Exception.unprocessable("MISSING_REFERENCE",
                    "通道引用的同场景模拟 IPC 不存在（禁止引用外部 ONVIF 设备）: " + ipcId,
                    "仅允许引用同场景本地模拟 IPC");
        }
        if (ipcId.equals(ownerDeviceId) || !"IPC".equals(ipc.active.path("kind").asText())) {
            throw V2Exception.unprocessable("ROLE_MISMATCH",
                    "通道来源仅允许引用同场景本地模拟 IPC 设备: " + ipcId,
                    "请选择同场景本地模拟 IPC");
        }
    }

    private void validateAndCheckChannelGbIdsLocked(DeviceRecord rec, ObjectNode config, String fieldPath) {
        for (JsonNode ch : config.path("channels")) {
            if ("IPC".equals(ch.path("source").path("type").asText())) {
                validateIpcChannelSourceLocked(rec.sceneId, rec.deviceId, ch.path("source").path("ipcId").asText());
            }
        }
        boolean hasGb = containsText(config.path("protocols"), "GB28181");
        String devGb = config.path("identity").path("gbId").asText("");
        List<String> chCodes = collectChannelGbIds(config);
        Set<String> seen = new HashSet<>();
        for (String ch : chCodes) {
            if (hasGb && !ch.matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("通道国标编码必须为 20 位数字", fieldPath);
            }
            if (hasGb && !devGb.isEmpty() && devGb.equals(ch)) {
                throw V2Exception.invalidInput("通道国标编码不能与设备国标编码相同: " + ch, fieldPath);
            }
            if (!seen.add(ch)) {
                throw V2Exception.resourceConflict("同一设备内通道国标编码重复: " + ch, fieldPath,
                        StrictJson.obj().put("kind", "DEVICE").put("id", rec.deviceId));
            }
        }
        synchronized (ids) {
            List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(null, chCodes, rec.deviceId);
            if (!conflicts.isEmpty()) {
                IdentityAllocator.ConflictEntry first = conflicts.get(0);
                ObjectNode ownerTarget = StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId());
                throw V2Exception.resourceConflict(
                        "通道国标编码冲突: " + first.value() + " (归属 " + first.ownerId() + ")",
                        fieldPath, ownerTarget);
            }
        }
    }

    private List<String> claimChannelGbIdsLocked(DeviceRecord rec, ObjectNode config, String fieldPath) {
        List<String> chCodes = collectChannelGbIds(config);
        synchronized (ids) {
            List<IdentityAllocator.ConflictEntry> conflicts = ids.findConflictEntries(null, chCodes, rec.deviceId);
            if (!conflicts.isEmpty()) {
                IdentityAllocator.ConflictEntry first = conflicts.get(0);
                ObjectNode ownerTarget = StrictJson.obj().put("kind", "DEVICE").put("id", first.ownerId());
                throw V2Exception.resourceConflict(
                        "通道国标编码冲突: " + first.value() + " (归属 " + first.ownerId() + ")",
                        fieldPath, ownerTarget);
            }
            List<String> claimed = ids.claimMissing(null, chCodes, rec.deviceId);
            for (String ch : chCodes) rec.unclaimedIdentities.remove("channel:" + ch);
            return claimed;
        }
    }

    private void syncChannelOwnershipAfterCommitLocked(DeviceRecord rec) {
        Set<String> keepCh = new HashSet<>();
        keepCh.addAll(collectChannelGbIds(rec.saved));
        keepCh.addAll(collectChannelGbIds(rec.active));
        String devGb = rec.active.path("identity").path("gbId").asText("");
        synchronized (ids) {
            ids.releaseUnreferencedChannelGbIds(rec.deviceId, devGb, keepCh);
        }
        rec.unclaimedIdentities.removeIf(k -> k.startsWith("channel:") && !keepCh.contains(k.substring("channel:".length())));
    }

    private void rollbackClaimedIdentitiesLocked(DeviceRecord rec, List<String> claimedNow, Set<String> prevUnclaimed) {
        rollbackClaimedIdentitiesLocked(rec, claimedNow, prevUnclaimed, rec.active.path("identity"));
    }

    private void rollbackClaimedIdentitiesLocked(DeviceRecord rec, List<String> claimedNow,
                                                 Set<String> prevUnclaimed, JsonNode identity) {
        if (!claimedNow.isEmpty()) {
            synchronized (ids) {
                ids.releaseFields(claimedNow, rec.deviceId, identity);
            }
        }
        rec.unclaimedIdentities.clear();
        rec.unclaimedIdentities.addAll(prevUnclaimed);
    }

    private static void recordIntraSceneConflict(Map<String, String> seen, String value, String field,
                                                 DeviceRecord rec, String sceneId, List<ObjectNode> issues) {
        if (value == null || value.isEmpty()) return;
        String prev = seen.putIfAbsent(value, rec.deviceId);
        if (prev != null && !prev.equals(rec.deviceId)) {
            issues.add(V2Exception.resourceConflict(
                    "场景内存在重复身份: " + field + "=" + value + " (同场景 " + prev + " 与 " + rec.deviceId + ")",
                    "/identity", StrictJson.obj().put("kind", "DEVICE").put("id", prev).put("sceneId", sceneId)).toIssueNode());
        }
    }

    private static void checkIntraSceneStartConflict(Map<String, String> seen, String value, String field, String deviceId) {
        if (value == null || value.isEmpty()) return;
        String prev = seen.putIfAbsent(value, deviceId);
        if (prev != null && !prev.equals(deviceId)) {
            throw V2Exception.resourceConflict(
                    "启动场景前发现场景内身份重复: " + field + "=" + value + " (冲突设备 " + prev + " / " + deviceId + ")",
                    "/identity", StrictJson.obj().put("kind", "DEVICE").put("id", prev));
        }
    }

    private Path deviceFile(String sceneId, String deviceId) {
        return store.resolve("scenes", sceneId, "devices", deviceId + ".json");
    }

    void persistDeviceLocked(DeviceRecord rec) {
        if (rec.temporary) return;
        ObjectNode doc = StrictJson.obj()
                .put("deviceId", rec.deviceId)
                .put("sceneId", rec.sceneId)
                .put("revision", rec.revision)
                .put("activeRevision", rec.activeRevision)
                .put("applyState", rec.applyState);
        doc.set("saved", rec.saved);
        doc.set("active", rec.active);
        if (!rec.unclaimedIdentities.isEmpty()) {
            ArrayNode arr = doc.putArray("unclaimedIdentities");
            rec.unclaimedIdentities.forEach(arr::add);
        }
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
