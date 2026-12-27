package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.GbUpperController;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.SessionMediaBuffer;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.Observation.signalFailed;

/** Local SIP/RTSP signalling and receiver observations (builtin UDP + optional ZLM engine). */
public final class LoopbackMediaSessionGateway implements MediaSessionGateway {
    private final LoopbackProtocolRegistry registry;
    private final ZlmMediaBridge zlmBridge;
    private final Map<String, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, List<WireStep>> sessionWireSteps = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile DecoderObserver decoderObserver;
    private volatile PlayerObserver playerObserver;

    private record StopResult(boolean fullyReleased, ObjectNode cleanup) {}

    private interface ActiveSession {
        StopResult stop(boolean external, Consumer<WireStep> trace);
        void control(String action, ObjectNode body);
    }

    public LoopbackMediaSessionGateway(LoopbackProtocolRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
        this.zlmBridge = new ZlmMediaBridge(registry.policy());
    }

    public ZlmMediaBridge zlmBridge() { return zlmBridge; }

    public void setDecoderObserver(DecoderObserver observer) { this.decoderObserver = observer; }

    public void setPlayerObserver(PlayerObserver observer) { this.playerObserver = observer; }

    @Override
    public Observation observe(String sessionId, String protocol, ObjectNode mediaInput, int observationMs, boolean receiverObservable) {
        return signalFailed("PRECONDITION", "缺少明确的设备、通道和主控端", MediaSessionGateway.signalOnly(mediaInput));
    }

    @Override
    public Observation startSession(SessionContext ctx) {
        boolean signalOnly = MediaSessionGateway.signalOnly(ctx.mediaInput());
        if (closed.get()) return signalFailed("UNREACHABLE", "媒体网关已关闭", signalOnly);
        if (!ctx.receiverObservable()) {
            return signalFailed("UNSUPPORTED", "该网关不代不可观测的主控端发起点播", signalOnly);
        }
        String propEngine = registry.deploymentProps().getProperty("v2.media.engine", "builtin").strip();
        boolean propBuiltin = "builtin".equalsIgnoreCase(propEngine);
        boolean propZlm = "zlm".equalsIgnoreCase(propEngine);
        if (!propBuiltin && !propZlm) {
            return signalFailed("UNSUPPORTED", "不支持的媒体引擎配置", signalOnly);
        }
        String reqEngine = ctx.mediaEngine();
        String effectiveEngine;
        if (reqEngine != null && !reqEngine.isBlank()) {
            effectiveEngine = reqEngine.strip().toUpperCase(Locale.ROOT);
            if (!"BUILTIN".equals(effectiveEngine) && !"ZLM".equals(effectiveEngine)) {
                return signalFailed("UNSUPPORTED", "不支持的媒体引擎", signalOnly);
            }
        } else if ("ONVIF".equals(ctx.protocol())) {
            effectiveEngine = "BUILTIN";
        } else {
            effectiveEngine = propZlm ? "ZLM" : "BUILTIN";
        }

        if ("ZLM".equals(effectiveEngine)) {
            if (!propZlm) {
                return signalFailed("UNSUPPORTED", "当前实例未启用 ZLM 媒体引擎，不会静默回退到内置引擎", signalOnly);
            }
            if (!"GB28181".equals(ctx.protocol())) {
                return signalFailed("UNSUPPORTED", "ZLM 媒体引擎仅适用于 GB28181 会话", signalOnly);
            }
        }

        String type = ctx.mediaInput() == null ? "LIVE" : ctx.mediaInput().path("type").asText("LIVE");
        if (!List.of("LIVE", "REPLAY", "DOWNLOAD", "SIGNAL_ONLY").contains(type)) {
            return signalFailed("UNSUPPORTED", "网关尚未实现该媒体类型或传输方向", signalOnly);
        }
        if (ctx.channelId() == null || ctx.channelId().isBlank()) {
            return signalFailed("PRECONDITION", "未指定媒体通道", signalOnly);
        }
        if (ctx.observationMs() <= 0) return signalFailed("INVALID_INPUT", "观测窗口必须为正", signalOnly);
        if (activeSessions.containsKey(ctx.sessionId()) || registry.sessionBuffer(ctx.sessionId()) != null) {
            return signalFailed("RESOURCE_CONFLICT", "媒体会话标识已被占用", signalOnly);
        }

        if ("ZLM".equals(effectiveEngine)) {
            return runZlmGbSession(ctx, signalOnly, "SIGNAL_ONLY".equals(type) ? "LIVE" : type);
        }
        if ("GB28181".equals(ctx.protocol()) && "UDP".equals(ctx.transport())) {
            return runGbSession(ctx, signalOnly, "SIGNAL_ONLY".equals(type) ? "LIVE" : type);
        }
        if ("ONVIF".equals(ctx.protocol()) && !signalOnly
                && ("RTSP_TCP".equals(ctx.transport()) || "RTSP_UDP".equals(ctx.transport()))) {
            return runOnvifRtspSession(ctx);
        }
        return signalFailed("UNSUPPORTED", "当前协议不支持所选传输或仅信令模式", signalOnly);
    }

