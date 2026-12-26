package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.server.DeviceManagement;
import io.github.lunasaw.onvif.server.EventSource;
import io.github.lunasaw.onvif.server.MediaProvider;
import io.github.lunasaw.onvif.server.OnvifServer;
import io.github.lunasaw.onvif.server.OnvifServerGroup;
import io.github.lunasaw.onvif.server.PtzPort;
import io.github.lunasaw.onvif.server.RecordingProvider;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.Header;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Real loopback (127.0.0.1) DeviceProtocolGateway bridging V2 devices to Sip-Proxy 1.8.12 (GB28181 multi-upper)
 * and Onvif-Proxy 0.1.4 (OnvifServer / OnvifServerGroup + shared PTZ/Events/Media providers + LoopbackRtspServer).
 */
public final class LoopbackDeviceProtocolGateway implements DeviceProtocolGateway {
    private static final int SIP_TX_TIMEOUT_MS = 2000;
    private static final int KEEPALIVE_PERIOD_MS = 3000;

    private final LoopbackProtocolRegistry registry;
    private final Map<String, GbDeviceRuntime> gbRuntimes = new ConcurrentHashMap<>();
    private final Map<String, OnvifDeviceRuntime> onvifRuntimes = new ConcurrentHashMap<>();
    private final Map<String, SharedOnvifGroup> sharedGroups = new HashMap<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile LoopbackRtspServer rtspServer;

    private static final class SharedOnvifGroup {
        final OnvifServerGroup group;
        int refs;
        SharedOnvifGroup(int port) throws IOException {
            this.group = new OnvifServerGroup(port, 32, 8);
        }
    }

    public LoopbackDeviceProtocolGateway(LoopbackProtocolRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
        this.scheduler = new ScheduledThreadPoolExecutor(3, r -> {
            Thread t = new Thread(r, "v2-dev-proto");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
    }

    @Override
    public void attachStateBridge(DeviceStateBridge bridge) {
        registry.attachStateBridge(bridge);
    }

    private synchronized LoopbackRtspServer ensureRtspServer() throws IOException {
        if (rtspServer == null) {
            rtspServer = new LoopbackRtspServer(registry);
        }
        return rtspServer;
    }

    @Override
    public synchronized void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long generation) {
        if (closed.get()) throw new IllegalStateException("DeviceProtocolGateway is closed");
        if ("GB28181".equals(protocol)) {
            startOrUpdateGb(deviceId, activeConfig, generation);
        } else if ("ONVIF".equals(protocol)) {
            startOrUpdateOnvif(deviceId, activeConfig, generation);
        } else {
            throw new IllegalArgumentException("Unsupported protocol: " + protocol);
        }
    }

    @Override
    public synchronized void stopProtocol(String deviceId, String protocol, long generation) {
        if ("GB28181".equals(protocol)) {
            GbDeviceRuntime rt = gbRuntimes.remove(deviceId);
            if (rt != null) rt.close();
            registry.unregisterGbDevice(deviceId);
        } else if ("ONVIF".equals(protocol)) {
            OnvifDeviceRuntime rt = onvifRuntimes.remove(deviceId);
            if (rt != null) rt.close();
            registry.unregisterOnvifDevice(deviceId);
            LoopbackRtspServer rs = rtspServer;
            if (rs != null) rs.unpublishDevice(deviceId);
        }
    }

    @Override
    public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long generation) {
        RegistrationEvidence ev = registerBindingDetailed(deviceId, bindingId, upper, generation);
        return new RegistrationResult(ev.state(), ev.heartbeat(), ev.issue());
    }

