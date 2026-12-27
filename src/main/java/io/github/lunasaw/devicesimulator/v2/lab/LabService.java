package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.SyntheticMediaCodec;
import io.github.lunasaw.devicesimulator.v2.domain.*;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.peer.RelationIndex;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Protocol Lab: multi-tab pairing, external view state, queries, remote control, 5-stage media sessions, subscriptions, captures & read-only extract. */
public final class LabService {
    private static final class LabRecord {
        final String labId;
        final String sceneId;
        final String viewId;
        final ObjectNode pair;
        final String openedAt;
        volatile String closedAt;
        String leaseId;
        String bindingId;
        String origin;
        String resolvedRole;
        long upperGeneration;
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
            String owner, String client, List<ObjectNode> params, List<ObjectNode> observed, List<String> suggestions,
            String sessionId, List<String> evidenceIds, String intent
    ) {}

    private record InboundDialogState(
            String sessionId,
            String operationId,
            String requestId,
            String sceneId,
            String managedKind,
            String deviceId,
            String peerId,
            String bindingId,
            String channelId,
            String channelGbId,
            String dialogKey,
            long deviceGeneration,
            String uniqueLabId,
            boolean signalOnly,
            boolean reverse,
            String mediaType,
            String stream,
            String correlation,
            List<String> evidenceIds
    ) {
        ObjectNode channelTarget() {
            return StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                    .put("sceneId", sceneId).put("DEVICE".equals(managedKind) ? "deviceId" : "peerId", deviceId);
        }
    }

    private record InboundRtspState(
            String sessionId,
            String operationId,
            String requestId,
            String sceneId,
            String deviceId,
            String channelId,
            String rtspSession,
            long deviceGeneration,
            String transport,
            String correlation,
            List<String> evidenceIds
    ) {}

    private static final String UNATTRIBUTED_ONVIF_ACTOR_ID = "onvif-external-unattributed";

    private record InboundRecordedAction(
            String sceneId,
            String protocol,
            String managedKind,
            String deviceId,
            String peerId,
            String channelId,
            String channelGbId,
            RecordedAction action
    ) {}

    private final InstanceRuntime runtime;
    private final Clock clock;
    private final PlanEngine plans;
    private final SceneService scenes;
    private final DeviceService devices;
    private final PhysicalStateService physical;
    private final PeerService peers;
    private final PreviewService previews;
    private final TimelineService timeline;
    private final StagedFileStore files;
    private final MediaSessionGateway mediaGw;
    private final LabPairPolicy policy;
    private final TargetCapabilities capabilities;

    private record SubscriptionLink(String peerId, String deviceId, String subscriptionRef, String sceneId, String labId,
                                    boolean gb, long controllerGeneration, long managedGeneration) {
        String protocol() { return gb ? "SIP" : "SOAP"; }
        SubscriptionLink renewed(String reference) {
            return new SubscriptionLink(peerId, deviceId, reference, sceneId, labId, gb, controllerGeneration, managedGeneration);
        }
    }

