package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.media.SourceCatalog;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/** View-exclusive media preview leases (30s TTL) serving fMP4 video and WAV/fMP4 audio over /content. */
public final class PreviewService {
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final ThreadPoolExecutor REAPER = createReaper();

    private static ThreadPoolExecutor createReaper() {
        AtomicLong threadSeq = new AtomicLong();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(2, 2, 10L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "ds2-preview-reaper-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private enum Phase {
        ACTIVE,
        RELEASING,
        RELEASE_PENDING,
        RELEASED
    }

    public record BoundSource(String viewId, String labId, String sessionId) {}

    private static final class Lease {
        final long order;
        final String previewId;
        final String sceneId;
        final String viewId;
        final String labId;
        final String sessionId;
        final String deviceId;
        final String channelId;
        final String sourceType;
        final ObjectNode sourceInput;
        final String activeState;
        final AtomicBoolean asyncReapScheduled = new AtomicBoolean();
        volatile Instant expiresAt;
        volatile Phase phase = Phase.ACTIVE;
        volatile boolean expiredRelease;

        Lease(long order, String previewId, String sceneId, String viewId, String labId, String sessionId,
              String deviceId, String channelId, String sourceType, ObjectNode sourceInput,
              String activeState, Instant expiresAt) {
            this.order = order;
            this.previewId = previewId;
            this.sceneId = sceneId;
            this.viewId = viewId;
            this.labId = labId;
            this.sessionId = sessionId;
            this.deviceId = deviceId;
            this.channelId = channelId;
            this.sourceType = sourceType;
            this.sourceInput = sourceInput;
            this.activeState = activeState;
            this.expiresAt = expiresAt;
        }
    }

    private final SceneService scenes;
    private final DeviceService devices;
    private final PreviewStreamGateway gateway;
    private final Clock clock;
    private final SourceCatalog sourceCatalog;
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private volatile BiPredicate<String, String> receiverDecodedPredicate = (sceneId, sessionId) -> false;
    private volatile SourceGuard sourceGuard = (scene, lab, view, input) -> {
        String source = input.path("source").asText();
        String sessionId = "LOCAL".equals(source) ? null : optionalText(input, "sessionId");
        return new BoundSource(view, lab, sessionId);
    };

    @FunctionalInterface
    public interface SourceGuard {
        BoundSource check(String scene, String lab, String view, ObjectNode input);
    }

    public void setSourceGuard(SourceGuard guard) {
        if (guard != null) this.sourceGuard = guard;
    }

    public PreviewService(SceneService scenes, DeviceService devices, PreviewStreamGateway gateway, Clock clock) {
        this(scenes, devices, gateway, clock, null);
    }

    public PreviewService(SceneService scenes, DeviceService devices, PreviewStreamGateway gateway,
                          Clock clock, SourceCatalog sourceCatalog) {
        this.scenes = scenes;
        this.devices = devices;
        this.gateway = gateway == null ? PreviewStreamGateway.defaultSyntheticGateway() : gateway;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.sourceCatalog = sourceCatalog;
    }

    public void setReceiverDecodedPredicate(BiPredicate<String, String> predicate) {
        if (predicate != null) this.receiverDecodedPredicate = predicate;
    }

    public void clearAll() {
        List<Lease> snapshot = new ArrayList<>(leases.values());
        for (Lease l : snapshot) {
            try {
                releaseLease(l, false);
            } catch (RuntimeException ignored) {
                // Best-effort cleanup during shutdown or restore reload.
            } finally {
                leases.remove(l.previewId, l);
            }
        }
    }

    public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId) {
        return snapshotJpeg(sceneId, deviceId, channelId, SourceCatalog.ROLE_MAIN);
    }

