package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real loopback PreviewStreamGateway producing same-origin fragmented fMP4 / WAV / JPEG streams.
 * Strictly separates LOCAL source rendering (never issues protocol INVITE/RTSP) from RECEIVER decoded
 * frames (serves ONLY actual received decoded bytes of the specified sessionId, never falling back to LOCAL).
 */
public final class LoopbackPreviewStreamGateway implements PreviewStreamGateway {
    private final LoopbackProtocolRegistry registry;
    private final boolean allowFfmpeg;
    private final AtomicLong localFrameSeq = new AtomicLong();

    public LoopbackPreviewStreamGateway(LoopbackProtocolRegistry registry) {
        this(registry, true);
    }

    public LoopbackPreviewStreamGateway(LoopbackProtocolRegistry registry, boolean allowFfmpeg) {
        this.registry = Objects.requireNonNull(registry);
        this.allowFfmpeg = allowFfmpeg;
    }

    @Override
    public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId) {
        double pan = 0.0, tilt = 0.0, zoom = 1.0;
        var bridge = registry.stateBridge();
        if (bridge != null) {
            ObjectNode view = bridge.deviceView(deviceId);
            if (view != null) {
                for (JsonNode ch : view.path("status").path("channels")) {
                    if (channelId.equals(ch.path("channelId").asText()) && ch.has("ptz")) {
                        JsonNode pose = ch.path("ptz").path("pose");
                        pan = pose.path("panDeg").asDouble(0.0);
                        tilt = pose.path("tiltDeg").asDouble(0.0);
                        zoom = pose.path("zoom").asDouble(1.0);
                        break;
                    }
                }
            }
        }
        return SyntheticMediaCodec.renderJpeg(deviceId + " / " + channelId, "LOCAL " + sceneId, pan, tilt, zoom);
    }

    @Override
    public StreamPayload openStream(String sceneId, ObjectNode previewInput) {
        String source = previewInput.path("source").asText("LOCAL");
        return switch (source) {
            case "LOCAL" -> openLocalVideoStream(previewInput);
            case "RECEIVER" -> openReceiverVideoStream(previewInput);
            case "AUDIO" -> openAudioStream(previewInput);
            default -> throw V2Exception.invalidInput("不支持的预览源类型: " + source, "/source");
        };
    }

    private StreamPayload openLocalVideoStream(ObjectNode previewInput) {
        String deviceId = previewInput.path("deviceId").asText("local");
        String channelId = previewInput.path("channelId").asText("C1");
        long baseSeq = localFrameSeq.getAndAdd(8);
        long now = System.currentTimeMillis();
        java.util.List<byte[]> frames = new java.util.ArrayList<>(8);
        for (int i = 0; i < 8; i++) {
            frames.add(SyntheticMediaCodec.buildH264AccessUnit(
                    "LOCAL:" + deviceId + ":" + channelId, baseSeq + i + 1, now + i * 100L));
        }
        // Pure-Java fMP4 produces real decodable Constrained Baseline I_PCM frames without spawning ffmpeg per request.
        byte[] fmp4 = SyntheticMediaCodec.buildFragmentedMp4(frames, 10, false);
        return new StreamPayload("video/mp4", "avc1.42C01E", fmp4);
    }

    private StreamPayload openReceiverVideoStream(ObjectNode previewInput) {
        String sessionId = previewInput.path("sessionId").asText("");
        LoopbackProtocolRegistry.SessionMediaBuffer buf = registry.sessionBuffer(sessionId);
        if (buf != null && buf.lastDecodedVideo() != null) {
            java.util.List<byte[]> recent = buf.recentDecodedVideoFrames();
            if (recent.isEmpty()) recent = java.util.List.of(buf.lastDecodedVideo().annexB());
            byte[] fmp4 = SyntheticMediaCodec.buildFragmentedMp4(recent, 10, false);
            return new StreamPayload("video/mp4", "avc1.42C01E", fmp4);
        }
        LoopbackProtocolRegistry.ZlmStreamSource zlm = registry.zlmStream(sessionId);
        if (zlm != null) {
            byte[] fmp4 = ZlmFmp4Reader.readClip(zlm.liveFmp4Uri(), 6, java.time.Duration.ofSeconds(3), 2 * 1024 * 1024);
            if (fmp4 == null || fmp4.length == 0) {
                fmp4 = zlm.cachedInitialClip();
            }
            if (fmp4 != null && fmp4.length > 0) {
                return new StreamPayload("video/mp4", "avc1.42C01E", fmp4);
            }
        }
        throw V2Exception.unprocessable("PRECONDITION",
                "接收端尚无已解码画面，严禁回退本地图 (sessionId=" + sessionId + ")",
                "等待首帧解码成功后再试");
    }

    private StreamPayload openAudioStream(ObjectNode previewInput) {
        String sessionId = previewInput.path("sessionId").asText(null);
        boolean reverse = "REVERSE".equalsIgnoreCase(previewInput.path("direction").asText("FORWARD"));
        byte[] pcma = null;
        if (sessionId != null && !sessionId.isBlank()) {
            var buf = registry.sessionBuffer(sessionId);
            if (buf != null) pcma = buf.lastDecodedAudioPcma(reverse);
            if (pcma == null || pcma.length == 0) {
                throw V2Exception.unprocessable("PRECONDITION",
                        "接收端尚无已解码音频帧，禁止用合成提示音替代 (sessionId=" + sessionId + ")",
                        "确认对讲/广播会话已收到 PCMA RTP 包后再试听");
            }
        }
        if (pcma == null || pcma.length == 0) {
            pcma = SyntheticMediaCodec.encodePcmaTone(reverse ? 4000L : 0L, 1600);
        }
        byte[] pcm16 = SyntheticMediaCodec.decodePcmaToPcm16Le(pcma);
        byte[] wav = SyntheticMediaCodec.buildWavFromPcm16Le(pcm16, 8000);
        return new StreamPayload("audio/wav", null, wav);
    }

    @Override
    public void onLeaseReleased(String previewId) {
        // Stateless per-request chunk stream; no lingering reader handle to hold.
    }

    @Override
    public void close() {}
}