    private final Map<String, LabRecord> labs = new ConcurrentHashMap<>();
    // Only serializes creation of missing controllers. Protocol callbacks never take this lock.
    private final Object quickSelection = new Object();
    private final Map<String, ObjectNode> queryResults = new ConcurrentHashMap<>();
    private final ProtocolOwnership ownership = new ProtocolOwnership();
    private final Map<String, ObjectNode> sessions = new ConcurrentHashMap<>();
    private final Map<String, InboundDialogState> inboundByDialog = new ConcurrentHashMap<>();
    private final Map<String, InboundDialogState> inboundBySession = new ConcurrentHashMap<>();
    private final Map<String, InboundRtspState> inboundRtspByToken = new ConcurrentHashMap<>();
    private final Map<String, InboundRtspState> inboundRtspBySession = new ConcurrentHashMap<>();
    private final List<InboundRecordedAction> inboundActions = new CopyOnWriteArrayList<>();
    private final Set<String> mediaReleased = ConcurrentHashMap.newKeySet();
    private final Map<String, ObjectNode> subscriptions = new ConcurrentHashMap<>();
    private final Map<String, SubscriptionLink> subscriptionLinks = new ConcurrentHashMap<>();
    private final Set<String> retiring = ConcurrentHashMap.newKeySet();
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
        this(runtime, plans, scenes, devices, physical, peers, previews, timeline, files, mediaGw, Clock.systemUTC());
    }

    public LabService(InstanceRuntime runtime, PlanEngine plans, SceneService scenes, DeviceService devices,
                      PhysicalStateService physical, PeerService peers, PreviewService previews,
                      TimelineService timeline, StagedFileStore files, MediaSessionGateway mediaGw, Clock clock) {
        this(runtime, plans, scenes, devices, physical, peers, previews, timeline, files, mediaGw, clock, null);
    }

    public LabService(InstanceRuntime runtime, PlanEngine plans, SceneService scenes, DeviceService devices,
                      PhysicalStateService physical, PeerService peers, PreviewService previews,
                      TimelineService timeline, StagedFileStore files, MediaSessionGateway mediaGw, Clock clock,
                      DeploymentPolicy deploymentPolicy) {
        this.clock = Objects.requireNonNull(clock);
        this.runtime = runtime;
        this.plans = plans;
        this.scenes = scenes;
        this.devices = devices;
        this.physical = physical;
        this.peers = peers;
        this.policy = new LabPairPolicy(devices, peers, runtime, deploymentPolicy);
        this.capabilities = new TargetCapabilities(this, policy, devices, peers);
        this.previews = previews;
        this.timeline = timeline;
        this.files = files;
        this.mediaGw = mediaGw == null ? MediaSessionGateway.defaultLocalGateway() : mediaGw;
        this.timeline.setInboundLabMatcher(this::matchesInboundEvent);
        this.previews.setReceiverDecodedPredicate(this::isSessionDecoded);
        this.previews.setSourceGuard(this::guardPreview);
    }

    public void clearAll() {
        for (SubscriptionLink h : List.copyOf(subscriptionLinks.values())) {
            try { cancelLink(h); } catch (RuntimeException ignored) {}
        }
        subscriptionLinks.clear();
        labs.clear();
        queryResults.clear();
        ownership.clear();
        sessions.clear();
        inboundByDialog.clear();
        inboundBySession.clear();
        inboundRtspByToken.clear();
        inboundRtspBySession.clear();
        inboundActions.clear();
        mediaReleased.clear();
        subscriptions.clear();
        notificationsBySub.clear();
        captures.clear();
    }

    public void guardRegistration(String scene, String labId, String device, String peer) {
        if (labId == null) return;
        LabRecord lab = requireLab(scene, labId);
        if (lab.closedAt != null) throw V2Exception.expired("实验室已关闭");
        if (!"GB28181".equals(lab.pair.path("protocol").asText())
                || !RelationIndex.matches(lab.pair, "DEVICE", device)
                || !RelationIndex.matches(lab.pair, "PEER", peer)) {
            throw V2Exception.targetDenied("注册绑定与指定实验室不匹配");
        }
    }

    private PreviewService.BoundSource guardPreview(String scene, String labId, String view, ObjectNode input) {
        if (view == null || view.isBlank()) throw V2Exception.targetDenied("缺少有效的视图标识 viewId");
        String requestedLab = (labId == null || labId.isBlank()) ? null : labId;
        LabRecord lab = requestedLab == null ? null : requireLab(scene, requestedLab);
        if (lab != null && !lab.viewId.equals(view)) throw V2Exception.targetDenied("预览与实验室的视图不匹配");
        if (lab != null && lab.closedAt != null) throw V2Exception.expired("实验室已关闭");
        if ("LOCAL".equals(input.path("source").asText())) {
            if (lab != null && (!RelationIndex.matches(lab.pair, "DEVICE", input.path("deviceId").asText())
                    || !input.path("channelId").equals(lab.pair.path("channelId")))) {
                throw V2Exception.targetDenied("本地预览与已选设备通道不匹配");
            }
            return new PreviewService.BoundSource(lab != null ? lab.viewId : view, lab != null ? lab.labId : null, null);
        }
        if ("AUDIO".equals(input.path("source").asText()) && requestedLab == null
                && (!input.hasNonNull("sessionId") || input.path("sessionId").asText("").isBlank())) {
            return new PreviewService.BoundSource(view, null, null);
        }
        String id = input.path("sessionId").asText();
        ObjectNode session = getSession(scene, id);
        String owner = session.path("labId").asText(null);
        String effectiveLab = requestedLab;
        String effectiveView = view;
        if (owner != null && !owner.isBlank()) {
            LabRecord original = requireLab(scene, owner);
            if (!original.viewId.equals(view) || (requestedLab != null && !owner.equals(requestedLab))) {
                throw V2Exception.targetDenied("该会话属于其他实验室或视图");
            }
            if (original.closedAt != null) throw V2Exception.expired("原实验室已关闭");
            effectiveLab = original.labId;
            effectiveView = original.viewId;
        } else if (lab != null) {
            throw V2Exception.targetDenied("该会话未关联到指定实验室");
        }
        if ("PROTOCOL".equals(session.path("source").asText())) ownership.check(id);
        if (Set.of("STOPPING", "RELEASED", "FAILED").contains(session.path("state").asText())) {
            throw V2Exception.expired("媒体会话已停止");
        }
        return new PreviewService.BoundSource(effectiveView, effectiveLab, id);
    }

    public void revoke(AuthorityChange change, OperationEngine operations) {
        ownership.revoke(change, operations, this::retire);
    }

    private void retire(String id) {
        ObjectNode session = sessions.get(id);
        if (session != null) {
            release(session.path("sceneId").asText(), id, session);
            return;
        }
        ObjectNode sub = subscriptions.get(id);
        if (sub != null) retireSubscription(id, sub, false);
    }

    /** Fence access before the I/O. An unacknowledged CANCEL remains addressable for retry. */
    private boolean retireSubscription(String id, ObjectNode sub, boolean expired) {
        if (!retiring.add(id)) return false;
        try {
            SubscriptionLink link;
            synchronized (sub) {
                link = subscriptionLinks.get(id);
                if (link == null) return true;
                sub.put("state", "EXPIRED");
            }
            boolean cancelled;
            try {
                cancelled = cancelLink(link);
            } catch (RuntimeException unavailable) {
                cancelled = false;
            }
            synchronized (sub) {
                if (cancelled && subscriptionLinks.remove(id, link)) {
                    sub.put("state", expired ? "EXPIRED" : "CANCELLED");
                    sub.remove("issue");
                    ownership.end(id);
                } else if (!cancelled) {
                    sub.set("issue", V2Exception.of(409, "RELEASE_PENDING", "远端退订尚未确认", "RELEASE",
                            true, "按原订阅标识重试取消").toIssueNode());
                }
            }
            return cancelled;
        } finally {
            retiring.remove(id);
        }
    }

    private void expireSubscription(ObjectNode sub) {
        synchronized (sub) {
            if (!"ACTIVE".equals(sub.path("state").asText())
                    || Instant.parse(sub.path("expiresAt").asText()).isAfter(clock.instant())) return;
            sub.put("state", "EXPIRED");
        }
        retireSubscription(sub.path("subscriptionId").asText(), sub, true);
    }

    private boolean isSessionDecoded(String sceneId, String sessionId) {
        ObjectNode s = sessions.get(sessionId);
        if (s == null || !sceneId.equals(s.path("sceneId").asText())
                || !Set.of("ACTIVE", "PAUSED").contains(s.path("state").asText())) return false;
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
            if (sessionId != null && !l.sessionIds.contains(sessionId) && !labHasInboundSession(l, sessionId)) continue;
            out.add(toLabView(l));
        }
        out.sort((a, b) -> comparePrefixedId(a.path("labId").asText(), b.path("labId").asText()));
        return out;
    }

    public synchronized ObjectNode getLab(String sceneId, String labId) {
        return toLabView(requireLab(sceneId, labId));
    }

    public String openLabDirectly(String sceneId, String viewId, ObjectNode pair) {
        return openView(sceneId, viewId, pair, false);
    }

    private String openView(String sceneId, String viewId, ObjectNode pair, boolean reuse) {
        // Resolving a pair can read the peer and device registries. Never hold the view lock there.
        LabPairPolicy.Pair resolved = policy.resolve(sceneId, pair);
        String diagUrl = findExternalDiagUrl(sceneId, pair);
        return publishView(sceneId, viewId, pair, resolved, diagUrl, reuse);
    }

    private synchronized String publishView(String sceneId, String viewId, ObjectNode pair,
                                            LabPairPolicy.Pair resolved, String diagUrl, boolean reuse) {
        if (reuse) {
            String lease = resolved.registration() == null ? null : resolved.registration().path("leaseId").asText();
            for (LabRecord existing : labs.values()) {
                if (sceneId.equals(existing.sceneId) && viewId.equals(existing.viewId)
                        && existing.closedAt == null && Objects.equals(existing.leaseId, lease)
                        && pair.equals(existing.pair)) return existing.labId;
            }
        }
        String id = "L" + labSeq.incrementAndGet();
        String extView = resolved.external() ? (diagUrl != null ? "AVAILABLE" : "UNAVAILABLE") : "NOT_APPLICABLE";
        LabRecord lab = new LabRecord(id, sceneId, viewId, pair.deepCopy(), extView, diagUrl);
        if (resolved.registration() != null) {
            JsonNode row = resolved.registration();
            lab.leaseId = row.path("leaseId").asText();
            lab.bindingId = row.at("/state/bindingId").asText();
            lab.origin = row.path("origin").asText();
            lab.resolvedRole = resolved.managed().role();
            lab.upperGeneration = row.path("upperGeneration").asLong();
        }
        labs.put(id, lab);
        return id;
    }

    public ObjectNode openLab(OperationEngine ops, String requestId, String fingerprint, String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "openLab", List.of(target), () -> {
            scenes.requireExists(sceneId);
            policy.resolve(sceneId, (ObjectNode) body.path("pair"));
        }, handle -> {
            String viewId = body.path("viewId").asText();
            ObjectNode pair = (ObjectNode) body.path("pair").deepCopy();
            String labId = openView(sceneId, viewId, pair, true);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", LabPairPolicy.target(sceneId, "LAB", labId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId, "viewId", viewId));
        });
    }

    public ObjectNode quickPair(OperationEngine ops, String requestId, String fingerprint, String sceneId, ObjectNode body) {
        ObjectNode target = LabPairPolicy.target(sceneId, "LAB", "quick-pair");
        return ops.submit(requestId, fingerprint, "quickPair", List.of(target), () -> {
            scenes.requireExists(sceneId);
            policy.quick(sceneId, body);
        }, handle -> {
            synchronized (quickSelection) {
                LabPairPolicy.Quick selected = policy.quick(sceneId, body);
                String peerId = selected.controllerId();
                String role = body.path("role").asText();
                if (peerId == null) {
                    peerId = peers.createPeerDirectly(sceneId, StrictJson.obj().put("name", "快速配对-" + role)
                            .put("source", "LOCAL").put("role", role), true);
                }
                ObjectNode pair = LabPairPolicy.pair(body.path("protocol").asText(), selected.managed(),
                        LabPairPolicy.target(sceneId, "PEER", peerId), selected.channel());
                String viewId = body.path("viewId").asText();
                String labId = openLabDirectly(sceneId, viewId, pair);
                ObjectNode result = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                result.set("target", LabPairPolicy.target(sceneId, "LAB", labId));
                Map<String, String> ids = new LinkedHashMap<>(Map.of("labId", labId, "peerId", peerId, "viewId", viewId));
                if ("DEVICE".equals(selected.managed().path("kind").asText())) {
                    ids.put("deviceId", selected.managed().path("id").asText());
                }
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(result), ids);
            }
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
            String viewId;
            synchronized (this) {
                LabRecord l = requireLab(sceneId, labId);
                if (l.closedAt == null) l.closedAt = StrictJson.nowUtc();
                viewId = l.viewId;
            }
            previews.releaseForViewAndLab(sceneId, viewId, labId);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("labId", labId));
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
            authorize(sceneId, labId, "query", body);
            if ("RECORDINGS".equals(body.path("type").asText()) && !body.has("window")) {
                throw V2Exception.invalidInput("RECORDINGS 查询必须提供时间窗 window", "/window");
            }
        }, handle -> {
            LabRecord l = requireLab(sceneId, labId);
            var route = authorize(sceneId, labId, "query", body);
            String qType = body.path("type").asText();
            String protocol = route.pair().protocol();
            ObjectNode query = route.profileToken() == null ? body : body.deepCopy().put("profileToken", route.profileToken());
            var gateway = peers.peerGateway();
            String controller = route.pair().controller().id();
            String managed = route.pair().managed().id();
            String leaseId = route.pair().registration() != null
                    ? route.pair().registration().path("leaseId").asText(null)
                    : (route.binding() != null ? route.binding().path("leaseId").asText(null) : null);
            var response = gateway.queryPeerDetailed(sceneId, controller, managed, route.channel(),
                    route.sharedCode(), leaseId, protocol, qType, query);
            if (response == null || response.entries() == null) {
                response = PeerProtocolGateway.QueryOutcome.failed("UNREACHABLE", "未收到业务响应", true, "核对注册与协议连接");
            }
            boolean complete = response.complete() && response.issue() == null;
            ObjectNode queryIssue = response.issue();
            if (!complete && queryIssue == null) {
                queryIssue = PeerProtocolGateway.QueryOutcome.failed("TIMEOUT", "未收到完整业务响应", true, "重试查询").issue();
            }
            ArrayNode entries = StrictJson.arr();
            response.entries().forEach(e -> entries.add(e.deepCopy()));

            ObjectNode result = StrictJson.obj()
                    .put("operationId", handle.operationId())
                    .put("type", qType)
                    .put("complete", complete)
                    .put("total", entries.size());
            result.set("entries", entries);
            if (queryIssue != null) result.set("issue", queryIssue.deepCopy());
            if (leaseId != null && !leaseId.isBlank()) {
                result.put("leaseId", leaseId);
                long upperGen = route.pair().registration() != null
                        ? route.pair().registration().path("upperGeneration").asLong(route.pair().controller().generation())
                        : route.pair().controller().generation();
                if (upperGen > 0) result.put("upperGeneration", upperGen);
            }
            queryResults.put(handle.operationId(), result.put("labId", labId));

            boolean queryFailed = !complete || queryIssue != null;
            boolean emptyCatalog = !queryFailed && "CATALOG".equals(qType) && entries.isEmpty();
            String observation = queryFailed ? "LOCAL" : (emptyCatalog ? "RECEIVED" : "CONFIRMED");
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
            String effect = queryFailed ? "NONE" : "APPLIED";
            ObjectNode res = StrictJson.obj().put("state", opState).put("effect", effect);
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.of(opState, effect, List.of(res), List.of(bizStage), queryIssue, null,
                    Map.of("labId", labId));
        });
    }

    public ObjectNode getQueryResult(String sceneId, String labId, String operationId,
                                     CursorCodec cursors, String filterHash, int limit, String cursor) {
        requireLab(sceneId, labId);
        ObjectNode res = queryResults.get(operationId);
        if (res == null || !labId.equals(res.path("labId").asText())) throw V2Exception.notFound("未找到查询操作结果: " + operationId);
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
        if (res.has("leaseId")) out.put("leaseId", res.path("leaseId").asText());
        if (res.has("upperGeneration")) out.put("upperGeneration", res.path("upperGeneration").asLong());
        return out;
    }

    public ObjectNode remotePtz(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String labId, ObjectNode body) {
        ObjectNode target = LabPairPolicy.target(sceneId, "LAB", labId);
        return ops.submit(requestId, fingerprint, "remotePtz", List.of(target),
                () -> authorize(sceneId, labId, "remotePtz", body), handle -> {
            var route = authorize(sceneId, labId, "remotePtz", body);
            ObjectNode cmd = body.get("command") instanceof ObjectNode nested ? nested : body;
            ObjectNode command = route.profileToken() == null ? cmd : cmd.deepCopy().put("profileToken", route.profileToken());
            String leaseId = route.pair().registration() != null
                    ? route.pair().registration().path("leaseId").asText(null)
                    : (route.binding() != null ? route.binding().path("leaseId").asText(null) : null);
            var ptzResult = peers.peerGateway().sendRemotePtzDetailed(sceneId, route.pair().controller().id(),
                    route.pair().managed().id(), route.channel(), route.sharedCode(), leaseId,
                    route.pair().protocol(), command);
            return controlOutcome(requireLab(sceneId, labId), target, route.channelTarget(), handle.operationId(),
                    "remotePtz", cmd, ptzResult.confirmed(), ptzResult.issue());
        });
    }

    private OperationEngine.Outcome controlOutcome(LabRecord lab, ObjectNode target, ObjectNode recipient,
                                                    String operationId, String action, ObjectNode body, boolean confirmed) {
        return controlOutcome(lab, target, recipient, operationId, action, body, confirmed, null);
    }

    private OperationEngine.Outcome controlOutcome(LabRecord lab, ObjectNode target, ObjectNode recipient,
                                                    String operationId, String action, ObjectNode body, boolean confirmed,
                                                    ObjectNode reportedIssue) {
        String state = confirmed ? "SUCCEEDED" : "FAILED";
        String effect = confirmed ? "APPLIED" : "NONE";
        ObjectNode actor = peerSideTarget(lab.pair);
        ObjectNode stage = StrictJson.obj().put("phase", "APPLY").put("state", state);
        ObjectNode issue = null;
        if (!confirmed) {
            issue = reportedIssue != null ? reportedIssue.deepCopy()
                    : StrictJson.obj().put("code", "UNREACHABLE").put("phase", "APPLY")
                            .put("message", "控制请求未取得确认").put("next", "核对协议连接并回读目标状态").put("retryable", true);
            stage.set("issue", issue.deepCopy());
        }
        String event = timeline.append(lab.sceneId, actor, recipient, confirmed ? "CONFIRMED" : "LOCAL",
                "ONVIF".equals(lab.pair.path("protocol").asText()) ? "SOAP" : "SIP",
                action + " " + body.path("action").asText(), "APPLY",
                operationId, lab.labId, null, null, null, null, null, null);
        recordAction(lab, operationId, action, actor, recipient, "SIMULATOR", paramsFromBody(body), List.of(stage),
                List.of("回读目标核对实际状态"), null, List.of(event), null);
        ObjectNode result = StrictJson.obj().put("state", state).put("effect", effect);
        result.set("target", target.deepCopy());
        return OperationEngine.Outcome.of(state, effect, List.of(result), List.of(stage), issue, null, Map.of("labId", lab.labId));
    }

    private String remoteRevision(String labId, LabPairPolicy.Route route, ObjectNode body) {
        var pair = route.pair();
        return "rdev:" + pair.scene() + ":" + labId + ":" + pair.managed().id() + ":" + pair.managed().generation()
                + ":" + pair.managed().document().path("activeRevision").asLong()
                + ":" + pair.controller().generation() + ":" + pair.controller().document().path("activeRevision").asLong()
                + ":" + body.path("action").asText();
    }

    public ObjectNode previewRemoteDevice(String sceneId, String labId, ObjectNode body, String bodyFp) {
        var route = authorize(sceneId, labId, "remoteDevice", body);
        String devId = route.pair().managed().id();
        return plans.create("remoteDevice", bodyFp, remoteRevision(labId, route, body),
                true, !"SET_TIME".equals(body.path("action").asText()), true, List.of(route.pair().managed().target()),
                List.of(), StrictJson.arr(), List.of(), List.of("远端设备控制将作用于本地模拟设备 " + devId),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeRemoteDevice(OperationEngine ops, String requestId, String fingerprint,
                                          String sceneId, String labId, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = LabPairPolicy.target(sceneId, "LAB", labId);
        return ops.submit(requestId, fingerprint, "remoteDevice", List.of(target), () -> {
            var route = authorize(sceneId, labId, "remoteDevice", body);
            plans.verify(planId, "remoteDevice", fingerprint, remoteRevision(labId, route, body), confirmed);
        }, handle -> {
            var route = authorize(sceneId, labId, "remoteDevice", body);
            boolean applied = peers.peerGateway().sendRemoteDevice(sceneId, route.pair().controller().id(),
                    route.pair().managed().id(), route.pair().protocol(), body);
            return controlOutcome(requireLab(sceneId, labId), target, route.pair().managed().target(),
                    handle.operationId(), "remoteDevice", body, applied);
        });
    }

    public ObjectNode play(OperationEngine ops, String requestId, String fingerprint,
                           String sceneId, String labId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "LAB").put("id", labId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "play", List.of(target),
                () -> authorize(sceneId, labId, "play", body), handle -> {
            LabRecord l = requireLab(sceneId, labId);
            var route = authorize(sceneId, labId, "play", body);
            String sessionId = "M" + sessSeq.incrementAndGet();
            String protocol = route.pair().protocol();
            String devId = route.pair().managed().id();
            String peerId = route.pair().controller().id();
            String chId = route.channel();
            ObjectNode mediaInput = (ObjectNode) body.path("media").deepCopy();
            if (route.profileToken() != null) mediaInput.put("profileToken", route.profileToken());
            if ("SIGNAL_ONLY".equals(route.pair().managed().active().at("/media/mode").asText())) {
                mediaInput.put("mode", "SIGNAL_ONLY");
            }
            String mediaType = mediaInput.path("type").asText("LIVE");
            int obsMs = body.path("observationMs").asInt(3000);
            LabPairPolicy.MediaPlan mediaPlan = policy.resolveMediaPlan(route.pair().gb(), body);
            boolean receiverObservable = "BROADCAST".equals(mediaType)
                    ? route.pair().managed().local() : route.pair().controller().local();

            var scope = ProtocolOwnership.Scope.of(route);
            ObjectNode sTarget = route.channelTarget();
            ObjectNode sess = StrictJson.obj()
                    .put("runId", runtime.runId())
                    .put("sessionId", sessionId)
                    .put("operationId", handle.operationId())
                    .put("sceneId", sceneId)
                    .put("generation", route.pair().sessionGeneration())
                    .put("initiatedBy", "LOCAL_CONTROLLER")
                    .put("mediaEngine", mediaPlan.mediaEngine())
                    .put("labId", labId)
                    .put("type", mediaType)
                    .put("state", "NEGOTIATING")
                    .put("startedAt", StrictJson.nowUtc())
                    .put("protocol", protocol)
                    .put("transport", mediaPlan.sessionTransport())
                    .put("source", "PROTOCOL");
            if (mediaPlan.tcpMode() != null) sess.put("tcpMode", mediaPlan.tcpMode());
            sess.set("target", sTarget);
            sess.put("peerId", peerId);
            if (route.profileToken() != null) sess.put("profileToken", route.profileToken());
            if (route.binding() != null) sess.put("bindingId", route.binding().path("bindingId").asText());
            if (scope.lease() != null) sess.put("leaseId", scope.lease()).put("upperGeneration", scope.controllerGeneration());
            if (mediaInput.has("stream")) sess.put("stream", mediaInput.path("stream").asText());
            if (mediaInput.has("window")) sess.set("window", mediaInput.path("window").deepCopy());
            if (mediaInput.has("rate")) sess.put("rate", mediaInput.path("rate").asDouble());
            if (mediaInput.has("audio")) sess.put("audio", mediaInput.path("audio").asText());
            if ("BROADCAST".equals(mediaType)) sess.put("direction", "PEER_TO_DEVICE");
            else if ("TALK".equals(mediaType)) sess.put("direction", "DUPLEX");
            else sess.put("direction", "DEVICE_TO_PEER");

            ArrayNode stArr = sess.putArray("stages");
            ownership.begin(sessionId, scope);
            try {
                ownership.check(sessionId, authorize(sceneId, labId, "play", body));
            } catch (RuntimeException denied) {
                ownership.end(sessionId);
                throw denied;
            }
            try {
                String remoteGbId = route.binding() != null ? route.binding().path("gbId").asText(null) : null;
                if (remoteGbId == null && route.pair().registration() != null) {
                    remoteGbId = route.pair().registration().path("deviceGbId").asText(null);
                }
                var obs = mediaGw.startSession(new MediaSessionGateway.SessionContext(
                        sceneId, labId, sessionId, protocol, devId, chId, peerId, mediaPlan.wireTransport(), mediaInput, obsMs,
                        receiverObservable, remoteGbId, route.sharedCode(), scope.lease(),
                        mediaPlan.mediaEngine(), mediaPlan.tcpMode(), runtime.instanceId(), runtime.runId(),
                        route.pair().sessionGeneration()));
                ownership.check(sessionId);
                sess.put("state", obs.sessionState()).put("receiverObservation", obs.receiverObservation());
                if (obs.ssrc() != null && !obs.ssrc().isBlank()) sess.put("ssrc", obs.ssrc());
                obs.stages().forEach(st -> stArr.add(st.deepCopy()));
                if (obs.sender() != null) sess.set("sender", obs.sender().deepCopy());
                if (obs.receiver() != null) sess.set("receiver", obs.receiver().deepCopy());
                boolean autoReleased = false;
                if (obs.cleanup() != null) {
                    sess.set("cleanup", obs.cleanup().deepCopy());
                    if (Set.of("FAILED", "INTERRUPTED", "RELEASED").contains(obs.sessionState())
                            && Set.of("RELEASED", "NOT_NEEDED").contains(obs.cleanup().path("local").asText())
                            && obs.cleanup().path("remaining").isEmpty()) {
                        sess.put("endedAt", StrictJson.nowUtc());
                        autoReleased = true;
                    }
                }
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

                publishSession(l, sessionId, sess);
                ownership.check(sessionId);
                if (autoReleased) ownership.end(sessionId);

                ObjectNode actor = peerSideTarget(l.pair);
                ObjectNode recipient = deviceSideTarget(l.pair);
                List<MediaSessionGateway.WireStep> wireSteps = mediaGw.drainSessionWireSteps(sessionId);
                List<String> evIds = new ArrayList<>();
                if (!wireSteps.isEmpty()) {
                    for (MediaSessionGateway.WireStep ws : wireSteps) {
                        ObjectNode wActor = "DEVICE".equals(ws.actorSide()) ? recipient : actor;
                        ObjectNode wRecipient = "DEVICE".equals(ws.recipientSide()) ? recipient : actor;
                        String wPhase = ws.phase() != null ? ws.phase()
                                : ("RTP".equals(ws.protocol()) ? ("SENT".equals(ws.observation()) ? "SEND" : "FIRST_PACKET")
                                : ("PLAYER".equals(ws.protocol()) ? "PRESENT" : "SIGNAL"));
                        evIds.add(timeline.append(sceneId, wActor, wRecipient,
                                ws.observation(), ws.protocol(), ws.message(),
                                wPhase, handle.operationId(), labId, sessionId, sess.path("bindingId").asText(null), null, null,
                                "sess-" + sessionId, ws.rawRedacted(), ws.elapsedMs(), List.of(),
                                new TimelineService.Context(null, l.origin, route.pair().sessionGeneration(),
                                        scope.lease() == null ? 0 : scope.controllerGeneration(), scope.lease(),
                                        "LOCAL_CONTROLLER", ws.checkpoint(), ws.decoder())));
                    }
                } else {
                    evIds.add(timeline.append(sceneId, actor, recipient,
                            "LOCAL", "CONTROL", "Play " + mediaType,
                            "SIGNAL", handle.operationId(), labId, sessionId, null, null, null, "sess-" + sessionId, null));
                }

                recordAction(l, handle.operationId(), "play", actor, sTarget,
                        "SIMULATOR", paramsFromBody(body), obs.stages(),
                        List.of("分别核对信令、发送、首包、解码和呈现的可观测证据"), sessionId, evIds, null);

                String opState = obs.issue() == null ? "SUCCEEDED"
                        : "OBSERVATION_MISSING".equals(obs.issue().path("code").asText()) ? "UNCONFIRMED" : "FAILED";
                ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
                res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
                Map<String, String> named = new LinkedHashMap<>();
                named.put("sessionId", sessionId);
                named.put("labId", labId);
                named.put("initiatedBy", "LOCAL_CONTROLLER");
                named.put("mediaEngine", sess.path("mediaEngine").asText());
                if (exportFileId != null) named.put("fileId", exportFileId);
                return OperationEngine.Outcome.of(opState, "APPLIED", List.of(res), obs.stages(), obs.issue(), null, named);
            } catch (RuntimeException failure) {
                var cleanup = release(sceneId, sessionId, sess);
                if (!cleanup.done()) publishSession(l, sessionId, sess);
                String effect = cleanup.done() ? "ROLLED_BACK" : "PENDING";
                ObjectNode issue = failure instanceof V2Exception rejection ? rejection.toIssueNode()
                        : V2Exception.of(500, "APPLY_FAILED", "启动或导出协议媒体失败", "APPLY", true,
                                "核对本次请求的协商和清理记录").toIssueNode();
                if (!cleanup.done()) {
                    issue = V2Exception.of(409, "RELEASE_PENDING", "媒体请求未完成，仍需清理", "RELEASE", true,
                            "按会话标识重试停止").toIssueNode();
                }
                ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", effect);
                res.set("target", target.deepCopy());
                var ids = new LinkedHashMap<>(Map.of("labId", labId));
                if (sessions.containsKey(sessionId)) ids.put("sessionId", sessionId);
                return OperationEngine.Outcome.of("FAILED", effect, List.of(res), List.of(), issue, cleanup.cleanup(), ids);
            }
        });
    }

    private synchronized void publishSession(LabRecord lab, String id, ObjectNode session) {
        sessions.put(id, session);
        lab.sessionIds.add(id);
    }

    /** A synthetic archive sample each second in the available intervals, with no network exchange. */
    private static byte[] archiveExport(String deviceId, String channelId, String stream, List<ObjectNode> segments) {
        List<byte[]> frames = new ArrayList<>();
        long size = 0;
        for (ObjectNode segment : segments) {
            Instant end = Instant.parse(segment.at("/window/end").asText());
            for (Instant at = Instant.parse(segment.at("/window/start").asText()); at.isBefore(end); at = at.plusSeconds(1)) {
                byte[] frame = SyntheticMediaCodec.buildH264AccessUnit(deviceId + ":" + channelId + ":" + stream,
                        frames.size(), at.toEpochMilli());
                size += frame.length;
                if (size > StagedFileStore.MAX_DECODED_BYTES) throw V2Exception.tooLarge("请缩短模拟录像下载区间");
                frames.add(frame);
            }
        }
        return SyntheticMediaCodec.buildPureJavaFragmentedMp4(frames, 1);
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
            String type = body.path("action").asText();
            String stream = body.path("stream").asText("MAIN");
            List<ObjectNode> segments = physical.segments(sceneId, deviceId, channelId,
                    body.at("/window/start").asText(), body.at("/window/end").asText());
            if (segments.isEmpty()) throw V2Exception.notFound("所选区间已无可用录像");
            String fileId = null;
            if ("DOWNLOAD".equals(type)) {
                byte[] mp4 = archiveExport(deviceId, channelId, stream, segments);
                fileId = files.createExport("MP4", mp4, Duration.ofMinutes(30));
            }
            ObjectNode sess = StrictJson.obj()
                    .put("runId", runtime.runId())
                    .put("sessionId", sessionId)
                    .put("operationId", handle.operationId())
                    .put("sceneId", sceneId)
                    .put("generation", Math.max(1L, devices.getDevice(sceneId, deviceId).at("/status/generation").asLong()))
                    .put("stream", stream)
                    .put("type", type)
                    .put("state", "DOWNLOAD".equals(type) ? "RELEASED" : "ACTIVE")
                    .put("startedAt", StrictJson.nowUtc())
                    .put("cursor", segments.get(0).at("/window/start").asText())
                    .put("rate", body.path("rate").asDouble(1.0))
                    .put("source", "LOCAL")
                    .put("receiverObservation", "NOT_APPLICABLE");
            sess.set("target", target.deepCopy());
            sess.set("window", body.path("window").deepCopy());
            sess.putArray("stages").add(StrictJson.obj().put("phase", "BUSINESS").put("state", "SUCCEEDED"))
                    .add(StrictJson.obj().put("phase", "DECODE").put("state", fileId == null ? "UNCONFIRMED" : "SKIPPED"));
            if (fileId != null) {
                sess.put("fileId", fileId).put("endedAt", StrictJson.nowUtc());
                sess.set("cleanup", localRelease(false));
            }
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
            ObjectNode copy;
            synchronized (s) { copy = s.deepCopy(); }
            if (sceneId != null && !sceneId.equals(copy.path("sceneId").asText())) continue;
            JsonNode target = copy.path("target");
            String owner = "DEVICE".equals(target.path("kind").asText())
                    ? target.path("id").asText(null) : target.path("deviceId").asText(null);
            if (deviceId != null && !deviceId.equals(owner)) continue;
            if (labId != null && !labId.equals(copy.path("labId").asText())
                    && !labMatchesInboundSession(labId, copy)) continue;
            if (state != null && !state.equals(copy.path("state").asText())) continue;
            out.add(copy);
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
        synchronized (s) { return s.deepCopy(); }
    }

    private void requireReplay(String sceneId, ObjectNode session, ObjectNode command) {
        if ("EXTERNAL_INBOUND".equals(session.path("initiatedBy").asText())) {
            throw LabPairPolicy.mismatch("入站回放只能由实际控制方操作");
        }
        if (!"REPLAY".equals(session.path("type").asText())) throw LabPairPolicy.unsupported("仅回放会话支持回放控制");
        if (!Set.of("ACTIVE", "PAUSED").contains(session.path("state").asText())) {
            throw LabPairPolicy.prerequisite("回放会话未建立或已关闭");
        }
        String action = command.path("action").asText();
        boolean local = "LOCAL".equals(session.path("source").asText());
        if (!local) {
            ownership.check(session.path("sessionId").asText());
            var route = authorize(sceneId, session.path("labId").asText(), "playbackControl", command);
            ownership.check(session.path("sessionId").asText(), route);
            if (!route.channelTarget().equals(session.path("target"))
                    || route.pair().sessionGeneration() != session.path("generation").asLong()
                    || !route.pair().controller().id().equals(session.path("peerId").asText())
                    || (session.has("bindingId") && (route.binding() == null ||
                    !session.path("bindingId").equals(route.binding().path("bindingId"))))) {
                throw V2Exception.expired("会话对应的协议身份已失效");
            }
            if ("SPEED".equals(action) || "SEEK".equals(action)) {
                throw LabPairPolicy.unsupported("当前协议会话未提供定位或变速确认");
            }
        }
        if ("SEEK".equals(action)) {
            Instant seek = Instant.parse(command.path("at").asText());
            Instant start = Instant.parse(session.at("/window/start").asText());
            Instant end = Instant.parse(session.at("/window/end").asText());
            if (seek.isBefore(start) || !seek.isBefore(end)) throw LabPairPolicy.prerequisite("定位时刻超出录像窗口，已保留原游标");
            String id = session.at("/target/deviceId").asText();
            if (physical.segments(sceneId, id, session.at("/target/id").asText(), seek.toString(),
                    seek.plusMillis(1).toString()).isEmpty()) throw LabPairPolicy.prerequisite("定位时刻落在录像缺口内，已保留原游标");
        }
    }

    public ObjectNode playbackControl(OperationEngine ops, String requestId, String fingerprint,
                                      String sceneId, String sessionId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "playbackControl", List.of(target),
                () -> requireReplay(sceneId, getSession(sceneId, sessionId), body), handle -> {
            ObjectNode s = sessions.get(sessionId);
            synchronized (s) {
                requireReplay(sceneId, s, body);
                String action = body.path("action").asText();
                if (!"LOCAL".equals(s.path("source").asText())) mediaGw.controlSession(sessionId, action, body);
                switch (action) {
                    case "PAUSE" -> s.put("state", "PAUSED");
                    case "RESUME" -> s.put("state", "ACTIVE");
                    case "SPEED" -> s.put("rate", body.path("rate").asDouble());
                    case "SEEK" -> s.put("cursor", body.path("at").asText());
                    default -> throw V2Exception.invalidInput("无效回放控制动作", "/action");
                }
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("sessionId", sessionId));
        });
    }

    private record Release(boolean done, boolean changed, ObjectNode cleanup) {}

    private Release release(String sceneId, String sessionId, ObjectNode session) {
        synchronized (session) {
            if ("RELEASED".equals(session.path("state").asText())) {
                return new Release(true, false, session.get("cleanup") instanceof ObjectNode old
                        ? old.deepCopy() : localRelease(false));
            }
            InboundDialogState inbound = inboundBySession.get(sessionId);
            if (inbound != null) {
                inboundByDialog.remove(inbound.dialogKey(), inbound);
                if ("PEER".equals(inbound.managedKind())) {
                    peers.peerGateway().stopLowerInboundDialog(inbound.deviceId(), inbound.dialogKey(), inbound.deviceGeneration());
                } else {
                    devices.deviceGateway().stopInboundDialog(inbound.deviceId(), inbound.dialogKey(), inbound.deviceGeneration());
                }
                ObjectNode cleanup = session.get("cleanup") instanceof ObjectNode old
                        ? old.deepCopy() : localRelease(true);
                cleanup.put("local", "RELEASED");
                if (!cleanup.has("remaining")) cleanup.putArray("remaining");
                boolean previewsDone = true;
                try {
                    previews.releaseForSession(sceneId, sessionId);
                } catch (RuntimeException failure) {
                    previewsDone = false;
                    cleanup.put("local", "FAILED");
                }
                session.set("cleanup", cleanup.deepCopy());
                if (previewsDone) {
                    session.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                    ownership.end(sessionId);
                }
                return new Release(previewsDone, true, cleanup);
            }
            InboundRtspState inboundRtsp = inboundRtspBySession.get(sessionId);
            if (inboundRtsp != null) {
                inboundRtspByToken.remove(inboundRtsp.rtspSession(), inboundRtsp);
                devices.deviceGateway().stopInboundRtspReader(
                        inboundRtsp.deviceId(), inboundRtsp.rtspSession(), inboundRtsp.deviceGeneration());
                ObjectNode cleanup = session.get("cleanup") instanceof ObjectNode old
                        ? old.deepCopy() : localRelease(true);
                cleanup.put("local", "RELEASED");
                if (!cleanup.has("remaining")) cleanup.putArray("remaining");
                boolean previewsDone = true;
                try {
                    previews.releaseForSession(sceneId, sessionId);
                } catch (RuntimeException failure) {
                    previewsDone = false;
                    cleanup.put("local", "FAILED");
                }
                session.set("cleanup", cleanup.deepCopy());
                if (previewsDone) {
                    session.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                    ownership.end(sessionId);
                }
                return new Release(previewsDone, true, cleanup);
            }
            boolean local = "LOCAL".equals(session.path("source").asText());
            session.put("state", "STOPPING");
            ObjectNode cleanup;
            boolean mediaDone = local || mediaReleased.contains(sessionId);
            if (mediaDone) {
                cleanup = session.get("cleanup") instanceof ObjectNode old && !local
                        ? old.deepCopy().put("local", "RELEASED") : localRelease(!local);
            } else {
                try {
                    boolean external = "EXTERNAL_INBOUND".equals(session.path("initiatedBy").asText());
                    ObjectNode observed = mediaGw.stopSession(sessionId, external);
                    cleanup = observed == null ? localRelease(true) : observed.deepCopy();
                } catch (RuntimeException failure) {
                    cleanup = localRelease(true).put("local", "FAILED");
                }
                if (!cleanup.has("remaining")) cleanup.putArray("remaining");
                mediaDone = Set.of("RELEASED", "NOT_NEEDED").contains(cleanup.path("local").asText())
                        && Set.of("RESTORED", "NOT_NEEDED").contains(cleanup.path("restored").asText())
                        && !"PENDING".equals(cleanup.path("remote").asText()) && cleanup.path("remaining").isEmpty();
                if (mediaDone) mediaReleased.add(sessionId);
            }
            if (!cleanup.has("remaining")) cleanup.putArray("remaining");
            boolean previewsDone = true;
            try {
                previews.releaseForSession(sceneId, sessionId);
            } catch (RuntimeException failure) {
                previewsDone = false;
                cleanup.put("local", "FAILED");
            }
            boolean done = mediaDone && previewsDone;
            session.set("cleanup", cleanup.deepCopy());
            if (done) {
                session.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
                ownership.end(sessionId);
                mediaReleased.remove(sessionId);
            }
            return new Release(done, true, cleanup);
        }
    }

    private static ObjectNode localRelease(boolean protocol) {
        ObjectNode cleanup = StrictJson.obj().put("local", "RELEASED")
                .put("remote", protocol ? "UNCONFIRMED" : "NOT_NEEDED").put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");
        return cleanup;
    }

    public ObjectNode stopSession(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, String sessionId) {
        ObjectNode target = StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "stopSession", List.of(target), () -> {
            getSession(sceneId, sessionId);
        }, handle -> {
            ObjectNode s = sessions.get(sessionId);
            String lid = s.path("labId").asText(null);
            Release result = release(sceneId, sessionId, s);
            ObjectNode cleanup = result.cleanup();
            if (!result.done()) {
                ObjectNode issue = StrictJson.obj().put("code", "RELEASE_PENDING").put("phase", "RELEASE")
                        .put("message", "媒体资源尚未完全回收").put("retryable", true).put("next", "按同一会话 ID 重新执行停止");
                ObjectNode stage = StrictJson.obj().put("phase", "RELEASE").put("state", "FAILED");
                stage.set("issue", issue.deepCopy());
                ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "PENDING");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.of("FAILED", "PENDING", List.of(res), List.of(stage), issue,
                        cleanup, Map.of("sessionId", sessionId));
            }
            if (result.changed()) {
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

    private static OperationEngine.Outcome subscriptionFailure(ObjectNode target, String labId,
                                                                PeerProtocolGateway.SubscriptionHandle result) {
        String code = result == null || result.issueCode() == null ? "UNREACHABLE" : result.issueCode();
        String message = result == null || result.issueMessage() == null ? "对端未确认订阅操作" : result.issueMessage();
        ObjectNode issue = StrictJson.obj().put("code", code).put("message", message).put("phase", "REQUEST")
                .put("retryable", true).put("next", "核对在线状态、订阅期限和服务权限");
        ObjectNode failed = StrictJson.obj().put("state", "FAILED").put("effect", "NONE");
        failed.set("target", target.deepCopy());
        ObjectNode stage = StrictJson.obj().put("phase", "REQUEST").put("state", "FAILED");
        stage.set("issue", issue.deepCopy());
        return OperationEngine.Outcome.of("FAILED", "NONE", List.of(failed), List.of(stage), issue, null, Map.of("labId", labId));
    }

    private boolean cancelLink(SubscriptionLink link) {
        return link.gb() ? peers.peerGateway().unsubscribeGb(link.peerId(), link.deviceId(), link.subscriptionRef())
                : peers.peerGateway().unsubscribeOnvifEvents(link.peerId(), link.deviceId(), link.subscriptionRef());
    }

    private String subscriptionExpiry(PeerProtocolGateway.SubscriptionHandle response, int lease) {
        String termination = response.terminationTime();
        if (termination == null || termination.isBlank()) return StrictJson.formatUtc(clock.instant().plusSeconds(lease));
        try {
            return StrictJson.formatUtc(Instant.parse(termination));
        } catch (java.time.format.DateTimeParseException ex) {
            throw LabPairPolicy.prerequisite("对端返回无效的订阅期限");
        }
    }

    public ObjectNode subscribe(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String labId, ObjectNode body) {
        ObjectNode target = LabPairPolicy.target(sceneId, "LAB", labId);
        return ops.submit(requestId, fingerprint, "subscribe", List.of(target),
                () -> authorize(sceneId, labId, "subscribe", body), handle -> {
            LabRecord lab = requireLab(sceneId, labId);
            var route = authorize(sceneId, labId, "subscribe", body);
            var pair = route.pair();
            String device = pair.managed().id();
            String peer = pair.controller().id();
            int lease = body.path("leaseSeconds").asInt(body.path("expiresSeconds").asInt(300));
            String type = body.path("type").asText();
            String subId = "SUB" + subSeq.incrementAndGet();
            ownership.begin(subId, ProtocolOwnership.Scope.of(route));
            String leaseId = pair.registration() != null
                    ? pair.registration().path("leaseId").asText(null)
                    : (route.binding() != null ? route.binding().path("leaseId").asText(null) : null);
            PeerProtocolGateway.SubscriptionHandle response;
            try {
                ownership.check(subId, authorize(sceneId, labId, "subscribe", body));
                response = pair.gb() ? peers.peerGateway().subscribeGb(sceneId, peer, device,
                        route.channel(), route.sharedCode(), leaseId, type, lease)
                        : peers.peerGateway().subscribeOnvifEvents(sceneId, peer, device, lease);
            } catch (RuntimeException failed) {
                ownership.end(subId);
                throw failed;
            }
            if (response == null || !response.ok()) {
                ownership.end(subId);
                return subscriptionFailure(target, labId, response);
            }
            var link = new SubscriptionLink(peer, device, response.subscriptionRef(), sceneId, labId, pair.gb(),
                    pair.controller().generation(), pair.managed().generation());
            String expiresAt;
            try {
                expiresAt = subscriptionExpiry(response, lease);
                if (!Instant.parse(expiresAt).isAfter(clock.instant())) throw V2Exception.expired("订阅已过期");
                validateSubscription(subId, link);
            } catch (RuntimeException failure) {
                ownership.end(subId);
                cancelLink(link);
                throw failure;
            }
            ObjectNode sub = StrictJson.obj().put("subscriptionId", subId).put("labId", labId)
                    .put("type", type).put("expiresAt", expiresAt).put("state", "ACTIVE");
            sub.set("target", pair.managed().target().deepCopy());
            synchronized (this) {
                notificationsBySub.put(subId, new ArrayList<>());
                subscriptionLinks.put(subId, link);
                subscriptions.put(subId, sub);
                lab.subscriptionIds.add(subId);
            }
            try {
                ownership.check(subId);
            } catch (V2Exception revoked) {
                retire(subId);
                throw revoked;
            }
            String event = timeline.append(sceneId, pair.controller().target(), pair.managed().target(), "CONFIRMED",
                    link.protocol(), (pair.gb() ? "SUBSCRIBE" : "CreatePullPointSubscription") + " (" + subId + ")",
                    "REQUEST", handle.operationId(), labId, null, null, subId, null, "sub-" + subId, null, 0L,
                    List.of(StrictJson.obj().put("key", "subscriptionId").put("value", subId),
                            StrictJson.obj().put("key", "terminationTime").put("value", expiresAt)));
            recordAction(lab, handle.operationId(), "subscribe", pair.controller().target(), pair.managed().target(),
                    "SIMULATOR", paramsFromBody(body),
                    List.of(StrictJson.obj().put("phase", "REQUEST").put("state", "SUCCEEDED")),
                    List.of("通过 notifications 核对实际通知"), null, List.of(event), null);
            ObjectNode result = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            result.set("target", LabPairPolicy.target(sceneId, "SUBSCRIPTION", subId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(result), Map.of("subscriptionId", subId, "labId", labId));
        });
    }

    private void validateSubscription(String id, SubscriptionLink link) {
        ObjectNode sub = subscriptions.get(id);
        if (sub != null) {
            expireSubscription(sub);
            synchronized (sub) {
                if (!"ACTIVE".equals(sub.path("state").asText()) || subscriptionLinks.get(id) != link) {
                    throw V2Exception.expired("订阅已不再活动");
                }
            }
        }
        ownership.check(id, authorize(link.sceneId(), link.labId(), "subscriptionControl", StrictJson.obj()));
    }

    public List<ObjectNode> listSubscriptions(String sceneId, String labId, String state) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode sub : subscriptions.values()) {
            LabRecord l = labs.get(sub.path("labId").asText());
            if (l == null || !sceneId.equals(l.sceneId)) continue;
            if (labId != null && !labId.equals(sub.path("labId").asText())) continue;
            expireSubscription(sub);
            synchronized (sub) {
                if (state != null && !state.equals(sub.path("state").asText())) continue;
                out.add(sub.deepCopy());
            }
        }
        return out;
    }

    private ObjectNode requireSubscriptionInScene(String sceneId, String subId) {
        scenes.requireExists(sceneId);
        ObjectNode sub = subscriptions.get(subId);
        if (sub == null) throw V2Exception.notFound("未找到订阅: " + subId);
        LabRecord l = labs.get(sub.path("labId").asText());
        if (l == null || !sceneId.equals(l.sceneId)) throw V2Exception.notFound("场景 " + sceneId + " 中未找到订阅: " + subId);
        expireSubscription(sub);
        return sub;
    }

    public ObjectNode subscriptionControl(OperationEngine ops, String requestId, String fingerprint,
                                          String sceneId, String subId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SUBSCRIPTION").put("id", subId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "subscriptionControl", List.of(target), () -> {
            requireSubscriptionInScene(sceneId, subId);
            SubscriptionLink link = subscriptionLinks.get(subId);
            if (link == null) throw V2Exception.expired("订阅已释放");
            if ("RENEW".equals(body.path("action").asText())) validateSubscription(subId, link);
        }, handle -> {
            ObjectNode sub = requireSubscriptionInScene(sceneId, subId);
            SubscriptionLink link = subscriptionLinks.get(subId);
            if (link == null) throw V2Exception.expired("订阅已释放");
            LabRecord lab = requireLab(sceneId, link.labId());
            boolean renew = "RENEW".equals(body.path("action").asText());
            if (renew) {
                validateSubscription(subId, link);
                if (!"ACTIVE".equals(sub.path("state").asText())) throw V2Exception.expired("订阅已不再活动");
                int seconds = body.path("leaseSeconds").asInt(body.path("expiresSeconds").asInt(300));
                var response = link.gb()
                        ? peers.peerGateway().renewGb(link.peerId(), link.deviceId(), link.subscriptionRef(), seconds)
                        : peers.peerGateway().renewOnvifEvents(link.peerId(), link.deviceId(), link.subscriptionRef(), seconds);
                if (response == null || !response.ok()) return subscriptionFailure(target, lab.labId, response);
                var renewed = link.renewed(response.subscriptionRef());
                try {
                    String expiresAt = subscriptionExpiry(response, seconds);
                    if (!Instant.parse(expiresAt).isAfter(clock.instant())) throw V2Exception.expired("续订返回的期限已过");
                    validateSubscription(subId, link);
                    synchronized (sub) {
                        ownership.check(subId);
                        if (!"ACTIVE".equals(sub.path("state").asText()) || subscriptionLinks.get(subId) != link
                                || !subscriptionLinks.replace(subId, link, renewed)) {
                            throw V2Exception.expired("续订响应已过期");
                        }
                        sub.put("expiresAt", expiresAt);
                    }
                } catch (RuntimeException stale) {
                    // A successful late renewal is a second remote resource, never a new local grant.
                    if (!renewed.equals(subscriptionLinks.get(subId))) cancelLink(renewed);
                    throw stale;
                }
            } else if (!retireSubscription(subId, sub, false)) {
                return subscriptionFailure(target, lab.labId, null);
            }
            timeline.append(sceneId, peerSideTarget(lab.pair), deviceSideTarget(lab.pair), "CONFIRMED", link.protocol(),
                    (renew ? "Renew" : "Unsubscribe") + " (" + subId + ")", renew ? "REQUEST" : "RELEASE",
                    handle.operationId(), lab.labId, null, null, subId, null, "sub-" + subId, null, 0L,
                    List.of(StrictJson.obj().put("key", "subscriptionId").put("value", subId)));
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
        SubscriptionLink oh = subscriptionLinks.get(subId);
        if (oh != null && !oh.gb() && "ACTIVE".equals(sub.path("state").asText())) {
            validateSubscription(subId, oh);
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

        List<RecordedAction> combined = new ArrayList<>(l.recordedActions);
        Set<String> existingOps = new HashSet<>();
        for (RecordedAction ra : combined) {
            if (ra.operationId() != null) existingOps.add(ra.operationId());
        }
        for (InboundRecordedAction ira : inboundActions) {
            if (!sceneId.equals(ira.sceneId())) continue;
            boolean matches = "ONVIF".equals(ira.protocol())
                    ? labMatchesInboundOnvif(l, ira.deviceId(), ira.channelId())
                    : labMatchesInbound(l, ira.managedKind(), ira.deviceId(), ira.peerId(), ira.channelId(), ira.channelGbId());
            if (!matches) continue;
            if (ira.action().operationId() != null && !existingOps.add(ira.action().operationId())) continue;
            combined.add(ira.action());
        }
        combined.sort(Comparator.comparing(RecordedAction::at)
                .thenComparing(a -> a.operationId() == null ? "" : a.operationId()));

        List<RecordedAction> matched = new ArrayList<>();
        Set<String> foundIds = new HashSet<>();
        Set<String> explicitEvidenceIds = new LinkedHashSet<>();
        for (RecordedAction ra : combined) {
            if (selectedOpIds == null || (ra.operationId() != null && selectedOpIds.contains(ra.operationId()))) {
                matched.add(ra);
                if (ra.operationId() != null) foundIds.add(ra.operationId());
                if (ra.sessionId() != null && inboundBySession.containsKey(ra.sessionId())) {
                    var dlg = inboundBySession.get(ra.sessionId());
                    synchronized (dlg.evidenceIds()) {
                        explicitEvidenceIds.addAll(dlg.evidenceIds());
                    }
                } else if (ra.sessionId() != null && inboundRtspBySession.containsKey(ra.sessionId())) {
                    var rtsp = inboundRtspBySession.get(ra.sessionId());
                    synchronized (rtsp.evidenceIds()) {
                        explicitEvidenceIds.addAll(rtsp.evidenceIds());
                    }
                } else {
                    explicitEvidenceIds.addAll(ra.evidenceIds());
                }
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
                    .put("owner", ra.owner())
                    .put("at", ra.at());
            if (ra.operationId() != null) step.put("operationId", ra.operationId());
            if (ra.client() != null) step.put("client", ra.client());
            step.set("actor", ra.actor().deepCopy());
            step.set("target", ra.target().deepCopy());
            ArrayNode pArr = step.putArray("parameters");
            ra.params().forEach(p -> pArr.add(p.deepCopy()));
            ArrayNode oArr = step.putArray("observed");
            List<ObjectNode> liveObserved = ra.observed();
            List<String> liveEvIds = ra.evidenceIds();
            if (ra.sessionId() != null && (inboundBySession.containsKey(ra.sessionId())
                    || inboundRtspBySession.containsKey(ra.sessionId()))) {
                ObjectNode liveSess = sessions.get(ra.sessionId());
                if (liveSess != null) {
                    List<ObjectNode> currentStages = new ArrayList<>();
                    synchronized (liveSess) {
                        for (JsonNode st : liveSess.path("stages")) currentStages.add((ObjectNode) st.deepCopy());
                    }
                    if (!currentStages.isEmpty()) liveObserved = currentStages;
                }
                if (inboundBySession.containsKey(ra.sessionId())) {
                    var dlg = inboundBySession.get(ra.sessionId());
                    synchronized (dlg.evidenceIds()) {
                        liveEvIds = List.copyOf(dlg.evidenceIds());
                    }
                } else {
                    var rtsp = inboundRtspBySession.get(ra.sessionId());
                    synchronized (rtsp.evidenceIds()) {
                        liveEvIds = List.copyOf(rtsp.evidenceIds());
                    }
                }
            }
            liveObserved.forEach(o -> oArr.add(o.deepCopy()));
            ArrayNode sArr = step.putArray("suggestions");
            ra.suggestions().forEach(sArr::add);
            if (ra.sessionId() != null) step.put("sessionId", ra.sessionId());
            ArrayNode eArr = step.putArray("evidenceIds");
            liveEvIds.forEach(eArr::add);
            if (ra.intent() != null) step.put("intent", ra.intent());
            steps.add(step);
        }
        ArrayNode mArr = out.putArray("missingIds");
        missing.forEach(mArr::add);
        ArrayNode evArr = out.putArray("evidence");
        timeline.evidenceForOperationOrIds(sceneId, foundIds, explicitEvidenceIds).forEach(evArr::add);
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

    private static boolean isSessionActive(ObjectNode s) {
        synchronized (s) {
            String st = s.path("state").asText();
            if ("RELEASED".equals(st)) return false;
            return !(Set.of("FAILED", "INTERRUPTED").contains(st)
                    && Set.of("RELEASED", "NOT_NEEDED").contains(s.at("/cleanup/local").asText())
                    && s.at("/cleanup/remaining").isEmpty());
        }
    }

    public List<String> activeSessionIdsForScene(String sceneId) {
        List<String> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            synchronized (s) {
                if (sceneId.equals(s.path("sceneId").asText()) && isSessionActive(s)) {
                    out.add(s.path("sessionId").asText());
                }
            }
        }
        return out;
    }

    public List<String> activeSessionIdsForDevice(String deviceId) {
        List<String> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            synchronized (s) {
                if (isSessionActive(s)
                        && (deviceId.equals(s.path("target").path("deviceId").asText())
                        || deviceId.equals(s.path("target").path("id").asText()))) {
                    out.add(s.path("sessionId").asText());
                }
            }
        }
        return out;
    }

    public int countActiveStreams(String sceneId) {
        return activeSessionIdsForScene(sceneId).size();
    }

    public List<String> allActiveSessionIds() {
        List<String> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            synchronized (s) {
                if (isSessionActive(s)) out.add(s.path("sessionId").asText());
            }
        }
        return out;
    }

    public List<ObjectNode> listAllSessions(String deviceId) {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode s : sessions.values()) {
            ObjectNode copy;
            synchronized (s) { copy = s.deepCopy(); }
            JsonNode target = copy.path("target");
            String owner = "DEVICE".equals(target.path("kind").asText())
                    ? target.path("id").asText(null) : target.path("deviceId").asText(null);
            if (deviceId != null && !deviceId.equals(owner)) continue;
            out.add(copy);
        }
        return out;
    }

    /** A destructive scene operation must preserve the only cleanup path while any resource is pending. */
    public void drainScene(String sceneId) {
        stopSceneSessions(sceneId);
        for (var entry : subscriptionLinks.entrySet()) {
            if (sceneId.equals(entry.getValue().sceneId())) retire(entry.getKey());
        }
        if (ownership.outstanding(sceneId) || !activeSessionIdsForScene(sceneId).isEmpty()) {
            throw V2Exception.of(409, "RELEASE_PENDING", "协议请求或资源尚未释放", "RELEASE",
                    true, "检查会话及订阅，待释放完成后重试");
        }
    }

    public void stopSceneSessions(String sceneId) {
        for (ObjectNode s : sessions.values()) {
            String sid = null;
            synchronized (s) {
                if (sceneId.equals(s.path("sceneId").asText()) && isSessionActive(s)) {
                    sid = s.path("sessionId").asText();
                }
            }
            if (sid != null) release(sceneId, sid, s);
        }
    }

    // ==================== External Inbound SIP Operations & Sessions (P2-01, §6.2) ====================

    public void onInboundInvite(DeviceProtocolGateway.InboundInviteEvent event, OperationEngine ops) {
        if (event == null || !event.externalUpper()) return;
        if (inboundByDialog.containsKey(event.dialogKey())) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        String managedKind = "DEVICE";
        if (sceneId == null) {
            sceneId = peers.findSceneIdForPeer(event.deviceId());
            managedKind = "PEER";
        }
        if (sceneId == null) return;

        List<LabRecord> matching = matchingOpenLabs(sceneId, managedKind, event.deviceId(), event.peerId(),
                event.channelId(), event.channelGbId());
        String uniqueLabId = matching.size() == 1 ? matching.get(0).labId : null;
        String sessionId = "M" + sessSeq.incrementAndGet();
        String correlation = "inb-" + sessionId;

        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", event.peerId()).put("sceneId", sceneId);
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", event.channelId())
                .put("sceneId", sceneId).put("DEVICE".equals(managedKind) ? "deviceId" : "peerId", event.deviceId());
        List<ObjectNode> initialStages = inboundNegotiatingStages(event.signalOnly());

        Map<String, String> namedIds = new LinkedHashMap<>();
        namedIds.put("sceneId", sceneId);
        if ("DEVICE".equals(managedKind)) namedIds.put("deviceId", event.deviceId());
        namedIds.put("peerId", event.peerId());
        namedIds.put("sessionId", sessionId);
        if (uniqueLabId != null) namedIds.put("labId", uniqueLabId);

        ObjectNode op = ops.recordInboundOperation("inboundInvite", "EXTERNAL_INBOUND", "BUILTIN",
                "RUNNING", "NONE", List.of(target), initialStages, List.of(), null, null, namedIds);
        String opId = op.path("operationId").asText();
        String reqId = op.path("requestId").asText();

        ObjectNode sess = StrictJson.obj()
                .put("runId", runtime.runId())
                .put("sessionId", sessionId)
                .put("operationId", opId)
                .put("sceneId", sceneId)
                .put("generation", Math.max(1L, event.deviceGeneration()))
                .put("initiatedBy", "EXTERNAL_INBOUND")
                .put("mediaEngine", "BUILTIN")
                .put("type", event.mediaType())
                .put("state", "NEGOTIATING")
                .put("startedAt", StrictJson.nowUtc())
                .put("protocol", "GB28181")
                .put("transport", event.transport())
                .put("ssrc", String.format("%010d", event.ssrc()))
                .put("source", "PROTOCOL")
                .put("peerId", event.peerId())
                .put("bindingId", event.bindingId())
                .put("direction", inboundDirection(event.mediaType()))
                .put("receiverObservation", event.signalOnly() ? "NOT_APPLICABLE" : "UNAVAILABLE");
        if (uniqueLabId != null) sess.put("labId", uniqueLabId);
        if (event.stream() != null && !event.stream().isBlank()) sess.put("stream", event.stream());
        sess.set("target", target.deepCopy());
        ArrayNode stArr = sess.putArray("stages");
        initialStages.forEach(s -> stArr.add(s.deepCopy()));

        List<String> evIds = new ArrayList<>();
        InboundDialogState state = new InboundDialogState(
                sessionId, opId, reqId, sceneId, managedKind, event.deviceId(), event.peerId(), event.bindingId(),
                event.channelId(), event.channelGbId(), event.dialogKey(), event.deviceGeneration(),
                uniqueLabId, event.signalOnly(), event.reverse(), event.mediaType(), event.stream(), correlation, evIds);

        var scope = new ProtocolOwnership.Scope(sceneId, "GB28181", event.deviceId(), event.peerId(),
                event.channelId(), null, event.bindingId(), event.deviceGeneration(), 0L, event.channelGbId());
        ownership.begin(sessionId, scope);
        sessions.put(sessionId, sess);
        inboundByDialog.put(event.dialogKey(), state);
        inboundBySession.put(sessionId, state);

        List<ObjectNode> fields = new ArrayList<>();
        fields.add(StrictJson.obj().put("key", "channelGbId").put("value", event.channelGbId()));
        fields.add(StrictJson.obj().put("key", "mediaType").put("value", event.mediaType()));
        fields.add(StrictJson.obj().put("key", "ssrc").put("value", String.format("%010d", event.ssrc())));
        String evId = timeline.append(sceneId, actor, target, "RECEIVED", "SIP",
                (event.reverse() ? "200 OK for reverse INVITE (" : "Inbound INVITE (") + event.mediaType() + (event.stream() != null ? " " + event.stream() : "") + ")",
                "SIGNAL", opId, uniqueLabId, sessionId, event.bindingId(), null, null,
                correlation, event.rawRedacted(), 0L, fields,
                new TimelineService.Context(null, null, event.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (evIds) { evIds.add(evId); }

        List<ObjectNode> params = new ArrayList<>();
        params.add(StrictJson.obj().put("key", "/media/type").put("value", event.mediaType()).put("type", "STRING").put("location", "BODY"));
        if (event.stream() != null) {
            params.add(StrictJson.obj().put("key", "/media/stream").put("value", event.stream()).put("type", "STRING").put("location", "BODY"));
        }
        params.add(StrictJson.obj().put("key", "/transport").put("value", event.transport()).put("type", "STRING").put("location", "BODY"));

        RecordedAction recorded = new RecordedAction(opId, "inboundInvite", StrictJson.nowUtc(),
                actor.deepCopy(), target.deepCopy(), "PLATFORM", "EXTERNAL", params, initialStages,
                List.of("核对外部入站会话的本地发送统计与接收侧 UNCONFIRMED 边界"),
                sessionId, List.of(evId), null);
        inboundActions.add(new InboundRecordedAction(sceneId, "GB28181", managedKind, event.deviceId(), event.peerId(),
                event.channelId(), event.channelGbId(), recorded));

        synchronized (this) {
            if (uniqueLabId != null && labs.containsKey(uniqueLabId)) {
                labs.get(uniqueLabId).sessionIds.add(sessionId);
            }
            for (LabRecord l : matching) {
                for (String cid : l.captureIds) {
                    ObjectNode cap = captures.get(cid);
                    if (cap != null && "RECORDING".equals(cap.path("state").asText())) {
                        ArrayNode ids = (ArrayNode) cap.path("operationIds");
                        boolean exists = false;
                        for (JsonNode id : ids) if (opId.equals(id.asText())) { exists = true; break; }
                        if (!exists) {
                            ids.add(opId);
                            cap.put("operationCount", ids.size());
                        }
                    }
                }
            }
        }
    }

    public void onInboundAck(DeviceProtocolGateway.InboundAckEvent event, OperationEngine ops) {
        if (event == null || !event.externalUpper()) return;
        InboundDialogState dlg = inboundByDialog.get(event.dialogKey());
        if (dlg == null || dlg.deviceGeneration() != event.deviceGeneration()) return;
        ObjectNode sess = sessions.get(dlg.sessionId());
        if (sess == null) return;

        List<ObjectNode> stages;
        ObjectNode opIssue = null;
        String opState;
        synchronized (sess) {
            if (!"NEGOTIATING".equals(sess.path("state").asText())) return;
            sess.put("state", "ACTIVE");
            if (dlg.signalOnly()) {
                stages = inboundSignalOnlyActiveStages();
                opState = "SUCCEEDED";
            } else {
                opIssue = StrictJson.obj().put("code", "OBSERVATION_MISSING")
                        .put("message", "外部主控接收侧不可观测").put("phase", "FIRST_PACKET")
                        .put("retryable", true).put("next", "在外部平台侧独立核实首包、解码与呈现");
                stages = inboundActiveStages(false, opIssue);
                opState = "UNCONFIRMED";
                sess.set("issue", opIssue.deepCopy());
                sess.remove("receiver");
                sess.put("receiverObservation", "UNAVAILABLE");
            }
            ArrayNode stArr = sess.putArray("stages");
            stages.forEach(s -> stArr.add(s.deepCopy()));
        }

        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", dlg.peerId()).put("sceneId", dlg.sceneId());
        ObjectNode target = dlg.channelTarget();
        String evId = timeline.append(dlg.sceneId(), dlg.reverse() ? target : actor, dlg.reverse() ? actor : target,
                dlg.reverse() ? "SENT" : "RECEIVED", "SIP",
                dlg.reverse() ? "Reverse ACK -> ACTIVE" : "Inbound ACK -> ACTIVE", "SIGNAL", dlg.operationId(), dlg.uniqueLabId(), dlg.sessionId(),
                dlg.bindingId(), null, null, dlg.correlation(), event.rawRedacted(), 0L, List.of(),
                new TimelineService.Context(null, null, dlg.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (dlg.evidenceIds()) { dlg.evidenceIds().add(evId); }

        ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "APPLIED");
        res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", dlg.sessionId()).put("sceneId", dlg.sceneId()));
        ops.updateInboundOperation(dlg.operationId(), opState, "APPLIED", stages, List.of(res),
                opIssue, opIssue == null, null, Map.of());
    }

    public void onInboundAudio(DeviceProtocolGateway.InboundAudioStats stats, OperationEngine ops) {
        if (stats == null || stats.packets() <= 0 || stats.bytes() <= 0) return;
        InboundDialogState dlg = inboundByDialog.get(stats.dialogKey());
        if (dlg == null || dlg.deviceGeneration() != stats.deviceGeneration() || !dlg.deviceId().equals(stats.deviceId())
                || !("BROADCAST".equals(dlg.mediaType()) || "TALK".equals(dlg.mediaType()))) return;
        ObjectNode sess = sessions.get(dlg.sessionId());
        if (sess == null) return;
        synchronized (sess) {
            if (!"ACTIVE".equals(sess.path("state").asText())) return;
            boolean first = !sess.has("receiver");
            ObjectNode receiver = first ? sess.putObject("receiver") : (ObjectNode) sess.get("receiver");
            receiver.put("packets", stats.packets()).put("bytes", stats.bytes())
                    .put("kbps", (long) (stats.bytes() * 8.0 / Math.max(20L, stats.elapsedMs() + 20L)))
                    .put("decodedFrames", stats.packets()).put("levelDbfs", stats.levelDbfs());
            if (!first) return;
            String now = StrictJson.nowUtc();
            receiver.put("firstPacketAt", now).put("firstFrameAt", now);
            sess.put("receiverObservation", "OBSERVED");
            sess.remove("issue");
            // A simulated speaker consumes PCMA without playing it on the host.
            List<ObjectNode> stages = List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED"),
                    StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED"),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED"),
                    StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED"),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "SKIPPED"));
            ArrayNode stageList = sess.putArray("stages");
            stages.forEach(s -> stageList.add(s.deepCopy()));
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", dlg.sessionId()).put("sceneId", dlg.sceneId()));
            ops.updateInboundOperation(dlg.operationId(), "SUCCEEDED", "APPLIED", stages, List.of(res),
                    null, true, null, Map.of());
        }
        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", dlg.peerId()).put("sceneId", dlg.sceneId());
        String evId = timeline.append(dlg.sceneId(), actor, dlg.channelTarget(), "RECEIVED", "RTP",
                "PCMA/8000 decoded", "DECODE", dlg.operationId(), dlg.uniqueLabId(), dlg.sessionId(), dlg.bindingId(),
                null, null, dlg.correlation(), null, stats.elapsedMs(), List.of(
                        StrictJson.obj().put("key", "levelDbfs").put("value", String.valueOf(stats.levelDbfs()))),
                new TimelineService.Context(null, null, dlg.deviceGeneration(), 0L, null, "EXTERNAL_INBOUND", null, null));
        synchronized (dlg.evidenceIds()) { dlg.evidenceIds().add(evId); }
    }

    public void onInboundSenderProgress(DeviceProtocolGateway.InboundSenderStats stats, OperationEngine ops) {
        if (stats == null || stats.sentPackets() <= 0 || stats.sentBytes() <= 0) return;
        InboundDialogState dlg = inboundByDialog.get(stats.dialogKey());
        if (dlg == null || dlg.deviceGeneration() != stats.deviceGeneration()) return;
        ObjectNode sess = sessions.get(dlg.sessionId());
        if (sess == null) return;

        boolean firstSend;
        List<ObjectNode> stages = null;
        ObjectNode opIssue = null;
        synchronized (sess) {
            if (!"ACTIVE".equals(sess.path("state").asText())) return;
            firstSend = !sess.has("sender");
            long kbps = (long) (stats.sentBytes() * 8.0 / Math.max(1L, stats.elapsedMs()));
            sess.set("sender", StrictJson.obj()
                    .put("packets", stats.sentPackets())
                    .put("bytes", stats.sentBytes())
                    .put("kbps", kbps));
            if (sess.has("receiver")) return;
            sess.put("receiverObservation", "UNAVAILABLE");
            if (firstSend) {
                opIssue = StrictJson.obj().put("code", "OBSERVATION_MISSING")
                        .put("message", "外部主控接收侧不可观测").put("phase", "FIRST_PACKET")
                        .put("retryable", true).put("next", "在外部平台侧独立核实首包、解码与呈现");
                stages = inboundActiveStages(true, opIssue);
                ArrayNode stArr = sess.putArray("stages");
                stages.forEach(s -> stArr.add(s.deepCopy()));
                sess.set("issue", opIssue.deepCopy());
            }
        }
        if (firstSend) {
            ObjectNode target = dlg.channelTarget();
            ObjectNode peer = StrictJson.obj().put("kind", "PEER").put("id", dlg.peerId()).put("sceneId", dlg.sceneId());
            String evId = timeline.append(dlg.sceneId(), target, peer, "SENT", "RTP",
                    ("TALK".equals(dlg.mediaType()) ? "Outbound PCMA/RTP (" : "Outbound PS/RTP (") + stats.sentPackets() + " packets)", "SEND",
                    dlg.operationId(), dlg.uniqueLabId(), dlg.sessionId(), dlg.bindingId(), null, null,
                    dlg.correlation(), null, stats.elapsedMs(),
                    List.of(StrictJson.obj().put("key", "packets").put("value", String.valueOf(stats.sentPackets())),
                            StrictJson.obj().put("key", "bytes").put("value", String.valueOf(stats.sentBytes()))),
                    new TimelineService.Context(null, null, dlg.deviceGeneration(), 0L, null,
                            "EXTERNAL_INBOUND", null, null));
            synchronized (dlg.evidenceIds()) { dlg.evidenceIds().add(evId); }

            ObjectNode res = StrictJson.obj().put("state", "UNCONFIRMED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", dlg.sessionId()).put("sceneId", dlg.sceneId()));
            synchronized (sess) {
                if (!sess.has("receiver") && "ACTIVE".equals(sess.path("state").asText())) {
                    ops.updateInboundOperation(dlg.operationId(), "UNCONFIRMED", "APPLIED", stages, List.of(res),
                            opIssue, false, null, Map.of());
                }
            }
        }
    }

    public void onInboundCancel(DeviceProtocolGateway.InboundCancelEvent event, OperationEngine ops) {
        if (event == null || !event.externalUpper()) return;
        InboundDialogState dlg = inboundByDialog.remove(event.dialogKey());
        if (dlg == null || dlg.deviceGeneration() != event.deviceGeneration()) return;
        ObjectNode sess = sessions.get(dlg.sessionId());
        if (sess == null) return;

        boolean timeout = "ACK_TIMEOUT".equals(event.reason());
        ObjectNode cleanup = StrictJson.obj()
                .put("local", "RELEASED")
                .put("remote", timeout ? "UNCONFIRMED" : "CONFIRMED")
                .put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");
        ObjectNode issue = timeout
                ? StrictJson.obj().put("code", "TIMEOUT").put("message", "入站 INVITE 等待 ACK 超时，已释放预留资源")
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "核对外部上级 ACK 链路")
                : null;
        List<ObjectNode> stages = inboundCancelledStages(dlg.signalOnly(), timeout, issue);

        synchronized (sess) {
            if (!"NEGOTIATING".equals(sess.path("state").asText())) return;
            sess.put("state", timeout ? "FAILED" : "RELEASED");
            sess.put("endedAt", StrictJson.nowUtc());
            sess.set("cleanup", cleanup.deepCopy());
            ArrayNode stArr = sess.putArray("stages");
            stages.forEach(s -> stArr.add(s.deepCopy()));
            if (issue != null) sess.set("issue", issue.deepCopy());
            ownership.end(dlg.sessionId());
        }

        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", dlg.peerId()).put("sceneId", dlg.sceneId());
        ObjectNode target = dlg.channelTarget();
        String evId = timeline.append(dlg.sceneId(), actor, target, timeout ? "LOCAL" : "RECEIVED", "SIP",
                timeout ? "Inbound INVITE ACK timeout -> FAILED" : "Inbound CANCEL -> RELEASED", "RELEASE",
                dlg.operationId(), dlg.uniqueLabId(), dlg.sessionId(), dlg.bindingId(), null, null,
                dlg.correlation(), event.rawRedacted(), 0L, List.of(),
                new TimelineService.Context(null, null, dlg.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (dlg.evidenceIds()) { dlg.evidenceIds().add(evId); }

        String opState = timeout ? "FAILED" : "CANCELLED";
        ObjectNode res = StrictJson.obj().put("state", opState).put("effect", "NONE");
        res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", dlg.sessionId()).put("sceneId", dlg.sceneId()));
        ops.updateInboundOperation(dlg.operationId(), opState, "NONE", stages, List.of(res),
                issue, issue == null, cleanup, Map.of());
    }

    public void onInboundBye(DeviceProtocolGateway.InboundByeEvent event, OperationEngine ops) {
        if (event == null || !event.externalUpper()) return;
        InboundDialogState dlg = inboundByDialog.remove(event.dialogKey());
        if (dlg == null || dlg.deviceGeneration() != event.deviceGeneration()) return;
        ObjectNode sess = sessions.get(dlg.sessionId());
        if (sess == null) return;

        ObjectNode cleanup = StrictJson.obj()
                .put("local", "RELEASED")
                .put("remote", event.remoteInitiated() ? "CONFIRMED" : "UNCONFIRMED")
                .put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");

        boolean wasNegotiating;
        synchronized (sess) {
            if ("RELEASED".equals(sess.path("state").asText())) return;
            wasNegotiating = "NEGOTIATING".equals(sess.path("state").asText());
            if (event.sentPackets() > 0 && event.sentBytes() > 0) {
                long kbps = (long) (event.sentBytes() * 8.0 / Math.max(1L, event.elapsedMs()));
                sess.set("sender", StrictJson.obj()
                        .put("packets", event.sentPackets())
                        .put("bytes", event.sentBytes())
                        .put("kbps", kbps));
                for (JsonNode st : sess.path("stages")) {
                    if ("SEND".equals(st.path("phase").asText()) && "WAITING".equals(st.path("state").asText())) {
                        ((ObjectNode) st).put("state", "SUCCEEDED");
                    }
                }
            }
            try { previews.releaseForSession(dlg.sceneId(), dlg.sessionId()); } catch (RuntimeException ignored) {}
            sess.set("cleanup", cleanup.deepCopy());
            sess.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
            ownership.end(dlg.sessionId());
        }

        ObjectNode peer = StrictJson.obj().put("kind", "PEER").put("id", dlg.peerId()).put("sceneId", dlg.sceneId());
        ObjectNode target = dlg.channelTarget();
        String evId = timeline.append(dlg.sceneId(),
                event.remoteInitiated() ? peer : target,
                event.remoteInitiated() ? target : peer,
                event.remoteInitiated() ? "RECEIVED" : "LOCAL", "SIP",
                "Inbound " + event.reason() + " -> RELEASED", "RELEASE",
                dlg.operationId(), dlg.uniqueLabId(), dlg.sessionId(), dlg.bindingId(), null, null,
                dlg.correlation(), event.rawRedacted(), 0L, List.of(),
                new TimelineService.Context(null, null, dlg.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (dlg.evidenceIds()) { dlg.evidenceIds().add(evId); }

        ops.updateInboundOperation(dlg.operationId(), wasNegotiating ? "CANCELLED" : null, null,
                null, null, null, false, cleanup, Map.of());
    }

    public void onInboundMessage(DeviceProtocolGateway.InboundMessageEvent event) {
        if (event == null || !event.externalUpper()) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        String managedKind = "DEVICE";
        if (sceneId == null) {
            sceneId = peers.findSceneIdForPeer(event.deviceId());
            managedKind = "PEER";
        }
        if (sceneId == null) return;
        List<LabRecord> matching = matchingOpenLabs(sceneId, managedKind, event.deviceId(), event.peerId(),
                event.channelId(), event.targetGbId());
        String uniqueLabId = matching.size() == 1 ? matching.get(0).labId : null;
        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", event.peerId()).put("sceneId", sceneId);
        ObjectNode recipient = event.channelId() != null
                ? StrictJson.obj().put("kind", "CHANNEL").put("id", event.channelId()).put("sceneId", sceneId)
                        .put("DEVICE".equals(managedKind) ? "deviceId" : "peerId", event.deviceId())
                : StrictJson.obj().put("kind", managedKind).put("id", event.deviceId()).put("sceneId", sceneId);
        String phase = "Control".equals(event.root()) ? "APPLY" : "BUSINESS";
        List<ObjectNode> fields = new ArrayList<>();
        if (event.cmdType() != null && !event.cmdType().isBlank()) {
            fields.add(StrictJson.obj().put("key", "cmdType").put("value", event.cmdType()));
        }
        if (event.sn() != null && !event.sn().isBlank()) {
            fields.add(StrictJson.obj().put("key", "sn").put("value", event.sn()));
        }
        if (event.targetGbId() != null && !event.targetGbId().isBlank()) {
            fields.add(StrictJson.obj().put("key", "targetGbId").put("value", event.targetGbId()));
        }
        fields.add(StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(event.sipStatus())));
        String evId = timeline.append(sceneId, actor, recipient, "RECEIVED", "SIP",
                "Inbound " + event.root() + " " + event.cmdType() + " (SIP " + event.sipStatus() + ")",
                phase, null, uniqueLabId, null, event.bindingId(), null, null,
                "inb-msg-" + event.cmdType() + "-" + event.sn(), event.rawRedacted(), 0L, fields,
                new TimelineService.Context(null, null, event.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        if (event.sipStatus() >= 200 && event.sipStatus() < 300) {
            RecordedAction recorded = new RecordedAction(null,
                    "Control".equals(event.root()) ? "inboundControl" : "inboundQuery",
                    StrictJson.nowUtc(), actor.deepCopy(), recipient.deepCopy(), "PLATFORM", "EXTERNAL",
                    List.of(StrictJson.obj().put("key", "/cmdType").put("value", event.cmdType())
                            .put("type", "STRING").put("location", "BODY")),
                    List.of(StrictJson.obj().put("phase", phase).put("state", "SUCCEEDED")),
                    List.of("核对设备侧实际收到的外部平台命令与响应"), null, List.of(evId), null);
            inboundActions.add(new InboundRecordedAction(sceneId, "GB28181", managedKind, event.deviceId(), event.peerId(),
                    event.channelId(), event.targetGbId(), recorded));
        }
    }

    public void onInboundSubscribe(DeviceProtocolGateway.InboundSubscribeEvent event) {
        if (event == null || !event.externalUpper()) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        String managedKind = "DEVICE";
        if (sceneId == null) {
            sceneId = peers.findSceneIdForPeer(event.deviceId());
            managedKind = "PEER";
        }
        if (sceneId == null) return;
        List<LabRecord> matching = matchingOpenLabs(sceneId, managedKind, event.deviceId(), event.peerId(), null, null);
        String uniqueLabId = matching.size() == 1 ? matching.get(0).labId : null;
        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", event.peerId()).put("sceneId", sceneId);
        ObjectNode recipient = StrictJson.obj().put("kind", managedKind).put("id", event.deviceId()).put("sceneId", sceneId);
        List<ObjectNode> fields = List.of(
                StrictJson.obj().put("key", "event").put("value", event.eventType()),
                StrictJson.obj().put("key", "expires").put("value", String.valueOf(event.expiresSeconds())),
                StrictJson.obj().put("key", "sipStatus").put("value", String.valueOf(event.sipStatus())));
        timeline.append(sceneId, actor, recipient, "RECEIVED", "SIP",
                "Inbound SUBSCRIBE (" + event.eventType() + ") -> " + event.sipStatus(),
                "REQUEST", null, uniqueLabId, null, event.bindingId(), null, null,
                "inb-sub-" + event.callId(), event.rawRedacted(), 0L, fields,
                new TimelineService.Context(null, null, event.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
    }

    // ==================== External Inbound ONVIF SOAP & RTSP Observation (C8, §6.6) ====================

    public void onInboundOnvifSoap(DeviceProtocolGateway.InboundOnvifSoapEvent event) {
        if (event == null || event.deviceId() == null) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        if (sceneId == null) return;
        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", UNATTRIBUTED_ONVIF_ACTOR_ID).put("sceneId", sceneId);
        ObjectNode recipient = (event.channelId() != null && !event.channelId().isBlank())
                ? StrictJson.obj().put("kind", "CHANNEL").put("id", event.channelId())
                        .put("sceneId", sceneId).put("deviceId", event.deviceId())
                : StrictJson.obj().put("kind", "DEVICE").put("id", event.deviceId()).put("sceneId", sceneId);
        boolean discovery = "Discovery".equals(event.service());
        String proto = discovery ? "DISCOVERY" : "SOAP";
        String phase = switch (event.service()) {
            case "Discovery" -> "DISCOVERY";
            case "PTZ" -> "APPLY";
            case "Events" -> "CreatePullPointSubscription".equals(event.operation()) || "Renew".equals(event.operation())
                    ? "REQUEST" : ("Unsubscribe".equals(event.operation()) ? "RELEASE" : "NOTIFY");
            default -> "BUSINESS";
        };
        List<ObjectNode> fields = new ArrayList<>();
        fields.add(StrictJson.obj().put("key", "attribution").put("value", "UNATTRIBUTED"));
        fields.add(StrictJson.obj().put("key", "service").put("value", event.service()));
        fields.add(StrictJson.obj().put("key", "operation").put("value", event.operation()));
        fields.add(StrictJson.obj().put("key", "success").put("value", String.valueOf(event.success())));
        if (event.httpStatus() > 0) {
            fields.add(StrictJson.obj().put("key", "httpStatus").put("value", String.valueOf(event.httpStatus())));
        }
        String evId = timeline.append(sceneId, actor, recipient, "RECEIVED", proto,
                "Inbound ONVIF " + event.service() + "/" + event.operation()
                        + (event.httpStatus() > 0 ? " (" + event.httpStatus() + ")" : ""),
                phase, null, null, null, null, null, null,
                "inb-onvif-" + event.deviceId() + "-" + event.operation(), null, 0L, fields,
                new TimelineService.Context(null, null, Math.max(1L, event.deviceGeneration()), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        if (event.success()) {
            RecordedAction recorded = new RecordedAction(null, "inboundOnvif" + event.service(), StrictJson.nowUtc(),
                    actor.deepCopy(), recipient.deepCopy(), "PLATFORM", "EXTERNAL",
                    List.of(StrictJson.obj().put("key", "/operation").put("value", event.operation())
                            .put("type", "STRING").put("location", "BODY")),
                    List.of(StrictJson.obj().put("phase", phase).put("state", "SUCCEEDED")),
                    List.of("无可靠外部引用匹配时保持未归属入站记录，不按来源 IP 猜测客户端档案"),
                    null, List.of(evId), null);
            inboundActions.add(new InboundRecordedAction(sceneId, "ONVIF", "DEVICE", event.deviceId(), null,
                    event.channelId(), null, recorded));
        }
    }

    public void onInboundRtspEvent(DeviceProtocolGateway.InboundRtspEvent event) {
        if (event == null || event.deviceId() == null) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        if (sceneId == null) return;
        InboundRtspState existing = inboundRtspByToken.get(event.rtspSession());
        String sessionId = existing == null ? null : existing.sessionId();
        String opId = existing == null ? null : existing.operationId();
        String corr = existing != null ? existing.correlation() : "inb-rtsp-" + event.rtspSession();
        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", UNATTRIBUTED_ONVIF_ACTOR_ID).put("sceneId", sceneId);
        ObjectNode recipient = StrictJson.obj().put("kind", "CHANNEL").put("id", event.channelId())
                .put("sceneId", sceneId).put("deviceId", event.deviceId());
        String phase = switch (event.method()) {
            case "DESCRIBE", "SETUP", "PLAY", "PAUSE" -> "SIGNAL";
            case "TEARDOWN", "DISCONNECT", "LEASE_EXPIRED" -> "RELEASE";
            default -> "SIGNAL";
        };
        List<ObjectNode> fields = new ArrayList<>();
        fields.add(StrictJson.obj().put("key", "attribution").put("value", "UNATTRIBUTED"));
        fields.add(StrictJson.obj().put("key", "method").put("value", event.method()));
        fields.add(StrictJson.obj().put("key", "rtspSession").put("value", event.rtspSession()));
        if (event.role() != null && !event.role().isBlank()) {
            fields.add(StrictJson.obj().put("key", "role").put("value", event.role()));
        }
        if (event.transport() != null && !event.transport().isBlank()) {
            fields.add(StrictJson.obj().put("key", "transport").put("value", event.transport()));
        }
        if (event.rtspStatus() > 0) {
            fields.add(StrictJson.obj().put("key", "rtspStatus").put("value", String.valueOf(event.rtspStatus())));
        }
        String evId = timeline.append(sceneId, actor, recipient,
                "LEASE_EXPIRED".equals(event.method()) ? "LOCAL" : "RECEIVED", "RTSP",
                "Inbound RTSP " + event.method() + " (session=" + event.rtspSession() + ")",
                phase, opId, null, sessionId, null, null, null, corr, null, 0L, fields,
                new TimelineService.Context(null, null, Math.max(1L, event.deviceGeneration()), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        if (existing != null) {
            synchronized (existing.evidenceIds()) { existing.evidenceIds().add(evId); }
        }
    }

    public void onInboundRtspPlay(DeviceProtocolGateway.InboundRtspPlayEvent event, OperationEngine ops) {
        if (event == null || event.deviceId() == null || event.rtspSession() == null) return;
        if (inboundRtspByToken.containsKey(event.rtspSession())) return;
        String sceneId = devices.findSceneIdForDevice(event.deviceId());
        if (sceneId == null) return;

        String sessionId = "M" + sessSeq.incrementAndGet();
        String correlation = "inb-rtsp-" + sessionId;
        String mediaType = event.role() != null && event.role().startsWith("replay-") ? "REPLAY" : "LIVE";
        String stream = "sub".equals(event.role()) ? "SUB" : ("main".equals(event.role()) ? "MAIN" : null);

        ObjectNode actor = StrictJson.obj().put("kind", "PEER").put("id", UNATTRIBUTED_ONVIF_ACTOR_ID).put("sceneId", sceneId);
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", event.channelId())
                .put("sceneId", sceneId).put("deviceId", event.deviceId());
        ObjectNode opIssue = StrictJson.obj().put("code", "OBSERVATION_MISSING")
                .put("message", "外部 ONVIF 客户端接收侧不可观测").put("phase", "FIRST_PACKET")
                .put("retryable", true).put("next", "在外部客户端侧独立核实首包、解码与呈现");
        List<ObjectNode> initialStages = inboundActiveStages(false, opIssue);

        Map<String, String> namedIds = new LinkedHashMap<>();
        namedIds.put("sceneId", sceneId);
        namedIds.put("deviceId", event.deviceId());
        namedIds.put("sessionId", sessionId);

        ObjectNode res = StrictJson.obj().put("state", "UNCONFIRMED").put("effect", "APPLIED");
        res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
        ObjectNode op = ops.recordInboundOperation("inboundRtspPlay", "EXTERNAL_INBOUND", "BUILTIN",
                "UNCONFIRMED", "APPLIED", List.of(target), initialStages, List.of(res), opIssue, null, namedIds);
        String opId = op.path("operationId").asText();
        String reqId = op.path("requestId").asText();

        ObjectNode sess = StrictJson.obj()
                .put("runId", runtime.runId())
                .put("sessionId", sessionId)
                .put("operationId", opId)
                .put("sceneId", sceneId)
                .put("generation", Math.max(1L, event.deviceGeneration()))
                .put("initiatedBy", "EXTERNAL_INBOUND")
                .put("mediaEngine", "BUILTIN")
                .put("type", mediaType)
                .put("state", "ACTIVE")
                .put("startedAt", StrictJson.nowUtc())
                .put("protocol", "ONVIF")
                .put("transport", event.transport())
                .put("ssrc", String.format("%010d", event.ssrc()))
                .put("source", "PROTOCOL")
                .put("direction", "DEVICE_TO_PEER")
                .put("receiverObservation", "UNAVAILABLE");
        if (stream != null) sess.put("stream", stream);
        sess.set("target", target.deepCopy());
        sess.set("issue", opIssue.deepCopy());
        ArrayNode stArr = sess.putArray("stages");
        initialStages.forEach(s -> stArr.add(s.deepCopy()));

        List<String> evIds = new ArrayList<>();
        InboundRtspState state = new InboundRtspState(
                sessionId, opId, reqId, sceneId, event.deviceId(), event.channelId(),
                event.rtspSession(), Math.max(1L, event.deviceGeneration()), event.transport(), correlation, evIds);

        var scope = new ProtocolOwnership.Scope(sceneId, "ONVIF", event.deviceId(), UNATTRIBUTED_ONVIF_ACTOR_ID,
                event.channelId(), null, null, Math.max(1L, event.deviceGeneration()), 0L, null);
        ownership.begin(sessionId, scope);
        sessions.put(sessionId, sess);
        inboundRtspByToken.put(event.rtspSession(), state);
        inboundRtspBySession.put(sessionId, state);

        List<ObjectNode> fields = List.of(
                StrictJson.obj().put("key", "attribution").put("value", "UNATTRIBUTED"),
                StrictJson.obj().put("key", "rtspSession").put("value", event.rtspSession()),
                StrictJson.obj().put("key", "transport").put("value", event.transport()),
                StrictJson.obj().put("key", "mediaType").put("value", mediaType));
        String evId = timeline.append(sceneId, actor, target, "RECEIVED", "RTSP",
                "Inbound RTSP PLAY -> ACTIVE (" + event.transport() + ")",
                "SIGNAL", opId, null, sessionId, null, null, null, correlation, null, 0L, fields,
                new TimelineService.Context(null, null, state.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (evIds) { evIds.add(evId); }

        List<ObjectNode> params = new ArrayList<>();
        params.add(StrictJson.obj().put("key", "/media/type").put("value", mediaType).put("type", "STRING").put("location", "BODY"));
        params.add(StrictJson.obj().put("key", "/transport").put("value", event.transport()).put("type", "STRING").put("location", "BODY"));
        RecordedAction recorded = new RecordedAction(opId, "inboundRtspPlay", StrictJson.nowUtc(),
                actor.deepCopy(), target.deepCopy(), "PLATFORM", "EXTERNAL", params, initialStages,
                List.of("核对本地 RTSP 发送统计与外部客户端接收侧 UNCONFIRMED 边界"),
                sessionId, List.of(evId), null);
        inboundActions.add(new InboundRecordedAction(sceneId, "ONVIF", "DEVICE", event.deviceId(), null,
                event.channelId(), null, recorded));
    }

    public void onInboundRtspSenderProgress(DeviceProtocolGateway.InboundRtspSenderStats stats, OperationEngine ops) {
        if (stats == null || stats.sentPackets() <= 0 || stats.sentBytes() <= 0) return;
        InboundRtspState state = inboundRtspByToken.get(stats.rtspSession());
        if (state == null || state.deviceGeneration() != stats.deviceGeneration()) return;
        ObjectNode sess = sessions.get(state.sessionId());
        if (sess == null) return;

        boolean firstSend;
        List<ObjectNode> stages = null;
        ObjectNode opIssue = null;
        synchronized (sess) {
            if (!"ACTIVE".equals(sess.path("state").asText())) return;
            firstSend = !sess.has("sender");
            long kbps = (long) (stats.sentBytes() * 8.0 / Math.max(1L, stats.elapsedMs()));
            sess.set("sender", StrictJson.obj()
                    .put("packets", stats.sentPackets())
                    .put("bytes", stats.sentBytes())
                    .put("kbps", kbps));
            sess.remove("receiver");
            sess.put("receiverObservation", "UNAVAILABLE");
            if (firstSend) {
                opIssue = StrictJson.obj().put("code", "OBSERVATION_MISSING")
                        .put("message", "外部 ONVIF 客户端接收侧不可观测").put("phase", "FIRST_PACKET")
                        .put("retryable", true).put("next", "在外部客户端侧独立核实首包、解码与呈现");
                stages = inboundActiveStages(true, opIssue);
                ArrayNode stArr = sess.putArray("stages");
                stages.forEach(s -> stArr.add(s.deepCopy()));
                sess.set("issue", opIssue.deepCopy());
            }
        }
        if (firstSend) {
            ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", state.channelId())
                    .put("sceneId", state.sceneId()).put("deviceId", state.deviceId());
            ObjectNode peer = StrictJson.obj().put("kind", "PEER").put("id", UNATTRIBUTED_ONVIF_ACTOR_ID)
                    .put("sceneId", state.sceneId());
            String evId = timeline.append(state.sceneId(), target, peer, "SENT", "RTP",
                    "Outbound RTSP/RTP (" + stats.sentPackets() + " packets)", "SEND",
                    state.operationId(), null, state.sessionId(), null, null, null,
                    state.correlation(), null, stats.elapsedMs(),
                    List.of(StrictJson.obj().put("key", "attribution").put("value", "UNATTRIBUTED"),
                            StrictJson.obj().put("key", "rtspSession").put("value", state.rtspSession()),
                            StrictJson.obj().put("key", "packets").put("value", String.valueOf(stats.sentPackets())),
                            StrictJson.obj().put("key", "bytes").put("value", String.valueOf(stats.sentBytes()))),
                    new TimelineService.Context(null, null, state.deviceGeneration(), 0L, null,
                            "EXTERNAL_INBOUND", null, null));
            synchronized (state.evidenceIds()) { state.evidenceIds().add(evId); }

            ObjectNode res = StrictJson.obj().put("state", "UNCONFIRMED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SESSION").put("id", state.sessionId()).put("sceneId", state.sceneId()));
            ops.updateInboundOperation(state.operationId(), "UNCONFIRMED", "APPLIED", stages, List.of(res),
                    opIssue, false, null, Map.of());
        }
    }

    public void onInboundRtspRelease(DeviceProtocolGateway.InboundRtspReleaseEvent event, OperationEngine ops) {
        if (event == null || event.rtspSession() == null) return;
        InboundRtspState state = inboundRtspByToken.remove(event.rtspSession());
        if (state == null || state.deviceGeneration() != event.deviceGeneration()) return;
        ObjectNode sess = sessions.get(state.sessionId());
        if (sess == null) return;

        boolean remoteConfirmed = event.remoteInitiated() && "TEARDOWN".equals(event.reason());
        ObjectNode cleanup = StrictJson.obj()
                .put("local", "RELEASED")
                .put("remote", remoteConfirmed ? "CONFIRMED" : "UNCONFIRMED")
                .put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");

        synchronized (sess) {
            if ("RELEASED".equals(sess.path("state").asText())) return;
            if (event.sentPackets() > 0 && event.sentBytes() > 0) {
                long kbps = (long) (event.sentBytes() * 8.0 / Math.max(1L, event.elapsedMs()));
                sess.set("sender", StrictJson.obj()
                        .put("packets", event.sentPackets())
                        .put("bytes", event.sentBytes())
                        .put("kbps", kbps));
                for (JsonNode st : sess.path("stages")) {
                    if ("SEND".equals(st.path("phase").asText()) && "WAITING".equals(st.path("state").asText())) {
                        ((ObjectNode) st).put("state", "SUCCEEDED");
                    }
                }
            }
            try { previews.releaseForSession(state.sceneId(), state.sessionId()); } catch (RuntimeException ignored) {}
            sess.set("cleanup", cleanup.deepCopy());
            sess.put("state", "RELEASED").put("endedAt", StrictJson.nowUtc());
            ownership.end(state.sessionId());
        }

        ObjectNode peer = StrictJson.obj().put("kind", "PEER").put("id", UNATTRIBUTED_ONVIF_ACTOR_ID).put("sceneId", state.sceneId());
        ObjectNode target = StrictJson.obj().put("kind", "CHANNEL").put("id", state.channelId())
                .put("sceneId", state.sceneId()).put("deviceId", state.deviceId());
        String evId = timeline.append(state.sceneId(),
                event.remoteInitiated() ? peer : target,
                event.remoteInitiated() ? target : peer,
                event.remoteInitiated() ? "RECEIVED" : "LOCAL", "RTSP",
                "Inbound RTSP " + event.reason() + " -> RELEASED", "RELEASE",
                state.operationId(), null, state.sessionId(), null, null, null,
                state.correlation(), null, 0L,
                List.of(StrictJson.obj().put("key", "attribution").put("value", "UNATTRIBUTED"),
                        StrictJson.obj().put("key", "rtspSession").put("value", state.rtspSession()),
                        StrictJson.obj().put("key", "reason").put("value", event.reason())),
                new TimelineService.Context(null, null, state.deviceGeneration(), 0L, null,
                        "EXTERNAL_INBOUND", null, null));
        synchronized (state.evidenceIds()) { state.evidenceIds().add(evId); }

        ops.updateInboundOperation(state.operationId(), null, null, null, null, null, false, cleanup, Map.of());
    }

    private synchronized List<LabRecord> matchingOpenLabs(String sceneId, String managedKind, String deviceId, String peerId,
                                                          String channelId, String channelGbId) {
        List<LabRecord> out = new ArrayList<>();
        for (LabRecord l : labs.values()) {
            if (l.closedAt != null || !sceneId.equals(l.sceneId)) continue;
            if (labMatchesInbound(l, managedKind, deviceId, peerId, channelId, channelGbId)) out.add(l);
        }
        return out;
    }

    private static boolean labMatchesInbound(LabRecord l, String managedKind, String deviceId, String peerId,
                                             String channelId, String channelGbId) {
        if (!"GB28181".equals(l.pair.path("protocol").asText())) return false;
        JsonNode managed = LabPairPolicy.managedTarget(l.pair);
        JsonNode controller = LabPairPolicy.controllerTarget(l.pair);
        if (!managedKind.equals(managed.path("kind").asText()) || !deviceId.equals(managed.path("id").asText())) {
            return false;
        }
        if (!"PEER".equals(controller.path("kind").asText()) || !peerId.equals(controller.path("id").asText())) {
            return false;
        }
        if (l.pair.has("channelId") && channelId != null && !channelId.isBlank()) {
            String labCh = l.pair.path("channelId").asText();
            if (!labCh.equals(channelId) && (channelGbId == null || !labCh.equals(channelGbId))) return false;
        }
        return true;
    }

    private boolean labMatchesInboundOnvif(LabRecord l, String deviceId, String channelId) {
        if (!"ONVIF".equals(l.pair.path("protocol").asText())) return false;
        if (!RelationIndex.matches(l.pair, "DEVICE", deviceId)) return false;
        String ctrlId = LabPairPolicy.controllerTarget(l.pair).path("id").asText("");
        if (ctrlId.isBlank() || !isExternalPeerId(l.sceneId, ctrlId)) return false;
        if (l.pair.has("channelId") && channelId != null && !channelId.isBlank()) {
            return l.pair.path("channelId").asText().equals(channelId);
        }
        return true;
    }

    private boolean isExternalPeerId(String sceneId, String peerId) {
        if (!peers.hasPeer(sceneId, peerId)) return false;
        try {
            return "EXTERNAL".equals(peers.getPeer(sceneId, peerId).at("/active/source").asText());
        } catch (V2Exception ignored) {
            return false;
        }
    }

    private boolean labMatchesInboundSession(String labId, ObjectNode session) {
        if (!"EXTERNAL_INBOUND".equals(session.path("initiatedBy").asText())) return false;
        LabRecord l = labs.get(labId);
        if (l == null || !session.path("sceneId").asText().equals(l.sceneId)) return false;
        if ("ONVIF".equals(session.path("protocol").asText())) {
            return labMatchesInboundOnvif(l, session.at("/target/deviceId").asText(null), session.at("/target/id").asText(null));
        }
        InboundDialogState dlg = inboundBySession.get(session.path("sessionId").asText());
        if (dlg != null) {
            return labMatchesInbound(l, dlg.managedKind(), dlg.deviceId(), dlg.peerId(), dlg.channelId(), dlg.channelGbId());
        }
        String managedKind = session.path("target").has("deviceId") ? "DEVICE" : "PEER";
        String devId = session.at("/target/deviceId").asText(session.at("/target/peerId").asText(null));
        String peerId = session.path("peerId").asText(null);
        String chId = session.at("/target/id").asText(null);
        return devId != null && peerId != null && labMatchesInbound(l, managedKind, devId, peerId, chId, null);
    }

    private boolean labHasInboundSession(LabRecord l, String sessionId) {
        ObjectNode s = sessions.get(sessionId);
        if (s == null) return false;
        ObjectNode copy;
        synchronized (s) { copy = s.deepCopy(); }
        if (!"EXTERNAL_INBOUND".equals(copy.path("initiatedBy").asText())) return false;
        if (!copy.path("sceneId").asText().equals(l.sceneId)) return false;
        if ("ONVIF".equals(copy.path("protocol").asText())) {
            return labMatchesInboundOnvif(l, copy.at("/target/deviceId").asText(null), copy.at("/target/id").asText(null));
        }
        InboundDialogState dlg = inboundBySession.get(sessionId);
        if (dlg != null) {
            return labMatchesInbound(l, dlg.managedKind(), dlg.deviceId(), dlg.peerId(), dlg.channelId(), dlg.channelGbId());
        }
        String managedKind = copy.path("target").has("deviceId") ? "DEVICE" : "PEER";
        String devId = copy.at("/target/deviceId").asText(copy.at("/target/peerId").asText(null));
        String peerId = copy.path("peerId").asText(null);
        return devId != null && peerId != null
                && labMatchesInbound(l, managedKind, devId, peerId, copy.at("/target/id").asText(null), null);
    }

    private boolean matchesInboundEvent(String labId, ObjectNode ev) {
        LabRecord l = labs.get(labId);
        if (l == null || !ev.path("sceneId").asText().equals(l.sceneId)) return false;
        String sid = ev.path("sessionId").asText(null);
        if (sid != null && inboundBySession.containsKey(sid)) {
            InboundDialogState dlg = inboundBySession.get(sid);
            return labMatchesInbound(l, dlg.managedKind(), dlg.deviceId(), dlg.peerId(), dlg.channelId(), dlg.channelGbId());
        }
        if (sid != null && inboundRtspBySession.containsKey(sid)) {
            InboundRtspState rtsp = inboundRtspBySession.get(sid);
            return labMatchesInboundOnvif(l, rtsp.deviceId(), rtsp.channelId());
        }
        JsonNode actor = ev.path("actor");
        JsonNode recipient = ev.path("recipient");
        if ("PEER".equals(actor.path("kind").asText())) {
            String peerId = actor.path("id").asText(null);
            String rKind = recipient.path("kind").asText();
            if (UNATTRIBUTED_ONVIF_ACTOR_ID.equals(peerId)) {
                String dId = "CHANNEL".equals(rKind) ? recipient.path("deviceId").asText(null)
                        : ("DEVICE".equals(rKind) ? recipient.path("id").asText(null) : null);
                String cId = "CHANNEL".equals(rKind) ? recipient.path("id").asText(null) : null;
                return dId != null && labMatchesInboundOnvif(l, dId, cId);
            }
            if ("CHANNEL".equals(rKind)) {
                boolean isDev = recipient.has("deviceId");
                String mId = isDev ? recipient.path("deviceId").asText(null) : recipient.path("peerId").asText(null);
                if (mId != null && peerId != null
                        && labMatchesInbound(l, isDev ? "DEVICE" : "PEER", mId, peerId, recipient.path("id").asText(null), null)) {
                    return true;
                }
            } else if (("DEVICE".equals(rKind) || "PEER".equals(rKind))
                    && peerId != null && labMatchesInbound(l, rKind, recipient.path("id").asText(null), peerId, null, null)) {
                return true;
            }
        }
        return false;
    }

    private static String inboundDirection(String mediaType) {
        if ("BROADCAST".equals(mediaType)) return "PEER_TO_DEVICE";
        if ("TALK".equals(mediaType)) return "DUPLEX";
        return "DEVICE_TO_PEER";
    }

    private static List<ObjectNode> inboundNegotiatingStages(boolean signalOnly) {
        String media = signalOnly ? "SKIPPED" : "NOT_STARTED";
        return List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "WAITING"),
                StrictJson.obj().put("phase", "SEND").put("state", media),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", media),
                StrictJson.obj().put("phase", "DECODE").put("state", media),
                StrictJson.obj().put("phase", "PRESENT").put("state", media));
    }

    private static List<ObjectNode> inboundSignalOnlyActiveStages() {
        return List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED"),
                StrictJson.obj().put("phase", "SEND").put("state", "SKIPPED"),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SKIPPED"),
                StrictJson.obj().put("phase", "DECODE").put("state", "SKIPPED"),
                StrictJson.obj().put("phase", "PRESENT").put("state", "SKIPPED"));
    }

    private static List<ObjectNode> inboundActiveStages(boolean sentPackets, ObjectNode firstPacketIssue) {
        ObjectNode fp = StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "UNCONFIRMED");
        if (firstPacketIssue != null) fp.set("issue", firstPacketIssue.deepCopy());
        return List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED"),
                StrictJson.obj().put("phase", "SEND").put("state", sentPackets ? "SUCCEEDED" : "WAITING"),
                fp,
                StrictJson.obj().put("phase", "DECODE").put("state", "UNCONFIRMED"),
                StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED"));
    }

    private static List<ObjectNode> inboundCancelledStages(boolean signalOnly, boolean timeout, ObjectNode issue) {
        String media = signalOnly ? "SKIPPED" : "NOT_STARTED";
        ObjectNode sig = StrictJson.obj().put("phase", "SIGNAL").put("state", timeout ? "TIMEOUT" : "FAILED");
        if (issue != null) sig.set("issue", issue.deepCopy());
        return List.of(
                sig,
                StrictJson.obj().put("phase", "SEND").put("state", media),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", media),
                StrictJson.obj().put("phase", "DECODE").put("state", media),
                StrictJson.obj().put("phase", "PRESENT").put("state", media));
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
                owner, null, params, observed, suggestions, sessionId, evIds, intent));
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
        out.put("relationId", RelationIndex.identity(l.pair));
        Set<String> allSessionIds = new LinkedHashSet<>(l.sessionIds);
        for (InboundDialogState dlg : inboundBySession.values()) {
            if (l.sceneId.equals(dlg.sceneId())
                    && labMatchesInbound(l, dlg.managedKind(), dlg.deviceId(), dlg.peerId(), dlg.channelId(), dlg.channelGbId())) {
                allSessionIds.add(dlg.sessionId());
            }
        }
        for (InboundRtspState rtsp : inboundRtspBySession.values()) {
            if (l.sceneId.equals(rtsp.sceneId())
                    && labMatchesInboundOnvif(l, rtsp.deviceId(), rtsp.channelId())) {
                allSessionIds.add(rtsp.sessionId());
            }
        }
        List<String> sortedSessionIds = new ArrayList<>(allSessionIds);
        sortedSessionIds.sort(LabService::comparePrefixedId);
        ArrayNode sArr = out.putArray("sessionIds"); sortedSessionIds.forEach(sArr::add);
        out.putArray("activeFaultIds");
        ArrayNode cArr = out.putArray("captureIds"); l.captureIds.forEach(cArr::add);
        ArrayNode pArr = out.putArray("previewIds"); previews.previewIdsForLab(l.sceneId, l.labId).forEach(pArr::add);
        ArrayNode subArr = out.putArray("subscriptionIds"); l.subscriptionIds.forEach(subArr::add);
        if (l.closedAt != null) out.put("closedAt", l.closedAt);
        if (l.leaseId != null) {
            out.put("leaseId", l.leaseId).put("runId", runtime.runId()).put("upperGeneration", l.upperGeneration)
                    .put("bindingId", l.bindingId).put("origin", l.origin).put("resolvedRole", l.resolvedRole);
        }
        if (l.externalViewUrl != null) out.put("externalViewUrl", l.externalViewUrl);
        return out;
    }

    public void checkCapability(Map<String, String> filters, ObjectNode result) {
        capabilities.check(filters, result);
    }

    LabPairPolicy.Route authorize(String scene, String id, String action, JsonNode body) {
        LabRecord lab = requireLab(scene, id);
        if (lab.closedAt != null) throw V2Exception.expired("实验室已关闭，请打开新的观察视图");
        LabPairPolicy.Pair pair = policy.resolve(scene, lab.pair);
        if (lab.leaseId != null && (pair.registration() == null
                || !lab.leaseId.equals(pair.registration().path("leaseId").asText())
                || lab.upperGeneration != pair.controller().generation())) {
            throw V2Exception.expired("注册租约已失效，请重新选择目标");
        }
        if (pair.registration() != null && lab.leaseId == null) {
            throw LabPairPolicy.prerequisite("观察视图尚未绑定此租约，请重新选择目标");
        }
        var route = policy.authorize(pair, action, body);
        boolean ptz = "remotePtz".equals(action) && pair.gb();
        if ((ptz && pair.managed().device()) || ("query".equals(action) && localGbChannelQuery(pair, body.path("type").asText()))) {
            var grants = devices.grantedChannelsForPeer(scene, pair.managed().id(), pair.controller().id());
            String deviceGbId = pair.managed().active().at("/identity/gbId").asText();
            if (PeerProtocolGateway.ChannelGrant.resolve(grants, deviceGbId, route.channel(), route.sharedCode()) == null) {
                throw LabPairPolicy.prerequisite("当前绑定没有唯一的通道授权编码");
            }
        }
        if (ptz) {
            JsonNode command = body.has("command") ? body.path("command") : body;
            if (command.has("action") && !PeerProtocolGateway.supportsGbPtz(command)) {
                throw LabPairPolicy.unsupported("当前国标云台仅支持非零方向移动、停止和编号 1–255 的预置位操作");
            }
        }
        return route;
    }

    private static boolean localGbChannelQuery(LabPairPolicy.Pair pair, String type) {
        return pair.gb() && pair.managed().device() && ("RECORDINGS".equals(type) || "PRESETS".equals(type));
    }

    private boolean isExternalPair(String sceneId, ObjectNode pair) {
        for (String side : List.of("initiator", "responder")) {
            JsonNode t = pair.path(side);
            if ("PEER".equals(t.path("kind").asText())) {
                String id = t.path("id").asText();
                if (!peers.hasPeer(sceneId, id)) return true;
                try {
                    ObjectNode p = peers.getPeer(sceneId, id);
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

    private static ObjectNode peerSideTarget(ObjectNode pair) {
        return LabPairPolicy.controllerTarget(pair);
    }

    private static ObjectNode deviceSideTarget(ObjectNode pair) {
        return LabPairPolicy.managedTarget(pair);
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
        if (key == null || key.isEmpty() || Set.of("profileToken", "credentialRef", "sessionId", "passwordConfigured",
                "credentialReady").contains(key)) return false;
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
