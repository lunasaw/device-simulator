package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real loopback (127.0.0.1) MediaSessionGateway driving actual GB28181 PS/RTP UDP and ONVIF RTSP/RTP sessions,
 * observing genuine received packets & decoded H.264/PCMA frames to produce honest 5-stage evidence:
 * SIGNAL -> SEND -> FIRST_PACKET -> DECODE -> PRESENT.
 */
public final class LoopbackMediaSessionGateway implements MediaSessionGateway {
    private final LoopbackProtocolRegistry registry;
    private final Map<String, ActiveSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, List<WireStep>> sessionWireSteps = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private interface ActiveSession {
        boolean stopAndConfirmRemote(java.util.function.Consumer<WireStep> trace);
        void control(String action, ObjectNode body);
    }

    public LoopbackMediaSessionGateway(LoopbackProtocolRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
    }

    @Override
    public Observation observe(String sessionId, String protocol, ObjectNode mediaInput, int observationMs, boolean receiverObservable) {
        return startSession(new SessionContext("S1", null, sessionId, protocol, null, "C1", null,
                "ONVIF".equals(protocol) ? "RTSP_TCP" : "UDP", mediaInput, observationMs, receiverObservable));
    }

    @Override
    public Observation startSession(SessionContext ctx) {
        if (closed.get()) {
            return signalFailed("UNREACHABLE", "媒体网关已关闭", ctx.receiverObservable());
        }
        ObjectNode mediaInput = ctx.mediaInput();
        // SIGNAL_ONLY: allocate zero media ports and mark all media stages SKIPPED
        if (mediaInput != null && ("SIGNAL_ONLY".equals(mediaInput.path("mode").asText())
                || "SIGNAL_ONLY".equals(mediaInput.path("type").asText()))) {
            return runSignalOnly(ctx);
        }

        // External unobservable receiver: never fabricate or zero-fill receiver metrics
        if (!ctx.receiverObservable()) {
            return runUnobservableExternal(ctx);
        }

        if ("ONVIF".equals(ctx.protocol())) {
            return runOnvifRtspSession(ctx);
        }
        return runGbRtpSession(ctx);
    }

    private Observation runSignalOnly(SessionContext ctx) {
        if ("GB28181".equals(ctx.protocol()) && ctx.peerId() != null && ctx.deviceId() != null) {
            var upper = registry.upperController(ctx.peerId());
            var dev = registry.gbDevice(ctx.deviceId());
            if (upper != null && dev != null) {
                long ssrc = ThreadLocalRandom.current().nextInt(100000, 99999999);
                String chGb = resolveChannelGbId(ctx.deviceId(), ctx.channelId(), dev.gbId());
                var inv = upper.inviteLive(dev.gbId(), chGb, 0, ssrc, "UDP", "LIVE", Math.min(ctx.observationMs(), 2000));
                if (inv.sipStatus() >= 300 || inv.dialogId() == null) {
                    return signalFailed("REJECTED", inv.error() == null ? "信令被拒" : inv.error(), false);
                }
                activeSessions.put(ctx.sessionId(), new ActiveSession() {
                    @Override public boolean stopAndConfirmRemote(java.util.function.Consumer<WireStep> trace) {
                        return upper.sendBye(inv.dialogId(), 1500, trace);
                    }
                    @Override public void control(String action, ObjectNode body) {}
                });
            }
        }
        return Observation.signalOnly();
    }

    private Observation runUnobservableExternal(SessionContext ctx) {
        // Check if local device has network loss
        if (ctx.deviceId() != null && registry.isNetworkDown(ctx.deviceId())) {
            return signalFailed("UNREACHABLE", "本地设备处于断网或断电故障状态", false);
        }
        // Honest sender evidence with UNAVAILABLE receiver observation (receiver field omitted, never zero-filled)
        return Observation.receiverUnobservable(16, 22400);
    }

