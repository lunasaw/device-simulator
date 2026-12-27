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
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.Observation.signalFailed;

/** Local SIP/RTSP signalling and receiver observations. No sender, decoder or player is attached here. */
public final class LoopbackMediaSessionGateway implements MediaSessionGateway {
    private final LoopbackProtocolRegistry registry;
    private final Map<String, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, List<WireStep>> sessionWireSteps = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private interface ActiveSession {
        boolean stopAndConfirmRemote(Consumer<WireStep> trace);
        void control(String action, ObjectNode body);
    }

    public LoopbackMediaSessionGateway(LoopbackProtocolRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
    }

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
        if (!"builtin".equalsIgnoreCase(registry.deploymentProps().getProperty("v2.media.engine", "builtin"))) {
            return signalFailed("UNSUPPORTED", "当前网关仅支持内置媒体引擎", signalOnly);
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
            public boolean stopAndConfirmRemote(Consumer<WireStep> trace) {
                if (socket != null) {
                    closeReceiver(socket);
                    registry.removeSessionBuffer(buffer);
                }
                return endDialog(upper, dialogId, trace);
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
        if (ep == null || ctx.peerId() == null || registry.isNetworkDown(ctx.deviceId())) {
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
        }

        if (!currentOnvifRoute(ctx, ep, profiles, selected)) {
            return signalFailed("PRECONDITION", "ONVIF 端点或 Profile 已发生变化", false);
        }
        boolean useUdp = "RTSP_UDP".equals(ctx.transport());
        LoopbackSipSupport.RtspClientHandle rtsp;
        try {
            rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, useUdp, Math.max(800, Math.min(ctx.observationMs(), 3000)), registry.policy());
            registry.onSocketOpened();
            boolean accepted = false;
            try {
                rtsp.setupAndPlay();
                accepted = currentOnvifRoute(ctx, ep, profiles, selected);
                if (!accepted) return signalFailed("PRECONDITION", "RTSP 建连期间 ONVIF 端点已变更", false);
            } finally {
                if (!accepted) {
                    try { rtsp.teardown(); } finally { registry.onSocketClosed(); }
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
        activeSessions.put(ctx.sessionId(), new ActiveSession() {
            @Override
            public boolean stopAndConfirmRemote(Consumer<WireStep> trace) {
                try {
                    return rtsp.teardown();
                } catch (RuntimeException ex) {
                    rtsp.close();
                    return false;
                } finally {
                    registry.onSocketClosed();
                    registry.removeSessionBuffer(buf);
                }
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
        Observation result = complete ? Observation.firstPacketTimeout(0, 0, ctx.observationMs())
                : Observation.receiverOnly(packets, buf.recvBytes.get(), sampleMs);
        result.stages().get(0).put("elapsedMs", signalMs);
        if (packets > 0 && result.receiver() != null && !complete) {
            if (firstPacketNs != 0) {
                result.stages().get(2).put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(firstPacketNs - startNs));
            }
            boolean demux = buf.lastDecodedVideo() != null;
            String track = "GB28181".equals(ctx.protocol()) ? "PS/H.264" : "H.264";
            String message = "RTP " + track + " 接收 " + packets + " 包" + (demux ? "，已解复用完整编码单元" : "");
            steps.add(new WireStep("DEVICE", "PEER", "RECEIVED", "RTP", message,
                    (long) sampleMs, null, demux ? "DEMUX" : null));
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
        ActiveSession s = activeSessions.remove(sessionId);
        boolean remoteConfirmed = false;
        List<WireStep> stopSteps = new CopyOnWriteArrayList<>();
        if (s != null) {
            boolean ok = s.stopAndConfirmRemote(stopSteps::add);
            remoteConfirmed = !external && ok;
        }
        if (!stopSteps.isEmpty()) {
            sessionWireSteps.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).addAll(stopSteps);
        }
        ObjectNode cleanup = StrictJson.obj()
                .put("local", s == null ? "NOT_NEEDED" : "RELEASED")
                .put("remote", remoteConfirmed ? "CONFIRMED" : "UNCONFIRMED")
                .put("restored", "NOT_NEEDED");
        cleanup.putArray("remaining");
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
        if (buf == null) return null;
        List<byte[]> frames = buf.recentDecodedVideoFrames();
        if (frames.isEmpty()) return null;
        return SyntheticMediaCodec.buildFragmentedMp4(frames, 10, false);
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
                try { s.stopAndConfirmRemote(null); } catch (RuntimeException ignored) {}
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