    public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId, String role) {
        ObjectNode ch = devices.getChannel(sceneId, deviceId, channelId);
        if (!ch.path("online").asBoolean(false)) {
            throw V2Exception.unprocessable("PRECONDITION", "通道离线，无法获取本地静态图", "请先启动设备并保持通道在线");
        }
        if (sourceCatalog != null && (sourceCatalog.hasBinding(sceneId, deviceId, channelId, role)
                || sourceCatalog.usesDefaultSnapshot(sceneId, deviceId, channelId, role))) {
            return sourceCatalog.snapshot(sceneId, deviceId, channelId, role).bytes();
        }
        return gateway.snapshotJpeg(sceneId, deviceId, channelId);
    }

    public ObjectNode openPreview(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PREVIEW").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "openPreview", List.of(target), () -> {
            scenes.requireExists(sceneId);
            String viewId = requireViewId(body);
            ObjectNode input = extractPreviewInput(body);
            validateAndBindForOpen(sceneId, optionalText(body, "labId"), viewId, input);
        }, handle -> {
            String viewId = requireViewId(body);
            String requestedLabId = optionalText(body, "labId");
            ObjectNode input = extractPreviewInput(body).deepCopy();
            BoundSource bound = validateAndBindForOpen(sceneId, requestedLabId, viewId, input);
            String sourceType = input.path("source").asText();
            String deviceId = "LOCAL".equals(sourceType) ? input.path("deviceId").asText() : null;
            String channelId = "LOCAL".equals(sourceType) ? input.path("channelId").asText() : null;
            String activeState = "RECEIVER".equals(sourceType)
                    && !receiverDecodedPredicate.test(sceneId, bound.sessionId())
                    ? "UNAVAILABLE" : "READY";
            long order = seq.incrementAndGet();
            String id = "PV" + order;
            Lease lease = new Lease(order, id, sceneId, bound.viewId(), bound.labId(), bound.sessionId(),
                    deviceId, channelId, sourceType, input, activeState, nextExpiry());
            leases.put(id, lease);
            try {
                BoundSource rechecked = validateAndBindForOpen(sceneId, bound.labId(), bound.viewId(), input);
                if (!Objects.equals(rechecked.viewId(), bound.viewId())
                        || !Objects.equals(rechecked.labId(), bound.labId())
                        || !Objects.equals(rechecked.sessionId(), bound.sessionId())) {
                    throw V2Exception.expired("预览源归属在建立期间已变更，请重新打开预览");
                }
                synchronized (lease) {
                    if (lease.phase != Phase.ACTIVE) {
                        throw V2Exception.expired("预览租约在建立期间已被释放");
                    }
                }
            } catch (RuntimeException failure) {
                boolean removedBeforeUse = false;
                synchronized (lease) {
                    if (lease.phase == Phase.ACTIVE) {
                        lease.phase = Phase.RELEASED;
                        leases.remove(id, lease);
                        removedBeforeUse = true;
                    }
                }
                if (!removedBeforeUse) {
                    try {
                        releaseLease(lease, false);
                    } catch (RuntimeException ignored) {}
                }
                throw failure;
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "PREVIEW").put("id", id).put("sceneId", sceneId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res),
                    Map.of("previewId", id, "viewId", bound.viewId()));
        });
    }

    private static ObjectNode extractPreviewInput(ObjectNode body) {
        if (body.has("source") && body.path("source").isObject()) return (ObjectNode) body.path("source");
        if (body.has("input") && body.path("input").isObject()) return (ObjectNode) body.path("input");
        throw V2Exception.invalidInput("缺少预览源配置 source", "/source");
    }

    private static String requireViewId(ObjectNode body) {
        String viewId = optionalText(body, "viewId");
        if (viewId == null) {
            throw V2Exception.invalidInput("缺少视图标识 viewId", "/viewId");
        }
        return viewId;
    }

    private static String optionalText(ObjectNode body, String field) {
        if (body == null || !body.hasNonNull(field)) return null;
        String value = body.path(field).asText("");
        return value.isBlank() ? null : value;
    }

    public ObjectNode getPreview(String sceneId, String previewId, String viewId) {
        Lease lease = requireLeaseOwnership(sceneId, previewId, viewId);
        Phase phase;
        boolean wasExpiredRelease;
        synchronized (lease) {
            phase = lease.phase;
            wasExpiredRelease = lease.expiredRelease;
        }
        if (phase == Phase.RELEASED) {
            if (wasExpiredRelease) {
                return toPreviewView(lease, "RELEASED");
            }
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (phase == Phase.RELEASE_PENDING) {
            releaseLease(lease, wasExpiredRelease);
            return toPreviewView(lease, "RELEASED");
        }
        if (phase == Phase.RELEASING) {
            releaseLease(lease, wasExpiredRelease);
            if (lease.expiredRelease) {
                return toPreviewView(lease, "RELEASED");
            }
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (isExpired(lease, clock.instant())) {
            releaseLease(lease, true);
            return toPreviewView(lease, "RELEASED");
        }
        revalidateActiveSource(lease);
        synchronized (lease) {
            phase = lease.phase;
            wasExpiredRelease = lease.expiredRelease;
        }
        if (phase == Phase.RELEASED) {
            if (wasExpiredRelease) {
                return toPreviewView(lease, "RELEASED");
            }
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (phase == Phase.RELEASE_PENDING || phase == Phase.RELEASING) {
            releaseLease(lease, wasExpiredRelease);
            if (phase == Phase.RELEASE_PENDING || lease.expiredRelease) {
                return toPreviewView(lease, "RELEASED");
            }
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (isExpired(lease, clock.instant())) {
            releaseLease(lease, true);
            return toPreviewView(lease, "RELEASED");
        }
        return toPreviewView(lease, lease.activeState);
    }

    public PreviewStreamGateway.StreamPayload readContent(String sceneId, String previewId, String viewId) {
        Lease lease = requireLeaseOwnership(sceneId, previewId, viewId);
        requireActiveLeaseForUse(lease);
        if ("UNAVAILABLE".equals(lease.activeState)) {
            throw V2Exception.unprocessable("PRECONDITION", "接收端尚无已解码画面，严禁回退本地图", "等待首帧解码成功后再试");
        }
        byte[] video = sourceCatalog == null ? null : sourceCatalog.demoPreview(sceneId, lease.sourceInput);
        PreviewStreamGateway.StreamPayload payload = video == null ? gateway.openStream(sceneId, lease.sourceInput.deepCopy())
                : new PreviewStreamGateway.StreamPayload("video/mp4", null, video);
        ensureLeaseStillValidAfterRead(lease);
        return payload;
    }

    public ObjectNode previewLease(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String previewId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PREVIEW").put("id", previewId).put("sceneId", sceneId);
        String viewId = optionalText(body, "viewId");
        String action = body.path("action").asText();
        return ops.submit(requestId, fingerprint, "previewLease", List.of(target), () -> {
            if (!"RENEW".equals(action) && !"RELEASE".equals(action)) {
                throw V2Exception.invalidInput("预览租约动作仅支持 RENEW 或 RELEASE", "/action");
            }
            Lease lease = requireLeaseOwnership(sceneId, previewId, viewId);
            if ("RENEW".equals(action)) {
                requireActiveLeaseForUse(lease);
            }
        }, handle -> {
            Lease lease = requireLeaseOwnership(sceneId, previewId, viewId);
            if ("RENEW".equals(action)) {
                renewLease(lease);
            } else {
                try {
                    releaseLease(lease, false);
                } catch (V2Exception pending) {
                    if ("RELEASE_PENDING".equals(pending.code)) {
                        ObjectNode issue = pending.toIssueNode();
                        ObjectNode stage = StrictJson.obj().put("phase", "RELEASE").put("state", "FAILED");
                        stage.set("issue", issue.deepCopy());
                        ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "PENDING");
                        res.set("target", target.deepCopy());
                        return OperationEngine.Outcome.of("FAILED", "PENDING", List.of(res), List.of(stage),
                                issue, null, Map.of("previewId", previewId));
                    }
                    throw pending;
                }
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("previewId", previewId));
        });
    }

    public List<String> previewIdsForLab(String sceneId, String labId) {
        if (sceneId == null || labId == null) return List.of();
        Instant now = clock.instant();
        List<Lease> active = new ArrayList<>();
        for (Lease l : leases.values()) {
            if (!sceneId.equals(l.sceneId) || !labId.equals(l.labId)) continue;
            if (l.phase != Phase.ACTIVE) continue;
            if (isExpired(l, now)) {
                scheduleAsyncExpiryRelease(l);
                continue;
            }
            active.add(l);
        }
        if (active.size() > 1) {
            active.sort(Comparator.comparingLong(l -> l.order));
        }
        List<String> out = new ArrayList<>(active.size());
        for (Lease l : active) out.add(l.previewId);
        return out;
    }

    public void releaseForViewAndLab(String sceneId, String viewId, String labId) {
        if (sceneId == null || viewId == null) return;
        RuntimeException firstFailure = null;
        for (Lease l : leases.values()) {
            if (sceneId.equals(l.sceneId)
                    && viewId.equals(l.viewId)
                    && (labId == null || labId.equals(l.labId))) {
                try {
                    releaseLease(l, false);
                } catch (RuntimeException failure) {
                    if (firstFailure == null) firstFailure = failure;
                }
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    /** Releases all preview leases bound to a stopped media session so stale READY leases cannot linger. */
    public void releaseForSession(String sceneId, String sessionId) {
        if (sceneId == null || sessionId == null || sessionId.isBlank()) return;
        RuntimeException firstFailure = null;
        for (Lease l : leases.values()) {
            if (sceneId.equals(l.sceneId) && sessionId.equals(l.sessionId)) {
                try {
                    releaseLease(l, false);
                } catch (RuntimeException failure) {
                    if (firstFailure == null) firstFailure = failure;
                }
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    /**
     * Idempotently releases LOCAL preview leases for the specified device (and optional channel).
     * When {@code channelId} is null or blank, releases LOCAL previews across all channels of {@code deviceId}.
     */
    public void releaseLocal(String sceneId, String deviceId, String channelId) {
        if (sceneId == null || sceneId.isBlank() || deviceId == null || deviceId.isBlank()) return;
        String targetChannel = (channelId == null || channelId.isBlank()) ? null : channelId;
        RuntimeException firstFailure = null;
        for (Lease l : leases.values()) {
            if (!sceneId.equals(l.sceneId)
                    || !"LOCAL".equals(l.sourceType)
                    || !deviceId.equals(l.deviceId)) {
                continue;
            }
            if (targetChannel != null && !targetChannel.equals(l.channelId)) {
                continue;
            }
            try {
                releaseLease(l, false);
            } catch (RuntimeException failure) {
                if (firstFailure == null) firstFailure = failure;
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    private BoundSource validateAndBindForOpen(String sceneId, String requestedLabId, String viewId, ObjectNode input) {
        BoundSource bound = sourceGuard.check(sceneId, requestedLabId, viewId, input);
        String sourceType = input.path("source").asText();
        String effectiveView = bound != null && bound.viewId() != null ? bound.viewId() : viewId;
        String effectiveLab = bound != null ? bound.labId() : requestedLabId;
        String effectiveSession = bound != null ? bound.sessionId()
                : ("LOCAL".equals(sourceType) ? null : optionalText(input, "sessionId"));
        if ("LOCAL".equals(sourceType)) {
            requireOpenLocalChannel(sceneId, input.path("deviceId").asText(), input.path("channelId").asText());
        }
        return new BoundSource(effectiveView, effectiveLab, effectiveSession);
    }

    private void requireOpenLocalChannel(String sceneId, String deviceId, String channelId) {
        ObjectNode device = devices.deviceSnapshot(sceneId, deviceId);
        for (JsonNode ch : device.at("/active/channels")) {
            if (channelId.equals(ch.path("channelId").asText())) {
                if (!ch.path("enabled").asBoolean(true)) {
                    throw V2Exception.unprocessable("PRECONDITION", "设备通道已禁用，无法打开本地预览", "请先启用目标通道");
                }
                return;
            }
        }
        throw V2Exception.notFound("设备 " + deviceId + " 中未找到通道: " + channelId);
    }

    private boolean isConfiguredLocalChannelActive(String sceneId, String deviceId, String channelId) {
        ObjectNode device;
        try {
            device = devices.deviceSnapshot(sceneId, deviceId);
        } catch (V2Exception missing) {
            if (missing.httpStatus == 404) return false;
            throw missing;
        }
        for (JsonNode ch : device.at("/active/channels")) {
            if (channelId.equals(ch.path("channelId").asText())) {
                return ch.path("enabled").asBoolean(true);
            }
        }
        return false;
    }

    private Lease requireLeaseOwnership(String sceneId, String previewId, String viewId) {
        scenes.requireExists(sceneId);
        Lease lease = leases.get(previewId);
        if (lease == null || !sceneId.equals(lease.sceneId)) {
            throw V2Exception.notFound("未找到预览租约: " + previewId);
        }
        if (viewId == null || !lease.viewId.equals(viewId)) {
            throw V2Exception.targetDenied("预览租约归属其他视图，拒绝跨视图访问");
        }
        return lease;
    }

    private void requireActiveLeaseForUse(Lease lease) {
        Phase phase = lease.phase;
        if (phase == Phase.RELEASE_PENDING) {
            throw releasePending("预览租约处于待释放状态，拒绝访问或续期");
        }
        if (phase != Phase.ACTIVE) {
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (isExpired(lease, clock.instant())) {
            releaseLease(lease, true);
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        revalidateActiveSource(lease);
        phase = lease.phase;
        if (phase == Phase.RELEASE_PENDING) {
            throw releasePending("预览租约处于待释放状态，拒绝访问或续期");
        }
        if (phase != Phase.ACTIVE) {
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        if (isExpired(lease, clock.instant())) {
            releaseLease(lease, true);
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
    }

    private void renewLease(Lease lease) {
        requireActiveLeaseForUse(lease);
        boolean expiredNow = false;
        synchronized (lease) {
            if (lease.phase == Phase.RELEASE_PENDING) {
                throw releasePending("预览租约处于待释放状态，拒绝续期");
            }
            if (lease.phase != Phase.ACTIVE) {
                throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
            }
            Instant now = clock.instant();
            if (isExpired(lease, now)) {
                expiredNow = true;
            } else {
                lease.expiresAt = nextExpiry(now);
            }
        }
        if (expiredNow) {
            releaseLease(lease, true);
            throw V2Exception.expired("预览租约已过期，请重新调用 openPreview");
        }
    }

    private void revalidateActiveSource(Lease lease) {
        try {
            validateBoundSourceStillActive(lease);
        } catch (V2Exception invalid) {
            if (invalid.httpStatus == 403) {
                throw invalid;
            }
            releaseLease(lease, false);
            throw invalid.httpStatus == 410 ? invalid : V2Exception.expired(invalid.getMessage());
        }
    }

    private void validateBoundSourceStillActive(Lease lease) {
        BoundSource bound = sourceGuard.check(lease.sceneId, lease.labId, lease.viewId, lease.sourceInput);
        if (bound != null && (!Objects.equals(bound.viewId(), lease.viewId)
                || !Objects.equals(bound.labId(), lease.labId)
                || !Objects.equals(bound.sessionId(), lease.sessionId))) {
            throw V2Exception.expired("预览源归属已变更，请重新调用 openPreview");
        }
        if ("LOCAL".equals(lease.sourceType)
                && !isConfiguredLocalChannelActive(lease.sceneId, lease.deviceId, lease.channelId)) {
            throw V2Exception.expired("本地预览对应的设备通道已移除或禁用，请重新调用 openPreview");
        }
    }

    private void ensureLeaseStillValidAfterRead(Lease lease) {
        if (lease.phase != Phase.ACTIVE) {
            throw V2Exception.expired("预览租约在读取期间已释放，丢弃迟到内容");
        }
        if (isExpired(lease, clock.instant())) {
            try {
                releaseLease(lease, true);
            } catch (RuntimeException ignored) {
                // Lease remains RELEASE_PENDING; still discard late content with 410.
            }
            throw V2Exception.expired("预览租约在读取期间已过期，丢弃迟到内容");
        }
        try {
            validateBoundSourceStillActive(lease);
        } catch (V2Exception invalid) {
            if (invalid.httpStatus == 403) throw invalid;
            try {
                releaseLease(lease, false);
            } catch (RuntimeException ignored) {
                // Lease remains RELEASE_PENDING; still discard late content with 410.
            }
            throw V2Exception.expired("预览源在读取期间已失效，丢弃迟到内容");
        }
        if (lease.phase != Phase.ACTIVE || isExpired(lease, clock.instant())) {
            throw V2Exception.expired("预览租约在读取期间已失效，丢弃迟到内容");
        }
    }

    private void scheduleAsyncExpiryRelease(Lease lease) {
        if (!lease.asyncReapScheduled.compareAndSet(false, true)) return;
        try {
            REAPER.execute(() -> {
                try {
                    if (lease.phase == Phase.ACTIVE && isExpired(lease, clock.instant())) {
                        releaseLease(lease, true);
                    }
                } catch (RuntimeException ignored) {
                    // Lease remains RELEASE_PENDING until retried via RELEASE or getPreview.
                } finally {
                    lease.asyncReapScheduled.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            lease.asyncReapScheduled.set(false);
        }
    }

    /**
     * Ensures the gateway has confirmed release of {@code lease}.
     * Guarantees {@link PreviewStreamGateway#onLeaseReleased(String)} succeeds at most once per previewId,
     * never invokes the gateway under any lock, and transitions to {@link Phase#RELEASE_PENDING} on failure.
     */
    private void releaseLease(Lease lease, boolean expired) {
        while (true) {
            synchronized (lease) {
                if (!expired) {
                    lease.expiredRelease = false;
                } else if (lease.phase == Phase.ACTIVE) {
                    lease.expiredRelease = true;
                }
                if (lease.phase == Phase.RELEASED) {
                    return;
                }
                if (lease.phase == Phase.RELEASING) {
                    try {
                        lease.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw releasePending("等待预览读取器释放确认被中断，请重试");
                    }
                    continue;
                }
                lease.phase = Phase.RELEASING;
            }
            boolean succeeded = false;
            try {
                gateway.onLeaseReleased(lease.previewId);
                succeeded = true;
            } catch (RuntimeException failure) {
                synchronized (lease) {
                    lease.phase = Phase.RELEASE_PENDING;
                    lease.notifyAll();
                }
                throw releasePending("预览读取器释放未确认，请重试释放");
            } catch (Error error) {
                synchronized (lease) {
                    lease.phase = Phase.RELEASE_PENDING;
                    lease.notifyAll();
                }
                throw error;
            }
            if (succeeded) {
                synchronized (lease) {
                    lease.phase = Phase.RELEASED;
                    lease.notifyAll();
                }
                return;
            }
        }
    }

    private Instant nextExpiry() {
        return nextExpiry(clock.instant());
    }

    private static Instant nextExpiry(Instant now) {
        return now.plus(LEASE_TTL).truncatedTo(ChronoUnit.SECONDS);
    }

    private static boolean isExpired(Lease lease, Instant now) {
        return !now.isBefore(lease.expiresAt);
    }

    private static V2Exception releasePending(String message) {
        return new V2Exception(503, "RELEASE_PENDING", message, "RELEASE", true,
                "重试 RELEASE 或重新读取预览直至网关确认释放", "PENDING", null, null, null, null, null, null);
    }

    private ObjectNode toPreviewView(Lease l, String state) {
        ObjectNode out = StrictJson.obj()
                .put("previewId", l.previewId)
                .put("viewId", l.viewId)
                .put("expiresAt", StrictJson.formatUtc(l.expiresAt))
                .put("state", state);
        out.set("source", l.sourceInput.deepCopy());
        if ("READY".equals(state)) {
            out.put("mediaPath", "/sim/v2/scenes/" + l.sceneId + "/previews/" + l.previewId + "/content?viewId=" + l.viewId);
        }
        if (l.labId != null) out.put("labId", l.labId);
        return out;
    }
}
