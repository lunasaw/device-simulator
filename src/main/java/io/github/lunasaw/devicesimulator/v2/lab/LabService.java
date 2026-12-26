package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.domain.*;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Protocol Lab: multi-tab pairing, external view state, queries, remote control, 5-stage media sessions, subscriptions, captures & read-only extract. */
public final class LabService {
    private static final class LabRecord {
        final String labId;
        final String sceneId;
        final String viewId;
        final ObjectNode pair;
        final String openedAt;
        String closedAt;
        String externalView;
        String externalViewUrl;
        final Set<String> sessionIds = new LinkedHashSet<>();
        final Set<String> subscriptionIds = new LinkedHashSet<>();
        final Set<String> captureIds = new LinkedHashSet<>();
        final List<RecordedAction> recordedActions = new ArrayList<>();

        LabRecord(String labId, String sceneId, String viewId, ObjectNode pair, String externalView, String externalViewUrl) {
            this.labId = labId;
            this.sceneId = sceneId;
            this.viewId = viewId;
            this.pair = pair;
            this.openedAt = StrictJson.nowUtc();
            this.externalView = externalView;
            this.externalViewUrl = externalViewUrl;
        }
    }

    private record RecordedAction(
            String operationId, String action, String at, ObjectNode actor, ObjectNode target,
            String owner, List<ObjectNode> params, List<ObjectNode> observed, List<String> suggestions,
            String sessionId, List<String> evidenceIds, String intent
    ) {}

    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SceneService scenes;
    private final DeviceService devices;
    private final PhysicalStateService physical;
    private final PeerService peers;
    private final PreviewService previews;
    private final TimelineService timeline;
    private final StagedFileStore files;
    private final MediaSessionGateway mediaGw;

    private record OnvifSubHandle(String peerId, String deviceId, String subscriptionRef, String sceneId, String labId) {}

    private final Map<String, LabRecord> labs = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> queryResults = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> sessions = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, OnvifSubHandle> onvifSubHandles = new ConcurrentHashMap<>();
    private final Map<String, List<ObjectNode>> notificationsBySub = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> captures = new ConcurrentHashMap<>();

    private final AtomicLong labSeq = new AtomicLong();
    private final AtomicLong sessSeq = new AtomicLong();
    private final AtomicLong subSeq = new AtomicLong();
    private final AtomicLong notifSeq = new AtomicLong();
    private final AtomicLong capSeq = new AtomicLong();

    public LabService(InstanceRuntime runtime, PlanEngine plans, SceneService scenes, DeviceService devices,
                      PhysicalStateService physical, PeerService peers, PreviewService previews,
                      TimelineService timeline, StagedFileStore files, MediaSessionGateway mediaGw) {
        this.runtime = runtime;
        this.plans = plans;
        this.scenes = scenes;
        this.devices = devices;
        this.physical = physical;
        this.peers = peers;
        this.previews = previews;
        this.timeline = timeline;
        this.files = files;
        this.mediaGw = mediaGw == null ? MediaSessionGateway.defaultLocalGateway() : mediaGw;
        this.previews.setReceiverDecodedPredicate(this::isSessionDecoded);
    }

    public void clearAll() {
        for (OnvifSubHandle h : List.copyOf(onvifSubHandles.values())) {
            try { peers.peerGateway().unsubscribeOnvifEvents(h.peerId(), h.deviceId(), h.subscriptionRef()); } catch (RuntimeException ignored) {}
        }
        onvifSubHandles.clear();
        labs.clear();
        queryResults.clear();
        sessions.clear();
        subscriptions.clear();
        notificationsBySub.clear();
        captures.clear();
    }

    private boolean isSessionDecoded(String sceneId, String sessionId) {
        ObjectNode s = sessions.get(sessionId);
        if (s == null || !sceneId.equals(s.path("sceneId").asText())) return false;
        for (JsonNode st : s.path("stages")) {
            if ("DECODE".equals(st.path("phase").asText()) && "SUCCEEDED".equals(st.path("state").asText())) return true;
        }
        return false;
    }

