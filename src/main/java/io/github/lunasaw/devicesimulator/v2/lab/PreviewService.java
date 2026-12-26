package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/** View-exclusive media preview leases (30s TTL) serving fMP4 video and WAV/fMP4 audio over /content. */
public final class PreviewService {
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);

    private static final class Lease {
        final String previewId;
        final String sceneId;
        final String viewId;
        final String labId;
        final ObjectNode sourceInput;
        Instant expiresAt;
        String state;

        Lease(String previewId, String sceneId, String viewId, String labId, ObjectNode sourceInput, Instant expiresAt) {
            this.previewId = previewId;
            this.sceneId = sceneId;
            this.viewId = viewId;
            this.labId = labId;
            this.sourceInput = sourceInput;
            this.expiresAt = expiresAt;
            this.state = "READY";
        }
    }

    private final SceneService scenes;
    private final DeviceService devices;
    private final PreviewStreamGateway gateway;
    private final Clock clock;
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private volatile BiPredicate<String, String> receiverDecodedPredicate = (sceneId, sessionId) -> false;
    private volatile SourceGuard sourceGuard = (scene, lab, view, input) -> {};

    @FunctionalInterface
    public interface SourceGuard {
        void check(String scene, String lab, String view, ObjectNode input);
    }

    public void setSourceGuard(SourceGuard guard) {
        this.sourceGuard = guard;
    }

    public PreviewService(SceneService scenes, DeviceService devices, PreviewStreamGateway gateway, Clock clock) {
        this.scenes = scenes;
        this.devices = devices;
        this.gateway = gateway == null ? PreviewStreamGateway.defaultSyntheticGateway() : gateway;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public void setReceiverDecodedPredicate(BiPredicate<String, String> predicate) {
        if (predicate != null) this.receiverDecodedPredicate = predicate;
    }

    public void clearAll() {
        for (String id : leases.keySet()) gateway.onLeaseReleased(id);
        leases.clear();
    }

    public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId) {
        ObjectNode ch = devices.getChannel(sceneId, deviceId, channelId);
        if (!ch.path("online").asBoolean(false)) {
            throw V2Exception.unprocessable("PRECONDITION", "通道离线，无法获取本地静态图", "请先启动设备并保持通道在线");
        }
        return gateway.snapshotJpeg(sceneId, deviceId, channelId);
    }

    public ObjectNode openPreview(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PREVIEW").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "openPreview", List.of(target), () -> {
            scenes.requireExists(sceneId);
            ObjectNode input = extractPreviewInput(body);
            sourceGuard.check(sceneId, body.path("labId").asText(null), body.path("viewId").asText(), input);
            if ("LOCAL".equals(input.path("source").asText())) {
                devices.getChannel(sceneId, input.path("deviceId").asText(), input.path("channelId").asText());
            }
        }, handle -> {
            String id = "PV" + seq.incrementAndGet();
            String viewId = body.path("viewId").asText();
            String labId = body.has("labId") ? body.path("labId").asText() : null;
            ObjectNode input = extractPreviewInput(body).deepCopy();
            Lease lease = new Lease(id, sceneId, viewId, labId, input, clock.instant().plus(LEASE_TTL));
            if ("RECEIVER".equals(input.path("source").asText())
                    && !receiverDecodedPredicate.test(sceneId, input.path("sessionId").asText())) {
                lease.state = "UNAVAILABLE";
            }
            leases.put(id, lease);
            try {
                sourceGuard.check(sceneId, labId, viewId, input);
            } catch (RuntimeException failure) {
                leases.remove(id, lease);
                throw failure;
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "PREVIEW").put("id", id).put("sceneId", sceneId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("previewId", id, "viewId", viewId));
        });
    }

    private static ObjectNode extractPreviewInput(ObjectNode body) {
        if (body.has("source") && body.path("source").isObject()) return (ObjectNode) body.path("source");
        if (body.has("input") && body.path("input").isObject()) return (ObjectNode) body.path("input");
        throw V2Exception.invalidInput("缺少预览源配置 source", "/source");
    }

    public ObjectNode getPreview(String sceneId, String previewId, String viewId) {
        Lease lease = requireValidLease(sceneId, previewId, viewId, false);
        return toPreviewView(lease);
    }

    public PreviewStreamGateway.StreamPayload readContent(String sceneId, String previewId, String viewId) {
        Lease lease = requireValidLease(sceneId, previewId, viewId, true);
        if ("UNAVAILABLE".equals(lease.state)) {
            throw V2Exception.unprocessable("PRECONDITION", "接收端尚无已解码画面，严禁回退本地图", "等待首帧解码成功后再试");
        }
        return gateway.openStream(sceneId, lease.sourceInput);
    }

    public ObjectNode previewLease(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String previewId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "PREVIEW").put("id", previewId).put("sceneId", sceneId);
        String viewId = body.path("viewId").asText();
        String action = body.path("action").asText();
        return ops.submit(requestId, fingerprint, "previewLease", List.of(target), () -> {
            if ("RENEW".equals(action)) {
                requireValidLease(sceneId, previewId, viewId, true);
            } else {
                // Idempotent RELEASE: verify ownership without failing 410 if stopSession already released the lease.
                requireLeaseOwnership(sceneId, previewId, viewId);
            }
        }, handle -> {
            Lease lease = leases.get(previewId);
            if ("RENEW".equals(action)) {
                lease.expiresAt = clock.instant().plus(LEASE_TTL);
            } else if (!"RELEASED".equals(lease.state)) {
                lease.state = "RELEASED";
                gateway.onLeaseReleased(previewId);
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("previewId", previewId));
        });
    }

    public List<String> previewIdsForLab(String sceneId, String labId) {
        List<String> out = new ArrayList<>();
        for (Lease l : leases.values()) {
            if (sceneId.equals(l.sceneId) && labId.equals(l.labId) && !"RELEASED".equals(l.state)) {
                out.add(l.previewId);
            }
        }
        return out;
    }

    public void releaseForViewAndLab(String sceneId, String viewId, String labId) {
        for (Lease l : leases.values()) {
            if (sceneId.equals(l.sceneId) && viewId.equals(l.viewId) && (labId == null || labId.equals(l.labId))) {
                l.state = "RELEASED";
                gateway.onLeaseReleased(l.previewId);
            }
        }
    }

    /** Releases all preview leases bound to a stopped media session so stale READY leases cannot linger. */
    public void releaseForSession(String sceneId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        for (Lease l : leases.values()) {
            if (sceneId.equals(l.sceneId)
                    && sessionId.equals(l.sourceInput.path("sessionId").asText())
                    && !"RELEASED".equals(l.state)) {
                l.state = "RELEASED";
                gateway.onLeaseReleased(l.previewId);
            }
        }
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

    private Lease requireValidLease(String sceneId, String previewId, String viewId, boolean enforceExpiry) {
        Lease lease = requireLeaseOwnership(sceneId, previewId, viewId);
        if ("RELEASED".equals(lease.state) || (enforceExpiry && clock.instant().isAfter(lease.expiresAt))) {
            lease.state = "RELEASED";
            gateway.onLeaseReleased(previewId);
            throw V2Exception.expired("预览租约已过期或已释放，请重新调用 openPreview");
        }
        sourceGuard.check(sceneId, lease.labId, viewId, lease.sourceInput);
        return lease;
    }

    private ObjectNode toPreviewView(Lease l) {
        String state = clock.instant().isAfter(l.expiresAt) ? "RELEASED" : l.state;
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
