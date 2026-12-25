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

    private final Map<String, LabRecord> labs = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> queryResults = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> sessions = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> subscriptions = new ConcurrentHashMap<>();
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
        out.sort(Comparator.comparing(n -> n.path("labId").asText()));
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

    public ObjectNode quickPair(OperationEngine ops, String requestId, String fingerprint, String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", "quick-pair").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "quickPair", List.of(target), () -> {
            scenes.requireExists(sceneId);
            devices.getDevice(sceneId, body.path("deviceId").asText());
        }, handle -> {
            String protocol = body.path("protocol").asText();
            String deviceId = body.path("deviceId").asText();
            String channelId = body.path("channelId").asText("C1");
            String viewId = body.path("viewId").asText();
            String role = "ONVIF".equals(protocol) ? "ONVIF_CLIENT" : "GB_UPPER";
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
            List<ObjectNode> gwEntries = (peerId != null && devId != null)
                    ? peers.peerGateway().queryPeer(sceneId, peerId, devId, chId, protocol, qType, body)
                    : null;
            if (gwEntries != null) {
                gwEntries.forEach(e -> entries.add(e.deepCopy()));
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
                    .put("complete", true)
                    .put("total", entries.size());
            result.set("entries", entries);
            queryResults.put(handle.operationId(), result);

            String evId = timeline.append(sceneId, (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
                    "CONFIRMED", "ONVIF".equals(protocol) ? "SOAP" : "SIP", "Query " + qType,
                    "BUSINESS", handle.operationId(), labId, null, null, null, null, "q-" + handle.operationId(), null);

            recordAction(l, handle.operationId(), "query", (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
                    "SIMULATOR", paramsFromBody(body), List.of(StrictJson.obj().put("phase", "BUSINESS").put("state", "SUCCEEDED")),
                    List.of("核对 queryResult.complete=true 及 entries 数量"), null, List.of(evId), null);

            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId));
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
            ObjectNode cmd = (ObjectNode) body.path("command");
            boolean sentOverProtocol = (devId != null && peerId != null)
                    && peers.peerGateway().sendRemotePtz(sceneId, peerId, devId, chId, protocol, cmd);
            if (!sentOverProtocol && devId != null) {
                physical.applyPtzCommand(sceneId, devId, chId, cmd);
            }
            String evId = timeline.append(sceneId, (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
                    "CONFIRMED", "ONVIF".equals(protocol) ? "SOAP" : "SIP",
                    "Remote PTZ " + cmd.path("action").asText(), "APPLY",
                    handle.operationId(), labId, null, null, null, null, null, null);
            recordAction(l, handle.operationId(), "remotePtz", (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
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
            String evId = timeline.append(sceneId, (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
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
            if ("TALK".equals(mediaType) && obs.sender() != null) {
                sess.set("reverseSender", obs.sender().deepCopy().put("levelDbfs", -18.5));
                if (obs.receiver() != null) sess.set("reverseReceiver", obs.receiver().deepCopy().put("levelDbfs", -19.2));
            }
            if (obs.issue() != null) sess.set("issue", obs.issue().deepCopy());

            sessions.put(sessionId, sess);
            l.sessionIds.add(sessionId);

            String evId = timeline.append(sceneId, (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
                    "SENT", "ONVIF".equals(protocol) ? "RTSP" : "SIP", "Play " + mediaType,
                    "SIGNAL", handle.operationId(), labId, sessionId, null, null, null, "sess-" + sessionId, null);

            recordAction(l, handle.operationId(), "play", (ObjectNode) l.pair.path("responder"), sTarget,
                    "SIMULATOR", paramsFromBody(body), obs.stages(),
                    List.of("断言 session.stages 中 FIRST_PACKET 与 DECODE 为 SUCCEEDED"), sessionId, List.of(evId), null);

            String opState = obs.issue() != null ? "FAILED" : "SUCCEEDED";
            ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
            return OperationEngine.Outcome.of(opState, "APPLIED", List.of(res), obs.stages(), obs.issue(), null,
                    Map.of("sessionId", sessionId, "labId", labId));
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
        out.sort(Comparator.comparing(n -> n.path("sessionId").asText()));
        return out;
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
                s.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                s.set("cleanup", cleanup.deepCopy());
                if (lid != null && labs.containsKey(lid)) {
                    LabRecord l = labs.get(lid);
                    recordAction(l, handle.operationId(), "stopSession", (ObjectNode) l.pair.path("responder"),
                            target, "SIMULATOR", List.of(StrictJson.obj().put("key", "/sessionId").put("value", sessionId)
                                    .put("type", "STRING").put("location", "PATH")),
                            List.of(StrictJson.obj().put("phase", "RELEASE").put("state", "SUCCEEDED")),
                            List.of("核对 session.state=RELEASED 且 cleanup.local=RELEASED"), sessionId, List.of(), null);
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
            String subId = "SUB" + subSeq.incrementAndGet();
            int expSecs = body.path("expiresSeconds").asInt(300);
            ObjectNode sub = StrictJson.obj()
                    .put("subscriptionId", subId)
                    .put("labId", labId)
                    .put("type", body.path("type").asText())
                    .put("expiresAt", StrictJson.formatUtc(Instant.now().plusSeconds(expSecs)))
                    .put("state", "ACTIVE");
            sub.set("target", l.pair.path("initiator").deepCopy());
            subscriptions.put(subId, sub);
            notificationsBySub.put(subId, new ArrayList<>());
            l.subscriptionIds.add(subId);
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
            String action = body.path("action").asText();
            if ("RENEW".equals(action)) {
                int secs = body.path("expiresSeconds").asInt(300);
                sub.put("expiresAt", StrictJson.formatUtc(Instant.now().plusSeconds(secs))).put("state", "ACTIVE");
            } else {
                sub.put("state", "CANCELLED");
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("subscriptionId", subId));
        });
    }

    public ObjectNode listNotifications(String sceneId, String subId, Long after, String cursor,
                                        int limit, CursorCodec cursors, String filterHash) {
        requireSubscriptionInScene(sceneId, subId);
        if (after != null && cursor != null) {
            throw V2Exception.invalidInput("after 与 cursor 互斥，不能同时传入", "/after");
        }
        List<ObjectNode> all = notificationsBySub.getOrDefault(subId, List.of());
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
            ObjectNode c = getCapture(sceneId, labId, captureId);
            if (!c.path("viewId").asText().equals(body.path("viewId").asText())) {
                throw V2Exception.targetDenied("仅录制所属视图可结束录制");
            }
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
                String evId = timeline.append(sceneId, (ObjectNode) l.pair.path("responder"), (ObjectNode) l.pair.path("initiator"),
                        "LOCAL", "CONTROL", "Manual step: " + intent, "PRESENT",
                        handle.operationId(), labId, null, null, null, null, null, null);
                recordAction(l, handle.operationId(), "noteManualStep", (ObjectNode) l.pair.path("responder"),
                        (ObjectNode) l.pair.path("initiator"), "MANUAL", paramsFromBody(body),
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
                ObjectNode cleanup = mediaGw.stopSession(sid, false);
                s.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                if (cleanup != null) s.set("cleanup", cleanup.deepCopy());
            }
        }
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

    private static List<ObjectNode> paramsFromBody(ObjectNode body) {
        List<ObjectNode> out = new ArrayList<>();
        flattenParams("", body, out);
        return out;
    }

    private static void flattenParams(String ptr, JsonNode node, List<ObjectNode> out) {
        if (node == null || node.isNull()) return;
        if (node.isObject()) {
            node.fields().forEachRemaining(e -> flattenParams(ptr + "/" + StrictJson.escapePointer(e.getKey()), e.getValue(), out));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) flattenParams(ptr + "/" + i, node.get(i), out);
        } else {
            String type = node.isBoolean() ? "BOOLEAN" : node.isIntegralNumber() ? "INTEGER" : node.isNumber() ? "NUMBER" : "STRING";
            out.add(StrictJson.obj().put("key", ptr.isEmpty() ? "/" : ptr).put("value", node.asText())
                    .put("type", type).put("location", "BODY"));
        }
    }
}