    public synchronized List<ObjectNode> listLabs(String sceneId, String viewId, String sessionId) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (LabRecord l : labs.values()) {
            if (!sceneId.equals(l.sceneId)) continue;
            if (viewId != null && !viewId.equals(l.viewId)) continue;
            if (sessionId != null && !l.sessionIds.contains(sessionId)) continue;
            out.add(toLabView(l));
        }
        out.sort((a, b) -> comparePrefixedId(a.path("labId").asText(), b.path("labId").asText()));
        return out;
    }

    public synchronized ObjectNode getLab(String sceneId, String labId) {
        return toLabView(requireLab(sceneId, labId));
    }

    public synchronized String openLabDirectly(String sceneId, String viewId, ObjectNode pair) {
        String id = "L" + labSeq.incrementAndGet();
        String diagUrl = findExternalDiagUrl(sceneId, pair);
        String extView = isExternalPair(sceneId, pair) ? (diagUrl != null ? "AVAILABLE" : "UNAVAILABLE") : "NOT_APPLICABLE";
        labs.put(id, new LabRecord(id, sceneId, viewId, pair.deepCopy(), extView, diagUrl));
        return id;
    }

    public ObjectNode openLab(OperationEngine ops, String requestId, String fingerprint, String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "openLab", List.of(target), () -> {
            scenes.requireExists(sceneId);
            validatePair(sceneId, (ObjectNode) body.path("pair"));
        }, handle -> {
            synchronized (this) {
                String viewId = body.path("viewId").asText();
                ObjectNode pair = (ObjectNode) body.path("pair").deepCopy();
                String pairKey = StrictJson.canonical(pair);
                for (LabRecord existing : labs.values()) {
                    if (sceneId.equals(existing.sceneId) && viewId.equals(existing.viewId)
                            && existing.closedAt == null && pairKey.equals(StrictJson.canonical(existing.pair))) {
                        ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                        res.set("target", StrictJson.obj().put("kind", "LAB").put("id", existing.labId).put("sceneId", sceneId));
                        return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", existing.labId, "viewId", viewId));
                    }
                }
                String labId = openLabDirectly(sceneId, viewId, pair);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId, "viewId", viewId));
            }
        });
    }

    /** Simulated device side of a quickPair request, resolved from the contract {@code target} (DEVICE or CHANNEL). */
    private record QuickPairTarget(String deviceId, String channelId) {}

    private QuickPairTarget resolveQuickPairTarget(String sceneId, ObjectNode body) {
        JsonNode t = body.path("target");
        String kind = t.path("kind").asText();
        if (t.hasNonNull("sceneId") && !sceneId.equals(t.path("sceneId").asText())) {
            throw V2Exception.targetDenied("快速配对目标不属于当前场景");
        }
        String deviceId;
        String channelId;
        if ("CHANNEL".equals(kind) && t.hasNonNull("deviceId")) {
            deviceId = t.path("deviceId").asText();
            channelId = t.path("id").asText();
        } else if ("DEVICE".equals(kind)) {
            deviceId = t.path("id").asText();
            JsonNode channels = devices.getDevice(sceneId, deviceId).path("status").path("channels");
            channelId = channels.size() > 0 ? channels.get(0).path("channelId").asText("C1") : "C1";
        } else {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "快速配对仅支持以本实例模拟设备或其通道为目标",
                    "target.kind 使用 DEVICE，或使用 CHANNEL 并提供 deviceId");
        }
        devices.getChannel(sceneId, deviceId, channelId);
        return new QuickPairTarget(deviceId, channelId);
    }

    private static void requireQuickPairRole(String protocol, String role) {
        String expected = "ONVIF".equals(protocol) ? "ONVIF_CLIENT" : "GB_UPPER";
        if (!expected.equals(role)) {
            throw V2Exception.unprocessable("ROLE_MISMATCH",
                    "面向模拟设备的 " + protocol + " 快速配对只能准备 " + expected + " 本地对端", "role 使用 " + expected);
        }
    }

    public ObjectNode quickPair(OperationEngine ops, String requestId, String fingerprint, String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", "quick-pair").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "quickPair", List.of(target), () -> {
            scenes.requireExists(sceneId);
            resolveQuickPairTarget(sceneId, body);
            requireQuickPairRole(body.path("protocol").asText(), body.path("role").asText());
        }, handle -> {
            String protocol = body.path("protocol").asText();
            QuickPairTarget qt = resolveQuickPairTarget(sceneId, body);
            String deviceId = qt.deviceId();
            String channelId = qt.channelId();
            String viewId = body.path("viewId").asText();
            String role = body.path("role").asText();
            // Reuse existing local peer of matching role or create one
            String peerId = peers.listPeers(sceneId, "LOCAL", role, null, null).stream()
                    .map(p -> p.path("status").path("peerId").asText()).findFirst().orElse(null);
            if (peerId == null) {
                peerId = peers.createPeerDirectly(sceneId, StrictJson.obj()
                        .put("name", "快速配对-" + role).put("source", "LOCAL").put("role", role), true);
            }
            ObjectNode pair = StrictJson.obj().put("protocol", protocol).put("channelId", channelId);
            ObjectNode devT = StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId);
            ObjectNode peerT = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
            if ("ONVIF".equals(protocol)) { pair.set("initiator", peerT); pair.set("responder", devT); }
            else { pair.set("initiator", devT); pair.set("responder", peerT); }
            String labId = openLabDirectly(sceneId, viewId, pair);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res),
                    Map.of("labId", labId, "peerId", peerId, "deviceId", deviceId, "viewId", viewId));
        });
    }

    public ObjectNode closeLab(OperationEngine ops, String requestId, String fingerprint,
                               String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "closeLab", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            if (!l.viewId.equals(body.path("viewId").asText())) {
                throw V2Exception.targetDenied("仅所属视图可关闭该实验室观察视图");
            }
        }, handle -> {
            synchronized (this) {
                LabRecord l = requireLab(sceneId, labId);
                l.closedAt = StrictJson.nowUtc();
                previews.releaseForViewAndLab(sceneId, l.viewId, labId);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId));
            }
        });
    }

    public ObjectNode externalView(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "labExternalView", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            if (!l.viewId.equals(body.path("viewId").asText())) {
                throw V2Exception.targetDenied("仅所属视图可同步外部诊断视图状态");
            }
            if (!isExternalPair(sceneId, l.pair)) {
                throw V2Exception.unprocessable("ROLE_MISMATCH", "本地对端组合不支持同步外部诊断视图状态", "仅外部平台/设备组合可调用 labExternalView");
            }
        }, handle -> {
            synchronized (this) {
                LabRecord l = requireLab(sceneId, labId);
                l.externalView = body.path("state").asText();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("labId", labId));
            }
        });
    }

    public ObjectNode query(OperationEngine ops, String requestId, String fingerprint,
                            String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "query", List.of(target), () -> {
            requireLab(sceneId, labId);
            if ("RECORDINGS".equals(body.path("type").asText()) && !body.has("window")) {
                throw V2Exception.invalidInput("RECORDINGS 查询必须提供时间窗 window", "/window");
            }
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            String qType = body.path("type").asText();
            String protocol = l.pair.path("protocol").asText();
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String chId = l.pair.path("channelId").asText("C1");

            ArrayNode entries = StrictJson.arr();
            var gwOutcome = (peerId != null && devId != null)
                    ? peers.peerGateway().queryPeerDetailed(sceneId, peerId, devId, chId, protocol, qType, body)
                    : null;
            boolean complete = true;
            ObjectNode queryIssue = null;
            if (gwOutcome != null) {
                complete = gwOutcome.complete();
                queryIssue = gwOutcome.issue() == null ? null : gwOutcome.issue().deepCopy();
                if (gwOutcome.entries() != null) {
                    gwOutcome.entries().forEach(e -> entries.add(e.deepCopy()));
                }
            } else if (devId != null && devices.existsInScene(sceneId, devId)) {
                if ("CATALOG".equals(qType) || "PROFILES".equals(qType)) {
                    for (ObjectNode ch : devices.grantedChannelsForPeer(sceneId, devId, peerId)) {
                        ObjectNode e = StrictJson.obj()
                                .put("name", ch.path("channelId").asText())
                                .put("online", ch.path("online").asBoolean())
                                .put("sharedCode", ch.path("gbId").asText());
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", ch.path("channelId").asText())
                                .put("sceneId", sceneId).put("deviceId", devId));
                        if ("ONVIF".equals(protocol)) e.put("profileToken", "prof-" + ch.path("channelId").asText());
                        entries.add(e);
                    }
                } else if ("RECORDINGS".equals(qType)) {
                    for (ObjectNode seg : physical.segments(sceneId, devId, chId,
                            body.path("window").path("start").asText(), body.path("window").path("end").asText())) {
                        ObjectNode e = StrictJson.obj().put("name", seg.path("segmentId").asText());
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", chId).put("sceneId", sceneId).put("deviceId", devId));
                        e.set("segment", seg);
                        entries.add(e);
                    }
                } else {
                    ObjectNode dev = devices.getDevice(sceneId, devId);
                    ObjectNode e = StrictJson.obj().put("name", dev.path("active").path("name").asText())
                            .put("online", "ON".equals(dev.path("status").path("power").asText()));
                    e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId));
                    if ("PTZ_STATUS".equals(qType) && dev.path("status").path("channels").size() > 0) {
                        JsonNode ptz = dev.path("status").path("channels").get(0).path("ptz");
                        if (!ptz.isMissingNode()) e.set("pose", ptz.deepCopy());
                    }
                    entries.add(e);
                }
            }

            ObjectNode result = StrictJson.obj()
                    .put("operationId", handle.operationId())
                    .put("type", qType)
                    .put("complete", complete)
                    .put("total", entries.size());
            result.set("entries", entries);
            if (queryIssue != null) result.set("issue", queryIssue.deepCopy());
            queryResults.put(handle.operationId(), result);

            boolean queryFailed = !complete || queryIssue != null;
            boolean emptyCatalog = !queryFailed && "CATALOG".equals(qType) && entries.isEmpty();
            String observation = queryFailed ? "SENT" : (emptyCatalog ? "RECEIVED" : "CONFIRMED");
            String evMsg = queryFailed
                    ? "Query " + qType + " failed"
                    : (emptyCatalog ? "Query CATALOG (0 items)" : "Query " + qType);
            String stageState = queryFailed
                    ? (queryIssue != null && "TIMEOUT".equals(queryIssue.path("code").asText()) ? "TIMEOUT" : "FAILED")
                    : "SUCCEEDED";

            ObjectNode actor = peerSideTarget(l.pair);
            ObjectNode recipient = deviceSideTarget(l.pair);
            String evId = timeline.append(sceneId, actor, recipient,
                    observation, "ONVIF".equals(protocol) ? "SOAP" : "SIP", evMsg,
                    "BUSINESS", handle.operationId(), labId, null, null, null, null, "q-" + handle.operationId(), null);

            ObjectNode bizStage = StrictJson.obj().put("phase", "BUSINESS").put("state", stageState);
            if (queryIssue != null) bizStage.set("issue", queryIssue.deepCopy());
            recordAction(l, handle.operationId(), "query", actor, recipient,
                    "SIMULATOR", paramsFromBody(body), List.of(bizStage),
                    List.of("核对 queryResult.complete 与 entries 数量"), null, List.of(evId), null);

            String opState = queryFailed ? "FAILED" : "SUCCEEDED";
            ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.of(opState, "APPLIED", List.of(res), List.of(bizStage), queryIssue, null,
                    Map.of("labId", labId));
        });
    }

    public ObjectNode getQueryResult(String sceneId, String labId, String operationId,
                                     CursorCodec cursors, String filterHash, int limit, String cursor) {
        requireLab(sceneId, labId);
        ObjectNode res = queryResults.get(operationId);
        if (res == null) throw V2Exception.notFound("未找到查询操作结果: " + operationId);
        List<ObjectNode> all = new ArrayList<>();
        res.path("entries").forEach(e -> all.add((ObjectNode) e.deepCopy()));
        var slice = cursors.paginate("qres:" + operationId, filterHash, all, limit, cursor);
        ObjectNode out = StrictJson.obj()
                .put("operationId", res.path("operationId").asText())
                .put("type", res.path("type").asText())
                .put("complete", res.path("complete").asBoolean())
                .put("total", slice.total());
        ArrayNode arr = out.putArray("entries");
        slice.items().forEach(arr::add);
        if (slice.nextCursor() != null) out.put("nextCursor", slice.nextCursor());
        if (res.has("issue")) out.set("issue", res.get("issue").deepCopy());
        return out;
    }

    public ObjectNode remotePtz(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "remotePtz", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String chId = l.pair.path("channelId").asText("C1");
            if (devId != null && !devices.isChannelGrantedToPeer(sceneId, devId, peerId, chId)) {
                throw V2Exception.notShared("通道未授权给当前上级，拒绝远端云台控制");
            }
            if (devId != null && !devices.getChannel(sceneId, devId, chId).has("ptz")) {
                throw V2Exception.unprocessable("UNSUPPORTED", "目标通道不支持云台控制", "选择支持 PTZ 的通道");
            }
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String protocol = l.pair.path("protocol").asText();
            String chId = l.pair.path("channelId").asText("C1");
            // DS2RemotePtzInput is the PTZ command object itself; in-process callers may still wrap it in "command".
            ObjectNode cmd = body.path("command").isObject() ? (ObjectNode) body.get("command") : body;
            boolean sentOverProtocol = (devId != null && peerId != null)
                    && peers.peerGateway().sendRemotePtz(sceneId, peerId, devId, chId, protocol, cmd);
            if (!sentOverProtocol && devId != null) {
                physical.applyPtzCommand(sceneId, devId, chId, cmd);
            }
            ObjectNode actor = peerSideTarget(l.pair);
            ObjectNode recipient = deviceSideTarget(l.pair);
            String evId = timeline.append(sceneId, actor, recipient,
                    "CONFIRMED", "ONVIF".equals(protocol) ? "SOAP" : "SIP",
                    "Remote PTZ " + cmd.path("action").asText(), "APPLY",
                    handle.operationId(), labId, null, null, null, null, null, null);
            recordAction(l, handle.operationId(), "remotePtz", actor, recipient,
                    "SIMULATOR", paramsFromBody(body), List.of(StrictJson.obj().put("phase", "APPLY").put("state", "SUCCEEDED")),
                    List.of("回读 channel.ptz 核对姿态"), null, List.of(evId), null);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId));
        });
    }

    public ObjectNode previewRemoteDevice(String sceneId, String labId, ObjectNode body, String bodyFp) {
        LabRecord l = requireLab(sceneId, labId);
        String devId = extractKindId(l.pair, "DEVICE");
        if (devId == null) {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "remoteDevice 仅允许面向本实例受控模拟设备", "不可对外部设备执行远控");
        }
        ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
        return plans.create("remoteDevice", bodyFp, "rdev:" + sceneId + ":" + labId + ":" + devId + ":" + body.path("action").asText(),
                true, !"SET_TIME".equals(body.path("action").asText()), true, List.of(target), List.of(), StrictJson.arr(),
                List.of(), List.of("远端设备控制将作用于本地模拟设备 " + devId), List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeRemoteDevice(OperationEngine ops, String requestId, String fingerprint,
                                          String sceneId, String labId, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "remoteDevice", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            String devId = extractKindId(l.pair, "DEVICE");
            if (devId == null) throw V2Exception.unprocessable("ROLE_MISMATCH", "仅允许对本地模拟设备执行 remoteDevice", "检查目标");
            plans.verify(planId, "remoteDevice", fingerprint,
                    "rdev:" + sceneId + ":" + labId + ":" + devId + ":" + body.path("action").asText(), confirmed);
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String protocol = l.pair.path("protocol").asText();
            if (devId != null && peerId != null) {
                peers.peerGateway().sendRemoteDevice(sceneId, peerId, devId, protocol, body);
            }
            String evId = timeline.append(sceneId, peerSideTarget(l.pair), deviceSideTarget(l.pair),
                    "CONFIRMED", "ONVIF".equals(protocol) ? "SOAP" : "SIP",
                    "RemoteDevice " + body.path("action").asText(), "APPLY",
                    handle.operationId(), labId, null, null, null, null, null, null);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId));
        });
    }

    public ObjectNode play(OperationEngine ops, String requestId, String fingerprint,
                           String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "play", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String chId = l.pair.path("channelId").asText("C1");
            if (devId != null && !devices.isChannelGrantedToPeer(sceneId, devId, peerId, chId)) {
                throw V2Exception.notShared("通道未共享给该上级，拒绝发起点播");
            }
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            String sessionId = "M" + sessSeq.incrementAndGet();
            String protocol = l.pair.path("protocol").asText();
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            String chId = l.pair.path("channelId").asText("C1");
            ObjectNode mediaInput = (ObjectNode) body.path("media");
            String mediaType = mediaInput.path("type").asText("LIVE");
            int obsMs = body.path("observationMs").asInt(3000);
            String transport = body.path("transport").asText("ONVIF".equals(protocol) ? "RTSP_TCP" : "UDP");
            boolean receiverObservable = !isExternalPair(sceneId, l.pair);

            MediaSessionGateway.Observation obs = mediaGw.startSession(new MediaSessionGateway.SessionContext(
                    sceneId, labId, sessionId, protocol, devId, chId, peerId, transport, mediaInput, obsMs, receiverObservable));

            ObjectNode sTarget = devId != null
                    ? StrictJson.obj().put("kind", "CHANNEL").put("id", chId).put("sceneId", sceneId).put("deviceId", devId)
                    : (ObjectNode) l.pair.path("responder").deepCopy();
            ObjectNode sess = StrictJson.obj()
                    .put("runId", runtime.runId())
                    .put("sessionId", sessionId)
                    .put("operationId", handle.operationId())
                    .put("sceneId", sceneId)
                    .put("generation", 1)
                    .put("labId", labId)
                    .put("type", mediaType)
                    .put("state", obs.sessionState())
                    .put("startedAt", StrictJson.nowUtc())
                    .put("protocol", protocol)
                    .put("transport", body.path("transport").asText("ONVIF".equals(protocol) ? "RTSP_TCP" : "UDP"))
                    .put("source", "PROTOCOL")
                    .put("receiverObservation", obs.receiverObservation());
            sess.set("target", sTarget);
            if (peerId != null) sess.put("peerId", peerId);
            if (mediaInput.has("stream")) sess.put("stream", mediaInput.path("stream").asText());
            if (mediaInput.has("window")) sess.set("window", mediaInput.path("window").deepCopy());
            if (mediaInput.has("rate")) sess.put("rate", mediaInput.path("rate").asDouble());
            if (mediaInput.has("audio")) sess.put("audio", mediaInput.path("audio").asText());
            if ("BROADCAST".equals(mediaType)) sess.put("direction", "PEER_TO_DEVICE");
            else if ("TALK".equals(mediaType)) sess.put("direction", "DUPLEX");
            else sess.put("direction", "DEVICE_TO_PEER");

            ArrayNode stArr = sess.putArray("stages");
            obs.stages().forEach(st -> stArr.add(st.deepCopy()));
            if (obs.sender() != null) sess.set("sender", obs.sender().deepCopy());
            if (obs.receiver() != null) sess.set("receiver", obs.receiver().deepCopy());
            if ("TALK".equals(mediaType)) {
                var rev = mediaGw.reverseCounters(sessionId);
                if (rev != null) {
                    if (rev.reverseSender() != null) sess.set("reverseSender", rev.reverseSender().deepCopy());
                    if (rev.reverseReceiver() != null) sess.set("reverseReceiver", rev.reverseReceiver().deepCopy());
                }
            }
            String exportFileId = null;
            if ("DOWNLOAD".equals(mediaType)) {
                byte[] mp4 = mediaGw.exportSessionRecordingMp4(sessionId);
                if (mp4 != null && mp4.length > 0) {
                    exportFileId = files.createExport("MP4", mp4, Duration.ofMinutes(30));
                    sess.put("fileId", exportFileId);
                }
            }
            if (obs.issue() != null) sess.set("issue", obs.issue().deepCopy());

            sessions.put(sessionId, sess);
            l.sessionIds.add(sessionId);

            ObjectNode actor = peerSideTarget(l.pair);
            ObjectNode recipient = deviceSideTarget(l.pair);
            List<MediaSessionGateway.WireStep> wireSteps = mediaGw.drainSessionWireSteps(sessionId);
            List<String> evIds = new ArrayList<>();
            if (!wireSteps.isEmpty()) {
                for (MediaSessionGateway.WireStep ws : wireSteps) {
                    ObjectNode wActor = "DEVICE".equals(ws.actorSide()) ? recipient : actor;
                    ObjectNode wRecipient = "DEVICE".equals(ws.recipientSide()) ? recipient : actor;
                    String wPhase = "RTP".equals(ws.protocol()) ? "SEND" : "SIGNAL";
                    evIds.add(timeline.append(sceneId, wActor, wRecipient,
                            ws.observation(), ws.protocol(), ws.message(),
                            wPhase, handle.operationId(), labId, sessionId, null, null, null,
                            "sess-" + sessionId, ws.rawRedacted(), ws.elapsedMs(), List.of()));
                }
            } else {
                evIds.add(timeline.append(sceneId, actor, recipient,
                        "SENT", "ONVIF".equals(protocol) ? "RTSP" : "SIP", "Play " + mediaType,
                        "SIGNAL", handle.operationId(), labId, sessionId, null, null, null, "sess-" + sessionId, null));
            }

            recordAction(l, handle.operationId(), "play", actor, sTarget,
                    "SIMULATOR", paramsFromBody(body), obs.stages(),
                    List.of("断言 session.stages 中 FIRST_PACKET 与 DECODE 为 SUCCEEDED"), sessionId, evIds, null);

            String opState = obs.issue() != null ? "FAILED" : "SUCCEEDED";
            ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
            Map<String, String> named = new LinkedHashMap<>();
            named.put("sessionId", sessionId);
            named.put("labId", labId);
            if (exportFileId != null) named.put("fileId", exportFileId);
            return OperationEngine.Outcome.of(opState, "APPLIED", List.of(res), obs.stages(), obs.issue(), null, named);
        });
    }

    public ObjectNode localPlayback(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String deviceId, String channelId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", channelId).put("sceneId", sceneId).put("deviceId", deviceId);
        return ops.submit(requestId, fingerprint, "localPlayback", List.of(target), () -> {
            devices.getChannel(sceneId, deviceId, channelId);
            var segs = physical.segments(sceneId, deviceId, channelId,
                    body.path("window").path("start").asText(), body.path("window").path("end").asText());
            if (segs.isEmpty()) throw V2Exception.notFound("指定时间窗内无可用模拟录像片段");
        }, handle -> {
            String sessionId = "M" + sessSeq.incrementAndGet();
            String type = body.path("type").asText("REPLAY");
            String fileId = null;
            if ("DOWNLOAD".equals(type)) {
                byte[] mp4 = new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', '5', 0, 0, 0, 1, 'i', 's', 'o', '5', 'a', 'v', 'c', '1'};
                fileId = files.createExport("MP4", mp4, Duration.ofMinutes(30));
            }
            ObjectNode sess = StrictJson.obj()
                    .put("runId", runtime.runId())
                    .put("sessionId", sessionId)
                    .put("operationId", handle.operationId())
                    .put("sceneId", sceneId)
                    .put("generation", 1)
                    .put("type", type)
                    .put("state", "DOWNLOAD".equals(type) ? "RELEASED" : "ACTIVE")
                    .put("startedAt", StrictJson.nowUtc())
                    .put("cursor", body.path("window").path("start").asText())
                    .put("rate", body.path("rate").asDouble(1.0))
                    .put("source", "LOCAL")
                    .put("receiverObservation", "NOT_APPLICABLE");
            sess.set("target", target.deepCopy());
            sess.set("window", body.path("window").deepCopy());
            sess.putArray("stages").add(StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED"));
            if (fileId != null) sess.put("fileId", fileId);
            sessions.put(sessionId, sess);

            Map<String, String> named = new LinkedHashMap<>();
            named.put("sessionId", sessionId);
            if (fileId != null) named.put("fileId", fileId);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), named);
        });
    }

    public List<ObjectNode> listSessions(String sceneId, String deviceId, String labId, String state) {
        if (sceneId != null) scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            if (sceneId != null && !sceneId.equals(s.path("sceneId").asText())) continue;
            if (deviceId != null && !deviceId.equals(s.path("target").path("deviceId").asText())
                    && !deviceId.equals(s.path("target").path("id").asText())) continue;
            if (labId != null && !labId.equals(s.path("labId").asText())) continue;
            if (state != null && !state.equals(s.path("state").asText())) continue;
            out.add(s.deepCopy());
        }
        out.sort((a, b) -> comparePrefixedId(a.path("sessionId").asText(), b.path("sessionId").asText()));
        return out;
    }

    /** Natural numeric ordering for prefixed IDs such as M2 < M9 < M10 and L2 < L10. */
    private static int comparePrefixedId(String a, String b) {
        int ia = a.length();
        while (ia > 0 && Character.isDigit(a.charAt(ia - 1))) ia--;
        int ib = b.length();
        while (ib > 0 && Character.isDigit(b.charAt(ib - 1))) ib--;
        int pref = a.substring(0, ia).compareTo(b.substring(0, ib));
        if (pref != 0) return pref;
        if (ia < a.length() && ib < b.length()) {
            try {
                int numCmp = Long.compare(Long.parseLong(a.substring(ia)), Long.parseLong(b.substring(ib)));
                if (numCmp != 0) return numCmp;
            } catch (NumberFormatException ignored) {}
        }
        return a.compareTo(b);
    }

    public ObjectNode getSession(String sceneId, String sessionId) {
        scenes.requireExists(sceneId);
        ObjectNode s = sessions.get(sessionId);
        if (s == null || !sceneId.equals(s.path("sceneId").asText())) {
            throw V2Exception.notFound("未找到媒体会话: " + sessionId);
        }
        return s.deepCopy();
    }

    public ObjectNode playbackControl(OperationEngine ops, String requestId, String fingerprint,
                                      String sceneId, String sessionId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "playbackControl", List.of(target), () -> {
            ObjectNode s = getSession(sceneId, sessionId);
            if (!"REPLAY".equals(s.path("type").asText())) {
                throw V2Exception.unprocessable("UNSUPPORTED", "仅回放会话支持 playbackControl", "检查会话类型");
            }
            if ("SEEK".equals(body.path("action").asText())) {
                Instant seek = Instant.parse(body.path("at").asText());
                Instant ws = Instant.parse(s.path("window").path("start").asText());
                Instant we = Instant.parse(s.path("window").path("end").asText());
                if (seek.isBefore(ws) || !seek.isBefore(we)) {
                    throw V2Exception.unprocessable("PRECONDITION", "定位时刻超出可用录像窗口，已保留原游标", "调整定位时间至有效片段内");
                }
                String devId = s.path("target").path("deviceId").asText("");
                if (!devId.isEmpty() && devices.existsInScene(sceneId, devId)) {
                    JsonNode gaps = devices.getDevice(sceneId, devId).path("active").path("archive").path("gaps");
                    for (JsonNode g : gaps) {
                        Instant gs = Instant.parse(g.path("start").asText());
                        Instant ge = Instant.parse(g.path("end").asText());
                        if (!seek.isBefore(gs) && seek.isBefore(ge)) {
                            throw V2Exception.unprocessable("PRECONDITION", "定位时刻落在录像缺口内，已保留原游标", "调整定位时间避开缺口");
                        }
                    }
                }
            }
        }, handle -> {
            ObjectNode s = sessions.get(sessionId);
            String action = body.path("action").asText();
            switch (action) {
                case "PAUSE" -> s.put("state", "PAUSED");
                case "RESUME" -> s.put("state", "ACTIVE");
                case "RATE" -> s.put("rate", body.path("rate").asDouble());
                case "SEEK" -> s.put("cursor", body.path("at").asText());
                default -> throw V2Exception.invalidInput("无效回放控制动作: " + action, "/action");
            }
            mediaGw.controlSession(sessionId, action, body);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("sessionId", sessionId));
        });
    }

    public ObjectNode stopSession(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, String sessionId) {
        ObjectNode target = StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "stopSession", List.of(target), () -> {
            getSession(sceneId, sessionId);
        }, handle -> {
            ObjectNode s = sessions.get(sessionId);
            String lid = s.path("labId").asText(null);
            boolean external = lid != null && labs.containsKey(lid) && isExternalPair(sceneId, labs.get(lid).pair);
            ObjectNode gwCleanup = !"RELEASED".equals(s.path("state").asText())
                    ? mediaGw.stopSession(sessionId, external) : null;
            ObjectNode cleanup = gwCleanup != null ? gwCleanup.deepCopy()
                    : (s.has("cleanup") ? (ObjectNode) s.get("cleanup").deepCopy()
                    : StrictJson.obj().put("local", "RELEASED")
                    .put("remote", external ? "UNCONFIRMED" : "CONFIRMED")
                    .put("restored", "NOT_NEEDED"));
            if (!cleanup.has("remaining")) cleanup.putArray("remaining");
            if (!"RELEASED".equals(s.path("state").asText())) {
                previews.releaseForSession(sceneId, sessionId);
                s.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                s.set("cleanup", cleanup.deepCopy());
                if (lid != null && labs.containsKey(lid)) {
                    LabRecord l = labs.get(lid);
                    ObjectNode actor = peerSideTarget(l.pair);
                    ObjectNode recipient = deviceSideTarget(l.pair);
                    List<MediaSessionGateway.WireStep> stopSteps = mediaGw.drainSessionWireSteps(sessionId);
                    List<String> evIds = new ArrayList<>();
                    for (MediaSessionGateway.WireStep ws : stopSteps) {
                        ObjectNode wActor = "DEVICE".equals(ws.actorSide()) ? recipient : actor;
                        ObjectNode wRecipient = "DEVICE".equals(ws.recipientSide()) ? recipient : actor;
                        evIds.add(timeline.append(sceneId, wActor, wRecipient,
                                ws.observation(), ws.protocol(), ws.message(),
                                "RELEASE", handle.operationId(), lid, sessionId, null, null, null,
                                "stop-" + sessionId, ws.rawRedacted(), ws.elapsedMs(), List.of()));
                    }
                    recordAction(l, handle.operationId(), "stopSession", actor,
                            target, "SIMULATOR", List.of(StrictJson.obj().put("key", "/sessionId").put("value", sessionId)
                                    .put("type", "STRING").put("location", "PATH")),
                            List.of(StrictJson.obj().put("phase", "RELEASE").put("state", "SUCCEEDED")),
                            List.of("核对 session.state=RELEASED 且 cleanup.local=RELEASED"), sessionId, evIds, null);
                }
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.of("SUCCEEDED", "APPLIED", List.of(res),
                    List.of(StrictJson.obj().put("phase", "RELEASE").put("state", "SUCCEEDED")),
                    null, cleanup, Map.of("sessionId", sessionId));
        });
    }

    public ObjectNode subscribe(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "subscribe", List.of(target), () -> {
            requireLab(sceneId, labId);
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            String protocol = l.pair.path("protocol").asText();
            String devId = extractKindId(l.pair, "DEVICE");
            String peerId = extractKindId(l.pair, "PEER");
            int leaseSecs = body.has("leaseSeconds") ? body.path("leaseSeconds").asInt(120) : body.path("expiresSeconds").asInt(300);
            String expiresAt = StrictJson.formatUtc(Instant.now().plusSeconds(leaseSecs));
            String onvifSubRef = null;
            if ("ONVIF".equals(protocol) && devId != null && peerId != null && !isExternalPair(sceneId, l.pair)) {
                var subHandle = peers.peerGateway().subscribeOnvifEvents(sceneId, peerId, devId, leaseSecs);
                if (subHandle != null) {
                    if (!subHandle.ok()) {
                        ObjectNode iss = StrictJson.obj()
                                .put("code", subHandle.issueCode() == null ? "UNREACHABLE" : subHandle.issueCode())
                                .put("message", subHandle.issueMessage() == null ? "ONVIF PullPoint 订阅失败" : subHandle.issueMessage())
                                .put("phase", "REQUEST").put("retryable", true).put("next", "检查 ONVIF 设备在线状态与事件服务");
                        ObjectNode failRes = StrictJson.obj().put("state", "FAILED").put("effect", "NONE");
                        failRes.set("target", target.deepCopy());
                        return OperationEngine.Outcome.of("FAILED", "NONE", List.of(failRes),
                                List.of(StrictJson.obj().put("phase", "REQUEST").put("state", "FAILED").set("issue", iss.deepCopy())),
                                iss, null, Map.of("labId", labId));
                    }
                    onvifSubRef = subHandle.subscriptionRef();
                    if (subHandle.terminationTime() != null && !subHandle.terminationTime().isBlank()) {
                        try { expiresAt = StrictJson.formatUtc(Instant.parse(subHandle.terminationTime())); } catch (Exception ignored) {}
                    }
                }
            }
            String subId = "SUB" + subSeq.incrementAndGet();
            ObjectNode sub = StrictJson.obj()
                    .put("subscriptionId", subId)
                    .put("labId", labId)
                    .put("type", body.path("type").asText())
                    .put("expiresAt", expiresAt)
                    .put("state", "ACTIVE");
            sub.set("target", l.pair.path("initiator").deepCopy());
            subscriptions.put(subId, sub);
            notificationsBySub.put(subId, new ArrayList<>());
            l.subscriptionIds.add(subId);
            if (onvifSubRef != null) {
                onvifSubHandles.put(subId, new OnvifSubHandle(peerId, devId, onvifSubRef, sceneId, labId));
                List<ObjectNode> fields = List.of(
                        StrictJson.obj().put("key", "subscriptionId").put("value", subId),
                        StrictJson.obj().put("key", "terminationTime").put("value", expiresAt));
                String evId = timeline.append(sceneId, peerSideTarget(l.pair), deviceSideTarget(l.pair),
                        "CONFIRMED", "SOAP", "CreatePullPointSubscription (" + subId + ")", "REQUEST",
                        handle.operationId(), labId, null, null, subId, null, "sub-" + subId, null, 0L, fields);
                recordAction(l, handle.operationId(), "subscribe", peerSideTarget(l.pair), deviceSideTarget(l.pair),
                        "SIMULATOR", paramsFromBody(body),
                        List.of(StrictJson.obj().put("phase", "REQUEST").put("state", "SUCCEEDED")),
                        List.of("触发报警后调用 notifications 核对实际 PullMessages 通知"), null, List.of(evId), null);
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SUBSCRIPTION").put("id", subId).put("sceneId", sceneId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("subscriptionId", subId, "labId", labId));
        });
    }

    public List<ObjectNode> listSubscriptions(String sceneId, String labId, String state) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode sub : subscriptions.values()) {
            LabRecord l = labs.get(sub.path("labId").asText());
            if (l == null || !sceneId.equals(l.sceneId)) continue;
            if (labId != null && !labId.equals(sub.path("labId").asText())) continue;
            if (state != null && !state.equals(sub.path("state").asText())) continue;
            out.add(sub.deepCopy());
        }
        return out;
    }

    private ObjectNode requireSubscriptionInScene(String sceneId, String subId) {
        scenes.requireExists(sceneId);
        ObjectNode sub = subscriptions.get(subId);
        if (sub == null) throw V2Exception.notFound("未找到订阅: " + subId);
        LabRecord l = labs.get(sub.path("labId").asText());
        if (l == null || !sceneId.equals(l.sceneId)) throw V2Exception.notFound("场景 " + sceneId + " 中未找到订阅: " + subId);
        return sub;
    }

    public ObjectNode subscriptionControl(OperationEngine ops, String requestId, String fingerprint,
                                          String sceneId, String subId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SUBSCRIPTION").put("id", subId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "subscriptionControl", List.of(target), () -> {
            requireSubscriptionInScene(sceneId, subId);
        }, handle -> {
            ObjectNode sub = requireSubscriptionInScene(sceneId, subId);
            LabRecord l = labs.get(sub.path("labId").asText());
            OnvifSubHandle oh = onvifSubHandles.get(subId);
            String action = body.path("action").asText();
            if ("RENEW".equals(action)) {
                int secs = body.has("leaseSeconds") ? body.path("leaseSeconds").asInt(120) : body.path("expiresSeconds").asInt(300);
                String nextExp = StrictJson.formatUtc(Instant.now().plusSeconds(secs));
                if (oh != null) {
                    var renewed = peers.peerGateway().renewOnvifEvents(oh.peerId(), oh.deviceId(), oh.subscriptionRef(), secs);
                    if (renewed == null || !renewed.ok()) {
                        ObjectNode iss = StrictJson.obj()
                                .put("code", renewed == null || renewed.issueCode() == null ? "EXPIRED" : renewed.issueCode())
                                .put("message", renewed == null || renewed.issueMessage() == null ? "ONVIF PullPoint 续订失败" : renewed.issueMessage())
                                .put("phase", "REQUEST").put("retryable", true).put("next", "重新创建订阅");
                        ObjectNode failRes = StrictJson.obj().put("state", "FAILED").put("effect", "NONE");
                        failRes.set("target", target.deepCopy());
                        return OperationEngine.Outcome.of("FAILED", "NONE", List.of(failRes),
                                List.of(StrictJson.obj().put("phase", "REQUEST").put("state", "FAILED").set("issue", iss.deepCopy())),
                                iss, null, Map.of("subscriptionId", subId));
                    }
                    if (renewed.terminationTime() != null && !renewed.terminationTime().isBlank()) {
                        try { nextExp = StrictJson.formatUtc(Instant.parse(renewed.terminationTime())); } catch (Exception ignored) {}
                    }
                }
                sub.put("expiresAt", nextExp).put("state", "ACTIVE");
                if (oh != null && l != null) {
                    timeline.append(sceneId, peerSideTarget(l.pair), deviceSideTarget(l.pair),
                            "CONFIRMED", "SOAP", "Renew (" + subId + ")", "REQUEST",
                            handle.operationId(), l.labId, null, null, subId, null, "sub-" + subId, null, 0L,
                            List.of(StrictJson.obj().put("key", "subscriptionId").put("value", subId),
                                    StrictJson.obj().put("key", "terminationTime").put("value", nextExp)));
                }
            } else {
                if (oh != null) {
                    peers.peerGateway().unsubscribeOnvifEvents(oh.peerId(), oh.deviceId(), oh.subscriptionRef());
                    onvifSubHandles.remove(subId);
                }
                sub.put("state", "CANCELLED");
                if (oh != null && l != null) {
                    timeline.append(sceneId, peerSideTarget(l.pair), deviceSideTarget(l.pair),
                            "CONFIRMED", "SOAP", "Unsubscribe (" + subId + ")", "RELEASE",
                            handle.operationId(), l.labId, null, null, subId, null, "sub-" + subId, null, 0L,
                            List.of(StrictJson.obj().put("key", "subscriptionId").put("value", subId)));
                }
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("subscriptionId", subId));
        });
    }

    public ObjectNode listNotifications(String sceneId, String subId, Long after, String cursor,
                                        int limit, CursorCodec cursors, String filterHash) {
        ObjectNode sub = requireSubscriptionInScene(sceneId, subId);
        if (after != null && cursor != null) {
            throw V2Exception.invalidInput("after 与 cursor 互斥，不能同时传入", "/after");
        }
        // Perform a genuine ONVIF PullMessages poll when the PullPoint subscription is active.
        OnvifSubHandle oh = onvifSubHandles.get(subId);
        if (oh != null && "ACTIVE".equals(sub.path("state").asText())) {
            var pulled = peers.peerGateway().pullOnvifEvents(oh.peerId(), oh.deviceId(), oh.subscriptionRef(), 300);
            LabRecord l = labs.get(oh.labId());
            if (!pulled.isEmpty() && l != null) {
                List<ObjectNode> storeList = notificationsBySub.computeIfAbsent(subId, k -> new ArrayList<>());
                for (var n : pulled) {
                    long seq = notifSeq.incrementAndGet();
                    String recvAt = StrictJson.nowUtc();
                    if (n.utc() != null && !n.utc().isBlank()) {
                        try { recvAt = StrictJson.formatUtc(Instant.parse(n.utc())); } catch (Exception ignored) {}
                    }
                    List<ObjectNode> fields = new ArrayList<>();
                    fields.add(StrictJson.obj().put("key", "subscriptionId").put("value", subId));
                    if (n.topic() != null && !n.topic().isBlank()) fields.add(StrictJson.obj().put("key", "topic").put("value", n.topic()));
                    if (n.propertyOperation() != null && !n.propertyOperation().isBlank()) {
                        fields.add(StrictJson.obj().put("key", "propertyOperation").put("value", n.propertyOperation()));
                    }
                    n.source().forEach((k, v) -> {
                        if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                            fields.add(StrictJson.obj().put("key", "source." + k).put("value", v));
                        }
                    });
                    n.data().forEach((k, v) -> {
                        if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                            fields.add(StrictJson.obj().put("key", "data." + k).put("value", v));
                        }
                    });
                    String shortTopic = n.topic() == null ? "Event" : (n.topic().contains("/") ? n.topic().substring(n.topic().lastIndexOf('/') + 1) : n.topic());
                    String evId = timeline.append(sceneId, deviceSideTarget(l.pair), peerSideTarget(l.pair),
                            "RECEIVED", "SOAP", "PullMessages " + shortTopic + (n.data().isEmpty() ? "" : " " + n.data()),
                            "NOTIFY", null, oh.labId(), null, null, subId, null, "sub-" + subId, null, 0L, fields);
                    ObjectNode notif = StrictJson.obj()
                            .put("subscriptionId", subId)
                            .put("seq", seq)
                            .put("receivedAt", recvAt)
                            .put("evidenceId", evId);
                    notif.set("target", deviceSideTarget(l.pair).deepCopy());
                    synchronized (storeList) { storeList.add(notif); }
                    sub.put("lastNotificationAt", recvAt);
                }
            }
        }
        List<ObjectNode> rawList = notificationsBySub.getOrDefault(subId, List.of());
        List<ObjectNode> all;
        synchronized (rawList) {
            all = new ArrayList<>(rawList);
        }
        if (after != null) {
            List<ObjectNode> filtered = all.stream().filter(n -> n.path("seq").asLong() > after)
                    .map(ObjectNode::deepCopy).toList();
            ObjectNode out = StrictJson.obj();
            ArrayNode arr = out.putArray("items");
            for (int i = 0; i < Math.min(limit, filtered.size()); i++) arr.add(filtered.get(i));
            out.put("total", filtered.size());
            out.put("asOf", StrictJson.nowUtc());
            return out;
        }
        var slice = cursors.paginate("notifs:" + subId, filterHash,
                all.stream().map(ObjectNode::deepCopy).toList(), limit, cursor);
        ObjectNode out = StrictJson.obj();
        ArrayNode arr = out.putArray("items");
        slice.items().forEach(arr::add);
        out.put("total", slice.total());
        out.put("asOf", slice.asOf());
        if (slice.nextCursor() != null) out.put("nextCursor", slice.nextCursor());
        return out;
    }

    public ObjectNode startCapture(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "startCapture", List.of(target), () -> {
            LabRecord l = requireLab(sceneId, labId);
            if (!l.viewId.equals(body.path("viewId").asText())) throw V2Exception.targetDenied("仅所属视图可开始录制");
        }, handle -> {
            synchronized (this) {
                LabRecord l = requireLab(sceneId, labId);
                String cid = "K" + capSeq.incrementAndGet();
                ObjectNode cap = StrictJson.obj()
                        .put("captureId", cid)
                        .put("labId", labId)
                        .put("viewId", l.viewId)
                        .put("state", "RECORDING")
                        .put("startedAt", StrictJson.nowUtc())
                        .put("operationCount", 0);
                cap.putArray("operationIds");
                captures.put(cid, cap);
                l.captureIds.add(cid);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", StrictJson.obj().put("kind", "CAPTURE").put("id", cid).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("captureId", cid, "labId", labId));
            }
        });
    }

    public synchronized List<ObjectNode> listCaptures(String sceneId, String labId, String viewId, String opId, String state) {
        requireLab(sceneId, labId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode c : captures.values()) {
            if (!labId.equals(c.path("labId").asText())) continue;
            if (viewId != null && !viewId.equals(c.path("viewId").asText())) continue;
            if (state != null && !state.equals(c.path("state").asText())) continue;
            if (opId != null) {
                boolean has = false;
                for (JsonNode id : c.path("operationIds")) if (opId.equals(id.asText())) has = true;
                if (!has) continue;
            }
            out.add(c.deepCopy());
        }
        return out;
    }

    public synchronized ObjectNode getCapture(String sceneId, String labId, String captureId) {
        requireLab(sceneId, labId);
        ObjectNode c = captures.get(captureId);
        if (c == null || !labId.equals(c.path("labId").asText())) throw V2Exception.notFound("未找到录制记录: " + captureId);
        return c.deepCopy();
    }

    public ObjectNode stopCapture(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, String labId, String captureId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "CAPTURE").put("id", captureId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "stopCapture", List.of(target), () -> {
            // DS2StopCaptureInput only carries {"action":"STOP"}; ownership is bound to the lab/capture path.
            getCapture(sceneId, labId, captureId);
        }, handle -> {
            synchronized (this) {
                ObjectNode c = captures.get(captureId);
                c.put("state", "STOPPED").put("endedAt", StrictJson.nowUtc());
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("captureId", captureId, "labId", labId));
            }
        });
    }

    public ObjectNode noteManualStep(OperationEngine ops, String requestId, String fingerprint,
                                     String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "noteManualStep", List.of(target), () -> {
            requireLab(sceneId, labId);
            String note = body.path("note").asText("");
            if (note.isBlank()) throw V2Exception.invalidInput("批注内容不能为空白", "/note");
        }, handle -> {
            synchronized (this) {
                LabRecord l = requireLab(sceneId, labId);
                String intent = body.path("intent").asText("VERIFY_RESULT");
                ObjectNode actor = peerSideTarget(l.pair);
                ObjectNode recipient = deviceSideTarget(l.pair);
                String evId = timeline.append(sceneId, actor, recipient,
                        "LOCAL", "CONTROL", "Manual step: " + intent, "PRESENT",
                        handle.operationId(), labId, null, null, null, null, null, null);
                recordAction(l, handle.operationId(), "noteManualStep", actor,
                        recipient, "MANUAL", paramsFromBody(body),
                        List.of(StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED")),
                        List.of("人工外部步骤需在平台侧独立核实"), null, List.of(evId), intent);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("labId", labId));
            }
        });
    }

    public synchronized ObjectNode extract(String sceneId, String labId, ObjectNode body) {
        LabRecord l = requireLab(sceneId, labId);
        String scope = body.path("scope").asText("ALL");
        Set<String> selectedOpIds = null;
        if ("CAPTURE".equals(scope)) {
            ObjectNode cap = getCapture(sceneId, labId, body.path("captureId").asText());
            selectedOpIds = new LinkedHashSet<>();
            for (JsonNode id : cap.path("operationIds")) selectedOpIds.add(id.asText());
        } else if ("SELECTION".equals(scope)) {
            selectedOpIds = new LinkedHashSet<>();
            for (JsonNode id : body.path("operationIds")) selectedOpIds.add(id.asText());
        }

        List<RecordedAction> matched = new ArrayList<>();
        Set<String> foundIds = new HashSet<>();
        for (RecordedAction ra : l.recordedActions) {
            if (selectedOpIds == null || selectedOpIds.contains(ra.operationId())) {
                matched.add(ra);
                foundIds.add(ra.operationId());
            }
        }
        List<String> missing = new ArrayList<>();
        if (selectedOpIds != null) {
            for (String wanted : selectedOpIds) if (!foundIds.contains(wanted)) missing.add(wanted);
        }
        String availability = missing.isEmpty() ? "COMPLETE" : (matched.isEmpty() ? "EXPIRED" : "PARTIAL");

        ObjectNode out = StrictJson.obj()
                .put("labId", labId)
                .put("availability", availability);
        String startAt = matched.isEmpty() ? l.openedAt : matched.get(0).at();
        String endAt = StrictJson.formatUtc(Instant.parse(matched.isEmpty() ? l.openedAt : matched.get(matched.size() - 1).at()).plusSeconds(1));
        out.set("range", StrictJson.obj().put("start", startAt).put("end", endAt));

        ArrayNode steps = out.putArray("steps");
        int seq = 0;
        for (RecordedAction ra : matched) {
            ObjectNode step = StrictJson.obj()
                    .put("seq", ++seq)
                    .put("action", ra.action())
                    .put("operationId", ra.operationId())
                    .put("owner", ra.owner())
                    .put("at", ra.at());
            step.set("actor", ra.actor().deepCopy());
            step.set("target", ra.target().deepCopy());
            ArrayNode pArr = step.putArray("parameters");
            ra.params().forEach(p -> pArr.add(p.deepCopy()));
            ArrayNode oArr = step.putArray("observed");
            ra.observed().forEach(o -> oArr.add(o.deepCopy()));
            ArrayNode sArr = step.putArray("suggestions");
            ra.suggestions().forEach(sArr::add);
            if (ra.sessionId() != null) step.put("sessionId", ra.sessionId());
            ArrayNode eArr = step.putArray("evidenceIds");
            ra.evidenceIds().forEach(eArr::add);
            if (ra.intent() != null) step.put("intent", ra.intent());
            steps.add(step);
        }
        ArrayNode mArr = out.putArray("missingIds");
        missing.forEach(mArr::add);
        ArrayNode evArr = out.putArray("evidence");
        timeline.evidenceForOperationIds(sceneId, foundIds).forEach(evArr::add);
        return out;
    }

    public ObjectNode exportHistory(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "exportHistory", List.of(target), () -> {
            requireLab(sceneId, labId);
        }, handle -> {
            ObjectNode extracted = extract(sceneId, labId, body);
            String fileId = files.createExport("JSON", StrictJson.toBytes(extracted), Duration.ofMinutes(30));
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", StrictJson.obj().put("kind", "FILE").put("id", fileId));
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("fileId", fileId, "labId", labId));
        });
    }

    public List<String> activeSessionIdsForScene(String sceneId) {
        return sessions.values().stream()
                .filter(s -> sceneId.equals(s.path("sceneId").asText()) && !"RELEASED".equals(s.path("state").asText()))
                .map(s -> s.path("sessionId").asText()).toList();
    }

    public List<String> activeSessionIdsForDevice(String deviceId) {
        return sessions.values().stream()
                .filter(s -> !"RELEASED".equals(s.path("state").asText())
                        && (deviceId.equals(s.path("target").path("deviceId").asText()) || deviceId.equals(s.path("target").path("id").asText())))
                .map(s -> s.path("sessionId").asText()).toList();
    }

    public int countActiveStreams(String sceneId) {
        return activeSessionIdsForScene(sceneId).size();
    }

    public List<String> allActiveSessionIds() {
        return sessions.values().stream()
                .filter(s -> !"RELEASED".equals(s.path("state").asText()))
                .map(s -> s.path("sessionId").asText()).toList();
    }

    public List<ObjectNode> listAllSessions(String deviceId) {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            if (deviceId != null && !deviceId.equals(s.path("target").path("deviceId").asText())
                    && !deviceId.equals(s.path("target").path("id").asText())) continue;
            out.add(s.deepCopy());
        }
        return out;
    }

    public void stopSceneSessions(String sceneId) {
        for (ObjectNode s : sessions.values()) {
            if (sceneId.equals(s.path("sceneId").asText()) && !"RELEASED".equals(s.path("state").asText())) {
                String sid = s.path("sessionId").asText();
                previews.releaseForSession(sceneId, sid);
                ObjectNode cleanup = mediaGw.stopSession(sid, false);
                s.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                if (cleanup != null) s.set("cleanup", cleanup.deepCopy());
            }
        }
    }

    /** Records an external lab-scoped action (such as device-side registration) into history & active captures. */
    public synchronized void recordExternalAction(String sceneId, String labId, String opId, String action,
                                                  ObjectNode actor, ObjectNode target, List<ObjectNode> params,
                                                  List<ObjectNode> observed, List<String> suggestions, String evidenceId) {
        if (labId == null || labId.isBlank()) return;
        LabRecord l = labs.get(labId);
        if (l == null || !sceneId.equals(l.sceneId)) return;
        List<String> evIds = evidenceId == null ? List.of() : List.of(evidenceId);
        recordAction(l, opId, action, actor, target, "SIMULATOR", params, observed, suggestions, null, evIds, null);
    }

    private synchronized void recordAction(LabRecord l, String opId, String action, ObjectNode actor, ObjectNode target,
                                           String owner, List<ObjectNode> params, List<ObjectNode> observed,
                                           List<String> suggestions, String sessionId, List<String> evIds, String intent) {
        l.recordedActions.add(new RecordedAction(opId, action, StrictJson.nowUtc(), actor.deepCopy(), target.deepCopy(),
                owner, params, observed, suggestions, sessionId, evIds, intent));
        for (String cid : l.captureIds) {
            ObjectNode cap = captures.get(cid);
            if (cap != null && "RECORDING".equals(cap.path("state").asText())) {
                ArrayNode ids = (ArrayNode) cap.path("operationIds");
                ids.add(opId);
                cap.put("operationCount", ids.size());
            }
        }
    }

    private LabRecord requireLab(String sceneId, String labId) {
        scenes.requireExists(sceneId);
        LabRecord l = labs.get(labId);
        if (l == null || !sceneId.equals(l.sceneId)) throw V2Exception.notFound("未找到调试会话: " + labId);
        return l;
    }

    private ObjectNode toLabView(LabRecord l) {
        ObjectNode out = StrictJson.obj()
                .put("labId", l.labId)
                .put("sceneId", l.sceneId)
                .put("viewId", l.viewId)
                .put("openedAt", l.openedAt)
                .put("externalView", l.externalView);
        out.set("pair", l.pair.deepCopy());
        ArrayNode sArr = out.putArray("sessionIds"); l.sessionIds.forEach(sArr::add);
        out.putArray("activeFaultIds");
        ArrayNode cArr = out.putArray("captureIds"); l.captureIds.forEach(cArr::add);
        ArrayNode pArr = out.putArray("previewIds"); previews.previewIdsForLab(l.sceneId, l.labId).forEach(pArr::add);
        ArrayNode subArr = out.putArray("subscriptionIds"); l.subscriptionIds.forEach(subArr::add);
        if (l.closedAt != null) out.put("closedAt", l.closedAt);
        if (l.externalViewUrl != null) out.put("externalViewUrl", l.externalViewUrl);
        return out;
    }

    private void validatePair(String sceneId, ObjectNode pair) {
        String initKind = pair.path("initiator").path("kind").asText();
        String respKind = pair.path("responder").path("kind").asText();
        if ("DEVICE".equals(initKind) && "DEVICE".equals(respKind)) {
            throw V2Exception.unprocessable("ROLE_MISMATCH", "两台模拟设备不能直接配对", "请选择设备与测试端配对");
        }
    }

    private boolean isExternalPair(String sceneId, ObjectNode pair) {
        for (String side : List.of("initiator", "responder")) {
            JsonNode t = pair.path(side);
            if ("PEER".equals(t.path("kind").asText())) {
                try {
                    ObjectNode p = peers.getPeer(sceneId, t.path("id").asText());
                    if ("EXTERNAL".equals(p.path("active").path("source").asText())) return true;
                } catch (V2Exception ignored) {}
            }
        }
        return false;
    }

    private String findExternalDiagUrl(String sceneId, ObjectNode pair) {
        for (String side : List.of("initiator", "responder")) {
            JsonNode t = pair.path(side);
            if ("PEER".equals(t.path("kind").asText())) {
                String url = peers.externalDiagnosticUrl(sceneId, t.path("id").asText());
                if (url != null) return url;
            }
        }
        return null;
    }

    private static String extractKindId(ObjectNode pair, String kind) {
        if (kind.equals(pair.path("initiator").path("kind").asText())) return pair.path("initiator").path("id").asText();
        if (kind.equals(pair.path("responder").path("kind").asText())) return pair.path("responder").path("id").asText();
        return null;
    }

    /** Peer/client side initiating queries, remote control, and play requests (regardless of pair orientation). */
    private static ObjectNode peerSideTarget(ObjectNode pair) {
        if ("PEER".equals(pair.path("initiator").path("kind").asText())) return (ObjectNode) pair.path("initiator");
        if ("PEER".equals(pair.path("responder").path("kind").asText())) return (ObjectNode) pair.path("responder");
        return (ObjectNode) pair.path("initiator");
    }

    /** Device side receiving queries, remote control, and play requests (regardless of pair orientation). */
    private static ObjectNode deviceSideTarget(ObjectNode pair) {
        if ("DEVICE".equals(pair.path("initiator").path("kind").asText())) return (ObjectNode) pair.path("initiator");
        if ("DEVICE".equals(pair.path("responder").path("kind").asText())) return (ObjectNode) pair.path("responder");
        return (ObjectNode) pair.path("responder");
    }

    private static List<ObjectNode> paramsFromBody(ObjectNode body) {
        List<ObjectNode> out = new ArrayList<>();
        flattenParams("", body, out);
        return out;
    }

    private static final List<String> SENSITIVE_PARAM_KEYS = List.of(
            "password", "passwd", "pwd", "secret", "token", "authorization", "credential", "cookie",
            "apikey", "api_key", "api-key", "jsessionid", "sessionid", "contentbase64");

    private static boolean isSensitiveKey(String key) {
        if (key == null || key.isEmpty()) return false;
        String lower = key.toLowerCase(Locale.ROOT);
        if ("pass".equals(lower) || lower.endsWith("_pass") || lower.endsWith("-pass")) return true;
        for (String marker : SENSITIVE_PARAM_KEYS) {
            if (lower.contains(marker)) return true;
        }
        return false;
    }

    private static void flattenParams(String ptr, String leafKey, boolean parentSensitive, JsonNode node, List<ObjectNode> out) {
        if (node == null || node.isNull()) return;
        boolean sensitive = parentSensitive || isSensitiveKey(leafKey);
        if (node.isObject()) {
            node.fields().forEachRemaining(e ->
                    flattenParams(ptr + "/" + StrictJson.escapePointer(e.getKey()), e.getKey(), sensitive, e.getValue(), out));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) flattenParams(ptr + "/" + i, leafKey, sensitive, node.get(i), out);
        } else {
            String type = node.isBoolean() ? "BOOLEAN" : node.isIntegralNumber() ? "INTEGER" : node.isNumber() ? "NUMBER" : "STRING";
            String value = sensitive
                    ? "***"
                    : (node.isTextual() ? LogRingBuffer.redact(node.asText()) : node.asText());
            out.add(StrictJson.obj().put("key", ptr.isEmpty() ? "/" : ptr).put("value", value)
                    .put("type", type).put("location", "BODY"));
        }
    }

    private static void flattenParams(String ptr, JsonNode node, List<ObjectNode> out) {
        flattenParams(ptr, "", false, node, out);
    }
}
