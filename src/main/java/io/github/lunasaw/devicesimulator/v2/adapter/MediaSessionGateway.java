package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.util.List;

/** Replaceable media session observation SPI enforcing honest 5-stage SIGNAL->SEND->FIRST_PACKET->DECODE->PRESENT evidence. */
@FunctionalInterface
public interface MediaSessionGateway {
    /** Optional receiver-side decoder observer. Only explicit decoder output may confirm or fail DECODE. */
    @FunctionalInterface
    interface DecoderObserver {
        record DecodeResult(boolean ok, long decodedFrames, String decoderName, String errorMessage) {
            public static DecodeResult decoded(long frames, String decoderName) {
                if (frames <= 0) throw new IllegalArgumentException("decodedFrames must be positive");
                String name = (decoderName == null || decoderName.isBlank()) ? "decoder" : decoderName.strip();
                return new DecodeResult(true, frames, name, null);
            }

            public static DecodeResult failed(String decoderName, String errorMessage) {
                String name = (decoderName == null || decoderName.isBlank()) ? "decoder" : decoderName.strip();
                String msg = (errorMessage == null || errorMessage.isBlank()) ? "解码器报错：视频帧损坏" : errorMessage.strip();
                return new DecodeResult(false, 0, name, msg);
            }
        }

        DecodeResult decode(String sessionId, String channelId, byte[] accessUnit);

        /**
         * Returns {@code true} when this decoder inspects real media payload bytes rather than acting as a
         * test double. Used by ZLM sessions to fetch a finite fMP4 clip only when a real decoder is attached.
         */
        default boolean requiresMediaBytes() {
            return false;
        }
    }

    /** Optional receiver-side player presentation observer. Only explicit player output confirms PRESENT. */
    @FunctionalInterface
    interface PlayerObserver {
        record PresentResult(boolean presented, String playerName, String presentedAt) {
            public static PresentResult presented(String playerName, String presentedAt) {
                String name = (playerName == null || playerName.isBlank()) ? "player" : playerName.strip();
                return new PresentResult(true, name, presentedAt);
            }

            public static PresentResult unconfirmed() {
                return new PresentResult(false, null, null);
            }
        }

        PresentResult observePresentation(String sessionId, String channelId, long decodedFrames);
    }

    /** Real wire exchange step captured during a protocol media session (redacted; never fabricated). */
    record WireStep(
            String actorSide,
            String recipientSide,
            String observation,
            String protocol,
            String message,
            long elapsedMs,
            String rawRedacted,
            String checkpoint,
            String decoder,
            String phase
    ) {
        public WireStep(String actorSide, String recipientSide, String observation, String protocol,
                        String message, long elapsedMs, String rawRedacted) {
            this(actorSide, recipientSide, observation, protocol, message, elapsedMs, rawRedacted, null, null, null);
        }

        public WireStep(String actorSide, String recipientSide, String observation, String protocol,
                        String message, long elapsedMs, String rawRedacted, String checkpoint) {
            this(actorSide, recipientSide, observation, protocol, message, elapsedMs, rawRedacted, checkpoint, null, null);
        }
    }