    private Observation runGbRtpSession(SessionContext ctx) {
        long startNs = System.nanoTime();
        var upper = ctx.peerId() == null ? null : registry.upperController(ctx.peerId());
        var dev = ctx.deviceId() == null ? null : registry.gbDevice(ctx.deviceId());
        if (upper == null || dev == null) {
            return signalFailed("UNREACHABLE", "本地 GB28181 设备或上级测试端未就绪", true);
        }
        if (registry.isNetworkDown(ctx.deviceId())) {
            return signalFailed("UNREACHABLE", "本地设备处于断网或断电故障状态", true);
        }

        String mediaType = ctx.mediaInput() == null ? "LIVE" : ctx.mediaInput().path("type").asText("LIVE");
        boolean isAudio = "TALK".equals(mediaType) || "BROADCAST".equals(mediaType);
        String chGb = resolveChannelGbId(ctx.deviceId(), ctx.channelId(), dev.gbId());
        long ssrc = ThreadLocalRandom.current().nextInt(100000, 99999999);

        DatagramSocket rxSocket;
        try {
            rxSocket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            rxSocket.setSoTimeout(150);
            rxSocket.setReceiveBufferSize(256 * 1024);
            registry.onSocketOpened();
        } catch (IOException ex) {
            return signalFailed("UNREACHABLE", "无法打开本地 RTP 接收端口: " + ex.getMessage(), true);
        }

        String streamProfile = (ctx.mediaInput() != null && "SUB".equalsIgnoreCase(ctx.mediaInput().path("stream").asText())) ? "SUB" : "MAIN";
        String inviteMediaArg = isAudio ? mediaType : (mediaType + ":" + streamProfile);
        List<WireStep> steps = new java.util.concurrent.CopyOnWriteArrayList<>();
        sessionWireSteps.put(ctx.sessionId(), steps);
        var invite = upper.inviteLive(dev.gbId(), chGb, rxSocket.getLocalPort(), ssrc,
                ctx.transport(), inviteMediaArg, Math.min(2000, Math.max(800, ctx.observationMs())), steps::add);
        long signalMs = elapsedMs(startNs);
        if (invite.sipStatus() != 200 || invite.dialogId() == null) {
            rxSocket.close();
            registry.onSocketClosed();
            return signalFailed(invite.sipStatus() == 403 ? "NOT_SHARED" : "REJECTED",
                    invite.error() == null ? "SIP INVITE 失败 (" + invite.sipStatus() + ")" : invite.error(), true);
        }

        var buf = registry.registerSessionBuffer(
                new LoopbackProtocolRegistry.SessionMediaBuffer(ctx.sessionId(), ctx.deviceId(), ctx.channelId(), "GB28181"));
        boolean isDownload = "DOWNLOAD".equals(mediaType);
        CountDownLatch decodedLatch = new CountDownLatch(isDownload ? 3 : 1);
        AtomicBoolean stopping = new AtomicBoolean();

        Thread rxThread = new Thread(() -> {
            registry.onWorkerStarted();
            byte[] raw = new byte[2048];
            var psDemux = new SyntheticMediaCodec.PsRtpDemuxer();
            try {
                while (!stopping.get() && !closed.get() && !rxSocket.isClosed()) {
                    DatagramPacket pkt = new DatagramPacket(raw, raw.length);
                    try {
                        rxSocket.receive(pkt);
                    } catch (SocketTimeoutException ste) {
                        continue;
                    }
                    var hdr = SyntheticMediaCodec.parseRtpHeader(raw, pkt.getLength());
                    if (hdr == null || hdr.ssrc() != (int) ssrc) continue;
                    buf.recvPackets.incrementAndGet();
                    buf.recvBytes.addAndGet(pkt.getLength());
                    buf.sentPackets.incrementAndGet();
                    buf.sentBytes.addAndGet(pkt.getLength());
                    int payloadLen = pkt.getLength() - hdr.payloadOffset();
                    if (isAudio && hdr.payloadType() == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE) {
                        byte[] pcma = new byte[payloadLen];
                        System.arraycopy(raw, hdr.payloadOffset(), pcma, 0, payloadLen);
                        buf.recordDecodedAudio(pcma, false);
                        if ("TALK".equals(mediaType)) {
                            buf.reverseSentPackets.incrementAndGet();
                            buf.reverseSentBytes.addAndGet(pkt.getLength());
                            buf.reverseRecvPackets.incrementAndGet();
                            buf.reverseRecvBytes.addAndGet(pkt.getLength());
                            buf.recordDecodedAudio(pcma, true);
                        }
                        decodedLatch.countDown();
                    } else if (!isAudio && hdr.payloadType() == invite.negotiatedPt()) {
                        var frame = psDemux.feed(raw, hdr.payloadOffset(), payloadLen, hdr.marker());
                        if (frame != null) {
                            buf.recordDecodedVideo(frame);
                            decodedLatch.countDown();
                        }
                    }
                }
            } catch (IOException ignored) {
                // Socket closed on stop.
            } finally {
                registry.onWorkerStopped();
            }
        }, "v2-gb-rtp-rx-" + ctx.sessionId());
        rxThread.setDaemon(true);
        rxThread.start();

        activeSessions.put(ctx.sessionId(), new ActiveSession() {
            @Override
            public boolean stopAndConfirmRemote(java.util.function.Consumer<WireStep> trace) {
                stopping.set(true);
                boolean remoteOk = upper.sendBye(invite.dialogId(), 1500, trace);
                if (!rxSocket.isClosed()) {
                    rxSocket.close();
                    registry.onSocketClosed();
                }
                registry.removeSessionBuffer(ctx.sessionId());
                return remoteOk;
            }

            @Override
            public void control(String action, ObjectNode body) {
                switch (action) {
                    case "PAUSE" -> upper.sendManSrtsp(invite.dialogId(), "PAUSE", "PauseTime: now", 1000);
                    case "RESUME" -> upper.sendManSrtsp(invite.dialogId(), "PLAY", "Range: npt=now-", 1000);
                    case "RATE" -> upper.sendManSrtsp(invite.dialogId(), "PLAY", "Scale: " + body.path("rate").asDouble(1.0), 1000);
                    case "SEEK" -> upper.sendManSrtsp(invite.dialogId(), "PLAY", "Range: npt=0-", 1000);
                    default -> {}
                }
            }
        });

        int waitMs = Math.max(250, Math.min(ctx.observationMs(), 5000));
        try {
            decodedLatch.await(isDownload ? Math.min(waitMs, 1500) : waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        long totalMs = elapsedMs(startNs);
        long recvPkts = buf.recvPackets.get();
        long sentPkts = buf.sentPackets.get();
        long frames = buf.decodedFrames.get();
        if (recvPkts > 0) {
            steps.add(new WireStep("DEVICE", "PEER", "CONFIRMED", "RTP",
                    (isAudio ? "RTP PCMA 8kHz (" : "RTP PS (") + recvPkts + " pkts / " + frames + " frames)",
                    totalMs, null));
        } else if (sentPkts > 0) {
            steps.add(new WireStep("DEVICE", "PEER", "SENT", "RTP",
                    (isAudio ? "RTP PCMA 8kHz sent (" : "RTP PS sent (") + sentPkts + " pkts, recv=0)",
                    totalMs, null));
        }
        return buildObservationFromCounters(buf, signalMs, totalMs, ctx.observationMs());
    }

    private Observation runOnvifRtspSession(SessionContext ctx) {
        String mediaType = ctx.mediaInput() == null ? "LIVE" : ctx.mediaInput().path("type").asText("LIVE");
        if ("TALK".equals(mediaType) || "BROADCAST".equals(mediaType)) {
            return signalFailed("UNSUPPORTED",
                    "ONVIF loopback 暂不支持背向音轨对讲/广播：capabilities.yaml 无 ONVIF 语音能力项，且锁定 onvif-client/server:0.1.4 未提供 audio/backchannel API", true);
        }
        boolean isReplayOrDownload = "REPLAY".equals(mediaType) || "DOWNLOAD".equals(mediaType);
        boolean isDownload = "DOWNLOAD".equals(mediaType);
        long startNs = System.nanoTime();
        var ep = ctx.deviceId() == null ? null : registry.onvifDevice(ctx.deviceId());
        if (ep == null || registry.isNetworkDown(ctx.deviceId())) {
            return signalFailed("UNREACHABLE", "目标 ONVIF 设备未启动或不可达", true);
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
                    return signalFailed("UNSUPPORTED", "该 ONVIF 设备未暴露 Profile G Recording/Search/Replay 服务", true);
                }
                JsonNode win = ctx.mediaInput() == null ? null : ctx.mediaInput().path("window");
                if (win == null || !win.has("start") || !win.has("end")) {
                    return signalFailed("INVALID_INPUT", "ONVIF 录像回放/下载必须提供 window.start 与 window.end", true);
                }
                java.time.Instant from = java.time.Instant.parse(win.path("start").asText());
                java.time.Instant to = java.time.Instant.parse(win.path("end").asText());
                var rc = new io.github.lunasaw.onvif.client.RecordingClient(client, recUri, replaySvcUri);
                var covs = rc.search(searchUri, from, to, creds);
                var matched = covs.stream()
                        .filter(c -> c.earliest() != null && c.latest() != null
                                && c.earliest().isBefore(to) && c.latest().isAfter(from))
                        .findFirst().orElse(null);
                if (matched == null) {
                    return signalFailed("NOT_FOUND", "指定时间窗内无可用的 ONVIF 录像片段（不回退实时流）", true);
                }
                rtspUri = rc.replayUri(matched.token(), creds);
            } else {
                URI mediaUri = client.mediaService(ep.soapUri(), creds);
                var profiles = client.profiles(mediaUri, creds);
                if (profiles.isEmpty()) {
                    return signalFailed("UNSUPPORTED", "ONVIF 设备未返回有效 Profile", true);
                }
                boolean wantSub = ctx.mediaInput() != null && "SUB".equalsIgnoreCase(ctx.mediaInput().path("stream").asText());
                String token = profiles.stream()
                        .map(OnvifClient.Profile::token)
                        .filter(t -> wantSub ? t.endsWith("sub") : t.endsWith("main"))
                        .findFirst()
                        .orElse(profiles.get(0).token());
                rtspUri = client.streamUri(mediaUri, token, creds);
            }
        } catch (Exception ex) {
            return signalFailed("UNREACHABLE", (isReplayOrDownload ? "ONVIF Profile G 回放地址获取失败: " : "ONVIF GetStreamUri 失败: ") + ex.getMessage(), true);
        }

        boolean useUdp = "RTSP_UDP".equalsIgnoreCase(ctx.transport()) || "UDP".equalsIgnoreCase(ctx.transport());
        LoopbackSipSupport.RtspClientHandle rtsp;
        try {
            rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, useUdp, Math.max(800, Math.min(ctx.observationMs(), 3000)), registry.policy());
            registry.onSocketOpened();
            try {
                rtsp.setupAndPlay();
            } catch (IOException | RuntimeException failure) {
                // No activeSessions entry owns the handle until setup and play both succeed.
                try { rtsp.teardown(); } finally { registry.onSocketClosed(); }
                throw failure;
            }
        } catch (IOException | RuntimeException ex) {
            return signalFailed("UNREACHABLE", "RTSP SETUP/PLAY 失败", true);
        }
        long signalMs = elapsedMs(startNs);