    @Override
    public RegistrationEvidence registerBindingDetailed(String deviceId, String bindingId, ObjectNode upper, long generation) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt == null) {
            ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "设备 GB28181 协议栈未运行")
                    .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动设备 GB28181 协议");
            return new RegistrationEvidence("IDLE", "NONE", iss, "LOCAL", null, null, null, null);
        }
        return rt.registerBindingDetailed(bindingId, upper, generation);
    }

    @Override
    public void unregisterBinding(String deviceId, String bindingId, long generation) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt != null) rt.unregisterBinding(bindingId, generation);
    }

    @Override
    public RegistrationEvidence unregisterBindingDetailed(String deviceId, String bindingId, long generation) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt == null) {
            return new RegistrationEvidence("MANUAL_OFF", "NONE", null, "LOCAL", null, 0, null, null);
        }
        return rt.unregisterBindingDetailed(bindingId, generation);
    }

    @Override
    public void setBindingHeartbeatPaused(String deviceId, String bindingId, boolean paused, long generation) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt != null) rt.setHeartbeatPaused(bindingId, paused);
    }

    @Override
    public List<ObjectNode> deliverAlarm(String sceneId, String deviceId, String channelId,
                                         ObjectNode alarm, List<ObjectNode> registeredBindings) {
        List<AlarmDeliveryEvidence> detailed = deliverAlarmDetailed(sceneId, deviceId, channelId, alarm, registeredBindings);
        List<ObjectNode> deliveries = new ArrayList<>();
        for (AlarmDeliveryEvidence ev : detailed) {
            ObjectNode d = StrictJson.obj()
                    .put("protocol", ev.protocol())
                    .put("state", ev.state())
                    .put("sentAt", ev.sentAt());
            d.set("target", StrictJson.obj().put("kind", "PEER").put("id", ev.peerId()).put("sceneId", sceneId));
            deliveries.add(d);
        }
        return deliveries;
    }

    @Override
    public List<AlarmDeliveryEvidence> deliverAlarmDetailed(String sceneId, String deviceId, String channelId,
                                                            ObjectNode alarm, List<ObjectNode> registeredBindings) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        OnvifDeviceRuntime ort = onvifRuntimes.get(deviceId);
        if (ort != null) ort.recordAlarmAndNotify(channelId, alarm);
        List<AlarmDeliveryEvidence> deliveries = new ArrayList<>();
        if (rt != null && registeredBindings != null) {
            for (ObjectNode b : registeredBindings) {
                if (!"REGISTERED".equals(b.path("state").asText())) continue;
                String bid = b.path("bindingId").asText();
                String peerId = b.path("peerId").asText();
                deliveries.add(rt.sendAlarmNotifyDetailed(bid, peerId, channelId, alarm));
            }
        }
        return deliveries;
    }

    @Override
    public void onPhysicalChange(String deviceId, String kind, String channelId, ObjectNode detail) {
        OnvifDeviceRuntime ort = onvifRuntimes.get(deviceId);
        if (ort != null && "alarm".equals(kind) && detail != null && "CLEARED".equals(detail.path("state").asText())) {
            ort.clearAlarmAndNotify(channelId, detail.path("alarmId").asText(""));
        } else if (ort != null && ("alarm".equals(kind) || "channel".equals(kind))) {
            ort.notifyEventChanged();
        }
        if ("fault".equals(kind) && detail != null) {
            String faultType = detail.path("type").asText();
            boolean active = detail.path("active").asBoolean(false);
            if ("STREAM_LOSS".equals(faultType) || "NETWORK_LOSS".equals(faultType) || "POWER_LOSS".equals(faultType)) {
                registry.markChannelStreamLoss(deviceId, channelId, active);
            }
        }
    }

    @Override
    public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long generation) {
        List<ObjectNode> stages = new ArrayList<>();
        String[] phases = {"DISCOVERY", "AUTH", "PROFILE", "STREAM_URI", "SETUP", "FIRST_PACKET", "DECODE"};
        LoopbackProtocolRegistry.OnvifDeviceEndpoint ipc = registry.onvifDevice(ipcId);
        if (ipc == null) {
            return failFrom(stages, phases, 0, "UNREACHABLE", "源 IPC 未启动 ONVIF 服务");
        }
        if (registry.isNetworkDown(ipcId)) {
            return failFrom(stages, phases, 0, "UNREACHABLE", "源 IPC 网络故障或断电");
        }
        // 1. DISCOVERY (real WS-Discovery unicast)
        URI soapUri;
        try {
            var found = new Discovery().unicast(ipc.discoveryAddress(), Duration.ofMillis(800));
            if (found.isEmpty()) {
                return failFrom(stages, phases, 0, "UNREACHABLE", "WS-Discovery 单播未收到 ProbeMatches");
            }
            soapUri = found.get(0).deviceService();
            stages.add(StrictJson.obj().put("phase", "DISCOVERY").put("state", "SUCCEEDED"));
        } catch (Exception ex) {
            return failFrom(stages, phases, 0, "UNREACHABLE", "WS-Discovery 失败: " + ex.getMessage());
        }

        // 2. AUTH (real SOAP GetDeviceInformation)
        OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ipc.digestAuth());
        OnvifClient.Credentials creds = (ipc.username() != null && !ipc.username().isBlank())
                ? new OnvifClient.Credentials(ipc.username(), ipc.password()) : null;
        try {
            var info = client.deviceInformation(soapUri, creds);
            if (info == null || info.serial() == null || info.serial().isBlank()) {
                return failFrom(stages, phases, 1, "AUTH_FAILED", "ONVIF GetDeviceInformation 身份为空");
            }
            stages.add(StrictJson.obj().put("phase", "AUTH").put("state", "SUCCEEDED"));
        } catch (Exception ex) {
            return failFrom(stages, phases, 1, "AUTH_FAILED", "ONVIF 鉴权或设备信息读取失败: " + ex.getMessage());
        }

        // 3. PROFILE (real SOAP GetProfiles)
        String profileToken;
        URI mediaUri;
        try {
            mediaUri = client.mediaService(soapUri, creds);
            var profiles = client.profiles(mediaUri, creds);
            if (profiles.isEmpty()) {
                return failFrom(stages, phases, 2, "UNSUPPORTED", "ONVIF 设备未返回任何 Media Profile");
            }
            profileToken = profiles.get(0).token();
            stages.add(StrictJson.obj().put("phase", "PROFILE").put("state", "SUCCEEDED"));
        } catch (Exception ex) {
            return failFrom(stages, phases, 2, "UNREACHABLE", "ONVIF GetProfiles 失败: " + ex.getMessage());
        }

        // 4. STREAM_URI (real SOAP GetStreamUri)
        URI rtspUri;
        try {
            rtspUri = client.streamUri(mediaUri, profileToken, creds);
            if (rtspUri == null || !"rtsp".equalsIgnoreCase(rtspUri.getScheme())) {
                return failFrom(stages, phases, 3, "UNSUPPORTED", "ONVIF GetStreamUri 未返回合法 RTSP URI");
            }
            stages.add(StrictJson.obj().put("phase", "STREAM_URI").put("state", "SUCCEEDED"));
        } catch (Exception ex) {
            return failFrom(stages, phases, 3, "UNREACHABLE", "ONVIF GetStreamUri 失败: " + ex.getMessage());
        }

        // 5. SETUP + 6. FIRST_PACKET + 7. DECODE (real RTSP/1.0 TCP interleaved receive & H.264 decode)
        var probeBuf = new LoopbackProtocolRegistry.SessionMediaBuffer("probe-" + nvrId + "-" + channelId, ipcId, channelId, "ONVIF");
        try (var rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, false, 1200)) {
            rtsp.setupAndPlay();
            stages.add(StrictJson.obj().put("phase", "SETUP").put("state", "SUCCEEDED"));
            rtsp.receiveInto(probeBuf, 800);
            rtsp.teardown();
        } catch (Exception ex) {
            return failFrom(stages, phases, 4, "UNREACHABLE", "RTSP SETUP/PLAY 失败: " + ex.getMessage());
        }
        if (probeBuf.recvPackets.get() <= 0) {
            return failFrom(stages, phases, 5, "TIMEOUT", "RTSP 拉流未收到首包 RTP");
        }
        stages.add(StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED"));
        if (probeBuf.decodedFrames.get() <= 0) {
            return failFrom(stages, phases, 6, "DECODE_FAILED", "收到 RTP 但未解出有效 H.264 关键帧");
        }
        stages.add(StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED"));
        return stages;
    }

    private static List<ObjectNode> failFrom(List<ObjectNode> stages, String[] phases, int failIdx, String code, String msg) {
        ObjectNode iss = StrictJson.obj().put("code", code).put("message", msg)
                .put("phase", phases[failIdx]).put("retryable", true).put("next", "检查源 IPC 状态、凭据与 RTSP 链路");
        stages.add(StrictJson.obj().put("phase", phases[failIdx]).put("state", "FAILED").set("issue", iss));
        for (int i = failIdx + 1; i < phases.length; i++) {
            stages.add(StrictJson.obj().put("phase", phases[i]).put("state", "NOT_STARTED"));
        }
        return stages;
    }

    private void startOrUpdateGb(String deviceId, ObjectNode activeConfig, long generation) {
        GbDeviceRuntime existing = gbRuntimes.get(deviceId);
        String bindIp = resolveBindIp(activeConfig);
        Integer explicitPort = activeConfig.path("network").has("sipPort")
                ? activeConfig.path("network").path("sipPort").asInt() : null;
        String gbId = activeConfig.path("identity").path("gbId").asText("34020000001320000001");

        if (existing != null) {
            boolean networkChanged = !existing.bindIp.equals(bindIp)
                    || (explicitPort != null && explicitPort != existing.localPort)
                    || !existing.gbId.equals(gbId);
            if (!networkChanged) {
                // Minimal-impact hot update: keep socket and untouched bindings alive!
                existing.updateConfig(activeConfig, generation);
                return;
            }
            // Rebind: open new runtime FIRST so failure preserves existing listener for rollback!
            GbDeviceRuntime next = new GbDeviceRuntime(deviceId, gbId, bindIp, explicitPort == null ? 0 : explicitPort,
                    activeConfig, generation);
            gbRuntimes.put(deviceId, next);
            registry.registerGbDevice(next.endpoint());
            existing.close();
            return;
        }
        GbDeviceRuntime created = new GbDeviceRuntime(deviceId, gbId, bindIp, explicitPort == null ? 0 : explicitPort,
                activeConfig, generation);
        gbRuntimes.put(deviceId, created);
        registry.registerGbDevice(created.endpoint());
    }

    private void startOrUpdateOnvif(String deviceId, ObjectNode activeConfig, long generation) {
        OnvifDeviceRuntime existing = onvifRuntimes.get(deviceId);
        String configuredBindIp = resolveBindIp(activeConfig);
        JsonNode net = activeConfig.path("network");
        boolean shared = "SHARED_LISTENER".equals(net.path("mode").asText());
        String listenerId = shared ? net.path("listenerId").asText("default") : null;
        Integer explicitPort = net.has("onvifPort") ? net.path("onvifPort").asInt() : null;
        String epr = activeConfig.path("identity").path("onvifUuid").asText("urn:uuid:" + UUID.randomUUID());
        String onvifBindIp = resolveOnvifBindIp(configuredBindIp, activeConfig, shared);

        if (existing != null) {
            boolean listenerChanged = !existing.bindIp.equals(onvifBindIp)
                    || (explicitPort != null && explicitPort != existing.httpPort)
                    || existing.shared != shared
                    || !Objects.equals(existing.listenerId, listenerId)
                    || !existing.epr.equals(epr);
            if (!listenerChanged) {
                existing.updateConfig(activeConfig, generation);
                return;
            }
            // Bind new listener before closing old so apply failure triggers clean rollback!
            OnvifDeviceRuntime next = startOnvifRuntime(deviceId, onvifBindIp, explicitPort == null ? 0 : explicitPort,
                    shared, listenerId, epr, activeConfig, generation);
            onvifRuntimes.put(deviceId, next);
            registry.registerOnvifDevice(next.endpoint());
            existing.close();
            return;
        }
        OnvifDeviceRuntime created = startOnvifRuntime(deviceId, onvifBindIp, explicitPort == null ? 0 : explicitPort,
                shared, listenerId, epr, activeConfig, generation);
        onvifRuntimes.put(deviceId, created);
        registry.registerOnvifDevice(created.endpoint());
    }

    private String resolveOnvifBindIp(String configuredBindIp, ObjectNode activeConfig, boolean shared) {
        if (shared) {
            // OnvifServerGroup in onvif-server:0.1.4 binds 127.0.0.1 and rejects any other bind address.
            return "127.0.0.1";
        }
        if (isOnvifServerBindableIpv4(configuredBindIp)) {
            return configuredBindIp;
        }
        // onvif-server:0.1.4 rejects 0.0.0.0 (and non-loopback/non-RFC1918 IPs) in OnvifServer.localAddress().
        // Resolve a concrete bindable IPv4: prefer advertisedIp when it is a bindable local NIC IP, else 127.0.0.1.
        String advertised = registry.policy().resolveAdvertisedIp(configuredBindIp, activeConfig.path("network"));
        if (isOnvifServerBindableIpv4(advertised) && registry.policy().isLocalInterfaceIp(advertised)) {
            return advertised;
        }
        return "127.0.0.1";
    }

    private static boolean isOnvifServerBindableIpv4(String ip) {
        if (ip == null || ip.isBlank() || "0.0.0.0".equals(ip)) return false;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            int o0 = Integer.parseInt(parts[0]);
            int o1 = Integer.parseInt(parts[1]);
            int o2 = Integer.parseInt(parts[2]);
            int o3 = Integer.parseInt(parts[3]);
            if ((o0 | o1 | o2 | o3) < 0 || o0 > 255 || o1 > 255 || o2 > 255 || o3 > 255) return false;
            return o0 == 127
                    || o0 == 10
                    || (o0 == 172 && o1 >= 16 && o1 <= 31)
                    || (o0 == 192 && o1 == 168);
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private OnvifDeviceRuntime startOnvifRuntime(String deviceId, String bindIp, int httpPort, boolean shared,
                                                 String listenerId, String epr, ObjectNode activeConfig, long generation) {
        try {
            LoopbackRtspServer rtsp = ensureRtspServer();
            return new OnvifDeviceRuntime(deviceId, bindIp, httpPort, shared, listenerId, epr, activeConfig, generation, rtsp);
        } catch (IOException ex) {
            throw new IllegalStateException("ONVIF listener bind failed on " + bindIp + ":" + httpPort + ": " + ex.getMessage(), ex);
        }
    }

    private String resolveBindIp(ObjectNode activeConfig) {
        String ip = activeConfig.path("network").path("bindIp").asText("").strip();
        if (ip.isBlank()) ip = "0.0.0.0";
        registry.policy().validateBindAddress(ip, "/network/bindIp");
        return ip;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (GbDeviceRuntime rt : List.copyOf(gbRuntimes.values())) {
            try { rt.close(); } catch (RuntimeException ignored) {}
        }
        gbRuntimes.clear();
        for (OnvifDeviceRuntime rt : List.copyOf(onvifRuntimes.values())) {
            try { rt.close(); } catch (RuntimeException ignored) {}
        }
        onvifRuntimes.clear();
        synchronized (sharedGroups) {
            for (SharedOnvifGroup g : sharedGroups.values()) {
                try { g.group.close(); } catch (RuntimeException ignored) {}
            }
            sharedGroups.clear();
        }
        LoopbackRtspServer rs = rtspServer;
        rtspServer = null;
        if (rs != null) rs.close();
        scheduler.shutdownNow();
    }

    // ==================== GB28181 Multi-Upper Device Runtime ====================

    private final class GbDeviceRuntime implements AutoCloseable {
        final String deviceId;
        final String gbId;
        final String bindIp;
        final String advertisedIp;
        final int localPort;
        final DatagramSocket socket;
        volatile ObjectNode activeConfig;
        volatile long generation;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqCounter = new AtomicLong(1);
        private final AtomicLong snCounter = new AtomicLong(100);
        private final Map<LoopbackSipSupport.TxKey, CompletableFuture<Response>> pending = new ConcurrentHashMap<>();
        private final Map<String, BindingSession> bindings = new ConcurrentHashMap<>();
        private final Map<String, ActiveMediaDialog> dialogs = new ConcurrentHashMap<>();
        private final Thread rxThread;

        private final class BindingSession {
            final String bindingId;
            final String peerId;
            final String remoteHost;
            final int remotePort;
            final String serverId;
            final String password;
            final String regCallId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
            volatile boolean registered;
            volatile boolean manualOff;
            volatile boolean heartbeatPaused;
            volatile ScheduledFuture<?> keepaliveTask;

            BindingSession(String bindingId, String peerId, String remoteHost, int remotePort, String serverId, String password) {
                this.bindingId = bindingId;
                this.peerId = peerId;
                this.remoteHost = remoteHost;
                this.remotePort = remotePort;
                this.serverId = serverId;
                this.password = password;
            }

            void cancelKeepalive() {
                ScheduledFuture<?> f = keepaliveTask;
                keepaliveTask = null;
                if (f != null) f.cancel(false);
            }
        }

        private final class ActiveMediaDialog {
            final String callId;
            final String channelId;
            final String channelGbId;
            final String remoteHost;
            final int remoteRtpPort;
            final int payloadType;
            final long ssrc;
            final boolean audioOnly;
            final String streamProfile;
            final String toTag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            final DatagramSocket rtpSocket;
            final AtomicInteger rtpSeq = new AtomicInteger(1);
            final AtomicLong frameSeq = new AtomicLong();
            volatile boolean paused;
            volatile ScheduledFuture<?> sendTask;

            ActiveMediaDialog(String callId, String channelId, String channelGbId, String remoteHost,
                              int remoteRtpPort, int payloadType, long ssrc, boolean audioOnly,
                              String streamProfile, DatagramSocket rtpSocket) {
                this.callId = callId;
                this.channelId = channelId;
                this.channelGbId = channelGbId;
                this.remoteHost = remoteHost;
                this.remoteRtpPort = remoteRtpPort;
                this.payloadType = payloadType;
                this.ssrc = ssrc;
                this.audioOnly = audioOnly;
                this.streamProfile = (streamProfile == null || streamProfile.isBlank()) ? "MAIN" : streamProfile;
                this.rtpSocket = rtpSocket;
            }

            void startSending() {
                if (rtpSocket == null || sendTask != null) return;
                sendTask = scheduler.scheduleAtFixedRate(() -> {
                    if (rtClosed.get() || paused || rtpSocket.isClosed()) return;
                    if (registry.isStreamLossActive(deviceId, channelId)) return;
                    try {
                        long seq = frameSeq.incrementAndGet();
                        List<byte[]> pkts;
                        if (audioOnly) {
                            byte[] pcma = SyntheticMediaCodec.encodePcmaTone(seq * 160L, 160);
                            pkts = SyntheticMediaCodec.packetizeRtp(pcma, SyntheticMediaCodec.PCMA_PAYLOAD_TYPE,
                                    (int) ssrc, rtpSeq.get(), (int) (seq * 160L), false);
                        } else {
                            byte[] h264 = SyntheticMediaCodec.buildH264AccessUnit(
                                    deviceId + ":" + channelId + ":" + streamProfile, seq, System.currentTimeMillis());
                            byte[] ps = SyntheticMediaCodec.wrapMpeg2Ps(h264, seq * 3600L, false, (int) seq);
                            pkts = SyntheticMediaCodec.packetizeRtp(ps, payloadType, (int) ssrc,
                                    rtpSeq.get(), (int) (seq * 3600L), true);
                        }
                        rtpSeq.addAndGet(pkts.size());
                        for (byte[] p : pkts) {
                            rtpSocket.send(new DatagramPacket(p, p.length));
                        }
                    } catch (IOException ignored) {
                        stop();
                    }
                }, 0, 40, TimeUnit.MILLISECONDS);
            }

            void stop() {
                ScheduledFuture<?> f = sendTask;
                sendTask = null;
                if (f != null) f.cancel(false);
                if (rtpSocket != null && !rtpSocket.isClosed()) {
                    rtpSocket.close();
                    registry.onSocketClosed();
                }
            }
        }

        GbDeviceRuntime(String deviceId, String gbId, String bindIp, int port, ObjectNode activeConfig, long generation) {
            this.deviceId = deviceId;
            this.gbId = gbId;
            this.bindIp = bindIp;
            this.advertisedIp = registry.policy().resolveAdvertisedIp(bindIp, activeConfig.path("network"));
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            try {
                java.nio.channels.DatagramChannel ch = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET);
                this.socket = ch.socket();
                this.socket.bind(new InetSocketAddress(InetAddress.getByName(bindIp), port));
                this.socket.setReceiveBufferSize(512 * 1024);
                registry.onSocketOpened();
            } catch (IOException ex) {
                throw new IllegalStateException("GB28181 UDP bind failed on " + bindIp + ":" + port + ": " + ex.getMessage(), ex);
            }
            this.localPort = socket.getLocalPort();
            this.rxThread = new Thread(this::receiveLoop, "v2-gb-dev-" + deviceId);
            this.rxThread.setDaemon(true);
            this.rxThread.start();
        }

        LoopbackProtocolRegistry.GbDeviceEndpoint endpoint() {
            return new LoopbackProtocolRegistry.GbDeviceEndpoint(deviceId, gbId, advertisedIp, localPort, generation);
        }

        void updateConfig(ObjectNode nextConfig, long gen) {
            this.activeConfig = nextConfig.deepCopy();
            this.generation = gen;
            // Remove bindings for uppers removed from config; keep untouched bindings alive.
            Set<String> keepPeers = new java.util.HashSet<>();
            for (JsonNode up : nextConfig.path("uppers")) {
                keepPeers.add(up.path("peerId").asText());
            }
            for (var it = bindings.entrySet().iterator(); it.hasNext(); ) {
                BindingSession bs = it.next().getValue();
                if (!keepPeers.contains(bs.peerId)) {
                    unregisterBinding(bs.bindingId, gen);
                    it.remove();
                }
            }
        }

        RegistrationEvidence registerBindingDetailed(String bindingId, ObjectNode upper, long gen) {
            if (rtClosed.get() || registry.isNetworkDown(deviceId)) {
                return new RegistrationEvidence("RECONNECTING", "NONE",
                        StrictJson.obj().put("code", "UNREACHABLE").put("message", "设备断网或已停止")
                                .put("phase", "SIGNAL").put("retryable", true).put("next", "恢复网络后重试"),
                        "LOCAL", null, null, null, null);
            }
            String peerId = upper == null ? "" : upper.path("peerId").asText("");
            BindingSession resolved = resolveUpperSession(bindingId, peerId, upper);
            if (resolved == null) {
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE")
                        .put("message", "目标上级未运行或无可用地址: " + peerId)
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动本地 GB_UPPER 测试端");
                return new RegistrationEvidence("RECONNECTING", "NONE", iss, "LOCAL", null, null, null, null);
            }
            resolved.manualOff = false;
            bindings.put(bindingId, resolved);
            return performRegisterDetailed(resolved, 3600);
        }

        void unregisterBinding(String bindingId, long gen) {
            unregisterBindingDetailed(bindingId, gen);
        }

        RegistrationEvidence unregisterBindingDetailed(String bindingId, long gen) {
            BindingSession bs = bindings.get(bindingId);
            if (bs == null) {
                return new RegistrationEvidence("MANUAL_OFF", "NONE", null, "LOCAL", null, 0, null, null);
            }
            bs.manualOff = true;
            bs.cancelKeepalive();
            if (bs.registered && !rtClosed.get()) {
                try {
                    return performRegisterDetailed(bs, 0);
                } catch (RuntimeException ex) {
                    bs.registered = false;
                    ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE")
                            .put("message", "UNREGISTER 发送异常: " + ex.getMessage())
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "核对本地网络与上级状态");
                    return new RegistrationEvidence("MANUAL_OFF", "NONE", iss, "SENT", null, 0, null, null);
                }
            }
            bs.registered = false;
            var upperCtrl = registry.upperController(bs.peerId);
            Boolean upperObserved = upperCtrl == null ? null : upperCtrl.isDeviceRegistered(gbId);
            return new RegistrationEvidence("MANUAL_OFF", "NONE", null, "LOCAL", null, 0, upperObserved, null);
        }

        void setHeartbeatPaused(String bindingId, boolean paused) {
            BindingSession bs = bindings.get(bindingId);
            if (bs != null) bs.heartbeatPaused = paused;
        }

        AlarmDeliveryEvidence sendAlarmNotifyDetailed(String bindingId, String peerId, String channelId, ObjectNode alarm) {
            String sentAt = StrictJson.nowUtc();
            long startNs = System.nanoTime();
            BindingSession bs = bindings.get(bindingId);
            if (bs == null || !bs.registered || rtClosed.get() || registry.isNetworkDown(deviceId)) {
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "FAILED", null, 0L, null, sentAt);
            }
            String chGb = findChannelGbId(channelId);
            String xml = buildAlarmNotifyXml(String.valueOf(snCounter.incrementAndGet()), chGb, alarm, Instant.now());
            StringBuilder transcript = new StringBuilder(1024);
            try {
                FromDevice from = FromDevice.getInstance(gbId, advertisedIp, localPort, "UDP");
                ToDevice to = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, "UDP");
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqCounter.incrementAndGet());
                appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(req));
                Response reply = sendAndAwait(req, bs.remoteHost, bs.remotePort);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                if (reply == null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, "(TIMEOUT: no SIP response)");
                    return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "UNCONFIRMED", null, elapsedMs,
                            capTranscript(transcript), sentAt);
                }
                appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(reply));
                int code = reply.getStatusCode();
                String state = (code >= 200 && code < 300) ? "CONFIRMED" : "FAILED";
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", state, code, elapsedMs,
                        capTranscript(transcript), sentAt);
            } catch (Exception ex) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "FAILED", null, elapsedMs,
                        capTranscript(transcript), sentAt);
            }
        }

        private BindingSession resolveUpperSession(String bindingId, String peerId, ObjectNode upper) {
            LoopbackProtocolRegistry.PeerEndpoint localPeer = registry.peer(peerId);
            String credRef = upper != null && upper.has("credentialRef") ? upper.path("credentialRef").asText("") : "";
            if (credRef.isBlank()) credRef = null;
            if (localPeer != null && localPeer.sipPort() > 0) {
                String pwd = registry.resolveGbPassword(credRef, peerId);
                BindingSession existing = bindings.get(bindingId);
                if (existing != null && existing.remotePort == localPeer.sipPort()
                        && existing.remoteHost.equals(localPeer.bindIp())
                        && existing.serverId.equals(localPeer.serverId())
                        && Objects.equals(existing.password, pwd)) {
                    return existing;
                }
                if (existing != null) existing.cancelKeepalive();
                return new BindingSession(bindingId, peerId, localPeer.bindIp(), localPeer.sipPort(), localPeer.serverId(), pwd);
            }
            // Check external peer config (direct address or approved targetRef)
            ObjectNode peerCfg = registry.lookupPeerConfig(peerId);
            if (peerCfg != null && "EXTERNAL".equals(peerCfg.path("source").asText())) {
                JsonNode directAddr = peerCfg.path("address");
                if (directAddr.isObject() && directAddr.has("ip") && directAddr.has("port")) {
                    String host = directAddr.path("ip").asText("").strip();
                    int port = directAddr.path("port").asInt(0);
                    if (!host.isBlank() && port >= 1 && port <= 65535) {
                        String serverId = firstNonBlank(
                                upper == null ? null : upper.path("serverId").asText(null),
                                upper == null ? null : upper.path("gbId").asText(null),
                                peerCfg.path("gbId").asText(null),
                                "34020000002000000001");
                        String pwd = peerCfg.hasNonNull("password")
                                ? peerCfg.path("password").asText()
                                : registry.resolveGbPassword(firstNonBlank(credRef, peerCfg.path("credentialRef").asText(null)), null);
                        BindingSession existing = bindings.get(bindingId);
                        if (existing != null && existing.remotePort == port
                                && existing.remoteHost.equals(host)
                                && existing.serverId.equals(serverId)
                                && Objects.equals(existing.password, pwd)) {
                            return existing;
                        }
                        if (existing != null) existing.cancelKeepalive();
                        return new BindingSession(bindingId, peerId, host, port, serverId, pwd);
                    }
                }
                String ref = peerCfg.path("targetRef").asText(null);
                ObjectNode ep = ref == null ? null : registry.policy().endpoint(ref);
                if (ep != null && ep.has("address")) {
                    String[] hp = ep.path("address").asText().split(":", 2);
                    if (hp.length == 2 && registry.policy().isHostAllowed(hp[0])) {
                        int port = Integer.parseInt(hp[1]);
                        String serverId = firstNonBlank(
                                upper == null ? null : upper.path("serverId").asText(null),
                                upper == null ? null : upper.path("gbId").asText(null),
                                peerCfg.path("gbId").asText(null),
                                registry.deploymentProps().getProperty("gb." + ref + ".serverId"),
                                "34020000002000000001");
                        String effectiveCredRef = firstNonBlank(
                                credRef,
                                peerCfg.path("credentialRef").asText(null),
                                ep.path("credentialRefs").size() > 0 ? ep.path("credentialRefs").get(0).asText(null) : null);
                        String pwd = registry.resolveGbPassword(effectiveCredRef, null);
                        return new BindingSession(bindingId, peerId, hp[0], port, serverId, pwd);
                    }
                }
            }
            return null;
        }

        private String firstNonBlank(String... values) {
            for (String v : values) {
                if (v != null && !v.isBlank()) return v.strip();
            }
            return null;
        }

        private RegistrationEvidence performRegisterDetailed(BindingSession bs, int expires) {
            StringBuilder transcript = new StringBuilder(1024);
            try {
                Request req = buildRegisterRequest(bs, expires);
                appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(req));
                Response reply = sendAndAwait(req, bs.remoteHost, bs.remotePort);
                if (reply != null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(reply));
                }
                if (reply != null && (reply.getStatusCode() == Response.UNAUTHORIZED
                        || reply.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    Request authReq = buildRegisterRequest(bs, expires);
                    Header authHdr = LoopbackSipSupport.buildDigestAuthorization(authReq, reply, gbId, bs.password);
                    if (authHdr != null) {
                        authReq.addHeader(authHdr);
                        appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort + " (Digest)",
                                LoopbackSipSupport.redactSipMessage(authReq));
                        reply = sendAndAwait(authReq, bs.remoteHost, bs.remotePort);
                        if (reply != null) {
                            appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort,
                                    LoopbackSipSupport.redactSipMessage(reply));
                        }
                    }
                }
                var upperCtrl = registry.upperController(bs.peerId);
                Boolean upperObserved = upperCtrl == null ? null : upperCtrl.isDeviceRegistered(gbId);
                if (reply == null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, "(TIMEOUT: no SIP response)");
                    if (expires > 0) bs.registered = false;
                    else { bs.registered = false; bs.cancelKeepalive(); }
                    ObjectNode iss = StrictJson.obj().put("code", "TIMEOUT").put("message", "REGISTER 未收到上级应答")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级 SIP 监听与端口");
                    return new RegistrationEvidence(expires == 0 ? "MANUAL_OFF" : "RECONNECTING", "NONE", iss,
                            "SENT", null, expires, upperObserved, capTranscript(transcript));
                }
                int code = reply.getStatusCode();
                if (code >= 200 && code < 300) {
                    if (expires == 0) {
                        bs.registered = false;
                        bs.cancelKeepalive();
                        return new RegistrationEvidence("MANUAL_OFF", "NONE", null,
                                "CONFIRMED", code, 0, upperObserved, capTranscript(transcript));
                    }
                    bs.registered = true;
                    scheduleKeepalive(bs);
                    return new RegistrationEvidence("REGISTERED", bs.heartbeatPaused ? "PAUSED" : "FRESH", null,
                            "CONFIRMED", code, expires, upperObserved, capTranscript(transcript));
                }
                bs.registered = false;
                ObjectNode iss = StrictJson.obj().put("code", code == 401 || code == 403 ? "AUTH_FAILED" : "REJECTED")
                        .put("message", "上级拒绝 REGISTER (SIP " + code + ")")
                        .put("phase", "SIGNAL").put("retryable", false).put("next", "核对设备国标编码与 Digest 凭据");
                return new RegistrationEvidence(expires == 0 ? "MANUAL_OFF" : "REJECTED", "NONE", iss,
                        "RECEIVED", code, expires, upperObserved, capTranscript(transcript));
            } catch (Exception ex) {
                bs.registered = false;
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "REGISTER 发送异常: " + ex.getMessage())
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "检查本地网络与目标端口");
                return new RegistrationEvidence(expires == 0 ? "MANUAL_OFF" : "RECONNECTING", "NONE", iss,
                        "SENT", null, expires, null, capTranscript(transcript));
            }
        }

        private static void appendTranscript(StringBuilder sb, String header, String body) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(header).append('\n').append(body);
        }

        private static String capTranscript(StringBuilder sb) {
            if (sb.isEmpty()) return null;
            return sb.length() <= 16_000 ? sb.toString() : sb.substring(0, 16_000);
        }

        private Request buildRegisterRequest(BindingSession bs, int expires) throws Exception {
            FromDevice from = FromDevice.getInstance(gbId, advertisedIp, localPort, "UDP");
            ToDevice to = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, "UDP");
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, bs.regCallId);
            var aor = SipRequestUtils.createAddress(gbId, bs.remoteHost + ":" + bs.remotePort);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(aor);
            ContactHeader contact = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (contact != null) contact.setExpires(expires);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqCounter.incrementAndGet());
            return req;
        }

        private void scheduleKeepalive(BindingSession bs) {
            bs.cancelKeepalive();
            bs.keepaliveTask = scheduler.scheduleAtFixedRate(() -> {
                if (rtClosed.get() || bs.manualOff || !bs.registered || bs.heartbeatPaused) return;
                if (registry.isNetworkDown(deviceId)) return;
                String xml = LoopbackSipSupport.manscdp("Notify", "Keepalive",
                        String.valueOf(snCounter.incrementAndGet()), gbId,
                        LoopbackSipSupport.xmlTag("Status", "OK"));
                sendMessageAndAwait(bs, xml);
            }, 500, KEEPALIVE_PERIOD_MS, TimeUnit.MILLISECONDS);
        }

        private Response sendMessageAndAwait(BindingSession bs, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(gbId, advertisedIp, localPort, "UDP");
                ToDevice to = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, "UDP");
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqCounter.incrementAndGet());
                return sendAndAwait(req, bs.remoteHost, bs.remotePort);
            } catch (Exception ex) {
                return null;
            }
        }

        private Response sendAndAwait(Request req, String host, int port) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            CompletableFuture<Response> fut = new CompletableFuture<>();
            pending.put(key, fut);
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(req);
                socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(host), port));
                return fut.get(SIP_TX_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                return null;
            } finally {
                pending.remove(key, fut);
            }
        }

        private void sendReply(Response resp, InetSocketAddress dest) {
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(resp);
                socket.send(new DatagramPacket(bytes, bytes.length, dest));
            } catch (IOException ignored) {}
        }

        private void receiveLoop() {
            registry.onWorkerStarted();
            byte[] buf = new byte[16384];
            try {
                while (!rtClosed.get() && !socket.isClosed()) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    try {
                        SIPMessage msg = LoopbackSipSupport.parseSip(pkt.getData(), pkt.getLength());
                        if (msg instanceof Response resp) {
                            if (resp.getStatusCode() >= 200) {
                                CompletableFuture<Response> fut = pending.remove(LoopbackSipSupport.TxKey.of(resp));
                                if (fut != null) fut.complete(resp);
                            }
                        } else if (msg instanceof Request req) {
                            handleInboundRequest(req, src);
                        }
                    } catch (Exception ignored) {
                        // Malformed packet ignored safely.
                    }
                }
            } catch (IOException ignored) {
                // Socket closed.
            } finally {
                pending.values().forEach(f -> f.complete(null));
                pending.clear();
                registry.onWorkerStopped();
            }
        }

        private void handleInboundRequest(Request req, InetSocketAddress src) throws Exception {
            if (registry.isNetworkDown(deviceId)) return;
            String method = req.getMethod();
            switch (method) {
                case Request.MESSAGE -> handleInboundMessage(req, src);
                case Request.INVITE -> handleInboundInvite(req, src);
                case Request.ACK -> handleInboundAck(req);
                case Request.BYE -> handleInboundBye(req, src);
                case Request.CANCEL -> handleInboundCancel(req, src);
                case Request.INFO -> handleInboundInfo(req, src);
                case Request.SUBSCRIBE -> sendReply(SipRequestUtils.createResponse(200, req), src);
                default -> sendReply(SipRequestUtils.createResponse(501, req), src);
            }
        }

        private void handleInboundMessage(Request req, InetSocketAddress src) throws Exception {
            LoopbackSipSupport.ParsedXml xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
            String fromServerId = LoopbackSipSupport.fromUser(req);
            BindingSession bs = findBindingByRemote(fromServerId, src);
            if ("Query".equals(xml.root())) {
                if (bs == null) {
                    sendReply(SipRequestUtils.createResponse(403, req), src);
                    return;
                }
                sendReply(SipRequestUtils.createResponse(200, req), src);
                String respXml = buildQueryResponseXml(xml, bs);
                if (respXml != null) {
                    scheduler.execute(() -> sendMessageAndAwait(bs, respXml));
                }
            } else if ("Control".equals(xml.root()) && "DeviceControl".equals(xml.cmdType())) {
                String targetGbId = xml.deviceId();
                String chId = findChannelIdByGbId(targetGbId);
                var bridge = registry.stateBridge();
                if (bs != null && bridge != null && chId != null && !bridge.isChannelGranted(deviceId, bs.peerId, chId)) {
                    sendReply(SipRequestUtils.createResponse(403, req), src);
                    return;
                }
                if (xml.fields().containsKey("PTZCmd") && bridge != null) {
                    ObjectNode ptzCmd = LoopbackSipSupport.decodeGbPtzHex(xml.fields().get("PTZCmd"));
                    bridge.applyProtocolPtz(deviceId, chId == null ? firstChannelId() : chId, ptzCmd);
                } else if (xml.fields().containsKey("TeleBoot") && bridge != null) {
                    bridge.applyProtocolReboot(deviceId);
                }
                sendReply(SipRequestUtils.createResponse(200, req), src);
                if (bs != null) {
                    String ackXml = LoopbackSipSupport.manscdp("Response", "DeviceControl", xml.sn(), targetGbId,
                            LoopbackSipSupport.xmlTag("Result", "OK"));
                    scheduler.execute(() -> sendMessageAndAwait(bs, ackXml));
                }
            } else {
                sendReply(SipRequestUtils.createResponse(200, req), src);
            }
        }

        private String buildQueryResponseXml(LoopbackSipSupport.ParsedXml xml, BindingSession bs) {
            var bridge = registry.stateBridge();
            String sn = xml.sn();
            String targetId = xml.deviceId();
            return switch (xml.cmdType()) {
                case "Catalog" -> {
                    List<ObjectNode> granted = (bridge != null && bs != null)
                            ? bridge.grantedChannels(deviceId, bs.peerId)
                            : defaultChannelsFromConfig();
                    StringBuilder items = new StringBuilder();
                    for (ObjectNode ch : granted) {
                        String cid = ch.path("channelId").asText("C1");
                        String chGb = ch.path("gbId").asText(cid);
                        boolean online = ch.path("online").asBoolean(true);
                        items.append("<Item>")
                                .append(LoopbackSipSupport.xmlTag("DeviceID", chGb))
                                .append(LoopbackSipSupport.xmlTag("Name", cid))
                                .append(LoopbackSipSupport.xmlTag("Manufacturer", "DeviceSimulator"))
                                .append(LoopbackSipSupport.xmlTag("Model", activeConfig.path("kind").asText("IPC")))
                                .append(LoopbackSipSupport.xmlTag("Owner", "V2"))
                                .append(LoopbackSipSupport.xmlTag("Status", online ? "ON" : "OFF"))
                                .append("</Item>");
                    }
                    yield LoopbackSipSupport.manscdp("Response", "Catalog", sn, targetId,
                            LoopbackSipSupport.xmlTag("SumNum", granted.size())
                                    + "<DeviceList Num=\"" + granted.size() + "\">" + items + "</DeviceList>");
                }
                case "DeviceInfo" -> LoopbackSipSupport.manscdp("Response", "DeviceInfo", sn, targetId,
                        LoopbackSipSupport.xmlTag("Result", "OK")
                                + LoopbackSipSupport.xmlTag("DeviceName", activeConfig.path("name").asText(deviceId))
                                + LoopbackSipSupport.xmlTag("Manufacturer", activeConfig.path("identity").path("manufacturer").asText("DeviceSimulator"))
                                + LoopbackSipSupport.xmlTag("Model", activeConfig.path("identity").path("model").asText("IPC"))
                                + LoopbackSipSupport.xmlTag("Firmware", activeConfig.path("identity").path("firmware").asText("2.0.0"))
                                + LoopbackSipSupport.xmlTag("Channel", activeConfig.path("channels").size()));
                case "DeviceStatus" -> {
                    ObjectNode view = bridge == null ? null : bridge.deviceView(deviceId);
                    String deviceTime = view == null ? Instant.now().toString()
                            : view.path("status").path("deviceTime").asText(Instant.now().toString());
                    boolean online = view == null || "ON".equals(view.path("status").path("power").asText("ON"));
                    yield LoopbackSipSupport.manscdp("Response", "DeviceStatus", sn, targetId,
                            LoopbackSipSupport.xmlTag("Result", "OK")
                                    + LoopbackSipSupport.xmlTag("Online", online ? "ONLINE" : "OFFLINE")
                                    + LoopbackSipSupport.xmlTag("Status", "OK")
                                    + LoopbackSipSupport.xmlTag("DeviceTime", deviceTime));
                }
                case "PresetQuery" -> {
                    String chId = findChannelIdByGbId(targetId);
                    String targetCh = chId == null ? firstChannelId() : chId;
                    ObjectNode view = bridge == null ? null : bridge.deviceView(deviceId);
                    StringBuilder items = new StringBuilder();
                    int count = 0;
                    if (view != null) {
                        for (JsonNode ch : view.path("status").path("channels")) {
                            if (!targetCh.equals(ch.path("channelId").asText())) continue;
                            for (JsonNode p : ch.path("ptz").path("presets")) {
                                count++;
                                items.append("<Item>")
                                        .append(LoopbackSipSupport.xmlTag("PresetID", p.path("presetId").asText()))
                                        .append(LoopbackSipSupport.xmlTag("PresetName", p.path("name").asText()))
                                        .append("</Item>");
                            }
                            break;
                        }
                    }
                    yield LoopbackSipSupport.manscdp("Response", "PresetQuery", sn, targetId,
                            LoopbackSipSupport.xmlTag("SumNum", count)
                                    + "<PresetList Num=\"" + count + "\">" + items + "</PresetList>");
                }
                case "MobilePosition" -> {
                    ObjectNode view = bridge == null ? null : bridge.deviceView(deviceId);
                    JsonNode pos = view == null ? null : view.path("status").path("position");
                    if (pos == null || pos.isMissingNode() || !pos.has("longitude") || !pos.has("latitude")) {
                        yield LoopbackSipSupport.manscdp("Response", "MobilePosition", sn, targetId,
                                LoopbackSipSupport.xmlTag("Result", "ERROR"));
                    }
                    String inner = LoopbackSipSupport.xmlTag("Result", "OK")
                            + LoopbackSipSupport.xmlTag("Time", Instant.now().toString())
                            + LoopbackSipSupport.xmlTag("Longitude", pos.path("longitude").asDouble())
                            + LoopbackSipSupport.xmlTag("Latitude", pos.path("latitude").asDouble());
                    if (pos.has("altitudeM")) inner += LoopbackSipSupport.xmlTag("Altitude", pos.path("altitudeM").asDouble());
                    yield LoopbackSipSupport.manscdp("Response", "MobilePosition", sn, targetId, inner);
                }
                case "RecordInfo" -> {
                    String start = xml.fields().getOrDefault("StartTime", Instant.now().minusSeconds(3600).toString());
                    String end = xml.fields().getOrDefault("EndTime", Instant.now().toString());
                    String chId = findChannelIdByGbId(targetId);
                    List<ObjectNode> segs = bridge == null ? List.of()
                            : bridge.archiveSegments(deviceId, chId == null ? firstChannelId() : chId, start, end);
                    StringBuilder items = new StringBuilder();
                    for (ObjectNode s : segs) {
                        items.append("<Item>")
                                .append(LoopbackSipSupport.xmlTag("DeviceID", targetId))
                                .append(LoopbackSipSupport.xmlTag("Name", s.path("segmentId").asText()))
                                .append(LoopbackSipSupport.xmlTag("StartTime", s.path("window").path("start").asText()))
                                .append(LoopbackSipSupport.xmlTag("EndTime", s.path("window").path("end").asText()))
                                .append("</Item>");
                    }
                    yield LoopbackSipSupport.manscdp("Response", "RecordInfo", sn, targetId,
                            LoopbackSipSupport.xmlTag("SumNum", segs.size())
                                    + "<RecordList Num=\"" + segs.size() + "\">" + items + "</RecordList>");
                }
                default -> LoopbackSipSupport.manscdp("Response", xml.cmdType(), sn, targetId,
                        LoopbackSipSupport.xmlTag("Result", "OK"));
            };
        }

        private void handleInboundInvite(Request req, InetSocketAddress src) throws Exception {
            String targetGb = LoopbackSipSupport.requestUser(req);
            String chId = findChannelIdByGbId(targetGb);
            if (chId == null) {
                sendReply(SipRequestUtils.createResponse(404, req), src);
                return;
            }
            BindingSession bs = findBindingByRemote(LoopbackSipSupport.fromUser(req), src);
            var bridge = registry.stateBridge();
            if (bs != null && bridge != null && !bridge.isChannelGranted(deviceId, bs.peerId, chId)) {
                sendReply(SipRequestUtils.createResponse(403, req), src);
                return;
            }
            String sdpText = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            LoopbackSipSupport.SimpleSdp offer = LoopbackSipSupport.parseSimpleSdp(sdpText);
            if (offer.host() == null || offer.host().isBlank() || "0.0.0.0".equals(offer.host())) {
                sendReply(SipRequestUtils.createResponse(488, req), src);
                return;
            }
            String callId = LoopbackSipSupport.callId(req);
            boolean signalOnly = offer.port() == 0;
            boolean audio = "audio".equalsIgnoreCase(offer.mediaType())
                    || "Talk".equalsIgnoreCase(offer.sessionName())
                    || "Broadcast".equalsIgnoreCase(offer.sessionName());
            boolean loopbackOffer = "127.0.0.1".equals(offer.host());
            String rtpBindIp = loopbackOffer ? "127.0.0.1" : bindIp;
            String sdpIp = loopbackOffer ? "127.0.0.1" : advertisedIp;
            DatagramSocket rtpSock = null;
            int localRtpPort = 0;
            if (!signalOnly) {
                rtpSock = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(rtpBindIp), 0));
                rtpSock.connect(new InetSocketAddress(InetAddress.getByName(offer.host()), offer.port()));
                registry.onSocketOpened();
                localRtpPort = rtpSock.getLocalPort();
            }
            String streamProfile = (offer.bandwidthKbps() > 0 && offer.bandwidthKbps() <= 768) ? "SUB" : "MAIN";
            ActiveMediaDialog dlg = new ActiveMediaDialog(callId, chId, targetGb, offer.host(), offer.port(),
                    offer.payloadType(), offer.ssrc(), audio, streamProfile, rtpSock);
            dialogs.put(callId, dlg);

            String answerSdp = "v=0\r\n"
                    + "o=" + targetGb + " 0 0 IN IP4 " + sdpIp + "\r\n"
                    + "s=" + offer.sessionName() + "\r\n"
                    + "c=IN IP4 " + sdpIp + "\r\n"
                    + "b=AS:" + ("SUB".equals(streamProfile) ? 512 : 1500) + "\r\n"
                    + "t=0 0\r\n"
                    + "m=" + (audio ? "audio " : "video ") + localRtpPort + " RTP/AVP " + offer.payloadType() + "\r\n"
                    + "a=" + (audio ? "sendrecv" : "sendonly") + "\r\n"
                    + "a=rtpmap:" + offer.payloadType() + (audio ? " PCMA/8000" : " PS/90000") + "\r\n"
                    + "y=" + String.format("%010d", offer.ssrc()) + "\r\n";

            Response ok = SipRequestUtils.createResponse(200, req);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(dlg.toTag);
            ok.setHeader(SipRequestUtils.createContactHeader(targetGb, advertisedIp + ":" + localPort));
            ok.setContent(answerSdp, SipRequestUtils.createContentTypeHeader("application", "sdp"));
            sendReply(ok, src);
        }

        private void handleInboundAck(Request req) {
            ActiveMediaDialog dlg = dialogs.get(LoopbackSipSupport.callId(req));
            if (dlg != null) dlg.startSending();
        }

        private void handleInboundBye(Request req, InetSocketAddress src) throws Exception {
            ActiveMediaDialog dlg = dialogs.remove(LoopbackSipSupport.callId(req));
            if (dlg != null) dlg.stop();
            sendReply(SipRequestUtils.createResponse(200, req), src);
        }

        private void handleInboundCancel(Request req, InetSocketAddress src) throws Exception {
            ActiveMediaDialog dlg = dialogs.remove(LoopbackSipSupport.callId(req));
            if (dlg != null) dlg.stop();
            sendReply(SipRequestUtils.createResponse(200, req), src);
        }

        private void handleInboundInfo(Request req, InetSocketAddress src) throws Exception {
            ActiveMediaDialog dlg = dialogs.get(LoopbackSipSupport.callId(req));
            if (dlg == null) {
                sendReply(SipRequestUtils.createResponse(481, req), src);
                return;
            }
            String body = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            if (body.startsWith("PAUSE ")) dlg.paused = true;
            else if (body.startsWith("PLAY ")) dlg.paused = false;
            else if (body.startsWith("TEARDOWN ")) {
                dialogs.remove(dlg.callId);
                dlg.stop();
            }
            sendReply(SipRequestUtils.createResponse(200, req), src);
        }

        private BindingSession findBindingByRemote(String serverId, InetSocketAddress src) {
            for (BindingSession bs : bindings.values()) {
                if ((serverId != null && serverId.equals(bs.serverId)) || bs.remotePort == src.getPort()) {
                    return bs;
                }
            }
            return null;
        }

        private String findChannelIdByGbId(String targetGb) {
            if (targetGb == null) return null;
            if (gbId.equals(targetGb)) return firstChannelId();
            for (JsonNode ch : activeConfig.path("channels")) {
                if (targetGb.equals(ch.path("gbId").asText()) || targetGb.equals(ch.path("channelId").asText())) {
                    return ch.path("channelId").asText();
                }
            }
            for (JsonNode up : activeConfig.path("uppers")) {
                for (JsonNode g : up.path("grants")) {
                    if (targetGb.equals(g.path("gbId").asText())) return g.path("channelId").asText();
                }
            }
            return null;
        }

        private String findChannelGbId(String channelId) {
            for (JsonNode ch : activeConfig.path("channels")) {
                if (channelId.equals(ch.path("channelId").asText())) {
                    return ch.path("gbId").asText(gbId);
                }
            }
            return gbId;
        }

        private String firstChannelId() {
            JsonNode chs = activeConfig.path("channels");
            return chs.size() > 0 ? chs.get(0).path("channelId").asText("C1") : "C1";
        }

        private List<ObjectNode> defaultChannelsFromConfig() {
            List<ObjectNode> out = new ArrayList<>();
            for (JsonNode ch : activeConfig.path("channels")) {
                out.add(StrictJson.obj()
                        .put("channelId", ch.path("channelId").asText("C1"))
                        .put("gbId", ch.path("gbId").asText(gbId))
                        .put("online", ch.path("enabled").asBoolean(true)));
            }
            return out;
        }

        @Override
        public void close() {
            if (!rtClosed.compareAndSet(false, true)) return;
            for (ActiveMediaDialog d : List.copyOf(dialogs.values())) d.stop();
            dialogs.clear();
            for (BindingSession bs : List.copyOf(bindings.values())) bs.cancelKeepalive();
            bindings.clear();
            if (!socket.isClosed()) {
                socket.close();
                registry.onSocketClosed();
            }
        }
    }

    // ==================== ONVIF Device Runtime (Onvif-Proxy 0.1.4) ====================

    private final class OnvifDeviceRuntime implements AutoCloseable {
        final String deviceId;
        final String bindIp;
        final int httpPort;
        final boolean shared;
        final String listenerId;
        final String epr;
        final String username;
        final String password;
        final boolean digestAuth;
        final OnvifServer server;
        final LoopbackRtspServer rtsp;
        final AtomicReference<Consumer<List<EventSource.State>>> eventSink = new AtomicReference<>();
        final Map<String, String> activeAlarmsByKey = new ConcurrentHashMap<>();
        final Map<String, URI> mainRtspByChannel = new LinkedHashMap<>();
        final Map<String, URI> subRtspByChannel = new LinkedHashMap<>();
        volatile ObjectNode activeConfig;
        volatile long generation;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final String sharedGroupKey;

        OnvifDeviceRuntime(String deviceId, String bindIp, int requestedHttpPort, boolean shared, String listenerId,
                           String epr, ObjectNode activeConfig, long generation, LoopbackRtspServer rtsp) throws IOException {
            this.deviceId = deviceId;
            this.bindIp = bindIp;
            this.shared = shared;
            this.listenerId = listenerId;
            this.epr = epr;
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            this.rtsp = rtsp;
            String credRef = activeConfig.path("onvifCredentialRef").asText("onvif-local-default");
            String[] creds = registry.resolveOnvifCredentials(credRef);
            this.username = creds[0];
            this.password = creds[1];
            this.digestAuth = false;

            publishRtspRoutes(activeConfig);
            URI firstMain = mainRtspByChannel.values().stream().findFirst()
                    .orElse(rtsp.publish(deviceId, "C1", "main", bindIp));
            URI firstSub = subRtspByChannel.values().stream().findFirst()
                    .orElse(rtsp.publish(deviceId, "C1", "sub", bindIp));
            String model = activeConfig.path("identity").path("model").asText(activeConfig.path("kind").asText("IPC"));
            String serial = activeConfig.path("identity").path("serial").asText("SN-" + deviceId);
            UUID uuid = parseEprUuid(epr, deviceId);

            OnvifServer.Config cfg = new OnvifServer.Config(
                    bindIp, shared ? 0 : requestedHttpPort, 0, firstMain, firstSub, model, username, password, false);
            OnvifServer.Identity identity = new OnvifServer.Identity(uuid, serial);
            V2OnvifBridge bridgeAdapter = new V2OnvifBridge();
            OnvifServer.Extensions extensions = new OnvifServer.Extensions(
                    bridgeAdapter, bridgeAdapter, bridgeAdapter, bridgeAdapter, bridgeAdapter,
                    null, buildScopes(activeConfig), false, digestAuth);

            if (shared) {
                this.sharedGroupKey = listenerId + ":" + requestedHttpPort;
                synchronized (sharedGroups) {
                    SharedOnvifGroup grp = sharedGroups.get(sharedGroupKey);
                    if (grp == null) {
                        grp = new SharedOnvifGroup(requestedHttpPort);
                        sharedGroups.put(sharedGroupKey, grp);
                    }
                    grp.refs++;
                    try {
                        this.server = grp.group.start(cfg, identity, ev -> {}, extensions);
                    } catch (IOException | RuntimeException ex) {
                        releaseSharedGroup(sharedGroupKey);
                        throw ex;
                    }
                }
            } else {
                this.sharedGroupKey = null;
                this.server = OnvifServer.start(cfg, identity, ev -> {}, extensions);
            }
            this.httpPort = server.endpoint().getPort();
            registry.onSocketOpened();
        }

        private void publishRtspRoutes(ObjectNode cfg) {
            mainRtspByChannel.clear();
            subRtspByChannel.clear();
            JsonNode channels = cfg.path("channels");
            if (channels.isArray() && channels.size() > 0) {
                for (JsonNode ch : channels) {
                    String cid = ch.path("channelId").asText("C1");
                    mainRtspByChannel.put(cid, rtsp.publish(deviceId, cid, "main", bindIp));
                    subRtspByChannel.put(cid, rtsp.publish(deviceId, cid, "sub", bindIp));
                }
            } else {
                mainRtspByChannel.put("C1", rtsp.publish(deviceId, "C1", "main", bindIp));
                subRtspByChannel.put("C1", rtsp.publish(deviceId, "C1", "sub", bindIp));
            }
        }

        void updateConfig(ObjectNode nextConfig, long gen) {
            this.activeConfig = nextConfig.deepCopy();
            this.generation = gen;
            publishRtspRoutes(nextConfig);
            server.updateScopes(buildScopes(nextConfig));
            registry.registerOnvifDevice(endpoint());
        }

        void recordAlarmAndNotify(String channelId, ObjectNode alarm) {
            if (alarm != null && channelId != null) {
                String aid = alarm.path("alarmId").asText("");
                String type = alarm.path("type").asText("");
                if (!aid.isBlank() && !type.isBlank()) {
                    activeAlarmsByKey.put(aid, channelId + ":" + type);
                }
            }
            notifyEventChanged();
        }

        void clearAlarmAndNotify(String channelId, String alarmId) {
            if (alarmId != null && !alarmId.isBlank()) {
                activeAlarmsByKey.remove(alarmId);
            }
            notifyEventChanged();
        }

        void notifyEventChanged() {
            Consumer<List<EventSource.State>> sink = eventSink.get();
            if (sink != null && !rtClosed.get()) {
                sink.accept(buildEventStates());
            }
        }

        LoopbackProtocolRegistry.OnvifDeviceEndpoint endpoint() {
            return new LoopbackProtocolRegistry.OnvifDeviceEndpoint(
                    deviceId,
                    activeConfig.path("identity").path("model").asText("IPC"),
                    epr,
                    server.endpoint(),
                    new InetSocketAddress(server.discoveryHost(), server.discoveryPort()),
                    username,
                    password,
                    digestAuth,
                    Map.copyOf(mainRtspByChannel),
                    Map.copyOf(subRtspByChannel),
                    generation);
        }

        private List<String> buildScopes(ObjectNode cfg) {
            String name = cfg.path("name").asText(deviceId);
            String enc = URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
            return List.of("onvif://www.onvif.org/name/" + enc, "onvif://www.onvif.org/Profile/Streaming");
        }

        private List<EventSource.State> buildEventStates() {
            List<EventSource.State> states = new ArrayList<>();
            Instant now = Instant.now();
            var bridge = registry.stateBridge();
            ObjectNode view = bridge == null ? null : bridge.deviceView(deviceId);
            JsonNode channels = view != null ? view.path("status").path("channels") : activeConfig.path("channels");
            for (JsonNode ch : channels) {
                String cid = ch.path("channelId").asText("C1");
                boolean online = ch.path("online").asBoolean(true);
                for (EventSource.Topic topic : EventSource.Topic.values()) {
                    boolean active = (topic == EventSource.Topic.VIDEO_LOSS && !online)
                            || activeAlarmsByKey.containsValue(cid + ":" + topic.name());
                    states.add(new EventSource.State(cid, topic, active, now, ""));
                }
            }
            return states;
        }

        @Override
        public void close() {
            if (!rtClosed.compareAndSet(false, true)) return;
            try {
                server.close();
            } finally {
                registry.onSocketClosed();
                if (sharedGroupKey != null) releaseSharedGroup(sharedGroupKey);
            }
        }

        private final class V2OnvifBridge implements PtzPort, EventSource, RecordingProvider, MediaProvider, DeviceManagement {
            private final Map<String, Boolean> recordingJobActive = new ConcurrentHashMap<>();

            @Override
            public List<Recording> recordings() {
                var bridge = registry.stateBridge();
                if (bridge == null) return List.of();
                ObjectNode view = bridge.deviceView(deviceId);
                if (view == null) return List.of();
                JsonNode archive = view.path("active").path("archive");
                if (!archive.path("enabled").asBoolean(false)) return List.of();
                Instant minStart = null;
                Instant maxEnd = null;
                for (JsonNode w : archive.path("windows")) {
                    try {
                        Instant s = Instant.parse(w.path("start").asText());
                        Instant e = Instant.parse(w.path("end").asText());
                        if (minStart == null || s.isBefore(minStart)) minStart = s;
                        if (maxEnd == null || e.isAfter(maxEnd)) maxEnd = e;
                    } catch (Exception ignored) {}
                }
                if (minStart == null || maxEnd == null || !minStart.isBefore(maxEnd)) return List.of();
                List<Recording> out = new ArrayList<>();
                for (String cid : heads()) {
                    List<ObjectNode> segs = bridge.archiveSegments(deviceId, cid, minStart.toString(), maxEnd.toString());
                    for (int i = 0; i < segs.size(); i++) {
                        ObjectNode seg = segs.get(i);
                        String segId = seg.path("segmentId").asText("SEG-" + (i + 1));
                        String token = cid + "-rec-" + (i + 1);
                        Instant s = Instant.parse(seg.path("window").path("start").asText());
                        Instant e = Instant.parse(seg.path("window").path("end").asText());
                        out.add(new Recording(token, "VideoTrack", cid, segId, "SimulatedArchive:" + segId, s, e));
                    }
                }
                return out;
            }

            @Override
            public URI replay(Recording recording) {
                if (recording == null) throw new IllegalArgumentException("Recording must not be null");
                return rtsp.publish(deviceId, recording.sourceId(), "replay-" + recording.token(), bindIp);
            }

            @Override
            public List<Job> jobs() {
                List<Job> out = new ArrayList<>();
                for (Recording r : recordings()) {
                    String jt = "job-" + r.token();
                    boolean active = recordingJobActive.getOrDefault(jt, false);
                    out.add(new Job(jt, r.token(), active, active ? RecordingProvider.State.Active : RecordingProvider.State.Idle));
                }
                return out;
            }

            @Override
            public void setMode(Job job, boolean active) {
                if (job != null && job.token() != null) {
                    recordingJobActive.put(job.token(), active);
                }
            }
            @Override
            public List<String> heads() {
                List<String> out = new ArrayList<>();
                for (JsonNode ch : activeConfig.path("channels")) out.add(ch.path("channelId").asText("C1"));
                return out.isEmpty() ? List.of("C1") : out;
            }

            @Override
            public String head(String profile) {
                List<String> hs = heads();
                String first = hs.get(0);
                if ("main".equals(profile) || "sub".equals(profile)) return first;
                for (String cid : hs) {
                    if (profile.equals(cid + "_main") || profile.equals(cid + "_sub") || profile.equals("prof-" + cid)) {
                        return cid;
                    }
                }
                throw new IllegalArgumentException("Unknown ONVIF PTZ profile: " + profile);
            }

            @Override
            public Status status(String head) {
                ObjectNode ch = findStatusChannel(head);
                JsonNode ptz = ch == null ? null : ch.path("ptz");
                double panDeg = ptz == null ? 0.0 : ptz.path("pose").path("panDeg").asDouble(0.0);
                double tiltDeg = ptz == null ? 0.0 : ptz.path("pose").path("tiltDeg").asDouble(0.0);
                double zoom = ptz == null ? 1.0 : ptz.path("pose").path("zoom").asDouble(1.0);
                double normPan = Math.max(-1.0, Math.min(1.0, (panDeg - 180.0) / 180.0));
                double normTilt = Math.max(-1.0, Math.min(1.0, tiltDeg / 90.0));
                double normZoom = Math.max(0.0, Math.min(1.0, (zoom - 1.0) / 39.0));
                boolean moving = ptz != null && ptz.path("moving").asBoolean(false);
                return new Status(new Position(normPan, normTilt, normZoom), moving, moving);
            }

            @Override
            public void move(String head, Mode mode, Double pan, Double tilt, Double zoom, Duration timeout) {
                var bridge = registry.stateBridge();
                if (bridge == null) return;
                if (mode == Mode.ABSOLUTE) {
                    double pDeg = pan == null ? 180.0 : Math.max(0.0, Math.min(360.0, (pan + 1.0) * 180.0));
                    double tDeg = tilt == null ? 0.0 : Math.max(-90.0, Math.min(90.0, tilt * 90.0));
                    double zVal = zoom == null ? 1.0 : Math.max(1.0, Math.min(40.0, 1.0 + zoom * 39.0));
                    ObjectNode cmd = StrictJson.obj().put("action", "GOTO");
                    cmd.set("pose", StrictJson.obj().put("panDeg", pDeg).put("tiltDeg", tDeg).put("zoom", zVal));
                    bridge.applyProtocolPtz(deviceId, head, cmd);
                } else {
                    ObjectNode cmd = StrictJson.obj().put("action", "MOVE")
                            .put("pan", pan == null ? 0.0 : pan)
                            .put("tilt", tilt == null ? 0.0 : tilt)
                            .put("zoom", zoom == null ? 0.0 : zoom);
                    bridge.applyProtocolPtz(deviceId, head, cmd);
                }
            }

            @Override
            public void stop(String head, boolean panTilt, boolean zoom) {
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.applyProtocolPtz(deviceId, head, StrictJson.obj().put("action", "STOP"));
                }
            }

            @Override
            public List<Preset> presets(String head) {
                List<Preset> out = new ArrayList<>();
                ObjectNode ch = findStatusChannel(head);
                if (ch != null && ch.has("ptz")) {
                    for (JsonNode p : ch.path("ptz").path("presets")) {
                        double pDeg = p.path("pose").path("panDeg").asDouble(0.0);
                        double tDeg = p.path("pose").path("tiltDeg").asDouble(0.0);
                        double zVal = p.path("pose").path("zoom").asDouble(1.0);
                        out.add(new Preset(
                                p.path("presetId").asText("P1"),
                                p.path("name").asText("Preset"),
                                new Position(Math.max(-1.0, Math.min(1.0, (pDeg - 180.0) / 180.0)),
                                        Math.max(-1.0, Math.min(1.0, tDeg / 90.0)),
                                        Math.max(0.0, Math.min(1.0, (zVal - 1.0) / 39.0)))));
                    }
                }
                return out;
            }

            @Override
            public String setPreset(String head, String token, String name) {
                String assigned = (token == null || token.isBlank()) ? "P" + (presets(head).size() + 1) : token;
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.applyProtocolPtz(deviceId, head, StrictJson.obj()
                            .put("action", "SAVE_PRESET")
                            .put("presetId", assigned)
                            .put("name", name == null || name.isBlank() ? assigned : name));
                }
                return assigned;
            }

            @Override
            public void gotoPreset(String head, String token) {
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.applyProtocolPtz(deviceId, head, StrictJson.obj()
                            .put("action", "CALL_PRESET").put("presetId", token));
                }
            }

            @Override
            public void removePreset(String head, String token) {
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.applyProtocolPtz(deviceId, head, StrictJson.obj()
                            .put("action", "DELETE_PRESET").put("presetId", token));
                }
            }

            @Override
            public Runnable attach(Consumer<List<EventSource.State>> receiver) {
                eventSink.set(receiver);
                receiver.accept(buildEventStates());
                return () -> eventSink.compareAndSet(receiver, null);
            }

            @Override
            public List<Profile> profiles() {
                List<Profile> out = new ArrayList<>();
                List<String> hs = heads();
                String first = hs.get(0);
                for (String cid : hs) {
                    String prefix = first.equals(cid) ? "" : cid + "_";
                    out.add(new Profile(prefix + "main", cid, "H264", 1280, 720, 25, 1500));
                    out.add(new Profile(prefix + "sub", cid, "H264", 640, 360, 25, 512));
                }
                return out;
            }

            @Override
            public void bitrate(String token, int kbps) {}

            @Override
            public Image image(String source) { return new Image(50, 50, 50); }

            @Override
            public void image(String source, Integer brightness, Integer contrast, Integer saturation) {}

            @Override
            public URI stream(String token) {
                String cid = head(token);
                boolean isSub = token.endsWith("sub");
                URI u = isSub ? subRtspByChannel.get(cid) : mainRtspByChannel.get(cid);
                return u != null ? u : rtsp.publish(deviceId, cid, isSub ? "sub" : "main", bindIp);
            }

            @Override
            public byte[] jpeg(String token) {
                String cid = head(token);
                return SyntheticMediaCodec.renderJpeg(deviceId + "/" + cid, "ONVIF Snapshot", 0, 0, 1);
            }

            @Override
            public Network network() {
                String mac = activeConfig.path("identity").path("mac").asText("02:00:00:00:00:01");
                return new Network(mac, bindIp, 24);
            }

            @Override
            public void network(Network next) {}

            @Override
            public void reboot() {
                var bridge = registry.stateBridge();
                if (bridge != null) bridge.applyProtocolReboot(deviceId);
            }

            private ObjectNode findStatusChannel(String chId) {
                var bridge = registry.stateBridge();
                if (bridge == null) return null;
                ObjectNode view = bridge.deviceView(deviceId);
                if (view == null) return null;
                for (JsonNode ch : view.path("status").path("channels")) {
                    if (chId.equals(ch.path("channelId").asText())) return (ObjectNode) ch;
                }
                return null;
            }
        }
    }

    private void releaseSharedGroup(String key) {
        synchronized (sharedGroups) {
            SharedOnvifGroup g = sharedGroups.get(key);
            if (g != null && --g.refs <= 0) {
                sharedGroups.remove(key);
                g.group.close();
            }
        }
    }

    static String buildAlarmNotifyXml(String sn, String channelGbId, ObjectNode alarm, Instant occurredAt) {
        String type = alarm == null ? "MOTION" : alarm.path("type").asText("MOTION");
        String method;
        String nestedType;
        switch (type) {
            case "MOTION" -> { method = "5"; nestedType = "2"; }
            case "TAMPER" -> { method = "5"; nestedType = "13"; }
            case "VIDEO_LOSS" -> { method = "2"; nestedType = "1"; }
            case "STORAGE" -> { method = "6"; nestedType = "1"; }
            case "INPUT" -> { method = "2"; nestedType = "2"; }
            default -> { method = "2"; nestedType = "1"; }
        }
        String priority = alarm != null && alarm.has("priority") ? alarm.path("priority").asText("2") : "2";
        String timestamp = occurredAt.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        String body = LoopbackSipSupport.xmlTag("AlarmPriority", priority)
                + LoopbackSipSupport.xmlTag("AlarmMethod", method)
                + LoopbackSipSupport.xmlTag("AlarmTime", timestamp)
                + LoopbackSipSupport.xmlTag("AlarmDescription", type)
                + "<Info>" + LoopbackSipSupport.xmlTag("AlarmType", nestedType) + "</Info>";
        return LoopbackSipSupport.manscdp("Notify", "Alarm", sn, channelGbId, body);
    }

    private static UUID parseEprUuid(String epr, String fallbackSeed) {
        if (epr != null && epr.startsWith("urn:uuid:")) {
            try { return UUID.fromString(epr.substring(9)); } catch (IllegalArgumentException ignored) {}
        }
        return UUID.nameUUIDFromBytes(("ds2-onvif:" + fallbackSeed).getBytes(StandardCharsets.UTF_8));
    }
}