    private Observation runGbSession(SessionContext ctx, boolean signalOnly, String type) {
        long startNs = System.nanoTime();
        var upper = ctx.peerId() == null ? null : registry.upperController(ctx.peerId());
        var upperPeer = ctx.peerId() == null ? null : registry.peer(ctx.peerId());
        var device = ctx.deviceId() == null ? null : registry.gbDevice(ctx.deviceId());
        if (upper == null) {
            return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
        }
        String deviceGbId;
        String channel;
        if (device != null) {
            if (registry.isNetworkDown(ctx.deviceId())) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            deviceGbId = device.gbIdFor(ctx.peerId());
            if (!upper.isDeviceRegistered(deviceGbId)) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            channel = resolveChannelGbId(ctx);
        } else {
            deviceGbId = resolveExternalDeviceGbId(ctx);
            if (deviceGbId == null || !upper.isDeviceRegistered(deviceGbId)) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            channel = resolveExternalChannelGbId(ctx);
        }
        if (channel == null) return signalFailed("PRECONDITION", "缺少授权的国标通道编码", signalOnly);
        String rxBindIp = resolveReceiverBindIp(upperPeer);
        if (rxBindIp == null) {
            return signalFailed("TARGET_DENIED", "接收端绑定地址未获部署授权", signalOnly);
        }
        boolean sub = ctx.mediaInput() != null && "SUB".equals(ctx.mediaInput().path("stream").asText());
        long ssrc = ThreadLocalRandom.current().nextInt(100000, 99999999);
        List<WireStep> steps = new CopyOnWriteArrayList<>();
        sessionWireSteps.put(ctx.sessionId(), steps);
        DatagramSocket socket = null;
        GbUpperController.InviteHandle invite = null;
        boolean owned = false;
        try {
            if (!signalOnly) {
                socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(rxBindIp), 0));
                registry.onSocketOpened();
                socket.setSoTimeout(150);
                socket.setReceiveBufferSize(256 * 1024);
            }
            int rxPort = signalOnly ? 0 : socket.getLocalPort();
            String mediaMode = type + (sub ? ":SUB" : ":MAIN");
            int inviteTimeout = Math.min(2000, ctx.observationMs());
            invite = device == null
                    ? upper.inviteLease(ctx.leaseId(), deviceGbId, channel, rxPort, ssrc,
                            ctx.transport(), mediaMode, inviteTimeout, steps::add)
                    : upper.inviteLive(deviceGbId, channel, rxPort, ssrc,
                            ctx.transport(), mediaMode, inviteTimeout, steps::add);
            long signalMs = elapsedMs(startNs);
            if (invite == null || invite.sipStatus() != 200 || invite.dialogId() == null || invite.dialogId().isBlank()) {
                return inviteFailed(invite, signalOnly);
            }
            if (invite.remoteIp() == null || !registry.policy().isHostAllowed(invite.remoteIp())
                    || invite.ssrc() != ssrc
                    || invite.negotiatedPt() != SyntheticMediaCodec.PS_PAYLOAD_TYPE
                    || (signalOnly ? invite.remotePort() != 0 : invite.remotePort() <= 0 || invite.remotePort() > 65535)) {
                return signalFailed("PEER_REJECTED", "国标应答的媒体参数与本次协商不匹配", signalOnly);
            }
            if (socket != null) socket.connect(InetAddress.getByName(invite.remoteIp()), invite.remotePort());
            if (closed.get()) return signalFailed("UNREACHABLE", "媒体网关已关闭", signalOnly);
            SessionMediaBuffer buffer = signalOnly ? null : registry.registerSessionBuffer(
                    new SessionMediaBuffer(ctx.sessionId(), ctx.deviceId(), ctx.channelId(), "GB28181"));
            activeSessions.put(ctx.sessionId(), gbSession(buffer, upper, invite.dialogId(), socket, type));
            owned = true;
            if (signalOnly) {
                Observation result = Observation.signalOnly();
                result.stages().get(0).put("elapsedMs", signalMs);
                return result;
            }
            return receiveGb(ctx, buffer, socket, invite, startNs, signalMs, steps, "DOWNLOAD".equals(type));
        } catch (IOException | RuntimeException ex) {
            if (owned) stopSession(ctx.sessionId(), false);
            return signalFailed("UNREACHABLE", "国标媒体会话建立失败", signalOnly);
        } finally {
            if (!owned) {
                if (socket != null) closeReceiver(socket);
                if (invite != null && invite.sipStatus() == 200 && invite.dialogId() != null) {
                    endDialog(upper, invite.dialogId(), steps::add);
                }
            }
        }
    }

    private static Observation inviteFailed(GbUpperController.InviteHandle invite, boolean signalOnly) {
        int status = invite == null ? 0 : invite.sipStatus();
        String code = switch (status) {
            case 0, 404 -> "UNREACHABLE";
            case 408, 504 -> "TIMEOUT";
            case 403 -> "NOT_SHARED";
            default -> "PEER_REJECTED";
        };
        return signalFailed(code, "SIP INVITE 未建立有效对话" + (status > 0 ? " (" + status + ")" : ""), signalOnly);
    }

    private ActiveSession gbSession(SessionMediaBuffer buffer, GbUpperController upper, String dialogId,
                                    DatagramSocket socket, String type) {
        return new ActiveSession() {
            @Override
            public StopResult stop(boolean external, Consumer<WireStep> trace) {
                if (socket != null) {
                    closeReceiver(socket);
                    registry.removeSessionBuffer(buffer);
                }
                boolean remoteConfirmed = !external && endDialog(upper, dialogId, trace);
                return new StopResult(true, releasedCleanup(remoteConfirmed));
            }

            @Override
            public void control(String action, ObjectNode body) {
                if (socket == null || !"REPLAY".equals(type)) throw unsupportedControl();
                boolean confirmed = switch (action) {
                    case "PAUSE" -> upper.sendManSrtsp(dialogId, "PAUSE", "PauseTime: now", 1000);
                    case "RESUME" -> upper.sendManSrtsp(dialogId, "PLAY", "Range: npt=now-", 1000);
                    // The built-in device handles PAUSE / PLAY, but ignores Range and Scale.
                    default -> throw unsupportedControl();
                };
                if (!confirmed) throw unconfirmedControl();
            }
        };
    }

    private Observation runZlmGbSession(SessionContext ctx, boolean signalOnly, String type) {
        ZlmMediaBridge.ZlmConfig config;
        try {
            config = ZlmMediaBridge.resolveConfig(registry.policy(), registry.deploymentProps());
        } catch (V2Exception denied) {
            return signalFailed(denied.code, denied.getMessage(), signalOnly);
        }

        int tcpMode = resolveZlmTcpMode(ctx.transport(), ctx.tcpMode());
        if (tcpMode < 0) {
            return signalFailed("UNSUPPORTED", "请选择 UDP、TCP_PASSIVE 或 TCP_ACTIVE，不接受方向不明的 TCP", signalOnly);
        }
        String offerTransport = tcpMode == ZlmMediaBridge.TCP_MODE_UDP ? "UDP"
                : (tcpMode == ZlmMediaBridge.TCP_MODE_PASSIVE ? "TCP_PASSIVE" : "TCP_ACTIVE");

        long startNs = System.nanoTime();
        var upper = ctx.peerId() == null ? null : registry.upperController(ctx.peerId());
        var upperPeer = ctx.peerId() == null ? null : registry.peer(ctx.peerId());
        var device = ctx.deviceId() == null ? null : registry.gbDevice(ctx.deviceId());
        if (upper == null) {
            return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
        }
        String deviceGbId;
        String channel;
        if (device != null) {
            if (registry.isNetworkDown(ctx.deviceId())) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            deviceGbId = device.gbIdFor(ctx.peerId());
            if (!upper.isDeviceRegistered(deviceGbId)) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            channel = resolveChannelGbId(ctx);
        } else {
            deviceGbId = resolveExternalDeviceGbId(ctx);
            if (deviceGbId == null || !upper.isDeviceRegistered(deviceGbId)) {
                return signalFailed("UNREACHABLE", "设备或上级未就绪，或设备没有有效注册", signalOnly);
            }
            channel = resolveExternalChannelGbId(ctx);
        }
        if (channel == null) return signalFailed("PRECONDITION", "缺少授权的国标通道编码", signalOnly);

        String instanceId = (ctx.instanceId() != null && !ctx.instanceId().isBlank()) ? ctx.instanceId() : registry.instanceId();
        String runId = (ctx.runId() != null && !ctx.runId().isBlank()) ? ctx.runId() : registry.runId();
        long generation = ctx.generation() > 0 ? ctx.generation()
                : (upperPeer != null ? Math.max(1L, upperPeer.generation()) : 1L);
        String streamId = ZlmMediaBridge.buildStreamId(instanceId, runId, ctx.sceneId(), ctx.sessionId(), generation);
        long ssrc = ThreadLocalRandom.current().nextInt(100000000, 999999999);
        String ssrcStr = String.format("%010d", ssrc);
        boolean sub = ctx.mediaInput() != null && "SUB".equals(ctx.mediaInput().path("stream").asText());
        String mediaMode = type + (sub ? ":SUB" : ":MAIN");
        List<WireStep> steps = new CopyOnWriteArrayList<>();
        sessionWireSteps.put(ctx.sessionId(), steps);

        ZlmMediaBridge.OwnedStream owned = null;
        int rxPort = 0;
        if (!signalOnly) {
            var openRes = zlmBridge.openRtpServer(config, instanceId, runId, ctx.sceneId(), ctx.sessionId(),
                    generation, streamId, tcpMode, config.mediaIp(), ssrc);
            if (!openRes.ok()) {
                // Never call closeRtpServer on open failure (especially -300 duplicate key!).
                steps.add(new WireStep("PEER", "PEER", "LOCAL", "CONTROL",
                        "ZLM openRtpServer failed (" + openRes.ds2Code() + ")", elapsedMs(startNs), null));
                return signalFailed(openRes.ds2Code(), openRes.safeMessage(), false)
                        .withCleanup(releasedCleanup(false).put("local", "NOT_NEEDED").put("remote", "NOT_NEEDED"))
                        .withSsrc(ssrcStr);
            }
            owned = openRes.ownedStream();
            rxPort = owned.allocatedPort();
            steps.add(new WireStep("PEER", "PEER", "CONFIRMED", "CONTROL",
                    "ZLM openRtpServer tcp_mode=" + tcpMode + " port=" + rxPort, elapsedMs(startNs), null));
        }

        int inviteTimeout = Math.min(2000, ctx.observationMs());
        GbUpperController.InviteHandle invite;
        try {
            invite = upper.inviteMedia(ctx.leaseId(), deviceGbId, channel, config.mediaIp(), rxPort, ssrc,
                    offerTransport, mediaMode, inviteTimeout, steps::add);
        } catch (RuntimeException ex) {
            ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, null, type, steps);
            return signalFailed("UNREACHABLE", "SIP INVITE 发起异常", signalOnly).withCleanup(cleanup).withSsrc(ssrcStr);
        }
        long signalMs = elapsedMs(startNs);
        if (invite == null || invite.sipStatus() != 200 || invite.dialogId() == null || invite.dialogId().isBlank()) {
            ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, null, type, steps);
            return inviteFailed(invite, signalOnly).withCleanup(cleanup).withSsrc(ssrcStr);
        }

        if (signalOnly) {
            if (invite.ssrc() != ssrc || invite.negotiatedPt() != SyntheticMediaCodec.PS_PAYLOAD_TYPE || invite.remotePort() != 0) {
                ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, null, upper, invite.dialogId(), type, steps);
                return signalFailed("PEER_REJECTED", "国标仅信令应答 SDP 参数不匹配", true).withCleanup(cleanup).withSsrc(ssrcStr);
            }
            activeSessions.put(ctx.sessionId(), new ZlmActiveSession(config, null, upper, invite.dialogId(),
                    ctx.sceneId(), ctx.sessionId(), type));
            Observation result = Observation.signalOnly().withSsrc(ssrcStr);
            result.stages().get(0).put("elapsedMs", signalMs);
            return result;
        }

        // Strict answer SDP validation per mode (never substitute SIP source IP or offer port!)
        SdpCheck sdpCheck = validateZlmAnswerSdp(invite, tcpMode, ssrc);
        if (!sdpCheck.ok()) {
            ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, invite.dialogId(), type, steps);
            return signalFailed(sdpCheck.code(), sdpCheck.message(), false).withCleanup(cleanup).withSsrc(ssrcStr);
        }

        // Re-authorize answer SDP media destination IP before any active connect or acceptance.
        if (!invite.hasSdpHost() || invite.remoteIp() == null || "0.0.0.0".equals(invite.remoteIp())
                || !registry.policy().isHostAllowed(invite.remoteIp())) {
            ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, invite.dialogId(), type, steps);
            return signalFailed("TARGET_DENIED", "国标应答 SDP 媒体目标地址未获部署授权", false).withCleanup(cleanup).withSsrc(ssrcStr);
        }

        // Active TCP connect ONLY when tcpMode == 2 (never called for UDP=0 or TCP_PASSIVE=1!)
        if (tcpMode == ZlmMediaBridge.TCP_MODE_ACTIVE) {
            var connRes = zlmBridge.connectRtpServer(config, owned, invite.remoteIp(), invite.remotePort());
            if (!connRes.ok()) {
                steps.add(new WireStep("PEER", "DEVICE", "LOCAL", "CONTROL",
                        "ZLM connectRtpServer failed (" + connRes.ds2Code() + ")", elapsedMs(startNs), null));
                ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, invite.dialogId(), type, steps);
                return Observation.connectFailed(connRes.ds2Code(), connRes.safeMessage(), signalMs, cleanup).withSsrc(ssrcStr);
            }
            steps.add(new WireStep("PEER", "DEVICE", "CONFIRMED", "CONTROL",
                    "ZLM connectRtpServer -> " + invite.remoteIp() + ":" + invite.remotePort(), elapsedMs(startNs), null));
        }

        if (closed.get()) {
            ObjectNode cleanup = cleanupFailedZlmStart(ctx, config, owned, upper, invite.dialogId(), type, steps);
            return signalFailed("UNREACHABLE", "媒体网关已关闭", false).withCleanup(cleanup).withSsrc(ssrcStr);
        }

        ZlmActiveSession zlmSession = new ZlmActiveSession(config, owned, upper, invite.dialogId(),
                ctx.sceneId(), ctx.sessionId(), type);
        activeSessions.put(ctx.sessionId(), zlmSession);
        return observeZlmMedia(ctx, zlmSession, config, owned, startNs, signalMs, ssrcStr, steps);
    }

    private Observation observeZlmMedia(SessionContext ctx, ZlmActiveSession zlmSession,
                                        ZlmMediaBridge.ZlmConfig config, ZlmMediaBridge.OwnedStream owned,
                                        long startNs, long signalMs, String ssrcStr, List<WireStep> steps) {
        CountDownLatch hookSignal = new CountDownLatch(1);
        AtomicBoolean rtpServerTimedOut = new AtomicBoolean();
        AtomicReference<ZlmMediaBridge.HookEvent> streamUpHook = new AtomicReference<>();
        zlmBridge.registerHookListener(owned, (o, ev) -> {
            if ("on_rtp_server_timeout".equals(ev.type())) {
                rtpServerTimedOut.set(true);
                hookSignal.countDown();
            } else if ("on_stream_changed".equals(ev.type()) && ev.regist()) {
                streamUpHook.set(ev);
                hookSignal.countDown();
            }
        });

        long deadline = startNs + TimeUnit.MILLISECONDS.toNanos(ctx.observationMs());
        boolean observationFailed = false;
        ZlmMediaBridge.MediaInfo observedMedia = null;
        ZlmMediaBridge.HookEvent observedHook = null;
        long firstPacketMs = 0L;

        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                if (rtpServerTimedOut.get()) break;

                ZlmMediaBridge.RtpInfo rtpInfo = zlmBridge.getRtpInfo(config, owned.streamId());
                ZlmMediaBridge.MediaInfo mediaInfo = zlmBridge.getMediaInfo(config, owned.vhost(), owned.app(),
                        owned.streamId(), ZlmMediaBridge.DEFAULT_SCHEMA);
                ZlmMediaBridge.HookEvent upEv = streamUpHook.get();

                boolean mediaHasStats = mediaInfo.ok() && (mediaInfo.totalBytes() > 0
                        || mediaInfo.bytesSpeed() > 0 || mediaInfo.totalTrackFrames() > 0);
                boolean hookHasStats = upEv != null && (upEv.totalBytes() > 0
                        || upEv.bytesSpeed() > 0 || !upEv.tracks().isEmpty());
                if (mediaHasStats || hookHasStats) {
                    observedMedia = mediaInfo.ok() ? mediaInfo : null;
                    observedHook = upEv;
                    firstPacketMs = elapsedMs(startNs);
                    break;
                }

                boolean rtpHealthy = rtpInfo.ok();
                boolean mediaHealthy = mediaInfo.ok() || mediaInfo.errorKind() == ZlmMediaBridge.ErrorKind.NOT_FOUND;
                if (!rtpHealthy && !mediaHealthy) {
                    observationFailed = true;
                    break;
                }

                long remainNs = deadline - System.nanoTime();
                if (remainNs <= 0) break;
                try {
                    hookSignal.await(Math.min(40L, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainNs))),
                            TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    observationFailed = true;
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            zlmBridge.unregisterHookListener(owned);
        }

        if (observedMedia != null || observedHook != null) {
            long totalBytes = observedMedia != null && observedMedia.totalBytes() > 0 ? observedMedia.totalBytes()
                    : (observedHook != null ? observedHook.totalBytes() : 0L);
            long bytesSpeed = observedMedia != null && observedMedia.bytesSpeed() > 0 ? observedMedia.bytesSpeed()
                    : (observedHook != null ? observedHook.bytesSpeed() : 0L);
            long trackFrames = observedMedia != null ? observedMedia.totalTrackFrames()
                    : sumHookFrames(observedHook);
            if (totalBytes <= 0 && bytesSpeed > 0) totalBytes = bytesSpeed;
            long packets = trackFrames > 0 ? trackFrames : Math.max(1L, (totalBytes + 1199L) / 1200L);
            long kbps = bytesSpeed > 0 ? (bytesSpeed * 8L / 1000L)
                    : (long) (totalBytes * 8.0 / Math.max(1.0, elapsedMs(startNs)));
            ObjectNode receiver = StrictJson.obj().put("packets", packets).put("bytes", totalBytes).put("kbps", kbps);

            boolean readyTrack = (observedMedia != null && observedMedia.hasReadyTrack()) || hasReadyHookTrack(observedHook);
            String codecName = observedMedia != null ? observedMedia.primaryCodecName() : primaryHookCodec(observedHook);
            String rtpMsg = "ZLM RTP " + codecName + " 观测 bytes=" + totalBytes
                    + (trackFrames > 0 ? " tracks.frames=" + trackFrames : "");
            steps.add(new WireStep("DEVICE", "PEER", "RECEIVED", "RTP", rtpMsg,
                    firstPacketMs, null, readyTrack ? "DEMUX" : null, null, "FIRST_PACKET"));

            byte[] zlmMediaBytes = null;
            DecoderObserver decObs = decoderObserver;
            boolean needZlmClip = (decObs != null && decObs.requiresMediaBytes()) || "DOWNLOAD".equals(zlmSession.type);
            if (needZlmClip) {
                URI liveFmp4Uri = config.apiBaseUri().resolve("/" + owned.app() + "/" + owned.streamId() + ".live.mp4");
                long remainMs = Math.max(1500L, Math.min(2500L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                int targetFrags = "DOWNLOAD".equals(zlmSession.type) ? 4 : 2;
                zlmMediaBytes = ZlmFmp4Reader.readClipWithRetry(liveFmp4Uri, targetFrags,
                        Duration.ofMillis(remainMs), 2 * 1024 * 1024);
            }
            registry.registerZlmStream(new LoopbackProtocolRegistry.ZlmStreamSource(
                    ctx.sessionId(), ctx.deviceId(), ctx.channelId(),
                    config.apiBaseUri(), owned.app(), owned.streamId(), owned.generation(), zlmMediaBytes));

            return applyOptionalObservers(ctx, null, receiver, zlmMediaBytes, startNs, signalMs, firstPacketMs, steps)
                    .withSsrc(ssrcStr);
        }

        // Complete observable window with zero media, or passive RTP server timeout -> send BYE & release ZLM stream
        StopResult stopRes = zlmSession.stop(false, steps::add);
        if (stopRes.fullyReleased()) activeSessions.remove(ctx.sessionId(), zlmSession);

        if (!observationFailed && !closed.get() && (rtpServerTimedOut.get() || System.nanoTime() >= deadline)) {
            Observation timeoutObs = Observation.firstPacketTimeout(0, 0, ctx.observationMs())
                    .withCleanup(stopRes.cleanup()).withSsrc(ssrcStr);
            timeoutObs.stages().get(0).put("elapsedMs", signalMs);
            return timeoutObs;
        }
        ObjectNode issue = StrictJson.obj().put("code", "INTERRUPTED").put("phase", "FIRST_PACKET")
                .put("message", "ZLM 接收观测中断").put("retryable", true).put("next", "核对 ZLM 服务连通性与会话释放状态");
        Observation interrupted = new Observation("INTERRUPTED", "UNAVAILABLE", List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", signalMs),
                StrictJson.obj().put("phase", "SEND").put("state", "UNCONFIRMED"),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "UNCONFIRMED").set("issue", issue.deepCopy()),
                StrictJson.obj().put("phase", "DECODE").put("state", "UNCONFIRMED"),
                StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED")
        ), null, null, issue, stopRes.cleanup(), ssrcStr);
        return interrupted;
    }

    private Observation applyOptionalObservers(SessionContext ctx, ObjectNode sender, ObjectNode receiver,
                                               byte[] demuxedAccessUnit, long startNs, long signalMs,
                                               long firstPacketMs, List<WireStep> steps) {
        DecoderObserver decObs = decoderObserver;
        PlayerObserver presObs = playerObserver;
        DecoderObserver.DecodeResult decRes = null;
        PlayerObserver.PresentResult presRes = null;
        if (decObs != null) {
            decRes = decObs.decode(ctx.sessionId(), ctx.channelId(), demuxedAccessUnit);
            if (decRes != null) {
                long decMs = elapsedMs(startNs);
                steps.add(new WireStep("DEVICE", "PEER", decRes.ok() ? "CONFIRMED" : "LOCAL", "RTP",
                        decRes.ok() ? "decoded frames=" + decRes.decodedFrames() : "decoder error: " + decRes.errorMessage(),
                        decMs, null, null, decRes.decoderName(), "DECODE"));
                if (decRes.ok() && presObs != null) {
                    presRes = presObs.observePresentation(ctx.sessionId(), ctx.channelId(), decRes.decodedFrames());
                    if (presRes != null && presRes.presented()) {
                        steps.add(new WireStep("PEER", "PEER", "CONFIRMED", "PLAYER",
                                "presented by " + presRes.playerName(), elapsedMs(startNs), null, null, null, "PRESENT"));
                    }
                }
            }
        }
        Observation obs = Observation.receiverObserved(sender, receiver, decRes, presRes);
        obs.stages().get(0).put("elapsedMs", signalMs);
        if (firstPacketMs >= 0) obs.stages().get(2).put("elapsedMs", firstPacketMs);
        return obs;
    }

    private ObjectNode cleanupFailedZlmStart(SessionContext ctx, ZlmMediaBridge.ZlmConfig config,
                                             ZlmMediaBridge.OwnedStream owned, GbUpperController upper,
                                             String dialogId, String type, List<WireStep> steps) {
        ZlmActiveSession tmp = new ZlmActiveSession(config, owned, upper, dialogId, ctx.sceneId(), ctx.sessionId(), type);
        StopResult res = tmp.stop(false, steps::add);
        if (!res.fullyReleased()) {
            activeSessions.put(ctx.sessionId(), tmp);
        }
        return res.cleanup();
    }

    private record SdpCheck(boolean ok, String code, String message) {
        static SdpCheck pass() { return new SdpCheck(true, null, null); }
        static SdpCheck fail(String code, String msg) { return new SdpCheck(false, code, msg); }
    }

    private static SdpCheck validateZlmAnswerSdp(GbUpperController.InviteHandle invite, int tcpMode, long expectedSsrc) {
        if (invite.ssrc() != expectedSsrc) {
            return SdpCheck.fail("PEER_REJECTED", "应答 SDP SSRC 与协商不一致");
        }
        if (invite.negotiatedPt() != SyntheticMediaCodec.PS_PAYLOAD_TYPE) {
            return SdpCheck.fail("PEER_REJECTED", "应答 SDP 载荷类型必须为 PS (96)");
        }
        if (invite.remotePort() < 1 || invite.remotePort() > 65535) {
            return SdpCheck.fail("PEER_REJECTED", "应答 SDP 媒体端口无效");
        }
        if (tcpMode == ZlmMediaBridge.TCP_MODE_UDP) {
            if (!"RTP/AVP".equalsIgnoreCase(invite.mediaProto())) {
                return SdpCheck.fail("PEER_REJECTED", "UDP 协商要求应答 SDP 使用 RTP/AVP");
            }
            if (invite.setup() != null || invite.connectionNew()) {
                return SdpCheck.fail("PEER_REJECTED", "UDP 应答 SDP 不应包含 TCP setup/connection 属性");
            }
            if (invite.direction() != null && !"sendonly".equalsIgnoreCase(invite.direction())
                    && !"sendrecv".equalsIgnoreCase(invite.direction())) {
                return SdpCheck.fail("PEER_REJECTED", "UDP 应答 SDP 方向无效");
            }
            return SdpCheck.pass();
        }
        // TCP_PASSIVE (1) or TCP_ACTIVE (2)
        if (!"TCP/RTP/AVP".equalsIgnoreCase(invite.mediaProto())) {
            return SdpCheck.fail("PEER_REJECTED", "TCP 协商要求应答 SDP 使用 TCP/RTP/AVP");
        }
        if (!invite.connectionNew()) {
            return SdpCheck.fail("PEER_REJECTED", "TCP 应答 SDP 缺少 a=connection:new");
        }
        if (!"sendonly".equalsIgnoreCase(invite.direction())) {
            return SdpCheck.fail("PEER_REJECTED", "TCP 应答 SDP 必须声明 a=sendonly");
        }
        if (!invite.rtpmapPs96()) {
            return SdpCheck.fail("PEER_REJECTED", "TCP 应答 SDP 缺少 a=rtpmap:96 PS/90000");
        }
        String expectedSetup = tcpMode == ZlmMediaBridge.TCP_MODE_PASSIVE ? "active" : "passive";
        if (!expectedSetup.equalsIgnoreCase(invite.setup())) {
            return SdpCheck.fail("PEER_REJECTED", "TCP 应答 SDP setup 方向冲突或缺失（期望 " + expectedSetup + "）");
        }
        return SdpCheck.pass();
    }

    private static int resolveZlmTcpMode(String transport, String tcpMode) {
        if ("UDP".equalsIgnoreCase(transport)) {
            return (tcpMode == null || tcpMode.isBlank()) ? ZlmMediaBridge.TCP_MODE_UDP : -1;
        }
        if ("TCP_PASSIVE".equalsIgnoreCase(transport)) {
            return (tcpMode == null || tcpMode.isBlank() || "TCP_PASSIVE".equalsIgnoreCase(tcpMode))
                    ? ZlmMediaBridge.TCP_MODE_PASSIVE : -1;
        }
        if ("TCP_ACTIVE".equalsIgnoreCase(transport)) {
            return (tcpMode == null || tcpMode.isBlank() || "TCP_ACTIVE".equalsIgnoreCase(tcpMode))
                    ? ZlmMediaBridge.TCP_MODE_ACTIVE : -1;
        }
        if ("TCP".equalsIgnoreCase(transport)) {
            if ("TCP_PASSIVE".equalsIgnoreCase(tcpMode)) return ZlmMediaBridge.TCP_MODE_PASSIVE;
            if ("TCP_ACTIVE".equalsIgnoreCase(tcpMode)) return ZlmMediaBridge.TCP_MODE_ACTIVE;
            return -1;
        }
        return -1;
    }

    private static long sumHookFrames(ZlmMediaBridge.HookEvent ev) {
        if (ev == null) return 0L;
        long total = 0L;
        for (var t : ev.tracks()) if (t.frames() > 0) total += t.frames();
        return total;
    }

    private static boolean hasReadyHookTrack(ZlmMediaBridge.HookEvent ev) {
        if (ev == null) return false;
        for (var t : ev.tracks()) if (t.ready() && t.frames() > 0) return true;
        return false;
    }

    private static String primaryHookCodec(ZlmMediaBridge.HookEvent ev) {
        if (ev == null) return "PS";
        for (var t : ev.tracks()) if (t.codecName() != null && !t.codecName().isBlank()) return t.codecName();
        return "PS";
    }

    private static ObjectNode releasedCleanup(boolean remoteConfirmed) {
        ObjectNode cleanup = StrictJson.obj()
                .put("local", "RELEASED")
                .put("remote", remoteConfirmed ? "CONFIRMED" : "UNCONFIRMED")
                .put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");
        return cleanup;
    }

    private static ObjectNode buildPendingZlmCleanup(String sceneId, String sessionId, String streamId,
                                                     boolean byeConfirmed, String reason) {
        ObjectNode cleanup = StrictJson.obj()
                .put("local", "FAILED")
                .put("remote", byeConfirmed ? "CONFIRMED" : "UNCONFIRMED")
                .put("restored", "NOT_NEEDED");
        ObjectNode rem = cleanup.putArray("remaining").addObject()
                .put("state", "FAILED")
                .put("effect", "PENDING");
        rem.set("target", StrictJson.obj().put("kind", "SESSION").put("id", sessionId).put("sceneId", sceneId));
        rem.putArray("resourceIds").add(streamId);
        rem.set("issue", StrictJson.obj()
                .put("code", "RELEASE_PENDING")
                .put("message", reason == null || reason.isBlank() ? "ZLM 流尚未释放: " + streamId : reason)
                .put("phase", "RELEASE")
                .put("retryable", true)
                .put("next", "按同一会话标识重试 stopSession 仅重试 ZLM 关流"));
        return cleanup;
    }

    private final class ZlmActiveSession implements ActiveSession {
        private final ZlmMediaBridge.ZlmConfig config;
        private final ZlmMediaBridge.OwnedStream owned;
        private final GbUpperController upper;
        private final String dialogId;
        private final String sceneId;
        private final String sessionId;
        private final String type;
        private boolean byeSent;
        private boolean byeConfirmed;
        private boolean zlmReleased;

        ZlmActiveSession(ZlmMediaBridge.ZlmConfig config, ZlmMediaBridge.OwnedStream owned,
                         GbUpperController upper, String dialogId, String sceneId, String sessionId, String type) {
            this.config = config;
            this.owned = owned;
            this.upper = upper;
            this.dialogId = dialogId;
            this.sceneId = sceneId;
            this.sessionId = sessionId;
            this.type = type;
            this.zlmReleased = (owned == null);
        }

        @Override
        public synchronized StopResult stop(boolean external, Consumer<WireStep> trace) {
            registry.removeZlmStream(sessionId);
            if (!byeSent && dialogId != null && !dialogId.isBlank()) {
                byeSent = true;
                byeConfirmed = !external && endDialog(upper, dialogId, trace);
            }
            String pendingReason = null;
            if (!zlmReleased && owned != null) {
                var closeRes = zlmBridge.closeRtpServer(config, owned);
                if (closeRes.released()) {
                    zlmReleased = true;
                } else {
                    pendingReason = closeRes.safeMessage();
                }
            }
            if (zlmReleased) {
                ObjectNode cleanup = releasedCleanup(byeConfirmed);
                if (dialogId == null || dialogId.isBlank()) cleanup.put("remote", "NOT_NEEDED");
                return new StopResult(true, cleanup);
            }
            return new StopResult(false, buildPendingZlmCleanup(sceneId, sessionId, owned.streamId(),
                    byeConfirmed, pendingReason));
        }

        @Override
        public void control(String action, ObjectNode body) {
            if (owned == null || !"REPLAY".equals(type)) throw unsupportedControl();
            boolean confirmed = switch (action) {
                case "PAUSE" -> upper.sendManSrtsp(dialogId, "PAUSE", "PauseTime: now", 1000);
                case "RESUME" -> upper.sendManSrtsp(dialogId, "PLAY", "Range: npt=now-", 1000);
                default -> throw unsupportedControl();
            };
            if (!confirmed) throw unconfirmedControl();
        }
    }

    private static boolean endDialog(GbUpperController upper, String dialogId, Consumer<WireStep> trace) {
        try {
            return upper.sendBye(dialogId, 1500, trace);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private void closeReceiver(DatagramSocket socket) {
        socket.close();
        registry.onSocketClosed();
    }

    private Observation receiveGb(SessionContext ctx, SessionMediaBuffer buf, DatagramSocket socket,
                                  GbUpperController.InviteHandle invite, long startNs, long signalMs,
                                  List<WireStep> steps, boolean download) {
        CountDownLatch ready = new CountDownLatch(1);
        long deadline = startNs + TimeUnit.MILLISECONDS.toNanos(ctx.observationMs());
        Thread rxThread = new Thread(() -> {
            registry.onWorkerStarted();
            byte[] raw = new byte[2048];
            var psDemux = new SyntheticMediaCodec.PsRtpDemuxer();
            int units = 0;
            try {
                while (!closed.get() && !socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(raw, raw.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException timeout) {
                        continue;
                    }
                    long receivedNs = System.nanoTime();
                    var header = SyntheticMediaCodec.parseRtpHeader(raw, packet.getLength());
                    if (header == null || header.ssrc() != (int) invite.ssrc()
                            || header.payloadType() != invite.negotiatedPt() || header.payloadOffset() >= packet.getLength()) continue;
                    if (receivedNs <= deadline) buf.recordReceivedPacket(packet.getLength(), receivedNs);
                    var unit = psDemux.feed(raw, header.payloadOffset(), packet.getLength() - header.payloadOffset(), header.marker());
                    if (buf.recordDemuxedVideo(unit) && ++units >= (download ? 3 : 1)) ready.countDown();
                }
            } catch (IOException | RuntimeException ex) {
                buf.markReaderInterrupted();
            } finally {
                registry.onWorkerStopped();
                ready.countDown();
            }
        }, "v2-gb-rtp-rx-" + ctx.sessionId());
        rxThread.setDaemon(true);
        rxThread.start();
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) {
            try {
                long budget = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(download ? 1500 : 5000));
                boolean early = ready.await(budget, TimeUnit.NANOSECONDS);
                if (!early && budget == remaining && !buf.readerInterrupted() && !socket.isClosed() && !closed.get()) {
                    buf.finishReceiveWindow();
                }
            } catch (InterruptedException ex) {
                buf.markReaderInterrupted();
                Thread.currentThread().interrupt();
            }
        }
        return receiverObservation(ctx, buf, startNs, signalMs, steps);
    }

    private boolean currentOnvifRoute(SessionContext ctx, LoopbackProtocolRegistry.OnvifDeviceEndpoint ep,
                                      LocalOnvifProfiles profiles, LocalOnvifProfiles.Binding selected) {
        if (closed.get()) return false;
        if (profiles != null) return profiles.confirms(ctx.sceneId(), ep, selected);
        // Standalone media calls have no lab token. Still require an unambiguous, live SOAP response.
        return !registry.hasOnvifGateway() && registry.peer(ctx.peerId()) == null && !registry.isNetworkDown(ctx.deviceId())
                && registry.onvifDevice(ctx.deviceId()) == ep;
    }

    private Observation runOnvifRtspSession(SessionContext ctx) {
        String mediaType = ctx.mediaInput() == null ? "LIVE" : ctx.mediaInput().path("type").asText("LIVE");
        boolean isReplayOrDownload = "REPLAY".equals(mediaType) || "DOWNLOAD".equals(mediaType);
        boolean isDownload = "DOWNLOAD".equals(mediaType);
        long startNs = System.nanoTime();
        var ep = ctx.deviceId() == null ? null : registry.onvifDevice(ctx.deviceId());
        if (ep == null) {
            return runExternalOnvifRtspSession(ctx, mediaType, isReplayOrDownload, isDownload, startNs);
        }
        if (ctx.peerId() == null || registry.isNetworkDown(ctx.deviceId())) {
            return signalFailed("UNREACHABLE", "目标 ONVIF 设备未启动或不可达", false);
        }

        var profiles = registry.onvifProfiles(ctx.peerId());
        var selected = profiles == null ? null : LocalOnvifProfiles.select(
                profiles.confirmed(ctx.sceneId(), ep), ctx.channelId(), ctx.mediaInput());
        if (selected == null && (registry.hasOnvifGateway() || registry.peer(ctx.peerId()) != null)) {
            return signalFailed("PRECONDITION", "未确认当前客户端与设备的 Profile 映射", false);
        }
        if (!ep.mainRtspByChannel().containsKey(ctx.channelId())
                || !LocalOnvifProfiles.allowedEndpoint(registry.policy(), ep)) {
            return signalFailed("PRECONDITION", "未找到所选 ONVIF 通道或服务", false);
        }

        URI rtspUri;
        registry.enterInternalOnvifSoap(ctx.deviceId());
        try {
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            if (isReplayOrDownload) {
                var svcs = client.services(ep.soapUri(), creds);
                URI recUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.RECORDING_SERVICE);
                URI searchUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.SEARCH_SERVICE);
                URI replaySvcUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.REPLAY_SERVICE);
                if (recUri == null || searchUri == null || replaySvcUri == null) {
                    return signalFailed("UNSUPPORTED", "该 ONVIF 设备未暴露 Profile G Recording/Search/Replay 服务", false);
                }
                if (!LocalOnvifProfiles.recordingServices(ep, recUri, searchUri, replaySvcUri)
                        || !currentOnvifRoute(ctx, ep, profiles, selected)) {
                    return signalFailed("PRECONDITION", "录像服务与当前设备不匹配", false);
                }
                JsonNode win = ctx.mediaInput() == null ? null : ctx.mediaInput().path("window");
                if (win == null || !win.has("start") || !win.has("end")) {
                    return signalFailed("INVALID_INPUT", "ONVIF 录像回放/下载必须提供 window.start 与 window.end", false);
                }
                java.time.Instant from = java.time.Instant.parse(win.path("start").asText());
                java.time.Instant to = java.time.Instant.parse(win.path("end").asText());
                var rc = new io.github.lunasaw.onvif.client.RecordingClient(client, recUri, replaySvcUri);
                var covs = rc.search(searchUri, from, to, creds);
                var matched = covs.stream()
                        .filter(c -> LocalOnvifProfiles.ownsRecording(ctx.channelId(), c.token())
                                && c.earliest() != null && c.latest() != null
                                && c.earliest().isBefore(to) && c.latest().isAfter(from))
                        .findFirst().orElse(null);
                if (matched == null) {
                    return signalFailed("NOT_FOUND", "指定时间窗内无可用的 ONVIF 录像片段（不回退实时流）", false);
                }
                if (!currentOnvifRoute(ctx, ep, profiles, selected)) {
                    return signalFailed("PRECONDITION", "录像查询期间 ONVIF 端点已变更", false);
                }
                rtspUri = rc.replayUri(matched.token(), creds);
                if (!LocalOnvifProfiles.sameReplay(ep, ctx.channelId(), matched.token(), rtspUri)) {
                    return signalFailed("PRECONDITION", "回放地址与所选通道不匹配", false);
                }
            } else {
                URI mediaUri = client.mediaService(ep.soapUri(), creds);
                if (!LocalOnvifProfiles.sameDevice(ep, mediaUri, "media_service")) {
                    return signalFailed("TARGET_DENIED", "ONVIF 媒体服务地址未经授权", false);
                }
                var advertised = LocalOnvifProfiles.bind(registry.policy(), ep, client.profiles(mediaUri, creds));
                var live = LocalOnvifProfiles.select(advertised, ctx.channelId(), ctx.mediaInput());
                if (live == null || selected != null && !selected.sameRoute(live)
                        || !currentOnvifRoute(ctx, ep, profiles, selected)) {
                    return signalFailed("PRECONDITION", "所选 Profile 不属于当前通道", false);
                }
                rtspUri = client.streamUri(mediaUri, live.token(), creds);
                if (!live.uri().equals(rtspUri)) {
                    return signalFailed("PRECONDITION", "Profile 的流地址与所选通道不匹配", false);
                }
            }
        } catch (Exception ex) {
            return signalFailed("UNREACHABLE", isReplayOrDownload ? "ONVIF Profile G 回放地址获取失败" : "ONVIF GetStreamUri 失败", false);
        } finally {
            registry.leaveInternalOnvifSoap(ctx.deviceId());
        }

        if (!currentOnvifRoute(ctx, ep, profiles, selected)) {
            return signalFailed("PRECONDITION", "ONVIF 端点或 Profile 已发生变化", false);
        }
        return openAndObserveRtsp(ctx, rtspUri, mediaType, isDownload, startNs, true,
                () -> currentOnvifRoute(ctx, ep, profiles, selected));
    }

    private Observation runExternalOnvifRtspSession(SessionContext ctx, String mediaType,
                                                    boolean isReplayOrDownload, boolean isDownload, long startNs) {
        if (ctx.deviceId() == null || ctx.peerId() == null) {
            return signalFailed("UNREACHABLE", "目标 ONVIF 设备未启动或不可达", false);
        }
        LoopbackProtocolRegistry.ExternalOnvif ext;
        try {
            ext = registry.resolveExternalOnvif(ctx.sceneId(), ctx.deviceId());
        } catch (V2Exception v2) {
            return signalFailed(v2.code, v2.getMessage(), false);
        }
        if (ext == null) {
            return signalFailed("UNREACHABLE", "目标 ONVIF 设备未启动或不可达", false);
        }
        if (!LocalOnvifProfiles.allowedExternalUri(registry.policy(), ext.soapUri())) {
            return signalFailed("TARGET_DENIED", "外部 ONVIF 设备地址未获部署授权", false);
        }
        var profiles = registry.onvifProfiles(ctx.peerId());
        var selected = profiles == null ? null : LocalOnvifProfiles.selectExternal(
                profiles.confirmedExternal(ctx.sceneId(), ext), ctx.channelId(), ctx.mediaInput());
        if (selected == null && (registry.hasOnvifGateway() || registry.peer(ctx.peerId()) != null)) {
            return signalFailed("PRECONDITION", "未确认当前客户端与外部 ONVIF 设备的 Profile 映射", false);
        }

        URI rtspUri;
        try {
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ext.digestAuth());
            OnvifClient.Credentials creds = resolveExternalCredentials(ext, ctx.peerId());
            if (isReplayOrDownload) {
                var svcs = client.services(ext.soapUri(), creds);
                URI recUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.RECORDING_SERVICE);
                URI searchUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.SEARCH_SERVICE);
                URI replaySvcUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.REPLAY_SERVICE);
                if (recUri == null || searchUri == null || replaySvcUri == null) {
                    return signalFailed("UNSUPPORTED", "该外部 ONVIF 设备未暴露 Profile G Recording/Search/Replay 服务", false);
                }
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ext.soapUri(), recUri)
                        || !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ext.soapUri(), searchUri)
                        || !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ext.soapUri(), replaySvcUri)) {
                    return signalFailed("TARGET_DENIED", "外部 ONVIF 录像服务地址未获部署授权", false);
                }
                JsonNode win = ctx.mediaInput() == null ? null : ctx.mediaInput().path("window");
                if (win == null || !win.has("start") || !win.has("end")) {
                    return signalFailed("INVALID_INPUT", "ONVIF 录像回放/下载必须提供 window.start 与 window.end", false);
                }
                java.time.Instant from = java.time.Instant.parse(win.path("start").asText());
                java.time.Instant to = java.time.Instant.parse(win.path("end").asText());
                var rc = new io.github.lunasaw.onvif.client.RecordingClient(client, recUri, replaySvcUri);
                var matched = rc.search(searchUri, from, to, creds).stream()
                        .filter(c -> c.earliest() != null && c.latest() != null
                                && c.earliest().isBefore(to) && c.latest().isAfter(from))
                        .findFirst().orElse(null);
                if (matched == null) {
                    return signalFailed("NOT_FOUND", "指定时间窗内无可用的外部 ONVIF 录像片段", false);
                }
                rtspUri = rc.replayUri(matched.token(), creds);
            } else {
                URI mediaUri = client.mediaService(ext.soapUri(), creds);
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ext.soapUri(), mediaUri)) {
                    return signalFailed("TARGET_DENIED", "外部 ONVIF 媒体服务地址未获部署授权", false);
                }
                var advertised = LocalOnvifProfiles.bindExternal(client.profiles(mediaUri, creds));
                var live = LocalOnvifProfiles.selectExternal(advertised, ctx.channelId(), ctx.mediaInput());
                if (live == null || (selected != null && !selected.sameToken(live))
                        || (profiles != null && !profiles.confirmsExternal(ctx.sceneId(), ext, selected))) {
                    return signalFailed("PRECONDITION", "所选 Profile 不属于当前外部 ONVIF 设备", false);
                }
                rtspUri = client.streamUri(mediaUri, live.token(), creds);
            }
            if (!LocalOnvifProfiles.allowedRtspUri(registry.policy(), ext.soapUri(), rtspUri)) {
                return signalFailed("TARGET_DENIED", "外部 ONVIF 返回的 RTSP 地址未获部署授权", false);
            }
        } catch (Exception ex) {
            var err = LocalOnvifProfiles.classifyOnvifError(ex, isReplayOrDownload ? "Profile G 回放" : "GetStreamUri");
            return signalFailed(err.code(), err.message(), false);
        }

        if (profiles != null && !profiles.confirmsExternal(ctx.sceneId(), ext, selected)) {
            return signalFailed("PRECONDITION", "外部 ONVIF 端点或 Profile 已发生变化", false);
        }
        return openAndObserveRtsp(ctx, rtspUri, mediaType, isDownload, startNs, false,
                () -> !closed.get() && (profiles == null || profiles.confirmsExternal(ctx.sceneId(), ext, selected)));
    }

    private OnvifClient.Credentials resolveExternalCredentials(LoopbackProtocolRegistry.ExternalOnvif ep, String clientPeerId) {
        if (ep.password() != null && !ep.password().isBlank()) {
            String u = ep.username() == null || ep.username().isBlank() ? "admin" : ep.username();
            return new OnvifClient.Credentials(u, ep.password());
        }
        ObjectNode clientCfg = clientPeerId == null ? null : registry.lookupPeerConfig(clientPeerId);
        if (clientCfg != null && clientCfg.hasNonNull("credentialRef")) {
            String ref = clientCfg.path("credentialRef").asText("");
            if (!ref.isBlank() && !"onvif-local-default".equals(ref)) {
                String pass = registry.policy().requireCredential(ref, "ONVIF", "LOCAL");
                if (pass != null && !pass.isBlank()) {
                    return new OnvifClient.Credentials(registry.policy().onvifUsername(ref), pass);
                }
            }
        }
        return null;
    }

    private Observation openAndObserveRtsp(SessionContext ctx, URI rtspUri, String mediaType, boolean isDownload,
                                           long startNs, boolean localTarget, java.util.function.BooleanSupplier stillValid) {
        boolean useUdp = "RTSP_UDP".equals(ctx.transport());
        LoopbackSipSupport.RtspClientHandle rtsp;
        InetSocketAddress localAddr = null;
        try {
            rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, useUdp,
                    Math.max(800, Math.min(ctx.observationMs(), 3000)), registry.policy());
            registry.onSocketOpened();
            if (localTarget) {
                localAddr = rtsp.localSocketAddress();
                registry.markInternalRtspClient(localAddr);
            }
            boolean accepted = false;
            try {
                rtsp.setupAndPlay();
                accepted = stillValid.getAsBoolean();
                if (!accepted) return signalFailed("PRECONDITION", "RTSP 建连期间 ONVIF 端点已变更", false);
            } finally {
                if (!accepted) {
                    try { rtsp.teardown(); } finally {
                        if (localAddr != null) registry.unmarkInternalRtspClient(localAddr);
                        registry.onSocketClosed();
                    }
                }
            }
        } catch (UnsupportedOperationException ex) {
            return signalFailed("UNSUPPORTED", "RTSP 轨道不受支持", false);
        } catch (IOException | RuntimeException ex) {
            return signalFailed("UNREACHABLE", "RTSP SETUP/PLAY 失败", false);
        }
        long signalMs = elapsedMs(startNs);
        List<WireStep> steps = new CopyOnWriteArrayList<>();
        sessionWireSteps.put(ctx.sessionId(), steps);
        steps.add(new WireStep("PEER", "DEVICE", "CONFIRMED", "RTSP", "RTSP SETUP / PLAY", signalMs, null));
        var buf = registry.registerSessionBuffer(
                new SessionMediaBuffer(ctx.sessionId(), ctx.deviceId(), ctx.channelId(), "ONVIF"));
        final InetSocketAddress trackedLocalAddr = localAddr;
        activeSessions.put(ctx.sessionId(), new ActiveSession() {
            @Override
            public StopResult stop(boolean external, Consumer<WireStep> trace) {
                boolean remoteConfirmed = false;
                try {
                    if (!external) {
                        remoteConfirmed = rtsp.teardown();
                        if (trace != null) {
                            trace.accept(new WireStep("PEER", "DEVICE", remoteConfirmed ? "CONFIRMED" : "SENT", "RTSP",
                                    "RTSP TEARDOWN", 0L, null));
                        }
                    } else {
                        rtsp.close();
                    }
                } catch (RuntimeException ex) {
                    rtsp.close();
                    remoteConfirmed = false;
                } finally {
                    if (trackedLocalAddr != null) registry.unmarkInternalRtspClient(trackedLocalAddr);
                    registry.onSocketClosed();
                    registry.removeSessionBuffer(buf);
                }
                return new StopResult(true, releasedCleanup(remoteConfirmed));
            }

            @Override
            public void control(String action, ObjectNode body) {
                if (!"REPLAY".equals(mediaType)) throw unsupportedControl();
                try {
                    if ("PAUSE".equals(action)) rtsp.pause();
                    else if ("RESUME".equals(action)) rtsp.resume();
                    else throw unsupportedControl();
                } catch (IOException ex) {
                    throw unconfirmedControl();
                }
            }
        });

        int remaining = ctx.observationMs() - (int) elapsedMs(startNs);
        if (remaining > 0) {
            try {
                rtsp.receiveInto(buf, Math.min(remaining, isDownload ? 1500 : 4000));
            } catch (RuntimeException ex) {
                buf.markReaderInterrupted();
            }
        }
        return receiverObservation(ctx, buf, startNs, signalMs, steps);
    }

    private Observation receiverObservation(SessionContext ctx, SessionMediaBuffer buf, long startNs,
                                            long signalMs, List<WireStep> steps) {
        long nowNs = System.nanoTime();
        double sampleMs = (nowNs - startNs) / 1_000_000.0;
        long firstPacketNs = buf.firstPacketNs();
        long packets = buf.recvPackets.get();
        boolean complete = buf.observedEmptyWindow() && sampleMs >= ctx.observationMs();
        Observation result;
        if (complete) {
            result = Observation.firstPacketTimeout(0, 0, ctx.observationMs());
            result.stages().get(0).put("elapsedMs", signalMs);
        } else if (packets > 0 && buf.recvBytes.get() > 0 && sampleMs > 0) {
            long firstMs = firstPacketNs != 0 ? Math.max(0L, TimeUnit.NANOSECONDS.toMillis(firstPacketNs - startNs)) : -1L;
            var demuxed = buf.lastDecodedVideo();
            boolean demux = demuxed != null;
            String track = "GB28181".equals(ctx.protocol()) ? "PS/H.264" : "H.264";
            String message = "RTP " + track + " 接收 " + packets + " 包" + (demux ? "，已解复用完整编码单元" : "");
            steps.add(new WireStep("DEVICE", "PEER", "RECEIVED", "RTP", message,
                    (long) sampleMs, null, demux ? "DEMUX" : null));
            ObjectNode receiver = StrictJson.obj()
                    .put("packets", packets)
                    .put("bytes", buf.recvBytes.get())
                    .put("kbps", (long) (buf.recvBytes.get() * 8.0 / sampleMs));
            result = applyOptionalObservers(ctx, null, receiver,
                    demux ? demuxed.annexB() : null, startNs, signalMs, firstMs, steps);
        } else {
            result = Observation.receiverOnly(packets, buf.recvBytes.get(), sampleMs);
            result.stages().get(0).put("elapsedMs", signalMs);
        }
        if (complete || buf.readerInterrupted()) {
            if (registry.sessionBuffer(ctx.sessionId()) == buf) stopSession(ctx.sessionId(), false);
            if (!complete) {
                ObjectNode issue = StrictJson.obj().put("code", "INTERRUPTED").put("phase", "FIRST_PACKET")
                        .put("message", "接收端读取已中断").put("retryable", true).put("next", "检查接收端及媒体连接");
                return new Observation("INTERRUPTED", result.receiverObservation(), result.stages(),
                        null, result.receiver(), issue);
            }
        }
        return result;
    }

    @Override
    public ObjectNode stopSession(String sessionId, boolean external) {
        ActiveSession s = activeSessions.get(sessionId);
        List<WireStep> stopSteps = new CopyOnWriteArrayList<>();
        ObjectNode cleanup;
        if (s != null) {
            StopResult res = s.stop(external, stopSteps::add);
            cleanup = res.cleanup();
            if (res.fullyReleased()) {
                activeSessions.remove(sessionId, s);
            }
        } else {
            cleanup = StrictJson.obj()
                    .put("local", "NOT_NEEDED")
                    .put("remote", "UNCONFIRMED")
                    .put("restored", "NOT_NEEDED");
            cleanup.putArray("remaining");
        }
        if (!stopSteps.isEmpty()) {
            sessionWireSteps.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).addAll(stopSteps);
        }
        return cleanup;
    }

    @Override
    public List<WireStep> drainSessionWireSteps(String sessionId) {
        List<WireStep> drained = sessionWireSteps.remove(sessionId);
        return drained == null ? List.of() : List.copyOf(drained);
    }

    @Override
    public byte[] exportSessionRecordingMp4(String sessionId) {
        var buf = registry.sessionBuffer(sessionId);
        if (buf != null) {
            List<byte[]> frames = buf.recentDecodedVideoFrames();
            if (!frames.isEmpty()) {
                return SyntheticMediaCodec.buildFragmentedMp4(frames, 10, false);
            }
        }
        var zlm = registry.zlmStream(sessionId);
        if (zlm != null) {
            byte[] live = ZlmFmp4Reader.readClip(zlm.liveFmp4Uri(), 6, Duration.ofSeconds(2), 2 * 1024 * 1024);
            if (live != null && live.length > 0) return live;
            return zlm.cachedInitialClip();
        }
        return null;
    }

    @Override
    public void controlSession(String sessionId, String action, ObjectNode body) {
        ActiveSession s = activeSessions.get(sessionId);
        if (s == null) throw V2Exception.unprocessable("PRECONDITION", "回放会话未建立或已结束", "核对当前会话");
        s.control(action, body);
    }

    private static V2Exception unsupportedControl() {
        return V2Exception.unprocessable("UNSUPPORTED", "该会话不支持所选回放控制", "核对媒体类型和协议能力");
    }

    private static V2Exception unconfirmedControl() {
        return V2Exception.of(422, "OBSERVATION_MISSING", "未确认回放控制结果", "SIGNAL", true, "核对会话状态和协议应答");
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (String sid : List.copyOf(activeSessions.keySet())) {
            ActiveSession s = activeSessions.remove(sid);
            if (s != null) {
                try { s.stop(false, null); } catch (RuntimeException ignored) {}
            }
        }
        sessionWireSteps.clear();
    }

    public int activeSessionCount() { return activeSessions.size(); }

    private String resolveReceiverBindIp(LoopbackProtocolRegistry.PeerEndpoint upperPeer) {
        String bindIp = (upperPeer == null || upperPeer.bindIp() == null || upperPeer.bindIp().isBlank())
                ? "127.0.0.1" : upperPeer.bindIp().strip();
        try {
            registry.policy().validateBindAddress(bindIp, "/network/bindIp");
        } catch (V2Exception denied) {
            return null;
        }
        if ("0.0.0.0".equals(bindIp)) {
            String adv = upperPeer == null ? null : upperPeer.advertisedIp();
            if (adv != null && !adv.isBlank() && !"0.0.0.0".equals(adv)
                    && registry.policy().isHostAllowed(adv) && registry.policy().isLocalInterfaceIp(adv)) {
                return adv;
            }
            return "0.0.0.0";
        }
        return bindIp;
    }

    private String resolveExternalDeviceGbId(SessionContext ctx) {
        if (ctx.remoteGbId() != null && ctx.remoteGbId().matches("[0-9]{20}")) return ctx.remoteGbId();
        if (ctx.deviceId() != null) {
            ObjectNode cfg = registry.lookupPeerConfig(ctx.deviceId());
            if (cfg != null) {
                String gb = cfg.path("gbId").asText("");
                if (gb.matches("[0-9]{20}")) return gb;
            }
            if (ctx.deviceId().matches("[0-9]{20}")) return ctx.deviceId();
        }
        return null;
    }

    private String resolveExternalChannelGbId(SessionContext ctx) {
        if (ctx.channelGbId() != null && ctx.channelGbId().matches("[0-9]{20}")) return ctx.channelGbId();
        if (ctx.channelId() != null && ctx.channelId().matches("[0-9]{20}")) return ctx.channelId();
        return null;
    }

    private String resolveChannelGbId(SessionContext ctx) {
        var bridge = registry.stateBridge();
        if (bridge == null) return null;
        String code = null;
        for (JsonNode channel : bridge.grantedChannels(ctx.deviceId(), ctx.peerId())) {
            if (!ctx.channelId().equals(channel.path("channelId").asText())) continue;
            if (code != null || !channel.path("gbId").asText().matches("[0-9]{20}")) return null;
            code = channel.path("gbId").asText();
        }
        return code;
    }

    private static long elapsedMs(long startNs) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
    }
}