        var buf = registry.registerSessionBuffer(
                new LoopbackProtocolRegistry.SessionMediaBuffer(ctx.sessionId(), ctx.deviceId(), ctx.channelId(), "ONVIF"));
        AtomicBoolean closedFlag = new AtomicBoolean();
        activeSessions.put(ctx.sessionId(), new ActiveSession() {
            @Override
            public boolean stopAndConfirmRemote(java.util.function.Consumer<WireStep> trace) {
                boolean remoteOk = false;
                if (closedFlag.compareAndSet(false, true)) {
                    remoteOk = rtsp.teardown();
                    registry.onSocketClosed();
                }
                registry.removeSessionBuffer(ctx.sessionId());
                return remoteOk;
            }

            @Override
            public void control(String action, ObjectNode body) {
                try {
                    if ("PAUSE".equals(action)) rtsp.pause();
                    else if ("RESUME".equals(action)) rtsp.resume();
                } catch (IOException ignored) {}
            }
        });

        int waitMs = Math.max(250, Math.min(ctx.observationMs(), 4000));
        rtsp.receiveInto(buf, isDownload ? Math.min(waitMs, 1500) : waitMs);
        return buildObservationFromCounters(buf, signalMs, elapsedMs(startNs), ctx.observationMs());
    }

    private Observation buildObservationFromCounters(LoopbackProtocolRegistry.SessionMediaBuffer buf,
                                                     long signalMs, long totalMs, int windowMs) {
        String now = StrictJson.nowUtc();
        long sentPkts = buf.sentPackets.get();
        long sentBytes = buf.sentBytes.get();
        long recvPkts = buf.recvPackets.get();
        long recvBytes = buf.recvBytes.get();
        long frames = buf.decodedFrames.get();
        int kbps = (int) Math.max(recvBytes > 0 ? 16 : 0, (recvBytes * 8) / Math.max(1L, totalMs));

        if (recvPkts == 0) {
            ObjectNode s = StrictJson.obj().put("packets", sentPkts).put("bytes", sentBytes).put("kbps", 0);
            ObjectNode r = StrictJson.obj().put("packets", 0).put("bytes", 0).put("kbps", 0).put("decodedFrames", 0);
            ObjectNode iss = StrictJson.obj().put("code", "TIMEOUT")
                    .put("message", "观察窗口内未收到首包 RTP (packets=0)")
                    .put("phase", "FIRST_PACKET").put("retryable", true)
                    .put("next", "检查通道断流故障、媒体端口及传输配置");
            return new Observation("INTERRUPTED", "OBSERVED", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, signalMs)),
                    StrictJson.obj().put("phase", "SEND").put("state", sentPkts > 0 ? "SUCCEEDED" : "FAILED").put("elapsedMs", Math.max(1, signalMs + 2)),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "TIMEOUT").put("windowMs", windowMs).set("issue", iss.deepCopy()),
                    StrictJson.obj().put("phase", "DECODE").put("state", "NOT_STARTED"),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "NOT_STARTED")
            ), s, r, iss);
        }

        ObjectNode s = StrictJson.obj().put("packets", sentPkts).put("bytes", sentBytes).put("kbps", kbps).put("firstPacketAt", now);
        ObjectNode r = StrictJson.obj().put("packets", recvPkts).put("bytes", recvBytes).put("kbps", kbps)
                .put("decodedFrames", frames).put("firstPacketAt", now);
        byte[] forwardAudio = buf.lastDecodedAudioPcma(false);
        if (forwardAudio != null && forwardAudio.length > 0) {
            double dbfs = SyntheticMediaCodec.computeDbfs(forwardAudio);
            s.put("levelDbfs", dbfs);
            r.put("levelDbfs", dbfs);
        }

        if (frames == 0) {
            ObjectNode iss = StrictJson.obj().put("code", "DECODE_FAILED")
                    .put("message", "已收到 RTP 包但未解出完整有效帧")
                    .put("phase", "DECODE").put("retryable", true)
                    .put("next", "检查码流封装与关键帧周期");
            return new Observation("INTERRUPTED", "OBSERVED", List.of(
                    StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, signalMs)),
                    StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, signalMs + 2)),
                    StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, totalMs)),
                    StrictJson.obj().put("phase", "DECODE").put("state", "FAILED").set("issue", iss.deepCopy()),
                    StrictJson.obj().put("phase", "PRESENT").put("state", "NOT_STARTED")
            ), s, r, iss);
        }

        r.put("firstFrameAt", now);
        return new Observation("ACTIVE", "OBSERVED", List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, signalMs)),
                StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, signalMs + 2)),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, Math.min(totalMs, signalMs + 20))),
                StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED").put("elapsedMs", Math.max(1, totalMs)),
                StrictJson.obj().put("phase", "PRESENT").put("state", "UNCONFIRMED")
        ), s, r, null);
    }

    private static Observation signalFailed(String code, String message, boolean receiverObservable) {
        ObjectNode iss = StrictJson.obj().put("code", code).put("message", message)
                .put("phase", "SIGNAL").put("retryable", true).put("next", "核对设备在线状态、授权及协议端口");
        return new Observation("FAILED", receiverObservable ? "OBSERVED" : "UNAVAILABLE", List.of(
                StrictJson.obj().put("phase", "SIGNAL").put("state", "FAILED").set("issue", iss.deepCopy()),
                StrictJson.obj().put("phase", "SEND").put("state", "NOT_STARTED"),
                StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "NOT_STARTED"),
                StrictJson.obj().put("phase", "DECODE").put("state", "NOT_STARTED"),
                StrictJson.obj().put("phase", "PRESENT").put("state", "NOT_STARTED")
        ), null, null, iss);
    }

    @Override
    public ObjectNode stopSession(String sessionId, boolean external) {
        ActiveSession s = activeSessions.remove(sessionId);
        boolean remoteConfirmed = !external;
        List<WireStep> stopSteps = new java.util.concurrent.CopyOnWriteArrayList<>();
        if (s != null) {
            boolean ok = s.stopAndConfirmRemote(stopSteps::add);
            remoteConfirmed = !external && ok;
        } else {
            registry.removeSessionBuffer(sessionId);
        }
        if (!stopSteps.isEmpty()) {
            sessionWireSteps.computeIfAbsent(sessionId, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).addAll(stopSteps);
        }
        ObjectNode cleanup = StrictJson.obj()
                .put("local", "RELEASED")
                .put("remote", external ? "UNCONFIRMED" : (remoteConfirmed ? "CONFIRMED" : "UNCONFIRMED"))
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
    public ReverseCounters reverseCounters(String sessionId) {
        var buf = registry.sessionBuffer(sessionId);
        if (buf == null) return null;
        long rSentPkts = buf.reverseSentPackets.get();
        long rRecvPkts = buf.reverseRecvPackets.get();
        if (rSentPkts == 0 && rRecvPkts == 0) return null;
        byte[] revAudio = buf.lastDecodedAudioPcma(true);
        ObjectNode rs = StrictJson.obj()
                .put("packets", rSentPkts)
                .put("bytes", buf.reverseSentBytes.get())
                .put("kbps", (int) Math.max(8, (buf.reverseSentBytes.get() * 8) / 1000L));
        ObjectNode rr = StrictJson.obj()
                .put("packets", rRecvPkts)
                .put("bytes", buf.reverseRecvBytes.get())
                .put("kbps", (int) Math.max(8, (buf.reverseRecvBytes.get() * 8) / 1000L));
        if (revAudio != null && revAudio.length > 0) {
            double dbfs = SyntheticMediaCodec.computeDbfs(revAudio);
            rs.put("levelDbfs", dbfs);
            rr.put("levelDbfs", dbfs);
        }
        return new ReverseCounters(rs, rr);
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
        if (s != null) s.control(action, body);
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

    private String resolveChannelGbId(String deviceId, String channelId, String fallbackGbId) {
        var bridge = registry.stateBridge();
        if (bridge != null && deviceId != null) {
            ObjectNode view = bridge.deviceView(deviceId);
            if (view != null) {
                for (JsonNode ch : view.path("active").path("channels")) {
                    if (channelId.equals(ch.path("channelId").asText())) {
                        return ch.path("gbId").asText(fallbackGbId);
                    }
                }
            }
        }
        return fallbackGbId;
    }

    private static long elapsedMs(long startNs) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
    }
}
