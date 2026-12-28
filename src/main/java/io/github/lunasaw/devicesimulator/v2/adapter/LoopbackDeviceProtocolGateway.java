package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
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
import javax.sip.header.FromHeader;
import javax.sip.header.Header;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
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
    private static final int REGISTRATION_SECONDS = 3600;
    private static final int KEEPALIVE_PERIOD_MS = 3000;

    private final LoopbackProtocolRegistry registry;
    private final Map<String, GbDeviceRuntime> gbRuntimes = new ConcurrentHashMap<>();
    private final Map<String, OnvifDeviceRuntime> onvifRuntimes = new ConcurrentHashMap<>();
    private final Map<String, SharedOnvifGroup> sharedGroups = new HashMap<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();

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
            GbDeviceRuntime rt = gbRuntimes.get(deviceId);
            if (rt == null || rt.generation != generation) return;
            gbRuntimes.remove(deviceId);
            registry.unregisterGbDevice(rt.endpoint());
            rt.close();
        } else if ("ONVIF".equals(protocol)) {
            OnvifDeviceRuntime rt = onvifRuntimes.get(deviceId);
            if (rt == null || rt.generation != generation) return;
            onvifRuntimes.remove(deviceId);
            registry.unregisterOnvifDevice(rt.published);
            rt.close();
        }
    }

    @Override
    public BindingTraffic bindingTraffic(String deviceId, String bindingId, long generation) {
        var rt = gbRuntimes.get(deviceId);
        var b = rt != null && rt.generation == generation ? rt.bindings.get(bindingId) : null;
        return b == null ? new BindingTraffic(false, 0, 0)
                : new BindingTraffic(b.registered && !b.manualOff, b.heartbeatAcks.get(), b.heartbeatFailures.get());
    }

    @Override
    public Integer sendDeviceReport(String deviceId, String bindingId, long generation, String action) {
        var rt = gbRuntimes.get(deviceId);
        if (rt == null || rt.generation != generation) return null;
        var b = rt.bindings.get(bindingId);
        return b == null ? null : rt.sendReport(b, action);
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
    public boolean stopInboundDialog(String deviceId, String dialogKey, long generation) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt == null || (generation > 0 && rt.generation != generation)) return false;
        return rt.stopInboundDialog(dialogKey);
    }

    String activeTcpConnectionId(String deviceId, String bindingId) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        return rt == null ? null : rt.activeTcpConnectionId(bindingId);
    }

    boolean isTcpConnected(String deviceId, String bindingId) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        return rt != null && rt.isTcpConnected(bindingId);
    }

    void forceCloseTcpConnection(String deviceId, String bindingId) {
        GbDeviceRuntime rt = gbRuntimes.get(deviceId);
        if (rt != null) rt.forceCloseTcpConnection(bindingId);
    }

    @Override
    public boolean stopInboundRtspReader(String deviceId, String rtspSession, long generation) {
        OnvifDeviceRuntime rt = onvifRuntimes.get(deviceId);
        if (rt == null || (generation > 0 && rt.generation != generation)) return false;
        return rt.rtsp.stopReader(deviceId, rtspSession);
    }

    @Override
    public List<ObjectNode> deliverAlarm(String sceneId, String deviceId, String channelId,
                                         ObjectNode alarm, List<ObjectNode> registeredBindings) {
        List<AlarmDeliveryEvidence> detailed = deliverAlarmDetailed(sceneId, deviceId, channelId, alarm, registeredBindings);
        List<ObjectNode> deliveries = new ArrayList<>();
        for (AlarmDeliveryEvidence ev : detailed) {
            ObjectNode d = StrictJson.obj()
                    .put("protocol", ev.protocol())
                    .put("state", ev.state());
            if (ev.sentAt() != null && !ev.sentAt().isBlank()) {
                d.put("sentAt", ev.sentAt());
            }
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
            Set<String> seenBindings = new java.util.HashSet<>();
            for (ObjectNode b : registeredBindings) {
                if (b == null || !"REGISTERED".equals(b.path("state").asText())) continue;
                String bid = b.path("bindingId").asText("");
                if (bid.isBlank() || !seenBindings.add(bid)) continue;
                AlarmDeliveryEvidence ev = rt.sendAlarmNotifyDetailed(b, channelId, alarm);
                if (ev != null) deliveries.add(ev);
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
        // 1-4. Internal NVR ONVIF_RTSP probe (marked internal so C8 inbound observer does not misclassify it)
        URI soapUri;
        URI rtspUri;
        registry.enterInternalOnvifSoap(ipcId);
        try {
            // 1. DISCOVERY (real WS-Discovery unicast)
            try {
                var found = new Discovery().unicast(ipc.discoveryAddress(), Duration.ofMillis(800));
                if (found.isEmpty()) {
                    return failFrom(stages, phases, 0, "UNREACHABLE", "WS-Discovery 单播未收到 ProbeMatches");
                }
                soapUri = found.get(0).deviceService();
                stages.add(StrictJson.obj().put("phase", "DISCOVERY").put("state", "SUCCEEDED"));
            } catch (Exception ex) {
                return failFrom(stages, phases, 0, "UNREACHABLE", "WS-Discovery 失败");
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
                return failFrom(stages, phases, 1, "AUTH_FAILED", "ONVIF 鉴权或设备信息读取失败");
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
                return failFrom(stages, phases, 2, "UNREACHABLE", "ONVIF GetProfiles 失败");
            }

            // 4. STREAM_URI (real SOAP GetStreamUri)
            try {
                rtspUri = client.streamUri(mediaUri, profileToken, creds);
                if (rtspUri == null || !"rtsp".equalsIgnoreCase(rtspUri.getScheme())) {
                    return failFrom(stages, phases, 3, "UNSUPPORTED", "ONVIF GetStreamUri 未返回合法 RTSP URI");
                }
                stages.add(StrictJson.obj().put("phase", "STREAM_URI").put("state", "SUCCEEDED"));
            } catch (Exception ex) {
                return failFrom(stages, phases, 3, "UNREACHABLE", "ONVIF GetStreamUri 失败");
            }
        } finally {
            registry.leaveInternalOnvifSoap(ipcId);
        }

        // This RTSP reader can observe RTP and demultiplex encoded access units, but has no decoder.
        var probeBuf = new LoopbackProtocolRegistry.SessionMediaBuffer("probe-" + nvrId + "-" + channelId, ipcId, channelId, "ONVIF");
        try (var rtsp = new LoopbackSipSupport.RtspClientHandle(rtspUri, false, 1200, registry.policy())) {
            InetSocketAddress localAddr = rtsp.localSocketAddress();
            registry.markInternalRtspClient(localAddr);
            try {
                rtsp.setupAndPlay();
                stages.add(StrictJson.obj().put("phase", "SETUP").put("state", "SUCCEEDED"));
                try {
                    rtsp.receiveInto(probeBuf, 800);
                } finally {
                    rtsp.teardown();
                }
            } finally {
                registry.unmarkInternalRtspClient(localAddr);
            }
        } catch (UnsupportedOperationException ex) {
            return failFrom(stages, phases, 4, "UNSUPPORTED", "RTSP 轨道不受支持");
        } catch (Exception ex) {
            if (stages.size() == 4) return failFrom(stages, phases, 4, "UNREACHABLE", "RTSP SETUP/PLAY 失败");
            // Keep any packets already observed; an interrupted read cannot establish zero packets.
        }
        MediaSessionGateway.Observation result = probeBuf.observedEmptyWindow()
                ? MediaSessionGateway.Observation.firstPacketTimeout(0, 0, 800)
                : MediaSessionGateway.Observation.receiverOnly(probeBuf.recvPackets.get(), probeBuf.recvBytes.get(), 800);
        stages.add(result.stages().get(2));
        stages.add(result.stages().get(3));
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

    private static boolean needsUdpSocket(JsonNode activeConfig) {
        JsonNode network = activeConfig.path("network");
        if ("TCP".equals(network.path("transport").asText(""))) return false;
        JsonNode uppers = activeConfig.path("uppers");
        if (uppers.isArray() && !uppers.isEmpty()) {
            String netTr = network.path("transport").asText("UDP");
            for (JsonNode up : uppers) {
                if ("UDP".equals(up.path("transport").asText(netTr))) return true;
            }
            return false;
        }
        return true;
    }

    private static String bindingTransport(JsonNode activeConfig, JsonNode upper) {
        String netTr = activeConfig.path("network").path("transport").asText("UDP");
        if (upper != null && upper.has("transport")) {
            return upper.path("transport").asText(netTr);
        }
        return netTr;
    }

    private void startOrUpdateGb(String deviceId, ObjectNode activeConfig, long generation) {
        GbDeviceRuntime current = gbRuntimes.get(deviceId);
        if (current != null && current.generation > generation) return;
        String bindIp = resolveBindIp(activeConfig);
        JsonNode network = activeConfig.path("network");
        int port = network.path("sipPort").asInt(0);
        String gbId = activeConfig.path("identity").path("gbId").asText("34020000001320000001");
        boolean nextNeedsUdp = needsUdpSocket(activeConfig);
        // The SIP socket is always wildcard (0.0.0.0), so a bindIp change never needs a rebind (and never
        // overlaps the old listener, which Linux rejects with EADDRINUSE).
        if (current != null && current.gbId.equals(gbId)
                && (current.socket != null) == nextNeedsUdp
                && (nextNeedsUdp || current.bindIp.equals(bindIp))
                && (port == current.localPort || (port == 0 && !current.activeConfig.path("network").has("sipPort")))) {
            current.updateConfig(activeConfig, generation, bindIp);
            return;
        }

        // Only a same-port UDP overlap requires giving up the old socket before binding the new one.
        boolean restart = current != null && current.socket != null && nextNeedsUdp && port == current.localPort;
        if (restart) {
            registry.policy().resolveAdvertisedIp(bindIp, network);
            current.close();
        }
        try {
            publishGb(new GbDeviceRuntime(deviceId, gbId, bindIp, port, activeConfig, generation));
        } catch (RuntimeException failure) {
            if (restart) {
                try {
                    publishGb(new GbDeviceRuntime(deviceId, current.gbId, current.bindIp, current.localPort,
                            current.activeConfig, current.generation));
                } catch (RuntimeException restoreFailure) {
                    gbRuntimes.remove(deviceId);
                    registry.unregisterGbDevice(current.endpoint());
                    failure.addSuppressed(restoreFailure);
                }
            }
            throw failure;
        }
        if (current != null && !restart) current.close();
    }

    private void publishGb(GbDeviceRuntime runtime) {
        gbRuntimes.put(runtime.deviceId, runtime);
        registry.registerGbDevice(runtime.endpoint());
    }

    /** Concrete ports once bound. A shared group's key retains its configured port (including auto). */
    private record OnvifListeners(String bindIp, int soap, int rtsp, int discovery, String groupKey) {
        boolean sharesAddress(OnvifListeners other) {
            return bindIp.equals(other.bindIp);
        }

        boolean ownsTcp(int port) {
            return soap == port || rtsp == port;
        }

        boolean needsSdkRelease(OnvifListeners old) {
            return sharesAddress(old) && (old.ownsTcp(soap) || rtsp == old.soap
                    || discovery == old.discovery || (groupKey != null && groupKey.equals(old.groupKey)));
        }
    }

    private void startOrUpdateOnvif(String deviceId, ObjectNode activeConfig, long generation) {
        OnvifDeviceRuntime current = onvifRuntimes.get(deviceId);
        if (current != null && current.generation > generation) return;
        OnvifListeners target = resolveOnvifListeners(activeConfig, current);
        String epr = activeConfig.path("identity").path("onvifUuid").asText(
                current == null ? "urn:uuid:" + UUID.randomUUID() : current.epr);
        if (current != null && target.equals(current.listeners) && current.epr.equals(epr)) {
            current.updateConfig(activeConfig, generation);
            return;
        }

        // SDK 0.1.4 owns SOAP and discovery as one unit. Keep the prior instance until the
        // candidate binds, except for an overlapping socket or a duplicate route in its group.
        boolean restart = current != null && target.needsSdkRelease(current.listeners);
        boolean reuseRtsp = current != null && target.sharesAddress(current.listeners)
                && target.rtsp == current.listeners.rtsp;
        boolean moveRtspToSoap = current != null && target.sharesAddress(current.listeners)
                && target.soap == current.listeners.rtsp;
        target = preflightOnvifListeners(target,
                current != null && target.sharesAddress(current.listeners) ? current.listeners : null);
        if (restart) {
            current.closeServer();
            if (moveRtspToSoap) current.rtsp.close();
        }
        OnvifDeviceRuntime next;
        try {
            next = restart
                    ? startOnvifRuntimeAfterRelease(deviceId, target, epr, activeConfig, generation, reuseRtsp ? current.rtsp : null)
                    : startOnvifRuntime(deviceId, target, epr, activeConfig, generation, reuseRtsp ? current.rtsp : null);
        } catch (RuntimeException failure) {
            if (restart) {
                try {
                    // Restore the exact assigned ports, including those originally chosen automatically.
                    OnvifDeviceRuntime restored = startOnvifRuntimeAfterRelease(deviceId, current.listeners, current.epr,
                            current.activeConfig, current.generation, moveRtspToSoap ? null : current.rtsp);
                    publishOnvif(restored);
                } catch (RuntimeException restoreFailure) {
                    current.rtsp.close();
                    onvifRuntimes.remove(deviceId);
                    registry.unregisterOnvifDevice(current.published);
                    failure.addSuppressed(restoreFailure);
                }
            }
            throw failure;
        }
        publishOnvif(next);
        if (current != null) {
            current.closeServer();
            if (!reuseRtsp) current.rtsp.close();
        }
    }

    private OnvifListeners resolveOnvifListeners(ObjectNode config, OnvifDeviceRuntime current) {
        String bindIp = resolveBindIp(config);
        JsonNode net = config.path("network");
        boolean shared = "SHARED_LISTENER".equals(net.path("mode").asText());
        String advertisedIp = registry.policy().resolveAdvertisedIp(bindIp, net);
        if ("0.0.0.0".equals(bindIp)) {
            bindIp = advertisedIp;
            registry.policy().validateBindAddress(bindIp, "/network/advertisedIp");
        }
        if (!bindIp.equals(advertisedIp)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "ONVIF 监听与通告必须使用同一具体地址",
                    "请让 advertisedIp 与 bindIp 一致，或使用获准的通配监听和本机通告地址");
        }
        if (shared && !"127.0.0.1".equals(bindIp)) {
            throw V2Exception.unprocessable(
                    "UNSUPPORTED", "共享 ONVIF 监听仅支持回环", "跨机请改用独立 ONVIF 监听");
        }
        int soap = Objects.requireNonNullElse(ResourceRegistry.soapPort(net), 0);
        int rtsp = net.path("rtspPort").asInt(0);
        int discovery = net.path("discoveryPort").asInt(0);
        String key = shared ? net.path("listenerId").asText("default") + ":" + soap : null;
        if (soap != 0 && soap == rtsp) {
            throw V2Exception.conflict("RESOURCE_CONFLICT", "SOAP 与 RTSP 不能占用相同的 TCP 端口", "请使用不同端口");
        }
        if (current != null && current.listeners.bindIp.equals(bindIp)) {
            JsonNode prior = current.activeConfig.path("network");
            OnvifListeners old = current.listeners;
            // Omitted twice means keep the assigned listener. Removing an explicit port requests a new one.
            if (soap == 0 && ResourceRegistry.soapPort(prior) == null && Objects.equals(key, old.groupKey)
                    && rtsp != old.soap) soap = old.soap;
            if (rtsp == 0 && !prior.has("rtspPort") && soap != old.rtsp) rtsp = old.rtsp;
            if (discovery == 0 && !prior.has("discoveryPort")) discovery = old.discovery;
        }
        return new OnvifListeners(bindIp, soap, rtsp, discovery, key);
    }

    /** Probe new ports before releasing a conflicting listener. The SDK accepts ports, not sockets,
     * and a failed discovery bind can leave its unstarted HTTP listener occupying a port. */
    private OnvifListeners preflightOnvifListeners(OnvifListeners target, OnvifListeners old) {
        SharedOnvifGroup prior = old == null || old.groupKey == null ? null : sharedGroups.get(old.groupKey);
        if (prior != null && prior.refs > 1 && (target.rtsp == old.soap
                || (target.soap == old.soap && !Objects.equals(target.groupKey, old.groupKey)))) {
            throw new IllegalStateException("ONVIF HTTP listener still in use by other devices");
        }
        try {
            InetAddress address = InetAddress.getByName(target.bindIp);
            boolean joinGroup = target.groupKey != null && sharedGroups.containsKey(target.groupKey);
            try (ServerSocket soap = joinGroup || (old != null && old.ownsTcp(target.soap))
                         ? null : probeTcp("soapPort", target.soap, address);
                 ServerSocket rtsp = old != null && old.ownsTcp(target.rtsp)
                         ? null : probeTcp("rtspPort", target.rtsp, address);
                 DatagramSocket discovery = old != null && target.discovery == old.discovery
                         ? null : probeDiscovery(target.discovery, address)) {
                // Pin automatic assignments while the old ports are still in use.
                return new OnvifListeners(target.bindIp, soap == null ? target.soap : soap.getLocalPort(),
                        rtsp == null ? target.rtsp : rtsp.getLocalPort(),
                        discovery == null ? target.discovery : discovery.getLocalPort(), target.groupKey);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("ONVIF listener replacement failed: " + ex.getMessage(), ex);
        }
    }

    private ServerSocket probeTcp(String field, int port, InetAddress address) throws IOException {
        try {
            return new ServerSocket(port, 1, address);
        } catch (BindException ex) {
            throw bindFailure(field, port, address.getHostAddress(), ex);
        }
    }

    private DatagramSocket probeDiscovery(int port, InetAddress address) throws IOException {
        try {
            return new DatagramSocket(port, address);
        } catch (BindException ex) {
            throw bindFailure("discoveryPort", port, address.getHostAddress(), ex);
        }
    }

    private IllegalStateException bindFailure(String field, int port, String ip, BindException cause) {
        // BindException can also indicate an unavailable local address. Changing the port cannot help.
        if (port == 0 || !("0.0.0.0".equals(ip) || registry.policy().isLocalInterfaceIp(ip))) {
            return new IllegalStateException("Listener bind failed on " + ip + ":" + port, cause);
        }
        return new ListenerPortInUse(field, port, cause);
    }

    /**
     * Rebinding ports the previous owner just closed: the OS may release a closed, selector-registered listener a
     * moment later (Linux), so retry address-in-use briefly instead of losing the device (e.g. while rolling back).
     */
    private OnvifDeviceRuntime startOnvifRuntimeAfterRelease(String deviceId, OnvifListeners target, String epr,
                                                             ObjectNode config, long generation, LoopbackRtspServer retained) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try {
                return startOnvifRuntime(deviceId, target, epr, config, generation, retained);
            } catch (IllegalStateException failure) {
                boolean busy = false;
                for (Throwable t = failure; t != null; t = t.getCause()) busy |= t instanceof BindException;
                if (!busy || System.nanoTime() > deadline) throw failure;
                try {
                    Thread.sleep(25);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    private OnvifDeviceRuntime startOnvifRuntime(String deviceId, OnvifListeners target, String epr,
                                                 ObjectNode config, long generation, LoopbackRtspServer retained) {
        try {
            LoopbackRtspServer rtsp = retained != null ? retained
                    : new LoopbackRtspServer(registry, target.bindIp, target.bindIp, target.rtsp);
            try {
                return new OnvifDeviceRuntime(deviceId, target, epr, config, generation, rtsp);
            } catch (IOException | RuntimeException failure) {
                if (retained == null) rtsp.close();
                throw failure;
            }
        } catch (IOException ex) {
            throw new IllegalStateException("ONVIF listener bind failed on " + target.bindIp + ":" + target.soap
                    + ": " + ex.getMessage(), ex);
        }
    }

    private void publishOnvif(OnvifDeviceRuntime runtime) {
        runtime.publishRtspRoutes();
        onvifRuntimes.put(runtime.deviceId, runtime);
        runtime.registerEndpoint();
    }

    private String resolveBindIp(ObjectNode activeConfig) {
        String ip = activeConfig.path("network").path("bindIp").asText("").strip();
        if (ip.isBlank()) ip = "127.0.0.1";
        registry.policy().validateBindAddress(ip, "/network/bindIp");
        return ip;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (GbDeviceRuntime rt : List.copyOf(gbRuntimes.values())) {
            registry.unregisterGbDevice(rt.endpoint());
            try { rt.close(); } catch (RuntimeException ignored) {}
        }
        gbRuntimes.clear();
        for (OnvifDeviceRuntime rt : List.copyOf(onvifRuntimes.values())) {
            registry.unregisterOnvifDevice(rt.published);
            try { rt.close(); } catch (RuntimeException ignored) {}
        }
        onvifRuntimes.clear();
        synchronized (sharedGroups) {
            for (SharedOnvifGroup g : sharedGroups.values()) {
                try { g.group.close(); } catch (RuntimeException ignored) {}
            }
            sharedGroups.clear();
        }
        scheduler.shutdownNow();
    }

    // ==================== GB28181 Multi-Upper Device Runtime ====================

    private final class GbDeviceRuntime implements AutoCloseable {
        final String deviceId;
        final String gbId;
        /** Configured address: validated and used for advertisement only; the UDP socket itself is always wildcard. */
        volatile String bindIp;
        volatile String advertisedIp;
        final int localPort;
        final DatagramSocket socket;
        volatile ObjectNode activeConfig;
        volatile long generation;
        private record PendingTx(InetSocketAddress expectedRemote, String connectionId, String fromUser, String toUser,
                                 String fromTag, CompletableFuture<Response> future) {}
        private record InviteTxScope(String bindingId, long generation, String callId, long cseq, String method, String branch) {}
        private record CachedInviteTx(Response response, String dialogKey, String fingerprint) {}
        private record TerminatedDialogKey(String bindingId, long generation, String callId, String fromTag, String toTag,
                                           String remoteHost, int remotePort) {}

        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqCounter = new AtomicLong(1);
        private final AtomicLong snCounter = new AtomicLong(100);
        private final Object dialogLock = new Object();
        private final Map<LoopbackSipSupport.TxKey, PendingTx> pending = new ConcurrentHashMap<>();
        private final Map<String, BindingSession> bindings = new ConcurrentHashMap<>();
        private final Map<String, ActiveMediaDialog> dialogs = new ConcurrentHashMap<>();
        private final Map<InviteTxScope, CachedInviteTx> inviteTxs = new LinkedHashMap<>();
        private final Set<InviteTxScope> cancelledTxs = new java.util.LinkedHashSet<>();
        private final Set<TerminatedDialogKey> terminatedDialogs = new java.util.LinkedHashSet<>();
        private final Thread rxThread;

        private final class BindingSession {
            final String bindingId;
            final String peerId;
            final boolean external;
            final String transport;
            final String remoteHost;
            final int remotePort;
            final String serverId;
            final String realm;
            final String registeredId;
            final String targetRef;
            final String credentialRef;
            final long upperGeneration;
            final SipTcpTransport.SipTcpClient tcpClient;
            volatile String regCallId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
            volatile String activeConnectionId;
            volatile InetSocketAddress activeTcpLocalAddress;
            volatile boolean registered;
            volatile boolean manualOff;
            volatile boolean heartbeatPaused;
            final AtomicLong heartbeatAcks = new AtomicLong();
            final AtomicLong heartbeatFailures = new AtomicLong();
            volatile ScheduledFuture<?> keepaliveTask;
            final AtomicBoolean broadcastPending = new AtomicBoolean();
            final Map<String, GbDeviceSubscription> subscriptions = new ConcurrentHashMap<>();

            void releaseSubscriptions() {
                subscriptions.values().forEach(GbDeviceSubscription::cancel);
                subscriptions.clear();
            }

            GbDeviceSubscription alarmSubscription(String channelCode) {
                return subscriptions.values().stream().filter(sub -> "Alarm".equals(sub.kind) && sub.active(System.nanoTime())
                        && (registeredId.equals(sub.target) || channelCode.equals(sub.target))).findFirst().orElse(null);
            }

            private ScheduledFuture<?> retryTask;
            private volatile long retryTicket;
            private int retryDelay = 1;

            BindingSession(String bindingId, String peerId, boolean external, String transport, String remoteHost, int remotePort,
                           String serverId, String realm, String targetRef, String credentialRef) {
                this.bindingId = bindingId;
                this.peerId = peerId;
                this.external = external;
                this.transport = LoopbackSipSupport.normalizeTransport(transport);
                this.registeredId = identityFor(peerId);
                this.remoteHost = remoteHost;
                this.remotePort = remotePort;
                this.serverId = serverId;
                this.realm = realm;
                this.targetRef = targetRef;
                this.credentialRef = credentialRef;
                var local = external ? null : registry.peer(peerId);
                this.upperGeneration = local == null ? -1 : local.generation();
                // One external upper can use the device's reserved SIP port as its stable TCP source.
                // Multiple bindings need separate connections and must not compete for that endpoint.
                int sourcePort = external && activeConfig.path("uppers").size() == 1 ? localPort : 0;
                this.tcpClient = "TCP".equals(this.transport)
                        ? new SipTcpTransport.SipTcpClient(deviceId + "-" + bindingId, bindIp, sourcePort, remoteHost, remotePort,
                                GbDeviceRuntime.this.generation, registry, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES,
                                SIP_TX_TIMEOUT_MS,
                                (conn, frame) -> onTcpFrame(this, conn, frame),
                                conn -> onTcpDisconnect(this, conn))
                        : null;
            }

            boolean tcp() { return "TCP".equals(transport); }

            int localSipPort() {
                if (tcp()) {
                    InetSocketAddress addr = activeTcpLocalAddress;
                    return addr != null ? addr.getPort() : Math.max(1, localPort);
                }
                return localPort;
            }

            void cancelKeepalive() {
                ScheduledFuture<?> f = keepaliveTask;
                keepaliveTask = null;
                if (f != null) f.cancel(false);
            }

            private boolean pending(long ticket) {
                return retryTicket == ticket && !rtClosed.get() && !manualOff && !registered
                        && gbRuntimes.get(deviceId) == GbDeviceRuntime.this && bindings.get(bindingId) == this;
            }

            synchronized void scheduleReconnect() {
                if (!external || !tcp() || !pending(retryTicket) || scheduler.isShutdown()) return;
                if (retryTask != null) retryTask.cancel(false);
                long ticket = ++retryTicket;
                long gen = generation;
                retryTask = scheduler.schedule(() -> {
                    var bridge = registry.stateBridge();
                    if (bridge != null && pending(ticket)) {
                        // Resolve the current binding and credentials again through the normal registration path.
                        bridge.retryRegistration(deviceId, peerId, gen, () -> pending(ticket));
                    }
                }, retryDelay, TimeUnit.SECONDS);
                retryDelay = Math.min(15, retryDelay * 2);
            }

            synchronized void cancelReconnect() {
                ++retryTicket;
                if (retryTask != null) retryTask.cancel(false);
                retryTask = null;
                retryDelay = 1;
            }

            void disconnectTcp() {
                releaseSubscriptions();
                InetSocketAddress prevAddr = activeTcpLocalAddress;
                activeConnectionId = null;
                activeTcpLocalAddress = null;
                if (prevAddr != null) {
                    registry.unregisterGbDeviceTcpSource(deviceId, peerId, GbDeviceRuntime.this.generation, prevAddr);
                } else {
                    registry.unregisterGbDeviceTcpSource(deviceId, peerId, GbDeviceRuntime.this.generation);
                }
                if (tcpClient != null) tcpClient.disconnectCurrent();
            }

            void closeTransport() {
                releaseSubscriptions();
                cancelReconnect();
                cancelKeepalive();
                InetSocketAddress prevAddr = activeTcpLocalAddress;
                activeConnectionId = null;
                activeTcpLocalAddress = null;
                if (prevAddr != null) {
                    registry.unregisterGbDeviceTcpSource(deviceId, peerId, GbDeviceRuntime.this.generation, prevAddr);
                } else {
                    registry.unregisterGbDeviceTcpSource(deviceId, peerId, GbDeviceRuntime.this.generation);
                }
                if (tcpClient != null) tcpClient.close();
            }
        }

        private final class ActiveMediaDialog {
            final String dialogKey;
            final String bindingId;
            final String peerId;
            final boolean external;
            final long deviceGeneration;
            final InviteTxScope inviteTxScope;
            final String callId;
            final String fromTag;
            final String toTag;
            final String sipRemoteHost;
            final int sipRemotePort;
            final String sipConnectionId;
            final String channelId;
            final String channelGbId;
            final String mediaType;
            final String remoteHost;
            final int remoteRtpPort;
            final int payloadType;
            final long ssrc;
            final boolean audioOnly;
            final String answerDirection;
            final boolean signalOnly;
            final String streamProfile;
            final DatagramSocket rtpSocket;
            final AtomicInteger rtpSeq = new AtomicInteger(1);
            final AtomicLong frameSeq = new AtomicLong();
            final AtomicLong sentPackets = new AtomicLong();
            final AtomicLong sentBytes = new AtomicLong();
            final AtomicLong sendStartNs = new AtomicLong();
            final AtomicLong lastReportedPackets = new AtomicLong();
            final AtomicBoolean acknowledged = new AtomicBoolean();
            final AtomicBoolean stopped = new AtomicBoolean();
            final AtomicBoolean socketClosed = new AtomicBoolean();
            volatile boolean paused;
            volatile ScheduledFuture<?> sendTask;
            volatile ScheduledFuture<?> ackTimeoutTask;

            ActiveMediaDialog(String dialogKey, String bindingId, String peerId, boolean external, long deviceGeneration,
                              InviteTxScope inviteTxScope, String callId, String fromTag, String toTag,
                              String sipRemoteHost, int sipRemotePort, String sipConnectionId, String channelId, String channelGbId,
                              String mediaType, String remoteHost, int remoteRtpPort, int payloadType, long ssrc,
                              boolean audioOnly, String answerDirection, boolean signalOnly, String streamProfile, DatagramSocket rtpSocket) {
                this.dialogKey = dialogKey;
                this.bindingId = bindingId;
                this.peerId = peerId;
                this.external = external;
                this.deviceGeneration = deviceGeneration;
                this.inviteTxScope = inviteTxScope;
                this.callId = callId;
                this.fromTag = fromTag;
                this.toTag = toTag;
                this.sipRemoteHost = sipRemoteHost;
                this.sipRemotePort = sipRemotePort;
                this.sipConnectionId = sipConnectionId;
                this.channelId = channelId;
                this.channelGbId = channelGbId;
                this.mediaType = mediaType;
                this.remoteHost = remoteHost;
                this.remoteRtpPort = remoteRtpPort;
                this.payloadType = payloadType;
                this.ssrc = ssrc;
                this.audioOnly = audioOnly;
                this.answerDirection = answerDirection;
                this.signalOnly = signalOnly;
                this.streamProfile = (streamProfile == null || streamProfile.isBlank()) ? "MAIN" : streamProfile;
                this.rtpSocket = rtpSocket;
            }

            boolean isAcknowledged() {
                return acknowledged.get();
            }

            boolean markAcknowledged() {
                if (stopped.get()) return false;
                if (acknowledged.compareAndSet(false, true)) {
                    ScheduledFuture<?> to = ackTimeoutTask;
                    ackTimeoutTask = null;
                    if (to != null) to.cancel(false);
                    return true;
                }
                return false;
            }

            TerminatedDialogKey terminatedKey() {
                return new TerminatedDialogKey(bindingId, deviceGeneration, callId, fromTag, toTag,
                        sipRemoteHost, sipRemotePort);
            }

            long elapsedSendMs() {
                long started = sendStartNs.get();
                return started == 0L ? 0L : Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }

            // The connected socket accepts packets only from the negotiated media endpoint.
            // Closing it on BYE / revoke / runtime shutdown also releases this blocking reader.
            void receiveAudio() {
                byte[] raw = new byte[2048];
                DatagramPacket packet = new DatagramPacket(raw, raw.length);
                long packets = 0, bytes = 0, start = 0;
                Integer stream = null;
                try {
                    // Also release a reverse leg if the upper disappears before sending BYE.
                    if ("recvonly".equals(answerDirection)) rtpSocket.setSoTimeout(15_000);
                    while (!stopped.get() && !rtClosed.get()) {
                        packet.setLength(raw.length);
                        rtpSocket.receive(packet);
                        int length = packet.getLength();
                        var header = SyntheticMediaCodec.parseRtpHeader(raw, length);
                        if (header == null || header.payloadType() != SyntheticMediaCodec.PCMA_PAYLOAD_TYPE
                                || (stream != null && stream != header.ssrc())
                                || (ssrc > 0 && ssrc != Integer.toUnsignedLong(header.ssrc()))) continue;
                        int padding = (raw[0] & 0x20) == 0 ? 0 : Byte.toUnsignedInt(raw[length - 1]);
                        int end = length - padding;
                        if (end <= header.payloadOffset() || (padding == 0 && (raw[0] & 0x20) != 0)) continue;
                        double level = SyntheticMediaCodec.computeDbfs(Arrays.copyOfRange(raw, header.payloadOffset(), end));
                        stream = header.ssrc();
                        if (packets++ == 0) start = System.nanoTime();
                        bytes += length;
                        var bridge = registry.stateBridge();
                        if (bridge != null && !stopped.get()) {
                            long elapsed = Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                            bridge.onInboundAudio(new InboundAudioStats(deviceId, dialogKey, deviceGeneration,
                                    packets, bytes, elapsed, level));
                        }
                    }
                } catch (IOException closed) {
                    if (!stopped.get() && stopInboundDialog(dialogKey)) {
                        var bridge = registry.stateBridge();
                        if (bridge != null) bridge.onInboundBye(new InboundByeEvent(
                                deviceId, bindingId, peerId, deviceGeneration, external, dialogKey, callId, false,
                                closed instanceof java.net.SocketTimeoutException ? "MEDIA_TIMEOUT" : "MEDIA_CLOSED",
                                sentPackets.get(), sentBytes.get(), elapsedSendMs(), null));
                    }
                }
            }

            void startSending() {
                if (stopped.get() || signalOnly || rtpSocket == null || sendTask != null) return;
                if (external && audioOnly && !"sendonly".equals(answerDirection)) {
                    Thread reader = new Thread(this::receiveAudio, "v2-pcma-" + dialogKey);
                    reader.setDaemon(true);
                    reader.start();
                }
                if ("recvonly".equals(answerDirection)) return;
                sendTask = scheduler.scheduleAtFixedRate(() -> {
                    if (rtClosed.get() || stopped.get() || paused || rtpSocket.isClosed()) return;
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
                        long nowNs = System.nanoTime();
                        sendStartNs.compareAndSet(0L, nowNs);
                        for (byte[] p : pkts) {
                            rtpSocket.send(new DatagramPacket(p, p.length));
                            sentPackets.incrementAndGet();
                            sentBytes.addAndGet(p.length);
                        }
                        long pktsNow = sentPackets.get();
                        if (external && pktsNow > 0 && (lastReportedPackets.get() == 0 || pktsNow - lastReportedPackets.get() >= 5)) {
                            lastReportedPackets.set(pktsNow);
                            var bridge = registry.stateBridge();
                            if (bridge != null) {
                                bridge.onInboundSenderProgress(new InboundSenderStats(
                                        deviceId, dialogKey, deviceGeneration, pktsNow, sentBytes.get(), elapsedSendMs()));
                            }
                        }
                    } catch (IOException ignored) {
                        stop();
                    }
                }, 0, audioOnly ? 20 : 40, TimeUnit.MILLISECONDS);
            }

            void stop() {
                stopped.set(true);
                ScheduledFuture<?> to = ackTimeoutTask;
                ackTimeoutTask = null;
                if (to != null) to.cancel(false);
                ScheduledFuture<?> f = sendTask;
                sendTask = null;
                if (f != null) f.cancel(false);
                if (rtpSocket != null && socketClosed.compareAndSet(false, true)) {
                    if (!rtpSocket.isClosed()) rtpSocket.close();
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
            if (needsUdpSocket(activeConfig)) {
                DatagramSocket candidate = null;
                try {
                    candidate = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET).socket();
                    candidate.bind(new InetSocketAddress(port));
                    candidate.setReceiveBufferSize(512 * 1024);
                    this.socket = candidate;
                    registry.onSocketOpened();
                } catch (IOException | RuntimeException ex) {
                    if (candidate != null) candidate.close();
                    if (ex instanceof BindException busy) throw bindFailure("sipPort", port, bindIp, busy);
                    throw new IllegalStateException("GB28181 UDP bind failed on " + bindIp + ":" + port + ": " + ex.getMessage(), ex);
                }
                this.localPort = socket.getLocalPort();
                this.rxThread = new Thread(this::receiveLoop, "v2-gb-dev-" + deviceId);
                this.rxThread.setDaemon(true);
                this.rxThread.start();
            } else {
                this.socket = null;
                this.localPort = port;
                this.rxThread = null;
            }
        }

        String activeTcpConnectionId(String bindingId) {
            BindingSession bs = bindings.get(bindingId);
            if (bs == null || bs.tcpClient == null) return null;
            SipTcpTransport.TcpConnection conn = bs.tcpClient.currentConnection();
            return conn == null ? null : conn.connectionId();
        }

        boolean isTcpConnected(String bindingId) {
            BindingSession bs = bindings.get(bindingId);
            return bs != null && bs.tcpClient != null && bs.tcpClient.isConnected();
        }

        void forceCloseTcpConnection(String bindingId) {
            BindingSession bs = bindings.get(bindingId);
            if (bs != null && bs.tcpClient != null) {
                SipTcpTransport.TcpConnection conn = bs.tcpClient.currentConnection();
                if (conn != null) conn.close();
            }
        }

        private String identityFor(String upperId) {
            for (JsonNode binding : activeConfig.path("uppers")) {
                if (upperId.equals(binding.path("peerId").asText())) return binding.path("gbId").asText(gbId);
            }
            return gbId;
        }

        LoopbackProtocolRegistry.GbDeviceEndpoint endpoint() {
            Map<String, String> mapped = new java.util.LinkedHashMap<>();
            for (JsonNode binding : activeConfig.path("uppers")) {
                mapped.put(binding.path("peerId").asText(), binding.path("gbId").asText(gbId));
            }
            return new LoopbackProtocolRegistry.GbDeviceEndpoint(deviceId, gbId, bindIp, advertisedIp, localPort, generation, mapped);
        }

        void updateConfig(ObjectNode nextConfig, long gen, String nextBindIp) {
            this.bindIp = nextBindIp;
            this.advertisedIp = registry.policy().resolveAdvertisedIp(nextBindIp, nextConfig.path("network"));
            this.activeConfig = nextConfig.deepCopy();
            this.generation = gen;
            registry.registerGbDevice(endpoint());
            // Remove bindings for uppers removed from config; keep untouched bindings alive.
            Set<String> keepPeers = new java.util.HashSet<>();
            for (JsonNode up : nextConfig.path("uppers")) {
                keepPeers.add(up.path("peerId").asText());
            }
            for (var it = bindings.entrySet().iterator(); it.hasNext(); ) {
                BindingSession bs = it.next().getValue();
                if (!keepPeers.contains(bs.peerId)) {
                    unregisterBinding(bs.bindingId, gen);
                    bs.closeTransport();
                    it.remove();
                }
            }
        }

        RegistrationEvidence registerBindingDetailed(String bindingId, ObjectNode upper, long gen) {
            if (rtClosed.get() || registry.isNetworkDown(deviceId)) {
                BindingSession interrupted = bindings.get(bindingId);
                if (interrupted != null) interrupted.scheduleReconnect();
                return new RegistrationEvidence("RECONNECTING", "NONE",
                        StrictJson.obj().put("code", "UNREACHABLE").put("message", "设备断网或已停止")
                                .put("phase", "SIGNAL").put("retryable", true).put("next", "恢复网络后重试"),
                        "LOCAL", null, null, null, null);
            }
            String peerId = upper == null ? "" : upper.path("peerId").asText("");
            String credentialRef = upper == null ? null : upper.path("credentialRef").asText(null);
            BindingSession resolved;
            String password;
            try {
                var target = registry.resolveGbUpper(deviceId, peerId, credentialRef);
                resolved = resolveUpperSession(bindingId, peerId, target, upper, credentialRef);
                password = resolved == null ? null : credentialFor(resolved, target);
            } catch (V2Exception denied) {
                BindingSession previous = bindings.remove(bindingId);
                if (previous != null) previous.closeTransport();
                return new RegistrationEvidence("REJECTED", "NONE", denied.toIssueNode(),
                        "LOCAL", null, null, null, null);
            }
            if (resolved == null) {
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE")
                        .put("message", "目标上级未运行或无可用地址: " + peerId)
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动本地 GB_UPPER 测试端");
                return new RegistrationEvidence("RECONNECTING", "NONE", iss, "LOCAL", null, null, null, null);
            }
            resolved.manualOff = false;
            bindings.put(bindingId, resolved);
            var result = performRegisterDetailed(resolved, REGISTRATION_SECONDS, password);
            if ("RECONNECTING".equals(result.state())) resolved.scheduleReconnect();
            else if ("REJECTED".equals(result.state())) resolved.cancelReconnect();
            return result;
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
            bs.cancelReconnect();
            bs.cancelKeepalive();
            stopDialogsForBinding(bindingId, "UNREGISTER");
            if (bs.registered && !rtClosed.get()) {
                try {
                    var target = registry.resolveGbUpper(deviceId, bs.peerId, bs.credentialRef);
                    return performRegisterDetailed(bs, 0, credentialFor(bs, target));
                } catch (V2Exception denied) {
                    bs.registered = false;
                    return new RegistrationEvidence("MANUAL_OFF", "NONE", denied.toIssueNode(),
                            "LOCAL", null, 0, null, null);
                } catch (RuntimeException ex) {
                    bs.registered = false;
                    ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE")
                            .put("message", "UNREGISTER 发送异常")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "核对本地网络与上级状态");
                    return new RegistrationEvidence("MANUAL_OFF", "NONE", iss, "SENT", null, 0, null, null);
                }
            }
            bs.registered = false;
            var upperCtrl = registry.upperController(bs.peerId);
            Boolean upperObserved = upperCtrl == null ? null : upperCtrl.isDeviceRegistered(bs.registeredId);
            return new RegistrationEvidence("MANUAL_OFF", "NONE", null, "LOCAL", null, 0, upperObserved, null);
        }

        void setHeartbeatPaused(String bindingId, boolean paused) {
            BindingSession bs = bindings.get(bindingId);
            if (bs != null) bs.heartbeatPaused = paused;
        }

        AlarmDeliveryEvidence sendAlarmNotifyDetailed(ObjectNode binding, String channelId, ObjectNode alarm) {
            if (binding == null || rtClosed.get() || channelId == null || channelId.isBlank()) {
                return null;
            }
            String bindingId = binding.path("bindingId").asText("");
            String peerId = binding.path("peerId").asText("");
            String expectedGbId = binding.path("gbId").asText("");
            JsonNode genNode = binding.get("generation");
            if (bindingId.isBlank() || peerId.isBlank() || expectedGbId.isBlank()
                    || genNode == null || !genNode.isIntegralNumber()) {
                return null;
            }
            long bindingGen = genNode.asLong(-1L);
            if (bindingGen <= 0 || bindingGen != this.generation) {
                return null;
            }
            BindingSession bs = bindings.get(bindingId);
            if (bs == null || !bs.registered || bs.manualOff
                    || !bs.peerId.equals(peerId)
                    || !bs.registeredId.equals(expectedGbId)
                    || !isCurrentUpperSession(bs)) {
                return null;
            }
            var bridge = registry.stateBridge();
            if (bridge == null || !bridge.isChannelGranted(deviceId, bs.peerId, channelId)) {
                return null;
            }
            var grant = PeerProtocolGateway.ChannelGrant.resolve(
                    bridge.grantedChannels(deviceId, bs.peerId), bs.registeredId, channelId, null);
            if (grant == null || !matchesBindingSharedChannels(binding, channelId, grant.sharedCode())) {
                return null;
            }
            if (rtClosed.get() || gbRuntimes.get(deviceId) != this || this.generation != bindingGen
                    || bindings.get(bindingId) != bs || !bs.registered || bs.manualOff
                    || !isCurrentUpperSession(bs)) {
                return null;
            }
            if (registry.isNetworkDown(deviceId)) {
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "FAILED", null, 0L, null, null);
            }
            long startNs = System.nanoTime();
            String xml = buildAlarmNotifyXml(String.valueOf(snCounter.incrementAndGet()), grant.sharedCode(), alarm, Instant.now());
            StringBuilder transcript = new StringBuilder(1024);
            AtomicReference<String> sentAt = new AtomicReference<>();
            try {
                Request req = reportRequest(bs, xml, bs.alarmSubscription(grant.sharedCode()));
                Response reply = sendAndAwaitStrict(bs, req, sentAt);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(req));
                if (reply == null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, "(TIMEOUT: no SIP response)");
                    return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "UNCONFIRMED", null, elapsedMs,
                            capTranscript(transcript), sentAt.get());
                }
                appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(reply));
                int code = reply.getStatusCode();
                String state = (code >= 200 && code < 300) ? "CONFIRMED" : "FAILED";
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", state, code, elapsedMs,
                        capTranscript(transcript), sentAt.get());
            } catch (Exception ex) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                return new AlarmDeliveryEvidence(peerId, bindingId, "GB28181", "FAILED", null, elapsedMs,
                        capTranscript(transcript), sentAt.get());
            }
        }

        private boolean isCurrentUpperSession(BindingSession bs) {
            if (bs.external) return registry.policy().isHostAllowed(bs.remoteHost);
            if (bs.upperGeneration < 0) return false;
            var upper = registry.peer(bs.peerId);
            var controller = registry.upperController(bs.peerId);
            return upper != null && upper.generation() == bs.upperGeneration
                    && upper.advertisedIp().equals(bs.remoteHost)
                    && upper.sipPort() == bs.remotePort
                    && upper.serverId().equals(bs.serverId)
                    && controller != null && controller.isDeviceRegistered(bs.registeredId);
        }

        private static boolean matchesBindingSharedChannels(ObjectNode binding, String channelId, String sharedCode) {
            if (!binding.has("sharedChannels")) return true;
            JsonNode shared = binding.get("sharedChannels");
            if (!shared.isArray()) return false;
            for (JsonNode entry : shared) {
                if (!channelId.equals(entry.path("channelId").asText(""))) continue;
                String explicitCode = entry.path("gbId").asText("");
                return explicitCode.isEmpty() || sharedCode.equals(explicitCode);
            }
            return false;
        }

        private String credentialFor(BindingSession session, LoopbackProtocolRegistry.GbUpper target) {
            if (target == null || target.external() != session.external
                    || !Objects.equals(target.targetRef(), session.targetRef)
                    || (target.external() && target.targetRef() == null
                    && (!Objects.equals(target.directHost(), session.remoteHost) || target.directPort() != session.remotePort))) {
                throw V2Exception.targetDenied("原上级已不可用");
            }
            return target.external() ? target.secret() : registry.resolveGbPassword(session.credentialRef, session.peerId);
        }

        private BindingSession resolveUpperSession(String bindingId, String peerId,
                                                   LoopbackProtocolRegistry.GbUpper target, ObjectNode upperCfg,
                                                   String credentialRef) {
            if (target == null) return null;
            String reqTransport = bindingTransport(activeConfig, upperCfg);
            if (!reqTransport.equals(target.transport())) {
                throw V2Exception.unprocessable("UNSUPPORTED",
                        "设备绑定 SIP 传输 (" + reqTransport + ") 与目标上级传输 (" + target.transport() + ") 不匹配，拒绝静默降级",
                        "请将设备与目标上级的 SIP 传输配置为一致");
            }
            if (!target.external()) {
                var peer = registry.peer(peerId);
                if (peer == null || !"GB_UPPER".equals(peer.role()) || peer.sipPort() <= 0) return null;
                if (!reqTransport.equals(peer.transport())) {
                    throw V2Exception.unprocessable("UNSUPPORTED",
                            "设备绑定 SIP 传输 (" + reqTransport + ") 与本地上级传输 (" + peer.transport() + ") 不匹配，拒绝静默降级",
                            "请将设备与目标上级的 SIP 传输配置为一致");
                }
                String realm = firstNonBlank(target.realm(), peer.serverId().length() >= 10 ? peer.serverId().substring(0, 10) : null);
                return sessionFor(bindingId, peerId, false, reqTransport, peer.advertisedIp(), peer.sipPort(), peer.serverId(), realm, null, credentialRef);
            }
            String ref = target.targetRef();
            if (ref != null) {
                ObjectNode ep = registry.policy().endpoint(ref);
                if (ep == null || !"GB_UPPER".equals(ep.path("role").asText())) return null;
                String[] hp = ep.path("address").asText().split(":", 2);
                if (hp.length != 2 || !registry.policy().isHostAllowed(hp[0])) return null;
                // uppers[].gbId identifies the device on this binding, never the registrar.
                String serverId = firstNonBlank(target.gbId(),
                        registry.deploymentProps().getProperty("gb." + ref + ".serverId"), "34020000002000000001");
                String realm = firstNonBlank(target.realm(), serverId.substring(0, 10));
                return sessionFor(bindingId, peerId, true, reqTransport, hp[0], Integer.parseInt(hp[1]), serverId, realm, ref, credentialRef);
            }
            if (target.directHost() != null && target.directPort() >= 1 && target.directPort() <= 65535) {
                if (!registry.policy().isHostAllowed(target.directHost())) {
                    throw V2Exception.targetDenied("外部上级直连地址未获部署授权");
                }
                String serverId = firstNonBlank(target.gbId(), "34020000002000000001");
                String realm = firstNonBlank(target.realm(), serverId.substring(0, 10));
                return sessionFor(bindingId, peerId, true, reqTransport, target.directHost(), target.directPort(),
                        serverId, realm, null, credentialRef);
            }
            return null;
        }

        private BindingSession sessionFor(String bindingId, String peerId, boolean external, String transport, String host, int port,
                                          String serverId, String realm, String targetRef, String credentialRef) {
            BindingSession existing = bindings.get(bindingId);
            var currentUpper = external ? null : registry.peer(peerId);
            if (existing != null && existing.peerId.equals(peerId) && existing.external == external
                    && existing.transport.equals(transport)
                    && existing.remotePort == port
                    && existing.upperGeneration == (currentUpper == null ? -1 : currentUpper.generation())
                    && existing.registeredId.equals(identityFor(peerId))
                    && existing.remoteHost.equals(host) && existing.serverId.equals(serverId)
                    && Objects.equals(existing.realm, realm)
                    && Objects.equals(existing.targetRef, targetRef) && Objects.equals(existing.credentialRef, credentialRef)) {
                return existing;
            }
            if (existing != null) existing.closeTransport();
            return new BindingSession(bindingId, peerId, external, transport, host, port, serverId, realm, targetRef, credentialRef);
        }

        private String firstNonBlank(String... values) {
            for (String v : values) {
                if (v != null && !v.isBlank()) return v.strip();
            }
            return null;
        }

        private boolean ensureTcpReadyForRegister(BindingSession bs) throws IOException {
            SipTcpTransport.TcpConnection conn = bs.tcpClient.ensureConnected();
            synchronized (bs) {
                if (conn != bs.tcpClient.currentConnection()) throw new IOException("SIP TCP connection retired");
                if (conn.connectionId().equals(bs.activeConnectionId)) return false;
                bs.activeConnectionId = conn.connectionId();
                bs.activeTcpLocalAddress = conn.localAddress();
                bs.regCallId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
                registry.registerGbDeviceTcpSource(deviceId, bs.peerId, this.generation, conn.localAddress());
                return true;
            }
        }

        private RegistrationEvidence performRegisterDetailed(BindingSession bs, int expires, String password) {
            StringBuilder transcript = new StringBuilder(1024);
            try {
                boolean reusedTcp = false;
                if (bs.tcp()) {
                    if (expires > 0) {
                        reusedTcp = !ensureTcpReadyForRegister(bs);
                    } else if (bs.tcpClient.currentConnection() == null) {
                        bs.registered = false;
                        bs.cancelKeepalive();
                        bs.disconnectTcp();
                        var upperCtrl = registry.upperController(bs.peerId);
                        Boolean upperObserved = upperCtrl == null ? null : upperCtrl.isDeviceRegistered(bs.registeredId);
                        return new RegistrationEvidence("MANUAL_OFF", "NONE", null,
                                "LOCAL", null, 0, upperObserved, null);
                    }
                }
                Request req = buildRegisterRequest(bs, expires);
                appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(req));
                Response reply;
                try {
                    reply = sendAndAwaitStrict(bs, req, null);
                } catch (IOException ioEx) {
                    if (bs.tcp() && expires > 0 && reusedTcp) {
                        // Half-open TCP connection broke on write; establish a fresh TCP connection once.
                        ensureTcpReadyForRegister(bs);
                        req = buildRegisterRequest(bs, expires);
                        appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort + " (Reconnect)",
                                LoopbackSipSupport.redactSipMessage(req));
                        reply = sendAndAwaitStrict(bs, req, null);
                    } else {
                        throw ioEx;
                    }
                }
                if (reply != null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, LoopbackSipSupport.redactSipMessage(reply));
                }
                if (password != null && reply != null && (reply.getStatusCode() == Response.UNAUTHORIZED
                        || reply.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    Request authReq = buildRegisterRequest(bs, expires);
                    Header authHdr = LoopbackSipSupport.buildDigestAuthorization(authReq, reply, bs.registeredId, password);
                    if (authHdr != null) {
                        authReq.addHeader(authHdr);
                        appendTranscript(transcript, ">>> " + bs.remoteHost + ":" + bs.remotePort + " (Digest)",
                                LoopbackSipSupport.redactSipMessage(authReq));
                        reply = sendAndAwait(bs, authReq);
                        if (reply != null) {
                            appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort,
                                    LoopbackSipSupport.redactSipMessage(reply));
                        }
                    }
                }
                var upperCtrl = registry.upperController(bs.peerId);
                Boolean upperObserved = upperCtrl == null ? null : upperCtrl.isDeviceRegistered(bs.registeredId);
                if (reply == null) {
                    appendTranscript(transcript, "<<< " + bs.remoteHost + ":" + bs.remotePort, "(TIMEOUT: no SIP response)");
                    if (expires > 0) bs.registered = false;
                    else { bs.registered = false; bs.cancelKeepalive(); if (bs.tcp()) bs.disconnectTcp(); }
                    ObjectNode iss = StrictJson.obj().put("code", "TIMEOUT").put("message", "REGISTER 未收到上级应答")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级 SIP 监听与端口");
                    return new RegistrationEvidence(expires == 0 ? "MANUAL_OFF" : "RECONNECTING", "NONE", iss,
                            "SENT", null, expires, upperObserved, capTranscript(transcript));
                }
                int code = reply.getStatusCode();
                if (code >= 200 && code < 300) {
                    if (expires == 0) {
                        bs.registered = false;
                        bs.releaseSubscriptions();
                        bs.cancelKeepalive();
                        if (bs.tcp()) bs.disconnectTcp();
                        return new RegistrationEvidence("MANUAL_OFF", "NONE", null,
                                "CONFIRMED", code, 0, upperObserved, capTranscript(transcript));
                    }
                    synchronized (bs) {
                        if (bs.tcp() && bs.tcpClient.currentConnection() == null) {
                            throw new IOException("SIP TCP connection closed during registration");
                        }
                        bs.cancelReconnect();
                        bs.registered = true;
                        scheduleKeepalive(bs);
                    }
                    return new RegistrationEvidence("REGISTERED", bs.heartbeatPaused ? "PAUSED" : "FRESH", null,
                            "CONFIRMED", code, expires, upperObserved, capTranscript(transcript));
                }
                bs.registered = false;
                if (expires == 0 && bs.tcp()) bs.disconnectTcp();
                ObjectNode iss = StrictJson.obj().put("code", code == 401 || code == 403 || code == 407 ? "AUTH_FAILED" : "PEER_REJECTED")
                        .put("message", "上级拒绝 REGISTER (SIP " + code + ")")
                        .put("phase", "SIGNAL").put("retryable", false).put("next", "核对设备国标编码与 Digest 凭据");
                return new RegistrationEvidence(expires == 0 ? "MANUAL_OFF" : "REJECTED", "NONE", iss,
                        "RECEIVED", code, expires, upperObserved, capTranscript(transcript));
            } catch (V2Exception denied) {
                bs.registered = false;
                if (bs.tcp()) bs.disconnectTcp();
                return new RegistrationEvidence("REJECTED", "NONE", denied.toIssueNode(),
                        "LOCAL", null, expires, null, capTranscript(transcript));
            } catch (Exception ex) {
                bs.registered = false;
                if (bs.tcp()) bs.disconnectTcp();
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "REGISTER 发送异常")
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
            int viaPort = bs.localSipPort();
            FromDevice from = FromDevice.getInstance(bs.registeredId, advertisedIp, viaPort, bs.transport);
            ToDevice to = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, bs.transport);
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, bs.regCallId);
            var aor = SipRequestUtils.createAddress(bs.registeredId, bs.remoteHost + ":" + bs.remotePort);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(aor);
            ContactHeader contact = LoopbackSipSupport.createContactHeader(bs.registeredId, advertisedIp + ":" + viaPort, bs.transport);
            contact.setExpires(expires);
            req.setHeader(contact);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqCounter.incrementAndGet());
            LoopbackSipSupport.applyTransport(req, bs.transport);
            return req;
        }

        private void scheduleKeepalive(BindingSession bs) {
            bs.cancelKeepalive();
            bs.keepaliveTask = scheduler.scheduleAtFixedRate(() -> sendReport(bs, "HEARTBEAT"),
                    500, KEEPALIVE_PERIOD_MS, TimeUnit.MILLISECONDS);
        }

        private Integer sendReport(BindingSession bs, String action) {
            if (rtClosed.get() || bs.manualOff || !bs.registered || registry.isNetworkDown(deviceId)) return null;
            boolean heartbeat = "HEARTBEAT".equals(action);
            if (heartbeat && bs.heartbeatPaused) return null;
            String body = heartbeat ? LoopbackSipSupport.xmlTag("Status", "OK") : positionBody(registry.stateBridge());
            if (body == null) return null;
            String xml = LoopbackSipSupport.manscdp("Notify", heartbeat ? "Keepalive" : "MobilePosition",
                    String.valueOf(snCounter.incrementAndGet()), bs.registeredId, body);
            Response response = sendMessageAndAwait(bs, xml);
            Integer code = response == null ? null : response.getStatusCode();
            if (heartbeat) {
                if (code != null && code >= 200 && code < 300) bs.heartbeatAcks.incrementAndGet();
                else bs.heartbeatFailures.incrementAndGet();
            }
            return code;
        }

        private Request reportRequest(BindingSession bs, String xml, GbDeviceSubscription subscription) throws Exception {
            FromDevice from = FromDevice.getInstance(bs.registeredId, advertisedIp, bs.localSipPort(), bs.transport);
            ToDevice to = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, bs.transport);
            Request req = subscription == null
                    ? SipRequestBuilderFactory.createMessageRequest(from, to, xml, UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp)
                    : SipRequestBuilderFactory.createNotifyRequest(from, to, xml, subscription.callId);
            req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                    SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqCounter.incrementAndGet());
            LoopbackSipSupport.applyTransport(req, bs.transport);
            if (subscription != null) subscription.apply(req, System.nanoTime());
            return req;
        }

        private Response sendMessageAndAwait(BindingSession bs, String xml) {
            try {
                return sendAndAwait(bs, reportRequest(bs, xml, null));
            } catch (Exception ex) {
                return null;
            }
        }

        private Response sendAndAwait(BindingSession bs, Request req) {
            try {
                return sendAndAwaitStrict(bs, req, null);
            } catch (Exception ex) {
                return null;
            }
        }

        private Response sendAndAwaitStrict(BindingSession bs, Request req, AtomicReference<String> sentAt) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            InetSocketAddress dest = new InetSocketAddress(InetAddress.getByName(bs.remoteHost), bs.remotePort);
            String connId = null;
            if (bs.tcp()) {
                SipTcpTransport.TcpConnection conn = bs.tcpClient == null ? null : bs.tcpClient.currentConnection();
                if (conn == null) throw new IOException("SIP TCP binding not connected");
                connId = conn.connectionId();
            } else if (socket == null || socket.isClosed()) {
                throw new IOException("SIP UDP socket unavailable");
            }
            CompletableFuture<Response> fut = new CompletableFuture<>();
            PendingTx tx = new PendingTx(dest, connId, LoopbackSipSupport.fromUser(req), LoopbackSipSupport.toUser(req),
                    fromTag(req), fut);
            pending.put(key, tx);
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(req);
                if (bs.tcp()) {
                    bs.tcpClient.sendOnCurrent(bytes);
                } else {
                    socket.send(new DatagramPacket(bytes, bytes.length, dest));
                }
                if (sentAt != null) sentAt.set(StrictJson.nowUtc());
                try {
                    return fut.get(SIP_TX_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException | InterruptedException ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    return null;
                }
            } finally {
                pending.remove(key, tx);
            }
        }

        private static String fromTag(Message msg) {
            FromHeader h = (FromHeader) msg.getHeader(FromHeader.NAME);
            return h == null ? null : h.getTag();
        }

        private static String toTag(Message msg) {
            ToHeader h = (ToHeader) msg.getHeader(ToHeader.NAME);
            return h == null ? null : h.getTag();
        }

        private void sendReply(Response resp, InetSocketAddress dest, SipTcpTransport.TcpConnection conn) {
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(resp);
                if (conn != null) {
                    conn.send(bytes);
                } else if (socket != null && !socket.isClosed()) {
                    socket.send(new DatagramPacket(bytes, bytes.length, dest));
                }
            } catch (IOException ignored) {}
        }

        private void onTcpFrame(BindingSession bs, SipTcpTransport.TcpConnection conn, byte[] frameBytes) {
            if (rtClosed.get() || gbRuntimes.get(deviceId) != this || conn == null
                    || conn.generation() != this.generation
                    || bindings.get(bs.bindingId) != bs
                    || bs.tcpClient == null || bs.tcpClient.currentConnection() != conn) {
                return;
            }
            try {
                SIPMessage msg = LoopbackSipSupport.parseSip(frameBytes, frameBytes.length);
                if (msg instanceof Response resp) {
                    if (resp.getStatusCode() >= 200) {
                        LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(resp);
                        PendingTx tx = pending.get(key);
                        ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                        if (tx != null && via != null && "TCP".equalsIgnoreCase(via.getTransport())
                                && tx.expectedRemote().equals(conn.remoteAddress())
                                && Objects.equals(tx.connectionId(), conn.connectionId())
                                && Objects.equals(tx.fromUser(), LoopbackSipSupport.fromUser(resp))
                                && Objects.equals(tx.toUser(), LoopbackSipSupport.toUser(resp))
                                && Objects.equals(tx.fromTag(), fromTag(resp))
                                && pending.remove(key, tx)) {
                            tx.future().complete(resp);
                        }
                    }
                } else if (msg instanceof Request req) {
                    handleInboundRequest(req, conn.remoteAddress(), conn);
                }
            } catch (Exception ignored) {
                // Malformed TCP SIP frame ignored safely.
            }
        }

        private void onTcpDisconnect(BindingSession bs, SipTcpTransport.TcpConnection conn) {
            if (rtClosed.get() || gbRuntimes.get(deviceId) != this || conn == null
                    || conn.generation() != this.generation
                    || bindings.get(bs.bindingId) != bs) {
                return;
            }
            boolean wasRegistered;
            synchronized (bs) {
                // A late close for the previous connection must not cancel a successful retry.
                if (!conn.connectionId().equals(bs.activeConnectionId)) return;
                wasRegistered = bs.registered;
                bs.releaseSubscriptions();
                bs.registered = false;
                bs.cancelKeepalive();
                bs.activeConnectionId = null;
                bs.activeTcpLocalAddress = null;
                registry.unregisterGbDeviceTcpSource(deviceId, bs.peerId, this.generation, conn.localAddress());
            }
            pending.values().forEach(tx -> {
                if (conn.connectionId().equals(tx.connectionId())) tx.future().complete(null);
            });
            stopDialogsForBinding(bs.bindingId, "TCP_DISCONNECTED");
            if (wasRegistered) bs.scheduleReconnect();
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
                        if (!LoopbackSipSupport.completeSipDatagram(pkt.getData(), pkt.getLength())) continue;
                        SIPMessage msg = LoopbackSipSupport.parseSip(pkt.getData(), pkt.getLength());
                        if (msg instanceof Response resp) {
                            if (resp.getStatusCode() >= 200) {
                                LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(resp);
                                PendingTx tx = pending.get(key);
                                ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                                if (tx != null && via != null && "UDP".equalsIgnoreCase(via.getTransport())
                                        && tx.connectionId() == null
                                        && tx.expectedRemote().equals(src)
                                        && Objects.equals(tx.fromUser(), LoopbackSipSupport.fromUser(resp))
                                        && Objects.equals(tx.toUser(), LoopbackSipSupport.toUser(resp))
                                        && Objects.equals(tx.fromTag(), fromTag(resp))
                                        && pending.remove(key, tx)) {
                                    tx.future().complete(resp);
                                }
                            }
                        } else if (msg instanceof Request req) {
                            handleInboundRequest(req, src, null);
                        }
                    } catch (Exception ignored) {
                        // Malformed packet ignored safely.
                    }
                }
            } catch (IOException ignored) {
                // Socket closed.
            } finally {
                pending.values().forEach(tx -> tx.future().complete(null));
                pending.clear();
                registry.onWorkerStopped();
            }
        }

        private void handleInboundRequest(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            if (registry.isNetworkDown(deviceId)) return;
            String method = req.getMethod();
            switch (method) {
                case Request.MESSAGE -> handleInboundMessage(req, src, conn);
                case Request.INVITE -> handleInboundInvite(req, src, conn);
                case Request.ACK -> handleInboundAck(req, src, conn);
                case Request.BYE -> handleInboundBye(req, src, conn);
                case Request.CANCEL -> handleInboundCancel(req, src, conn);
                case Request.INFO -> handleInboundInfo(req, src, conn);
                case Request.SUBSCRIBE -> handleInboundSubscribe(req, src, conn);
                default -> sendReply(SipRequestUtils.createResponse(501, req), src, conn);
            }
        }

        private BindingSession messageBinding(String serverId, InetSocketAddress source, SipTcpTransport.TcpConnection conn) {
            if (serverId == null || serverId.isBlank() || source == null || source.getAddress() == null) return null;
            String expectedTransport = conn != null ? "TCP" : "UDP";
            BindingSession match = null;
            for (BindingSession bs : bindings.values()) {
                if (!bs.registered || bs.manualOff || !expectedTransport.equals(bs.transport)
                        || !bs.serverId.equals(serverId)
                        || bs.remotePort != source.getPort() || !bs.remoteHost.equals(source.getAddress().getHostAddress())) continue;
                if (conn != null && !conn.connectionId().equals(bs.activeConnectionId)) continue;
                if (match != null) return null;
                match = bs;
            }
            if (match == null) return null;
            if (!match.external && match.upperGeneration >= 0) {
                var upper = registry.peer(match.peerId);
                var controller = registry.upperController(match.peerId);
                if (upper == null || upper.generation() != match.upperGeneration
                        || controller == null || !controller.isDeviceRegistered(match.registeredId)) return null;
            }
            return match;
        }

        private void handleInboundSubscribe(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            var bridge = registry.stateBridge();
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            String target = LoopbackSipSupport.requestUser(req);
            if (bs == null || bridge == null || target == null || !target.equals(LoopbackSipSupport.toUser(req))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            boolean authorized = bs.registeredId.equals(target);
            if (!authorized) {
                var grant = PeerProtocolGateway.ChannelGrant.resolve(
                        bridge.grantedChannels(deviceId, bs.peerId), bs.registeredId, null, target);
                authorized = grant != null && bridge.isChannelGranted(deviceId, bs.peerId, grant.channelId());
            }
            if (!authorized) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            ExpiresHeader expHdr = (ExpiresHeader) req.getHeader(ExpiresHeader.NAME);
            int expires = expHdr == null ? 300 : Math.max(0, expHdr.getExpires());
            Header evHdr = req.getHeader("Event");
            String eventType = evHdr == null ? "Catalog" : evHdr.toString().replaceFirst("(?i)^Event\\s*:\\s*", "").strip();
            Response ok = SipRequestUtils.createResponse(200, req);
            ok.setHeader(SipRequestUtils.createExpiresHeader(expires));
            GbDeviceSubscription next = null;
            if (bs.external) {
                String id = LoopbackSipSupport.callId(req);
                var previous = bs.subscriptions.get(id);
                try {
                    next = new GbDeviceSubscription(req, previous, expires, System.nanoTime());
                    next.accept(ok);
                    ok.setHeader(LoopbackSipSupport.createContactHeader(target, advertisedIp + ":" + bs.localSipPort(), bs.transport));
                } catch (Exception invalid) {
                    sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                    return;
                }
                if (previous != null && bs.subscriptions.remove(id, previous)) previous.cancel();
                if (expires > 0) bs.subscriptions.put(id, next);
            }
            bridge.onInboundSubscribe(new InboundSubscribeEvent(
                    deviceId, bs.bindingId, bs.peerId, this.generation, bs.external,
                    LoopbackSipSupport.callId(req), eventType, expires, 200,
                    src.getAddress().getHostAddress(), src.getPort(), LoopbackSipSupport.redactSipMessage(req)));
            sendReply(ok, src, conn);
            if (next != null && expires > 0) {
                var sub = next;
                if ("Alarm".equals(sub.kind)) {
                    sub.schedule(scheduler.schedule(() -> bs.subscriptions.remove(sub.callId, sub), expires, TimeUnit.SECONDS));
                } else {
                    int period = "Catalog".equals(sub.kind) ? 1 : Math.min(expires, sub.interval);
                    sub.schedule(scheduler.scheduleWithFixedDelay(() -> notifySubscriber(bs, sub), 0, period, TimeUnit.SECONDS));
                }
            }
        }

        private void notifySubscriber(BindingSession bs, GbDeviceSubscription sub) {
            if (rtClosed.get() || !bs.registered || bs.manualOff || bindings.get(bs.bindingId) != bs
                    || bs.subscriptions.get(sub.callId) != sub || !sub.active(System.nanoTime())) {
                bs.subscriptions.remove(sub.callId, sub);
                sub.cancel();
                return;
            }
            if (registry.isNetworkDown(deviceId)) return;
            var bridge = registry.stateBridge();
            if (bridge == null) return;
            try {
                var grants = bridge.grantedChannels(deviceId, bs.peerId);
                if (!bs.registeredId.equals(sub.target)
                        && PeerProtocolGateway.ChannelGrant.resolve(grants, bs.registeredId, null, sub.target) == null) return;
                String body;
                if ("Catalog".equals(sub.kind)) {
                    StringBuilder rows = new StringBuilder();
                    int total = 0;
                    for (var channel : grants) {
                        String code = channel.path("gbId").asText();
                        if (!bs.registeredId.equals(sub.target) && !code.equals(sub.target)) continue;
                        if (!bridge.isChannelGranted(deviceId, bs.peerId, channel.path("channelId").asText())) continue;
                        rows.append("<Item>").append(LoopbackSipSupport.xmlTag("DeviceID", code))
                                .append(LoopbackSipSupport.xmlTag("Event", channel.path("online").asBoolean() ? "ON" : "OFF"))
                                .append("</Item>");
                        total++;
                    }
                    body = LoopbackSipSupport.xmlTag("SumNum", total)
                            + "<DeviceList Num=\"" + total + "\">" + rows + "</DeviceList>";
                    if (!sub.changed(body)) return;
                } else {
                    body = positionBody(bridge);
                    if (body == null) return;
                }
                String xml = LoopbackSipSupport.manscdp("Notify", sub.kind, String.valueOf(snCounter.incrementAndGet()), sub.target, body);
                if (bs.subscriptions.get(sub.callId) != sub || !sub.active(System.nanoTime())) return;
                Response response = sendAndAwait(bs, reportRequest(bs, xml, sub));
                if (response != null && response.getStatusCode() == 200) sub.delivered(body);
            } catch (Exception ignored) {
                // A transient failure must not cancel the scheduled subscription before expiry.
            }
        }

        private String positionBody(DeviceStateBridge bridge) {
            ObjectNode view = bridge.deviceView(deviceId);
            JsonNode pos = view == null ? null : view.at("/status/position");
            if (pos == null || !pos.has("longitude") || !pos.has("latitude")) return null;
            String body = LoopbackSipSupport.xmlTag("Time", view.at("/status/deviceTime").asText(Instant.now().toString()))
                    + LoopbackSipSupport.xmlTag("Longitude", pos.path("longitude").asDouble())
                    + LoopbackSipSupport.xmlTag("Latitude", pos.path("latitude").asDouble());
            if (pos.has("altitudeM")) body += LoopbackSipSupport.xmlTag("Altitude", pos.path("altitudeM").asDouble());
            return body;
        }

        private void handleInboundMessage(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            var bridge = registry.stateBridge();
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            LoopbackSipSupport.ParsedXml xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
            boolean query = "Query".equals(xml.root());
            boolean broadcast = "Notify".equals(xml.root()) && "Broadcast".equals(xml.cmdType());
            boolean control = "Control".equals(xml.root()) && "DeviceControl".equals(xml.cmdType());
            boolean ptz = control && xml.fields().containsKey("PTZCmd");
            boolean reboot = control && xml.fields().containsKey("TeleBoot");
            boolean record = control && xml.fields().containsKey("RecordCmd");
            boolean reset = control && xml.fields().containsKey("AlarmCmd");
            boolean channelQuery = query && ("PresetQuery".equals(xml.cmdType()) || "RecordInfo".equals(xml.cmdType())
                    || "Alarm".equals(xml.cmdType()) || "PTZPosition".equals(xml.cmdType()));
            boolean channelScoped = channelQuery || record || reset || ptz || broadcast;
            String target = xml.deviceId();
            String recipient = LoopbackSipSupport.requestUser(req);
            // Some uppers route a channel MESSAGE to its registered device. Both SIP addresses
            // must agree, and the XML channel still needs a unique grant on this binding.
            if (bs == null || bridge == null || !Objects.equals(recipient, LoopbackSipSupport.toUser(req))
                    || !(target.equals(recipient) || (channelScoped && bs.registeredId.equals(recipient)))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            if (broadcast && (!bs.external || !bs.serverId.equals(xml.fields().get("SourceID"))
                    || !bs.registeredId.equals(target) || xml.fields().getOrDefault("TargetID", "").isBlank())) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            if (!query && !control && !broadcast) {
                sendReply(SipRequestUtils.createResponse(200, req), src, conn);
                return;
            }

            if (control && ((ptz ? 1 : 0) + (reboot ? 1 : 0) + (record ? 1 : 0) + (reset ? 1 : 0) != 1)) {
                sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                return;
            }
            String channelId = null;
            String channelCode = broadcast ? xml.fields().get("TargetID") : target;
            if (channelScoped) {
                List<ObjectNode> grants = bridge.grantedChannels(deviceId, bs.peerId);
                // A device-only command can identify a channel only on a single-channel camera.
                // Never pick a first channel on NVRs or translate a device-scoped PTZ request.
                if (!ptz && bs.registeredId.equals(channelCode) && grants.size() == 1
                        && activeConfig.path("channels").size() == 1
                        && activeConfig.at("/channels/0/channelId").asText().equals(grants.get(0).path("channelId").asText())) {
                    channelCode = grants.get(0).path("gbId").asText();
                }
                var grant = PeerProtocolGateway.ChannelGrant.resolve(grants, bs.registeredId, null, channelCode);
                if (grant == null || !bridge.isChannelGranted(deviceId, bs.peerId, grant.channelId())) {
                    sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                    return;
                }
                channelId = grant.channelId();
            } else if (!bs.registeredId.equals(target)) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }

            String redactedReq = LoopbackSipSupport.redactSipMessage(req);
            if (broadcast) {
                boolean available = dialogs.values().stream().noneMatch(d -> d.bindingId.equals(bs.bindingId)
                        && d.audioOnly && !d.stopped.get()) && bs.broadcastPending.compareAndSet(false, true);
                bridge.onInboundMessage(new InboundMessageEvent(deviceId, bs.bindingId, bs.peerId, generation, true,
                        xml.root(), xml.cmdType(), xml.sn(), target, channelId, 200,
                        src.getAddress().getHostAddress(), src.getPort(), redactedReq));
                sendReply(SipRequestUtils.createResponse(200, req), src, conn);
                String response = LoopbackSipSupport.manscdp("Response", "Broadcast", xml.sn(), target,
                        LoopbackSipSupport.xmlTag("Result", available ? "OK" : "ERROR"));
                String granted = channelId;
                String code = channelCode;
                scheduler.execute(() -> {
                    try {
                        Response ok = sendMessageAndAwait(bs, response);
                        if (available && ok != null && ok.getStatusCode() == 200) {
                            reverseBroadcast(bs, granted, code, src, conn);
                        }
                    } finally {
                        if (available) bs.broadcastPending.set(false);
                    }
                });
                return;
            }
            if (query) {
                GbRecordingWindow recording = null;
                if ("RecordInfo".equals(xml.cmdType()) || "Alarm".equals(xml.cmdType())) {
                    try {
                        recording = GbRecordingWindow.parse(xml.fields(), activeConfig.at("/clock/timeZone").asText("UTC"));
                    } catch (java.time.DateTimeException invalidTime) {
                        sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                        return;
                    }
                }
                bridge.onInboundMessage(new InboundMessageEvent(
                        deviceId, bs.bindingId, bs.peerId, this.generation, bs.external,
                        xml.root(), xml.cmdType(), xml.sn(), target, channelId, 200,
                        src.getAddress().getHostAddress(), src.getPort(), redactedReq));
                sendReply(SipRequestUtils.createResponse(200, req), src, conn);
                String respXml = buildQueryResponseXml(xml, bs, bridge, channelId, channelCode, recording);
                scheduler.execute(() -> sendMessageAndAwait(bs, respXml));
                return;
            }
            boolean applied = true;
            if (ptz) {
                ObjectNode command;
                try {
                    command = LoopbackSipSupport.decodeGbPtzHex(xml.fields().get("PTZCmd"));
                } catch (IllegalArgumentException invalid) {
                    sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                    return;
                }
                bridge.applyProtocolPtz(deviceId, channelId, command);
            } else if (record && ("Record".equals(xml.fields().get("RecordCmd")) || "StopRecord".equals(xml.fields().get("RecordCmd")))) {
                applied = bridge.applyProtocolRecording(deviceId, channelId, "Record".equals(xml.fields().get("RecordCmd")));
            } else if (reset && "ResetAlarm".equals(xml.fields().get("AlarmCmd"))) {
                var ids = GbDeviceDetails.resetTargets(bridge.channelAlarms(deviceId, channelId), xml.fields());
                applied = bridge.resetAlarms(deviceId, channelId, ids);
            } else if (!reboot || !"Boot".equals(xml.fields().get("TeleBoot"))) {
                sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                return;
            }
            bridge.onInboundMessage(new InboundMessageEvent(
                    deviceId, bs.bindingId, bs.peerId, this.generation, bs.external,
                    xml.root(), xml.cmdType(), xml.sn(), target, channelId, 200,
                    src.getAddress().getHostAddress(), src.getPort(), redactedReq));
            sendReply(SipRequestUtils.createResponse(200, req), src, conn);
            String ackXml = LoopbackSipSupport.manscdp("Response", "DeviceControl", xml.sn(), target,
                    LoopbackSipSupport.xmlTag("Result", applied ? "OK" : "ERROR")
                            + LoopbackSipSupport.xmlTag("ControlType", ptz ? "PTZCmd" : record ? xml.fields().get("RecordCmd")
                                    : reset ? "ResetAlarm" : "TeleBoot"));
            // Unregister / re-register needs the very socket reader that delivered this MESSAGE.
            // Finish the transaction on that connection before the power cycle.
            scheduler.execute(() -> {
                sendMessageAndAwait(bs, ackXml);
                if (reboot && !rtClosed.get() && gbRuntimes.get(deviceId) == this && bindings.get(bs.bindingId) == bs) {
                    bridge.applyProtocolReboot(deviceId);
                }
            });
        }

        private String buildQueryResponseXml(LoopbackSipSupport.ParsedXml xml, BindingSession bs,
                                             DeviceStateBridge bridge, String channelId, String channelCode,
                                             GbRecordingWindow recording) {
            String sn = xml.sn();
            String targetId = xml.deviceId();
            return switch (xml.cmdType()) {
                case "Catalog" -> {
                    List<ObjectNode> granted = bridge.grantedChannels(deviceId, bs.peerId);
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
                    ObjectNode view = bridge.deviceView(deviceId);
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
                    ObjectNode view = bridge.deviceView(deviceId);
                    StringBuilder items = new StringBuilder();
                    int count = 0;
                    if (view != null) {
                        for (JsonNode ch : view.path("status").path("channels")) {
                            if (!channelId.equals(ch.path("channelId").asText())) continue;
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
                    String body = positionBody(bridge);
                    yield LoopbackSipSupport.manscdp("Response", "MobilePosition", sn, targetId,
                            body == null ? LoopbackSipSupport.xmlTag("Result", "ERROR")
                                    : LoopbackSipSupport.xmlTag("Result", "OK") + body);
                }
                case "PTZPosition" -> {
                    ObjectNode view = bridge.deviceView(deviceId);
                    JsonNode ptz = null;
                    if (view != null) {
                        for (JsonNode ch : view.path("status").path("channels")) {
                            if (channelId.equals(ch.path("channelId").asText())) {
                                ptz = ch.path("ptz");
                                break;
                            }
                        }
                    }
                    if (ptz == null || !ptz.isObject()) {
                        yield LoopbackSipSupport.manscdp("Response", "PTZPosition", sn, targetId,
                                LoopbackSipSupport.xmlTag("Result", "ERROR"));
                    }
                    JsonNode pose = ptz.path("pose");
                    yield LoopbackSipSupport.manscdp("Response", "PTZPosition", sn, targetId,
                            LoopbackSipSupport.xmlTag("Pan", pose.path("panDeg").asDouble(180.0))
                                    + LoopbackSipSupport.xmlTag("Tilt", pose.path("tiltDeg").asDouble(0.0))
                                    + LoopbackSipSupport.xmlTag("Zoom", pose.path("zoom").asDouble(1.0)));
                }
                case "ConfigDownload" -> LoopbackSipSupport.manscdp("Response", "ConfigDownload", sn, targetId,
                        GbDeviceDetails.config(activeConfig, xml.fields().getOrDefault("ConfigType", ""),
                                REGISTRATION_SECONDS, KEEPALIVE_PERIOD_MS / 1000));
                case "Alarm" -> LoopbackSipSupport.manscdp("Response", "Alarm", sn, targetId,
                        GbDeviceDetails.alarmHistory(bridge.channelAlarms(deviceId, channelId), xml.fields(), channelCode, recording));
                case "RecordInfo" -> {
                    List<ObjectNode> segs = bridge.archiveSegments(deviceId, channelId, recording.start(), recording.end());
                    StringBuilder items = new StringBuilder();
                    for (ObjectNode s : segs) {
                        items.append("<Item>")
                                .append(LoopbackSipSupport.xmlTag("DeviceID", channelCode))
                                .append(LoopbackSipSupport.xmlTag("Name", s.path("segmentId").asText()))
                                .append(LoopbackSipSupport.xmlTag("StartTime", recording.format(s.at("/window/start").asText())))
                                .append(LoopbackSipSupport.xmlTag("EndTime", recording.format(s.at("/window/end").asText())))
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

        private void reverseBroadcast(BindingSession bs, String channelId, String channelCode, InetSocketAddress src,
                                      SipTcpTransport.TcpConnection conn) {
            var bridge = registry.stateBridge();
            DatagramSocket rtp = null;
            ActiveMediaDialog dlg = null;
            try {
                if (rtClosed.get() || bridge == null || bs != messageBinding(bs.serverId, src, conn)
                        || !bridge.isChannelGranted(deviceId, bs.peerId, channelId)) return;
                String mediaBind = resolveMediaBindIp(bs.remoteHost);
                rtp = RtpSockets.bind(InetAddress.getByName(mediaBind), registry.policy());
                registry.onSocketOpened();
                long seq = cseqCounter.incrementAndGet();
                long ssrc = java.util.concurrent.ThreadLocalRandom.current().nextLong(100000000L, 1000000000L);
                var camera = FromDevice.getInstance(bs.registeredId, advertisedIp, bs.localSipPort(), bs.transport);
                var upper = ToDevice.getInstance(bs.serverId, bs.remoteHost, bs.remotePort, bs.transport);
                Request invite = GbBroadcastDialog.invite(camera, upper, channelCode, bs.transport,
                        resolveMediaAnswerIp(bs.remoteHost, mediaBind), rtp.getLocalPort(), ssrc, seq);
                Response reply = sendAndAwaitStrict(bs, invite, null);
                if (reply == null || bs != messageBinding(bs.serverId, src, conn)) return;
                Request ack = GbBroadcastDialog.ack(invite, reply);
                byte[] wire = LoopbackSipSupport.encodeSip(ack);
                // An upper may send its first PCMA packet as soon as it sees ACK.
                // DatagramSocket.connect can discard packets already queued on an unconnected socket.
                InboundInviteEvent negotiated;
                try {
                    var answer = GbBroadcastDialog.answer(reply, bs.remoteHost, ssrc);
                    if (answer == null || toTag(reply) == null || !registry.policy().isHostAllowed(answer.host())
                            || !bridge.isChannelGranted(deviceId, bs.peerId, channelId)) return;
                    rtp.connect(new InetSocketAddress(InetAddress.getByName(answer.host()), answer.port()));
                    String call = LoopbackSipSupport.callId(invite);
                    String key = "DLG-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                    var tx = new InviteTxScope(bs.bindingId, generation, call, seq, Request.INVITE,
                            ((ViaHeader) invite.getHeader(ViaHeader.NAME)).getBranch());
                    // Store tags in the order of future requests from the upper (e.g. BYE).
                    dlg = new ActiveMediaDialog(key, bs.bindingId, bs.peerId, true, generation, tx,
                            call, toTag(reply), fromTag(invite), src.getAddress().getHostAddress(), src.getPort(),
                            conn == null ? null : conn.connectionId(), channelId, channelCode, "BROADCAST",
                            answer.host(), answer.port(), 8, ssrc, true, "recvonly", false, null, rtp);
                    synchronized (dialogLock) {
                        if (rtClosed.get() || !bs.registered || bs != bindings.get(bs.bindingId)) return;
                        dialogs.put(key, dlg);
                        rtp = null; // now owned by the dialog
                    }
                    negotiated = new InboundInviteEvent(deviceId, bs.bindingId, bs.peerId, generation, true,
                            key, call, dlg.fromTag, dlg.toTag, channelId, channelCode, "BROADCAST", null, "UDP", false,
                            ssrc, dlg.sipRemoteHost, src.getPort(), answer.host(), answer.port(), true,
                            LoopbackSipSupport.redactSipMessage(reply));
                } finally {
                    // A final INVITE response must be acknowledged even if its SDP is unusable.
                    if (conn != null) conn.send(wire);
                    else socket.send(new DatagramPacket(wire, wire.length, src));
                }
                if (!dlg.markAcknowledged()) return;
                // Publish only after the ACK was written. A failed write must not leave a negotiating session.
                bridge.onInboundInvite(negotiated);
                bridge.onInboundAck(new InboundAckEvent(deviceId, bs.bindingId, bs.peerId, generation, true,
                        dlg.dialogKey, dlg.callId, dlg.fromTag, dlg.toTag, channelId, LoopbackSipSupport.redactSipMessage(ack)));
                dlg.startSending();
            } catch (Exception failure) {
                if (dlg != null && rtp == null) stopInboundDialog(dlg.dialogKey);
            } finally {
                if (rtp != null) {
                    rtp.close();
                    registry.onSocketClosed();
                }
            }
        }

        private void handleInboundInvite(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            var bridge = registry.stateBridge();
            ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
            CSeqHeader cs = (CSeqHeader) req.getHeader(CSeqHeader.NAME);
            String expectedTransport = conn != null ? "TCP" : "UDP";
            String connId = conn == null ? null : conn.connectionId();
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            String fromUser = LoopbackSipSupport.fromUser(req);
            String targetGb = LoopbackSipSupport.requestUser(req);
            if (via == null || via.getBranch() == null || via.getBranch().isBlank()
                    || !expectedTransport.equalsIgnoreCase(via.getTransport())
                    || cs == null || !Request.INVITE.equals(cs.getMethod())
                    || callId.isBlank() || fromTag == null || fromTag.isBlank()) {
                sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                return;
            }
            if (toTag != null && !toTag.isBlank()) {
                sendReply(SipRequestUtils.createResponse(488, req), src, conn);
                return;
            }
            BindingSession bs = messageBinding(fromUser, src, conn);
            if (bs == null || bridge == null || targetGb == null || !targetGb.equals(LoopbackSipSupport.toUser(req))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }

            String sdpText = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            String reqFingerprint = StrictJson.sha256Hex(String.join("|",
                    bs.bindingId, Long.toString(this.generation), fromUser, targetGb, fromTag, sdpText));
            InviteTxScope txScope = new InviteTxScope(bs.bindingId, this.generation, callId,
                    cs.getSeqNumber(), cs.getMethod(), via.getBranch());

            // 1. Retransmission deduplication within (bindingId, generation, Via branch, Call-ID, CSeq, method)
            synchronized (dialogLock) {
                CachedInviteTx cached = inviteTxs.get(txScope);
                if (cached != null) {
                    if (cached.fingerprint().equals(reqFingerprint)) {
                        sendReply(cached.response(), src, conn);
                    } else {
                        sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                    }
                    return;
                }
                if (cancelledTxs.contains(txScope)) {
                    sendReply(SipRequestUtils.createResponse(487, req), src, conn);
                    return;
                }
                for (ActiveMediaDialog existing : dialogs.values()) {
                    if (existing.bindingId.equals(bs.bindingId) && existing.deviceGeneration == this.generation
                            && existing.callId.equals(callId) && Objects.equals(existing.fromTag, fromTag)) {
                        sendReply(SipRequestUtils.createResponse(491, req), src, conn);
                        return;
                    }
                }
            }

            // 2. Per-binding channel grant authorization
            var grant = PeerProtocolGateway.ChannelGrant.resolve(
                    bridge.grantedChannels(deviceId, bs.peerId), bs.registeredId, null, targetGb);
            if (grant == null || !bridge.isChannelGranted(deviceId, bs.peerId, grant.channelId())) {
                int code = (findChannelIdByGbId(targetGb) != null || bs.registeredId.equals(targetGb)) ? 403 : 404;
                sendReply(SipRequestUtils.createResponse(code, req), src, conn);
                return;
            }
            String chId = grant.channelId();

            // 3. SDP media destination & transport policy check (reject 0.0.0.0 and unapproved hosts with 488)
            if (sdpText.isBlank() || !sdpText.contains("c=IN IP4 ")) {
                sendReply(SipRequestUtils.createResponse(488, req), src, conn);
                return;
            }
            LoopbackSipSupport.SimpleSdp offer;
            try {
                offer = LoopbackSipSupport.parseSimpleSdp(sdpText);
            } catch (IllegalArgumentException badSdp) {
                sendReply(SipRequestUtils.createResponse(400, req), src, conn);
                return;
            }
            if (!"UDP".equalsIgnoreCase(offer.transport()) || offer.port() < 0 || offer.port() > 65535
                    || !registry.policy().isHostAllowed(offer.host())) {
                sendReply(SipRequestUtils.createResponse(488, req), src, conn);
                return;
            }

            boolean signalOnly = offer.port() == 0;
            boolean audio = "audio".equalsIgnoreCase(offer.mediaType())
                    || "Talk".equalsIgnoreCase(offer.sessionName())
                    || "Broadcast".equalsIgnoreCase(offer.sessionName());
            if (audio && !GbBroadcastDialog.pcma(offer, sdpText)) {
                sendReply(SipRequestUtils.createResponse(488, req), src, conn);
                return;
            }
            String answerDirection = !audio || "recvonly".equals(offer.direction()) ? "sendonly"
                    : "sendonly".equals(offer.direction()) ? "recvonly" : "sendrecv";
            String mediaType = "recvonly".equals(answerDirection) ? "BROADCAST"
                    : mediaTypeFromSessionName(offer.sessionName(), audio);
            String rtpBindIp = resolveMediaBindIp(offer.host());
            String answerIp = resolveMediaAnswerIp(offer.host(), rtpBindIp);

            DatagramSocket rtpSock = null;
            int localRtpPort = 0;
            if (!signalOnly) {
                try {
                    rtpSock = RtpSockets.bind(InetAddress.getByName(rtpBindIp), registry.policy());
                    rtpSock.connect(new InetSocketAddress(InetAddress.getByName(offer.host()), offer.port()));
                    registry.onSocketOpened();
                    localRtpPort = rtpSock.getLocalPort();
                } catch (IOException | RuntimeException bindEx) {
                    if (rtpSock != null && !rtpSock.isClosed()) rtpSock.close();
                    sendReply(SipRequestUtils.createResponse(488, req), src, conn);
                    return;
                }
            }
            String streamProfile = audio ? null : ((offer.bandwidthKbps() > 0 && offer.bandwidthKbps() <= 768) ? "SUB" : "MAIN");
            String dialogKey = "DLG-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            ActiveMediaDialog dlg = new ActiveMediaDialog(dialogKey, bs.bindingId, bs.peerId, bs.external,
                    this.generation, txScope, callId, fromTag, UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    src.getAddress().getHostAddress(), src.getPort(), connId,
                    chId, targetGb, mediaType, offer.host(), offer.port(), offer.payloadType(), offer.ssrc(),
                    audio, answerDirection, signalOnly, streamProfile, rtpSock);

            String answerSdp = "v=0\r\n"
                    + "o=" + targetGb + " 0 0 IN IP4 " + answerIp + "\r\n"
                    + "s=" + offer.sessionName() + "\r\n"
                    + "c=IN IP4 " + answerIp + "\r\n"
                    + "b=AS:" + ("SUB".equals(streamProfile) ? 512 : 1500) + "\r\n"
                    + "t=0 0\r\n"
                    + "m=" + (audio ? "audio " : "video ") + localRtpPort + " RTP/AVP " + offer.payloadType() + "\r\n"
                    + "a=" + answerDirection + "\r\n"
                    + "a=rtpmap:" + offer.payloadType() + (audio ? " PCMA/8000" : " PS/90000") + "\r\n"
                    + "y=" + String.format("%010d", offer.ssrc()) + "\r\n";

            Response ok = SipRequestUtils.createResponse(200, req);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(dlg.toTag);
            ok.setHeader(LoopbackSipSupport.createContactHeader(targetGb, advertisedIp + ":" + bs.localSipPort(), expectedTransport));
            ok.setContent(answerSdp, SipRequestUtils.createContentTypeHeader("application", "sdp"));

            synchronized (dialogLock) {
                if (rtClosed.get()) {
                    dlg.stop();
                    return;
                }
                dialogs.put(dialogKey, dlg);
                rememberInviteTx(txScope, new CachedInviteTx(ok, dialogKey, reqFingerprint));
                dlg.ackTimeoutTask = scheduler.schedule(() -> onAckTimeout(dlg), ackTimeoutMs(), TimeUnit.MILLISECONDS);
            }

            bridge.onInboundInvite(new InboundInviteEvent(
                    deviceId, bs.bindingId, bs.peerId, this.generation, bs.external,
                    dialogKey, callId, fromTag, dlg.toTag, chId, targetGb, mediaType, streamProfile,
                    "UDP", signalOnly, offer.ssrc(), src.getAddress().getHostAddress(), src.getPort(),
                    offer.host(), offer.port(), false, LoopbackSipSupport.redactSipMessage(req)));
            sendReply(ok, src, conn);
        }

        private void onAckTimeout(ActiveMediaDialog dlg) {
            boolean timedOut;
            synchronized (dialogLock) {
                timedOut = !dlg.isAcknowledged() && dialogs.remove(dlg.dialogKey, dlg);
                if (timedOut) {
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                }
            }
            if (!timedOut) return;
            dlg.stop();
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundCancel(new InboundCancelEvent(
                        deviceId, dlg.bindingId, dlg.peerId, dlg.deviceGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, "ACK_TIMEOUT", null));
            }
        }

        private void handleInboundAck(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) {
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            if (bs == null) return;
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            String connId = conn == null ? null : conn.connectionId();
            ActiveMediaDialog dlg;
            synchronized (dialogLock) {
                dlg = findDialogLocked(bs.bindingId, this.generation, callId, fromTag, toTag, src, connId);
            }
            if (dlg == null) return;
            if (!dlg.markAcknowledged()) return; // duplicate ACK is an idempotent no-op
            var bridge = registry.stateBridge();
            if (bridge != null && !bridge.isChannelGranted(deviceId, bs.peerId, dlg.channelId)) {
                synchronized (dialogLock) {
                    dialogs.remove(dlg.dialogKey, dlg);
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                }
                dlg.stop();
                bridge.onInboundBye(new InboundByeEvent(
                        deviceId, dlg.bindingId, dlg.peerId, dlg.deviceGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, false, "REVOKED",
                        dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(), null));
                return;
            }
            if (bridge != null) {
                bridge.onInboundAck(new InboundAckEvent(
                        deviceId, dlg.bindingId, dlg.peerId, dlg.deviceGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, dlg.fromTag, dlg.toTag, dlg.channelId,
                        LoopbackSipSupport.redactSipMessage(req)));
            }
            dlg.startSending();
        }

        private void handleInboundBye(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            if (bs == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            String connId = conn == null ? null : conn.connectionId();
            ActiveMediaDialog dlg;
            boolean alreadyTerminated = false;
            synchronized (dialogLock) {
                dlg = findDialogLocked(bs.bindingId, this.generation, callId, fromTag, toTag, src, connId);
                if (dlg != null) {
                    dialogs.remove(dlg.dialogKey, dlg);
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                } else {
                    alreadyTerminated = terminatedDialogs.contains(new TerminatedDialogKey(
                            bs.bindingId, this.generation, callId, fromTag, toTag,
                            src.getAddress().getHostAddress(), src.getPort()));
                }
            }
            if (dlg == null) {
                sendReply(SipRequestUtils.createResponse(alreadyTerminated ? 200 : 481, req), src, conn);
                return;
            }
            dlg.stop();
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundBye(new InboundByeEvent(
                        deviceId, dlg.bindingId, dlg.peerId, dlg.deviceGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, true, "BYE",
                        dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(),
                        LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, conn);
        }

        private void handleInboundCancel(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            if (bs == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
            CSeqHeader cs = (CSeqHeader) req.getHeader(CSeqHeader.NAME);
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String branch = via == null ? "" : via.getBranch();
            long cseqNum = cs == null ? -1L : cs.getSeqNumber();
            String connId = conn == null ? null : conn.connectionId();

            ActiveMediaDialog toCancel = null;
            boolean alreadyConfirmed = false;
            boolean alreadyCancelled = false;
            synchronized (dialogLock) {
                InviteTxScope txScope = new InviteTxScope(bs.bindingId, this.generation, callId, cseqNum, Request.INVITE, branch);
                if (cancelledTxs.contains(txScope)) {
                    alreadyCancelled = true;
                } else {
                    for (ActiveMediaDialog candidate : dialogs.values()) {
                        if (!candidate.bindingId.equals(bs.bindingId) || candidate.deviceGeneration != this.generation
                                || !candidate.callId.equals(callId) || !Objects.equals(candidate.fromTag, fromTag)
                                || !candidate.sipRemoteHost.equals(src.getAddress().getHostAddress())
                                || candidate.sipRemotePort != src.getPort()
                                || !Objects.equals(candidate.sipConnectionId, connId)) continue;
                        if (candidate.inviteTxScope.branch().equals(branch) || candidate.inviteTxScope.cseq() == cseqNum) {
                            if (candidate.isAcknowledged()) {
                                alreadyConfirmed = true;
                            } else {
                                toCancel = candidate;
                                dialogs.remove(candidate.dialogKey, candidate);
                                inviteTxs.remove(candidate.inviteTxScope);
                                rememberCancelled(candidate.inviteTxScope);
                                rememberTerminated(candidate.terminatedKey());
                            }
                            break;
                        }
                    }
                }
            }
            if (alreadyConfirmed) {
                // Late CANCEL after ACK (ACTIVE dialog) MUST NOT stop the session!
                sendReply(SipRequestUtils.createResponse(481, req), src, conn);
                return;
            }
            if (alreadyCancelled) {
                sendReply(SipRequestUtils.createResponse(200, req), src, conn);
                return;
            }
            if (toCancel == null) {
                sendReply(SipRequestUtils.createResponse(481, req), src, conn);
                return;
            }
            toCancel.stop();
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundCancel(new InboundCancelEvent(
                        deviceId, toCancel.bindingId, toCancel.peerId, toCancel.deviceGeneration, toCancel.external,
                        toCancel.dialogKey, toCancel.callId, "CANCEL", LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, conn);
        }

        private void handleInboundInfo(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection conn) throws Exception {
            BindingSession bs = messageBinding(LoopbackSipSupport.fromUser(req), src, conn);
            if (bs == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, conn);
                return;
            }
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            String connId = conn == null ? null : conn.connectionId();
            ActiveMediaDialog dlg;
            synchronized (dialogLock) {
                dlg = findDialogLocked(bs.bindingId, this.generation, callId, fromTag, toTag, src, connId);
            }
            if (dlg == null) {
                sendReply(SipRequestUtils.createResponse(481, req), src, conn);
                return;
            }
            String body = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            if (body.startsWith("PAUSE ")) dlg.paused = true;
            else if (body.startsWith("PLAY ")) dlg.paused = false;
            else if (body.startsWith("TEARDOWN ")) {
                synchronized (dialogLock) {
                    dialogs.remove(dlg.dialogKey, dlg);
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                }
                dlg.stop();
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.onInboundBye(new InboundByeEvent(
                            deviceId, dlg.bindingId, dlg.peerId, dlg.deviceGeneration, dlg.external,
                            dlg.dialogKey, dlg.callId, true, "TEARDOWN",
                            dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(),
                            LoopbackSipSupport.redactSipMessage(req)));
                }
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, conn);
        }

        private ActiveMediaDialog findDialogLocked(String bindingId, long gen, String callId,
                                                   String fromTag, String toTag, InetSocketAddress src,
                                                   String connId) {
            if (callId == null || callId.isBlank() || src == null || src.getAddress() == null) return null;
            String host = src.getAddress().getHostAddress();
            int port = src.getPort();
            for (ActiveMediaDialog d : dialogs.values()) {
                if (d.bindingId.equals(bindingId) && d.deviceGeneration == gen && d.callId.equals(callId)
                        && Objects.equals(d.fromTag, fromTag) && Objects.equals(d.toTag, toTag)
                        && Objects.equals(d.sipConnectionId, connId)
                        && d.sipRemoteHost.equals(host) && d.sipRemotePort == port) {
                    return d;
                }
            }
            return null;
        }

        boolean stopInboundDialog(String dialogKey) {
            ActiveMediaDialog dlg;
            synchronized (dialogLock) {
                dlg = dialogs.remove(dialogKey);
                if (dlg != null) {
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                }
            }
            if (dlg == null) return false;
            dlg.stop();
            return true;
        }

        private void stopDialogsForBinding(String bindingId, String reason) {
            List<ActiveMediaDialog> removed = new ArrayList<>();
            synchronized (dialogLock) {
                for (var it = dialogs.entrySet().iterator(); it.hasNext(); ) {
                    ActiveMediaDialog d = it.next().getValue();
                    if (bindingId.equals(d.bindingId)) {
                        it.remove();
                        inviteTxs.remove(d.inviteTxScope);
                        rememberTerminated(d.terminatedKey());
                        removed.add(d);
                    }
                }
            }
            var bridge = registry.stateBridge();
            for (ActiveMediaDialog d : removed) {
                d.stop();
                if (bridge != null) {
                    bridge.onInboundBye(new InboundByeEvent(
                            deviceId, d.bindingId, d.peerId, d.deviceGeneration, d.external,
                            d.dialogKey, d.callId, false, reason,
                            d.sentPackets.get(), d.sentBytes.get(), d.elapsedSendMs(), null));
                }
            }
        }

        private void rememberInviteTx(InviteTxScope scope, CachedInviteTx tx) {
            if (inviteTxs.size() >= 512) inviteTxs.remove(inviteTxs.keySet().iterator().next());
            inviteTxs.put(scope, tx);
        }

        private void rememberCancelled(InviteTxScope scope) {
            if (cancelledTxs.size() >= 512) cancelledTxs.remove(cancelledTxs.iterator().next());
            cancelledTxs.add(scope);
        }

        private void rememberTerminated(TerminatedDialogKey key) {
            if (terminatedDialogs.size() >= 512) terminatedDialogs.remove(terminatedDialogs.iterator().next());
            terminatedDialogs.add(key);
        }

        private long ackTimeoutMs() {
            String raw = registry.deploymentProps().getProperty("v2.gb.ackTimeoutMs");
            if (raw != null && !raw.isBlank()) {
                try {
                    return Math.max(50L, Long.parseLong(raw.strip()));
                } catch (NumberFormatException ignored) {}
            }
            return 32_000L;
        }

        private String resolveMediaBindIp(String targetHost) {
            if (targetHost != null && targetHost.startsWith("127.")) {
                return bindIp.startsWith("127.") ? bindIp : "127.0.0.1";
            }
            if (!bindIp.startsWith("127.")) return bindIp;
            if (!advertisedIp.startsWith("127.") && registry.policy().isLocalInterfaceIp(advertisedIp)) {
                return advertisedIp;
            }
            return "0.0.0.0";
        }

        private String resolveMediaAnswerIp(String targetHost, String mediaBindIp) {
            if (targetHost != null && targetHost.startsWith("127.")) {
                return advertisedIp.startsWith("127.") ? advertisedIp : mediaBindIp;
            }
            return advertisedIp;
        }

        private static String mediaTypeFromSessionName(String sessionName, boolean audio) {
            if ("Playback".equalsIgnoreCase(sessionName)) return "REPLAY";
            if ("Download".equalsIgnoreCase(sessionName)) return "DOWNLOAD";
            if ("Broadcast".equalsIgnoreCase(sessionName)) return "BROADCAST";
            if ("Talk".equalsIgnoreCase(sessionName) || audio) return "TALK";
            return "LIVE";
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

        @Override
        public void close() {
            if (!rtClosed.compareAndSet(false, true)) return;
            List<ActiveMediaDialog> remaining;
            synchronized (dialogLock) {
                remaining = new ArrayList<>(dialogs.values());
                dialogs.clear();
                inviteTxs.clear();
            }
            var bridge = registry.stateBridge();
            for (ActiveMediaDialog d : remaining) {
                d.stop();
                if (bridge != null) {
                    try {
                        bridge.onInboundBye(new InboundByeEvent(
                                deviceId, d.bindingId, d.peerId, d.deviceGeneration, d.external,
                                d.dialogKey, d.callId, false, "DEVICE_STOPPED",
                                d.sentPackets.get(), d.sentBytes.get(), d.elapsedSendMs(), null));
                    } catch (RuntimeException ignored) {}
                }
            }
            for (BindingSession bs : List.copyOf(bindings.values())) bs.closeTransport();
            bindings.clear();
            registry.unregisterAllGbDeviceTcpSources(deviceId, this.generation);
            pending.values().forEach(tx -> tx.future().complete(null));
            pending.clear();
            if (socket != null && !socket.isClosed()) {
                socket.close();
                registry.onSocketClosed();
            }
        }
    }

    // ==================== ONVIF Device Runtime (Onvif-Proxy 0.1.4) ====================

    private final class OnvifDeviceRuntime implements AutoCloseable {
        final String deviceId;
        final String bindIp;
        final OnvifListeners listeners;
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
        final ThreadLocal<String> currentSoapChannel = new ThreadLocal<>();
        volatile ObjectNode activeConfig;
        volatile long generation;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final String sharedGroupKey;
        private LoopbackProtocolRegistry.OnvifDeviceEndpoint published;

        OnvifDeviceRuntime(String deviceId, OnvifListeners target, String epr, ObjectNode activeConfig,
                           long generation, LoopbackRtspServer rtsp) throws IOException {
            this.deviceId = deviceId;
            this.bindIp = target.bindIp;
            this.sharedGroupKey = target.groupKey;
            this.epr = epr;
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            this.rtsp = rtsp;
            String credRef = activeConfig.path("onvifCredentialRef").asText("onvif-local-default");
            String[] creds = registry.resolveOnvifCredentials(credRef);
            this.username = creds[0];
            this.password = creds[1];
            this.digestAuth = false;

            prepareRtspRoutes(activeConfig);
            URI firstMain = mainRtspByChannel.values().stream().findFirst()
                    .orElseThrow();
            URI firstSub = subRtspByChannel.values().stream().findFirst()
                    .orElseThrow();
            String model = activeConfig.path("identity").path("model").asText(activeConfig.path("kind").asText("IPC"));
            String serial = activeConfig.path("identity").path("serial").asText("SN-" + deviceId);
            UUID uuid = parseEprUuid(epr, deviceId);

            OnvifServer.Config cfg = new OnvifServer.Config(
                    bindIp, sharedGroupKey != null ? 0 : target.soap, target.discovery,
                    firstMain, firstSub, model, username, password, false);
            OnvifServer.Identity identity = new OnvifServer.Identity(uuid, serial);
            V2OnvifBridge bridgeAdapter = new V2OnvifBridge();
            OnvifServer.Extensions extensions = new OnvifServer.Extensions(
                    bridgeAdapter, bridgeAdapter, bridgeAdapter, bridgeAdapter, bridgeAdapter,
                    null, buildScopes(activeConfig), false, digestAuth);

            if (sharedGroupKey != null) {
                synchronized (sharedGroups) {
                    SharedOnvifGroup grp = sharedGroups.get(sharedGroupKey);
                    if (grp == null) {
                        grp = new SharedOnvifGroup(target.soap);
                        sharedGroups.put(sharedGroupKey, grp);
                    }
                    grp.refs++;
                    try {
                        this.server = grp.group.start(cfg, identity, this::onOnvifServerEvent, extensions);
                    } catch (IOException | RuntimeException ex) {
                        releaseSharedGroup(sharedGroupKey);
                        throw ex;
                    }
                }
            } else {
                // SDK 0.1.4 allocates HTTP before discovery. On JDK 17 a failed UDP bind can
                // leave that unstarted HTTP listener occupying its port. Check even on first start.
                if (target.discovery != 0) {
                    probeDiscovery(target.discovery, InetAddress.getByName(bindIp)).close();
                }
                this.server = OnvifServer.start(cfg, identity, this::onOnvifServerEvent, extensions);
            }
            this.listeners = new OnvifListeners(bindIp, server.endpoint().getPort(), rtsp.port(), server.discoveryPort(),
                    sharedGroupKey);
            this.rtsp.setDeviceGeneration(deviceId, generation);
            registry.onSocketOpened();
        }

        private void onOnvifServerEvent(String json) {
            String channel = currentSoapChannel.get();
            currentSoapChannel.remove();
            if (json == null || json.isBlank() || rtClosed.get()) return;
            if (registry.isInternalOnvifSoap(deviceId)) return;
            var bridge = registry.stateBridge();
            if (bridge == null) return;
            try {
                JsonNode node = StrictJson.MAPPER.readTree(json);
                String evType = node.path("event").asText("");
                if (!"soap".equals(evType) && !"discovery".equals(evType)) return;
                String op = node.path("operation").asText("");
                if (op.isBlank()) return;
                boolean ok = node.path("success").asBoolean(false);
                int status = node.path("status").asInt("discovery".equals(evType) ? 200 : 0);
                bridge.onInboundOnvifSoap(new InboundOnvifSoapEvent(
                        deviceId, generation, onvifServiceForOperation(op), op, ok, status, channel));
            } catch (Exception ignored) {
                // Ignore malformed non-JSON server logs cleanly.
            }
        }

        private static String onvifServiceForOperation(String op) {
            return switch (op) {
                case "ProbeMatches" -> "Discovery";
                case "GetProfiles", "GetStreamUri", "GetSnapshotUri", "GetVideoEncoderConfiguration",
                        "SetVideoEncoderConfiguration", "GetImagingSettings", "SetImagingSettings" -> "Media";
                case "GetStatus", "ContinuousMove", "AbsoluteMove", "RelativeMove", "Stop",
                        "GetPresets", "SetPreset", "GotoPreset", "RemovePreset", "GetNodes",
                        "GetConfigurations", "GetConfiguration" -> "PTZ";
                case "CreatePullPointSubscription", "PullMessages", "Renew", "Unsubscribe",
                        "SetSynchronizationPoint", "GetEventProperties" -> "Events";
                case "GetRecordings", "FindRecordings", "GetRecordingSearchResults", "EndSearch",
                        "GetReplayUri", "GetRecordingJobs", "GetRecordingJobConfiguration",
                        "GetRecordingJobState", "SetRecordingJobMode" -> "Recording";
                default -> "Device";
            };
        }

        // A candidate can borrow the current RTSP listener. Do not change its routes until SDK startup succeeds.
        private void prepareRtspRoutes(ObjectNode cfg) {
            mainRtspByChannel.clear();
            subRtspByChannel.clear();
            JsonNode channels = cfg.path("channels");
            for (JsonNode ch : channels) prepareRtspChannel(ch.path("channelId").asText("C1"));
            if (mainRtspByChannel.isEmpty()) prepareRtspChannel("C1");
        }

        private void prepareRtspChannel(String cid) {
            mainRtspByChannel.put(cid, rtsp.uri(deviceId, cid, "main"));
            subRtspByChannel.put(cid, rtsp.uri(deviceId, cid, "sub"));
        }

        private void publishRtspRoutes() {
            rtsp.unpublishDevice(deviceId);
            for (String cid : mainRtspByChannel.keySet()) {
                rtsp.publish(deviceId, cid, "main");
                rtsp.publish(deviceId, cid, "sub");
            }
        }

        void updateConfig(ObjectNode nextConfig, long gen) {
            this.activeConfig = nextConfig.deepCopy();
            this.generation = gen;
            rtsp.setDeviceGeneration(deviceId, gen);
            prepareRtspRoutes(nextConfig);
            publishRtspRoutes();
            server.updateScopes(buildScopes(nextConfig));
            registerEndpoint();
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

        void registerEndpoint() {
            published = new LoopbackProtocolRegistry.OnvifDeviceEndpoint(
                    deviceId,
                    activeConfig.path("identity").path("model").asText("IPC"),
                    epr,
                    server.endpoint(),
                    new InetSocketAddress(server.discoveryHost(), server.discoveryPort()),
                    username,
                    password,
                    digestAuth,
                    mainRtspByChannel,
                    subRtspByChannel,
                    generation,
                    mainRtspByChannel.keySet().iterator().next());
            registry.registerOnvifDevice(published);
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
            try {
                rtsp.closeReadersForDevice(deviceId, "DEVICE_STOPPED");
                closeServer();
            } finally {
                rtsp.close();
            }
        }

        void closeServer() {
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
                return rtsp.publish(deviceId, recording.sourceId(), "replay-" + recording.token());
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
                if ("main".equals(profile) || "sub".equals(profile)) {
                    currentSoapChannel.set(first);
                    return first;
                }
                for (String cid : hs) {
                    if (profile.equals(cid + "_main") || profile.equals(cid + "_sub") || profile.equals("prof-" + cid)) {
                        currentSoapChannel.set(cid);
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
                return u != null ? u : rtsp.publish(deviceId, cid, isSub ? "sub" : "main");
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
        return GbDeviceDetails.alarmNotifyXml(sn, channelGbId, alarm, occurredAt, "2");
    }

    private static UUID parseEprUuid(String epr, String fallbackSeed) {
        if (epr != null && epr.startsWith("urn:uuid:")) {
            try { return UUID.fromString(epr.substring(9)); } catch (IllegalArgumentException ignored) {}
        }
        return UUID.nameUUIDFromBytes(("ds2-onvif:" + fallbackSeed).getBytes(StandardCharsets.UTF_8));
    }
}