    record Observation(
            String sessionState,
            String receiverObservation,
            List<ObjectNode> stages,
            ObjectNode sender,
            ObjectNode receiver,
            ObjectNode issue,
            ObjectNode cleanup,
            String ssrc
    ) {
        public Observation(String sessionState, String receiverObservation, List<ObjectNode> stages,
                           ObjectNode sender, ObjectNode receiver, ObjectNode issue) {
            this(sessionState, receiverObservation, stages, sender, receiver, issue, null, null);
        }

        public Observation withCleanup(ObjectNode cleanup) {
            return new Observation(sessionState, receiverObservation, stages, sender, receiver, issue, cleanup, ssrc);
        }

        public Observation withSsrc(String ssrc) {
            return new Observation(sessionState, receiverObservation, stages, sender, receiver, issue, cleanup, ssrc);
        }
        /** Compatibility helper for injected one-second samples. Only a decoder may supply frames. */
        public static Observation decoded(long sentPkts, long sentBytes, long recvPkts, long recvBytes, long frames) {
            return decoded(sentPkts, sentBytes, recvPkts, recvBytes, frames, 1000);
        }

        public static Observation decoded(long sentPkts, long sentBytes, long recvPkts, long recvBytes,
                                          long frames, int sampleMs) {
            ObjectNode sender = senderCounters(sentPkts, sentBytes, sampleMs);
            if (recvPkts <= 0 || recvBytes <= 0) return missingReceiver(sender);
            ObjectNode receiver = counters(recvPkts, recvBytes, sampleMs);
            if (frames > 0) receiver.put("decodedFrames", frames);
            return received(sender, receiver);
        }

        /** Explicit observation of the full requested window. An unknown sender is omitted. */
        public static Observation firstPacketTimeout(long sentPkts, long sentBytes, int windowMs) {
            ObjectNode sender = senderCounters(sentPkts, sentBytes, windowMs);
            ObjectNode issue = issue("TIMEOUT", "观察窗口内未收到首包", "FIRST_PACKET", true,
                    "检查媒体端口、防火墙及故障开关");
            return new Observation("INTERRUPTED", "OBSERVED", List.of(
                    stage("SIGNAL", "SUCCEEDED"), sendStage(sender),
                    stage("FIRST_PACKET", "TIMEOUT").put("windowMs", windowMs).set("issue", issue.deepCopy()),
                    stage("DECODE", "NOT_STARTED"), stage("PRESENT", "NOT_STARTED")
            ), sender, counters(0, 0, windowMs), issue);
        }

        /** Compatibility helper for an explicitly supplied one-second sender sample. */
        public static Observation receiverUnobservable(long sentPkts, long sentBytes) {
            return receiverUnobservable(sentPkts, sentBytes, 1000);
        }

        public static Observation receiverUnobservable(long sentPkts, long sentBytes, int sampleMs) {
            return missingReceiver(senderCounters(sentPkts, sentBytes, sampleMs));
        }

        /** Requires a completed signalling exchange. No media lease is applicable. */
        public static Observation signalOnly() {
            return signalResult("ACTIVE", "SUCCEEDED", true, null);
        }

        static Observation unobserved(boolean signalOnly) {
            return signalResult("INTERRUPTED", "UNCONFIRMED", signalOnly,
                    issue("OBSERVATION_MISSING", "当前网关没有信令或媒体观测", "SIGNAL", false,
                            "使用可观测的协议网关或显式提供测量结果"));
        }

        static Observation signalFailed(String code, String message, boolean signalOnly) {
            boolean timeout = "TIMEOUT".equals(code);
            return signalResult("FAILED", timeout ? "TIMEOUT" : "FAILED", signalOnly,
                    issue(code, message, "SIGNAL", timeout || "UNREACHABLE".equals(code),
                            "核对设备在线状态、授权及协议能力"));
        }

        private static Observation signalResult(String sessionState, String state, boolean signalOnly, ObjectNode issue) {
            String media = signalOnly ? "SKIPPED" : "UNCONFIRMED".equals(state) ? "UNCONFIRMED" : "NOT_STARTED";
            ObjectNode signal = stage("SIGNAL", state);
            if (issue != null) signal.set("issue", issue.deepCopy());
            return new Observation(sessionState, signalOnly ? "NOT_APPLICABLE" : "UNAVAILABLE", List.of(
                    signal, stage("SEND", media), stage("FIRST_PACKET", media),
                    stage("DECODE", media), stage("PRESENT", media)
            ), null, null, issue);
        }

        private static Observation missingReceiver(ObjectNode sender) {
            ObjectNode issue = issue("OBSERVATION_MISSING", "缺少完整的接收端观测", "FIRST_PACKET", true,
                    "核对接收端与观测窗口");
            return new Observation("ACTIVE", "UNAVAILABLE", List.of(
                    stage("SIGNAL", "SUCCEEDED"), sendStage(sender),
                    stage("FIRST_PACKET", "UNCONFIRMED").set("issue", issue.deepCopy()),
                    stage("DECODE", "UNCONFIRMED"), stage("PRESENT", "UNCONFIRMED")
            ), sender, null, issue);
        }

        private static Observation received(ObjectNode sender, ObjectNode receiver) {
            boolean decoded = receiver.path("decodedFrames").asLong() > 0;
            ObjectNode issue = decoded ? null : issue("OBSERVATION_MISSING", "接收端未提供解码输出", "DECODE", false,
                    "核对接收端解码器的独立观测");
            ObjectNode decode = stage("DECODE", decoded ? "SUCCEEDED" : "UNCONFIRMED");
            if (issue != null) decode.set("issue", issue.deepCopy());
            return new Observation("ACTIVE", "OBSERVED", List.of(
                    stage("SIGNAL", "SUCCEEDED"), sendStage(sender), stage("FIRST_PACKET", "SUCCEEDED"),
                    decode, stage("PRESENT", "UNCONFIRMED")
            ), sender, receiver, issue);
        }

        static Observation receiverOnly(long packets, long bytes, double sampleMs) {
            if (packets <= 0 || bytes <= 0 || sampleMs <= 0) return missingReceiver(null);
            return received(null, counters(packets, bytes, sampleMs));
        }

        static Observation receiverObserved(ObjectNode sender, ObjectNode receiver,
                                            DecoderObserver.DecodeResult decodeResult,
                                            PlayerObserver.PresentResult presentResult) {
            if (receiver == null || receiver.path("bytes").asLong(0L) <= 0) {
                return missingReceiver(sender);
            }
            ObjectNode safeReceiver = receiver.deepCopy();
            safeReceiver.remove("decodedFrames");
            safeReceiver.remove("firstFrameAt");
            if (decodeResult == null) {
                return received(sender, safeReceiver);
            }
            if (!decodeResult.ok()) {
                ObjectNode issue = issue("UNSUPPORTED_MEDIA", decodeResult.errorMessage(), "DECODE", false,
                        "检查媒体编码格式及码流完整性");
                ObjectNode decodeStage = stage("DECODE", "FAILED").set("issue", issue.deepCopy());
                return new Observation("FAILED", "OBSERVED", List.of(
                        stage("SIGNAL", "SUCCEEDED"), sendStage(sender), stage("FIRST_PACKET", "SUCCEEDED"),
                        decodeStage, stage("PRESENT", "NOT_STARTED")
                ), sender, safeReceiver, issue);
            }
            safeReceiver.put("decodedFrames", decodeResult.decodedFrames());
            boolean presented = presentResult != null && presentResult.presented();
            return new Observation("ACTIVE", "OBSERVED", List.of(
                    stage("SIGNAL", "SUCCEEDED"), sendStage(sender), stage("FIRST_PACKET", "SUCCEEDED"),
                    stage("DECODE", "SUCCEEDED"), stage("PRESENT", presented ? "SUCCEEDED" : "UNCONFIRMED")
            ), sender, safeReceiver, null);
        }

        static Observation connectFailed(String code, String message, long signalMs, ObjectNode cleanup) {
            boolean timeout = "TIMEOUT".equals(code);
            ObjectNode issue = issue(code, message, "FIRST_PACKET", timeout || "UNREACHABLE".equals(code),
                    "核对被动端监听地址、端口授权与网络连通性");
            ObjectNode signal = stage("SIGNAL", "SUCCEEDED").put("elapsedMs", Math.max(0L, signalMs));
            ObjectNode firstPkt = stage("FIRST_PACKET", timeout ? "TIMEOUT" : "FAILED").set("issue", issue.deepCopy());
            return new Observation("FAILED", "UNAVAILABLE", List.of(
                    signal, stage("SEND", "UNCONFIRMED"), firstPkt,
                    stage("DECODE", "NOT_STARTED"), stage("PRESENT", "NOT_STARTED")
            ), null, null, issue, cleanup, null);
        }

        private static ObjectNode senderCounters(long packets, long bytes, int sampleMs) {
            return packets > 0 && bytes > 0 ? counters(packets, bytes, sampleMs) : null;
        }

        private static ObjectNode counters(long packets, long bytes, double sampleMs) {
            if (sampleMs <= 0) throw new IllegalArgumentException("采样窗口必须为正");
            return StrictJson.obj().put("packets", packets).put("bytes", bytes)
                    .put("kbps", (long) (bytes * 8.0 / sampleMs));
        }

        private static ObjectNode sendStage(ObjectNode sender) {
            return stage("SEND", sender == null ? "UNCONFIRMED" : "SUCCEEDED");
        }

        private static ObjectNode stage(String phase, String state) {
            return StrictJson.obj().put("phase", phase).put("state", state);
        }

        private static ObjectNode issue(String code, String message, String phase, boolean retryable, String next) {
            return StrictJson.obj().put("code", code).put("message", message).put("phase", phase)
                    .put("retryable", retryable).put("next", next);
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
            boolean receiverObservable,
            String remoteGbId,
            String channelGbId,
            String leaseId,
            String mediaEngine,
            String tcpMode,
            String instanceId,
            String runId,
            long generation
    ) {
        public SessionContext(String sceneId, String labId, String sessionId, String protocol,
                              String deviceId, String channelId, String peerId, String transport,
                              ObjectNode mediaInput, int observationMs, boolean receiverObservable) {
            this(sceneId, labId, sessionId, protocol, deviceId, channelId, peerId, transport,
                    mediaInput, observationMs, receiverObservable, null, null, null, null, null, null, null, 0L);
        }

        public SessionContext(String sceneId, String labId, String sessionId, String protocol,
                              String deviceId, String channelId, String peerId, String transport,
                              ObjectNode mediaInput, int observationMs, boolean receiverObservable,
                              String remoteGbId, String channelGbId, String leaseId) {
            this(sceneId, labId, sessionId, protocol, deviceId, channelId, peerId, transport,
                    mediaInput, observationMs, receiverObservable, remoteGbId, channelGbId, leaseId,
                    null, null, null, null, 0L);
        }
    }

    Observation observe(String sessionId, String protocol, ObjectNode mediaInput, int observationMs, boolean receiverObservable);

    default Observation startSession(SessionContext ctx) {
        return observe(ctx.sessionId(), ctx.protocol(), ctx.mediaInput(), ctx.observationMs(), ctx.receiverObservable());
    }

    default ObjectNode stopSession(String sessionId, boolean external) {
        return null;
    }

    default void controlSession(String sessionId, String action, ObjectNode body) {
        throw V2Exception.unprocessable("UNSUPPORTED", "当前媒体网关不支持回放控制", "核对会话及协议能力");
    }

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

    static boolean signalOnly(ObjectNode mediaInput) {
        return mediaInput != null && ("SIGNAL_ONLY".equals(mediaInput.path("mode").asText())
                || "SIGNAL_ONLY".equals(mediaInput.path("type").asText()));
    }

    static MediaSessionGateway defaultLocalGateway() {
        return (sessionId, protocol, mediaInput, observationMs, receiverObservable) ->
                Observation.unobserved(signalOnly(mediaInput));
    }
}
