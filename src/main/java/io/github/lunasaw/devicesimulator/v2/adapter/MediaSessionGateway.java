package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.List;

/** Replaceable media session observation SPI enforcing honest 5-stage SIGNAL->SEND->FIRST_PACKET->DECODE->PRESENT evidence. */
@FunctionalInterface
public interface MediaSessionGateway {
    /** Real wire exchange step captured during a protocol media session (redacted; never fabricated). */
    record WireStep(
            String actorSide,
            String recipientSide,
            String observation,
            String protocol,
            String message,
            long elapsedMs,
            String rawRedacted
    ) {}

    record Observation(
            String sessionState,
            String receiverObservation,
            List<ObjectNode> stages,
            ObjectNode sender,
            ObjectNode receiver,
            ObjectNode issue
    ) {
        public static Observation decoded(long sentPkts, long sentBytes, long recvPkts, long recvBytes, long frames) {
            String now = StrictJson.nowUtc();
            ObjectNode s = StrictJson.obj().put("packets", sentPkts).put("bytes", sentBytes).put("kbps", 1500).put("firstPacketAt", now);
            ObjectNode r = StrictJson.obj().put("packets", recvPkts).put("bytes", recvBytes).put("kbps", 1500)
                    .put("decodedFrames", frames).put("firstPacketAt", now).put("firstFrameAt", now);
            return new Observation("ACTIVE", "OBSERVED", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", 12),
                    StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", 18),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED").put("elapsedMs", 45),
                    StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED").put("elapsedMs", 90),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED")
            ), s, r, null);
        }

        public static Observation firstPacketTimeout(long sentPkts, long sentBytes, int windowMs) {
            String now = StrictJson.nowUtc();
            ObjectNode s = StrictJson.obj().put("packets", sentPkts).put("bytes", sentBytes).put("kbps", 1200).put("firstPacketAt", now);
            ObjectNode r = StrictJson.obj().put("packets", 0).put("bytes", 0).put("kbps", 0).put("decodedFrames", 0);
            ObjectNode iss = StrictJson.obj().put("code", "TIMEOUT").put("message", "观察窗口内未收到首包")
                    .put("phase", "FIRST_PACKET").put("retryable", true).put("next", "检查媒体端口、防火墙及故障开关");
            return new Observation("INTERRUPTED", "OBSERVED", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", 10),
                    StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", 20),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "TIMEOUT").put("windowMs", windowMs).set("issue", iss.deepCopy()),
                    StrictJson.obj().put("phase", "DECODE").put("state", "NOT_STARTED"),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "NOT_STARTED")
            ), s, r, iss);
        }

        public static Observation receiverUnobservable(long sentPkts, long sentBytes) {
            String now = StrictJson.nowUtc();
            ObjectNode s = StrictJson.obj().put("packets", sentPkts).put("bytes", sentBytes).put("kbps", 1200).put("firstPacketAt", now);
            return new Observation("ACTIVE", "UNAVAILABLE", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", 10),
                    StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", 20),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "UNCONFIRMED"),
                    StrictJson.obj().put("phase", "DECODE").put("state", "UNCONFIRMED"),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED")
            ), s, null, null);
        }

        public static Observation signalOnly() {
            return new Observation("ACTIVE", "NOT_APPLICABLE", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", 8),
                    StrictJson.obj().put("phase", "SEND").put("state", "SKIPPED"),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SKIPPED"),
                    StrictJson.obj().put("phase", "DECODE").put("state", "SKIPPED"),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "SKIPPED")
            ), null, null, null);
        }
    }

    record SessionContext(
            String sceneId,
            String labId,
            String sessionId,
            String protocol,
            String deviceId,
            String channelId,
            String peerId,
            String transport,
            ObjectNode mediaInput,
            int observationMs,
            boolean receiverObservable
    ) {}

    Observation observe(String sessionId, String protocol, ObjectNode mediaInput, int observationMs, boolean receiverObservable);

    default Observation startSession(SessionContext ctx) {
        return observe(ctx.sessionId(), ctx.protocol(), ctx.mediaInput(), ctx.observationMs(), ctx.receiverObservable());
    }

    default ObjectNode stopSession(String sessionId, boolean external) {
        return null;
    }

    default void controlSession(String sessionId, String action, ObjectNode body) {}

    record ReverseCounters(ObjectNode reverseSender, ObjectNode reverseReceiver) {}

    /** Drains real wire signaling/media summary steps captured for a session (empty for mock/unobserved adapters). */
    default List<WireStep> drainSessionWireSteps(String sessionId) {
        return List.of();
    }

    /** Returns real reverse audio counters and measured dBFS for duplex sessions (null if unmeasured). */
    default ReverseCounters reverseCounters(String sessionId) {
        return null;
    }

    /** Muxes real received video frames for a DOWNLOAD session into a playable MP4 (null if no frames received). */
    default byte[] exportSessionRecordingMp4(String sessionId) {
        return null;
    }

    default void close() {}

    static MediaSessionGateway defaultLocalGateway() {
        return (sessionId, protocol, mediaInput, observationMs, receiverObservable) -> {
            if (mediaInput != null && ("SIGNAL_ONLY".equals(mediaInput.path("mode").asText())
                    || "SIGNAL_ONLY".equals(mediaInput.path("type").asText()))) {
                return Observation.signalOnly();
            }
            if (!receiverObservable) return Observation.receiverUnobservable(16, 22400);
            return Observation.decoded(25, 35000, 25, 35000, 12);
        };
    }
}
