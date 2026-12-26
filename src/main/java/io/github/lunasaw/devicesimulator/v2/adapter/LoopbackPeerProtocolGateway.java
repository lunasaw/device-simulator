package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationTable.RegisteredClient;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.CSeqHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.Header;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Multi-instance loopback PeerProtocolGateway encapsulating:
 * - Local GB_UPPER (Sip-Proxy 1.8.12 Digest server + independent session table + active SIP Query/PTZ/INVITE/BYE)
 * - Local GB_LOWER (cascade lower registering to one or more GB_UPPER peers with sharedSources)
 * - Local ONVIF_CLIENT (Onvif-Proxy 0.1.4 Discovery.unicast + OnvifClient + PtzClient)
 */
public final class LoopbackPeerProtocolGateway implements PeerProtocolGateway {
    private static final int SIP_TIMEOUT_MS = 2000;

    private record StoppedUpper(long generation, List<ObjectNode> rows) {}

    private final LoopbackProtocolRegistry registry;
    private final Map<String, StoppedUpper> stoppedUppers = new ConcurrentHashMap<>();
    private final Map<String, LocalGbUpperRuntime> upperRuntimes = new ConcurrentHashMap<>();
    private final Map<String, LocalGbLowerRuntime> lowerRuntimes = new ConcurrentHashMap<>();
    private final Map<String, LocalOnvifClientRuntime> onvifClients = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger peerNumberSeq = new AtomicInteger(1);

    private final Clock clock;
    private volatile Consumer<UpperEvent> upperObserver = event -> {};

    public LoopbackPeerProtocolGateway(LoopbackProtocolRegistry registry) {
        this(registry, Clock.systemUTC());
    }

    LoopbackPeerProtocolGateway(LoopbackProtocolRegistry registry, Clock clock) {
        this.clock = Objects.requireNonNull(clock);
        this.registry = Objects.requireNonNull(registry);
        this.scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "v2-peer-proto");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
        registry.attachOnvifClients(onvifClients);
    }

    @Override
    public void onUpperEvent(Consumer<UpperEvent> observer) {
        upperObserver = Objects.requireNonNull(observer);
    }

    @Override public boolean authoritativeRegistrations() { return true; }

    @Override
    public boolean matchesLocalRegistration(String id, String role, long generation, ObjectNode registration) {
        String remote = registration.at("/remoteAddress/ip").asText();
        int port = registration.at("/remoteAddress/port").asInt(-1);
        String regTransport = registration.path("transport").asText("UDP");
        String upperPeerId = registration.path("upperPeerId").asText("");
        if ("GB_DEVICE".equals(role)) {
            var device = registry.gbDevice(id);
            if (device == null || generation != device.generation()) return false;
            if ("TCP".equals(regTransport)) {
                return registry.matchesGbDeviceTcpSource(id, upperPeerId, generation, remote, port);
            }
            return port == device.sipPort() && remote.equals(device.bindIp());
        }
        var peer = registry.peer(id);
        if (peer == null || !role.equals(peer.role()) || generation != peer.generation()) return false;
        if ("TCP".equals(regTransport)) {
            return registry.matchesGbLowerTcpSource(id, upperPeerId, generation, remote, port);
        }
        return port == peer.sipPort() && remote.equals(peer.bindIp());
    }

    @Override
    public synchronized List<ObjectNode> registrations(String peerId, long generation) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        if (up != null) return up.generation == generation ? up.registrations.registrations() : List.of();
        StoppedUpper stopped = stoppedUppers.get(peerId);
        return stopped != null && stopped.generation() == generation
                ? stopped.rows().stream().map(ObjectNode::deepCopy).toList() : List.of();
    }

    @Override
    public void startPeer(String peerId, String role, ObjectNode activeConfig, long generation) {
        Launch launch = null;
        if ("GB_UPPER".equals(role)) {
            JsonNode network = activeConfig.path("network");
            if (!network.path("bindIp").asText("127.0.0.1").startsWith("127.")
                    || !network.path("advertisedIp").asText("127.0.0.1").startsWith("127.")
                    || !"gb-local-default".equals(activeConfig.path("credentialRef").asText("gb-local-default"))
                    || activeConfig.has("password") || activeConfig.has("authMode") || activeConfig.has("registrationPolicy")
                    || activeConfig.has("clearPassword") || activeConfig.path("passwordConfigured").asBoolean()) {
                throw V2Exception.targetDenied("上级配置需要已授权的启动上下文");
            }
            launch = new Launch("loopback", "local", registry.resolveGbPassword("gb-local-default", null), Set.of());
        }
        startPeer(peerId, role, activeConfig, generation, launch);
    }

    @Override
    public synchronized void startPeer(String peerId, String role, ObjectNode activeConfig, long generation, Launch launch) {
        if (closed.get()) throw new IllegalStateException("PeerProtocolGateway is closed");
        var existing = registry.peer(peerId);
        var stopped = stoppedUppers.get(peerId);
        if (stopped != null && stopped.generation() >= generation
                || existing != null && (existing.generation() >= generation || !existing.role().equals(role))) {
            throw V2Exception.expired("测试端启动代次或角色不匹配");
        }
        if ("ONVIF_CLIENT".equals(role) && !"LOCAL".equals(activeConfig.path("source").asText("LOCAL"))) {
            throw V2Exception.targetDenied("仅本地 ONVIF 客户端可启动");
        }
        if (existing != null && !"GB_UPPER".equals(role)) stopPeer(peerId, role, existing.generation());
        switch (role) {
            case "GB_UPPER" -> {
                String serverId = activeConfig.path("gbId").asText("");
                if (!activeConfig.has("gbId")) {
                    serverId = String.format("3402000000200%07d", peerNumberSeq.getAndIncrement());
                } else if (!serverId.matches("[0-9]{20}")) {
                    throw V2Exception.invalidInput("上级国标编码应为 20 位数字", "/gbId");
                }
                JsonNode net = activeConfig.path("network");
                String bindIp = net.path("bindIp").asText("").strip();
                if (bindIp.isBlank()) bindIp = "127.0.0.1";
                registry.policy().validateBindAddress(bindIp, "/network/bindIp");
                String advertisedIp = registry.policy().resolveAdvertisedIp(bindIp, net);
                int requestedPort = net.has("sipPort") ? net.path("sipPort").asInt() : 0;
                LocalGbUpperRuntime up = new LocalGbUpperRuntime(peerId, serverId, bindIp, advertisedIp, requestedPort,
                        activeConfig, launch, generation);
                stoppedUppers.remove(peerId);
                LocalGbUpperRuntime previous = upperRuntimes.put(peerId, up);
                if (previous != null) previous.close();
                registry.registerPeer(up.endpoint(), up);
                up.start();
            }
            case "GB_LOWER" -> {
                String lowerId = activeConfig.path("gbId").asText("");
                if (!lowerId.matches("[0-9]{20}")) {
                    lowerId = String.format("3402000000201%07d", peerNumberSeq.getAndIncrement());
                }
                JsonNode net = activeConfig.path("network");
                String bindIp = net.path("bindIp").asText("").strip();
                if (bindIp.isBlank()) bindIp = "127.0.0.1";
                registry.policy().validateBindAddress(bindIp, "/network/bindIp");
                String advertisedIp = registry.policy().resolveAdvertisedIp(bindIp, net);
                LocalGbLowerRuntime lo = new LocalGbLowerRuntime(peerId, lowerId, bindIp, advertisedIp, activeConfig, generation, launch);
                lowerRuntimes.put(peerId, lo);
                registry.registerPeer(lo.endpoint(), null);
            }
            case "ONVIF_CLIENT" -> {
                var client = new LoopbackProtocolRegistry.PeerEndpoint(
                        peerId, "ONVIF_CLIENT", "127.0.0.1", 0, "", "", generation);
                registry.registerPeer(client, null);
                var profiles = new LocalOnvifProfiles(registry, client, launch == null ? null : launch.sceneId());
                onvifClients.put(peerId, new LocalOnvifClientRuntime(profiles));
            }
            default -> {
                // External or passive peer role
            }
        }
    }

    @Override
    public Integer boundSipPort(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        if (up != null) return up.sipPort;
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null) return lo.sipPort;
        return null;
    }

    @Override
    public synchronized void stopPeer(String peerId, String role, long generation) {
        var endpoint = registry.peer(peerId);
        if (endpoint == null || endpoint.generation() != generation || !role.equals(endpoint.role())) return;
        LocalGbUpperRuntime up = upperRuntimes.remove(peerId);
        if (up != null) stoppedUppers.put(peerId, new StoppedUpper(generation, up.stop()));
        LocalGbLowerRuntime lo = lowerRuntimes.remove(peerId);
        if (lo != null) lo.close();
        onvifClients.remove(peerId);
        registry.unregisterPeer(peerId);
    }

    @Override
    public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String peerId, String bindingId, ObjectNode upper, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo == null || lo.generation != generation) {
            ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "本地模拟下级未启动")
                    .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动本地 GB_LOWER");
            return new DeviceProtocolGateway.RegistrationResult("IDLE", "NONE", iss);
        }
        return lo.registerUpper(bindingId, upper, generation);
    }

    @Override
    public void unregisterLowerBinding(String peerId, String bindingId, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null && lo.generation == generation) lo.unregisterUpper(bindingId);
    }

    @Override
    public void setLowerHeartbeatPaused(String peerId, String bindingId, boolean paused, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null && lo.generation == generation) lo.setHeartbeatPaused(bindingId, paused);
    }

    @Override
    public List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return List.of();
        return oc.discover(targetRef, timeoutMs);
    }

    @Override
    public List<ObjectNode> onvifProfiles(String sceneId, String clientId, String managedId) {
        var client = onvifClients.get(clientId);
        if (client == null) return List.of();
        var entries = client.profiles.confirmed(sceneId, registry.onvifDevice(managedId));
        return client.profileRows(sceneId, managedId, entries);
    }

    @Override
    public List<ObjectNode> queryPeer(String sceneId, String peerId, String deviceId, String channelId,
                                      String protocol, String queryType, ObjectNode queryBody) {
        QueryOutcome outcome = queryPeerDetailed(sceneId, peerId, deviceId, channelId, protocol, queryType, queryBody);
        return outcome == null ? null : outcome.entries();
    }

    @Override
    public QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                          String protocol, String queryType, ObjectNode queryBody) {
        return queryPeerDetailed(sceneId, peerId, deviceId, channelId, null, protocol, queryType, queryBody);
    }

    @Override
    public QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                          String sharedCode, String protocol, String queryType, ObjectNode queryBody) {
        return queryPeerDetailed(sceneId, peerId, deviceId, channelId, sharedCode, null, protocol, queryType, queryBody);
    }

    @Override
    public QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                          String sharedCode, String leaseId, String protocol,
                                          String queryType, ObjectNode queryBody) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            if (up == null || !up.inScene(sceneId)) {
                return QueryOutcome.failed("UNREACHABLE", "本地上级未启动或不属于当前场景", true, "检查已生效的上级配置");
            }
            boolean localDevice = deviceId != null && registry.gbDevice(deviceId) != null;
            boolean localLower = !localDevice && deviceId != null && registry.peer(deviceId) != null
                    && "GB_LOWER".equals(registry.peer(deviceId).role());
            RegisteredClient client;
            if (localDevice || localLower) {
                client = up.registeredClient(deviceId);
                if (client != null && leaseId != null && !leaseId.isBlank() && !leaseId.equals(client.leaseId())) {
                    client = null;
                }
            } else {
                client = (leaseId != null && !leaseId.isBlank())
                        ? up.routeByLease(leaseId)
                        : (deviceId != null && deviceId.startsWith("dyn-") ? up.routeByTemporaryId(deviceId) : null);
            }
            if (client == null) {
                return QueryOutcome.failed("UNREACHABLE",
                        "目标国标端未在本代本地上级有效注册，无法执行 " + queryType + " 查询",
                        true, "确认目标已向当前本地上级注册且租约有效");
            }
            String targetGbId = client.deviceGbId();
            boolean channelScoped = "RECORDINGS".equals(queryType) || "PRESETS".equals(queryType);
            if (channelScoped) {
                if (localDevice) {
                    var grant = currentGrant(deviceId, peerId, client, channelId, sharedCode);
                    if (grant == null) return channelDenied();
                    targetGbId = grant.sharedCode();
                } else if (!localLower) {
                    String confirmedCode = up.registrations.confirmedChannelCode(client, channelId, sharedCode);
                    if (confirmedCode == null) return channelDenied();
                    targetGbId = confirmedCode;
                }
            }
            return up.executeQueryDetailed(sceneId, deviceId, !localDevice, client, channelId, targetGbId, queryType, queryBody);
        }
        if ("ONVIF".equals(protocol)) {
            LocalOnvifClientRuntime oc = onvifClients.get(peerId);
            if (oc == null) return null;
            return oc.executeQueryDetailed(sceneId, deviceId, channelId, queryType, queryBody);
        }
        return null;
    }

    private ChannelGrant currentGrant(String deviceId, String peerId, RegisteredClient client,
                                      String channelId, String sharedCode) {
        var device = registry.gbDevice(deviceId);
        var bridge = registry.stateBridge();
        if (channelId == null || channelId.isBlank() || bridge == null || device == null
                || !device.gbIdFor(peerId).equals(client.deviceGbId())) return null;
        boolean sourceMatch = client.connectionId() != null
                ? registry.matchesGbDeviceTcpSource(deviceId, peerId, device.generation(), client.host(), client.port())
                : (device.sipPort() == client.port() && device.bindIp().equals(client.host()));
        if (!sourceMatch) return null;
        var grant = ChannelGrant.resolve(bridge.grantedChannels(deviceId, peerId),
                device.gbIdFor(peerId), channelId, sharedCode);
        // Reading grants may call back into the service and replace the device or its bridge.
        return device.equals(registry.gbDevice(deviceId)) && bridge == registry.stateBridge() ? grant : null;
    }

    private static QueryOutcome channelDenied() {
        return QueryOutcome.failed("NOT_SHARED", "当前绑定没有唯一的通道授权编码", false, "核对上级绑定与通道授权");
    }

    @Override
    public boolean sendRemotePtz(String sceneId, String peerId, String deviceId, String channelId,
                                 String protocol, ObjectNode command) {
        return sendRemotePtz(sceneId, peerId, deviceId, channelId, null, null, protocol, command);
    }

    @Override
    public boolean sendRemotePtz(String sceneId, String peerId, String deviceId, String channelId,
                                 String sharedCode, String leaseId, String protocol, ObjectNode command) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            if (up == null || !up.inScene(sceneId) || channelId == null || channelId.isBlank()) return false;
            if (!PeerProtocolGateway.supportsGbPtz(command)) return false;
            boolean localDevice = deviceId != null && registry.gbDevice(deviceId) != null;
            if (localDevice) {
                RegisteredClient client = up.registeredClient(deviceId);
                if (client == null || (leaseId != null && !leaseId.isBlank() && !leaseId.equals(client.leaseId()))) {
                    return false;
                }
                var grant = currentGrant(deviceId, peerId, client, channelId, sharedCode);
                return grant != null && up.sendPtz(client, grant.sharedCode(), command);
            }
            RegisteredClient client = (leaseId != null && !leaseId.isBlank())
                    ? up.routeByLease(leaseId)
                    : (deviceId != null && deviceId.startsWith("dyn-") ? up.routeByTemporaryId(deviceId) : null);
            if (client == null) return false;
            String confirmedCode = up.registrations.confirmedChannelCode(client, channelId, sharedCode);
            return confirmedCode != null && up.sendPtz(client, confirmedCode, command);
        }
        if ("ONVIF".equals(protocol)) {
            LocalOnvifClientRuntime oc = onvifClients.get(peerId);
            if (oc == null) return false;
            return oc.sendPtz(sceneId, deviceId, channelId, command);
        }
        return false;
    }

    @Override
    public boolean sendRemoteDevice(String sceneId, String peerId, String deviceId,
                                    String protocol, ObjectNode body) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            if (up == null || !up.inScene(sceneId) || !"RESTART".equals(body.path("action").asText())) return false;
            var device = deviceId == null ? null : registry.gbDevice(deviceId);
            if (device == null) return false;
            RegisteredClient client = up.registeredClient(deviceId);
            return client != null && up.sendReboot(client);
        }
        return false;
    }

    @Override
    public SubscriptionHandle subscribeOnvifEvents(String sceneId, String peerId, String deviceId, int leaseSeconds) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return new SubscriptionHandle(null, null, "UNREACHABLE", "本地 ONVIF 客户端未启动");
        return oc.subscribeEvents(deviceId, leaseSeconds);
    }

    @Override
    public List<EventNotificationRecord> pullOnvifEvents(String peerId, String deviceId, String subscriptionRef, int timeoutMs) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return List.of();
        return oc.pullEvents(subscriptionRef, timeoutMs);
    }

    @Override
    public SubscriptionHandle renewOnvifEvents(String peerId, String deviceId, String subscriptionRef, int leaseSeconds) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return new SubscriptionHandle(null, null, "UNREACHABLE", "本地 ONVIF 客户端未启动");
        return oc.renewEvents(subscriptionRef, leaseSeconds);
    }

    @Override
    public boolean unsubscribeOnvifEvents(String peerId, String deviceId, String subscriptionRef) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return false;
        return oc.unsubscribeEvents(subscriptionRef);
    }

    /** Test/inspection helper returning live registration count observed on a local GB_UPPER. */
    public int upperRegisteredCount(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null ? 0 : up.registeredCount();
    }

    public int upperAlarmCount(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null ? 0 : up.alarmCount();
    }

    int upperActiveTcpConnectionCount(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null || up.tcpServer == null ? 0 : up.tcpServer.activeConnectionCount();
    }

    Set<String> upperActiveTcpConnectionIds(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null || up.tcpServer == null ? Set.of() : up.tcpServer.activeConnectionIds();
    }

    void disconnectUpperTcpClients(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        if (up != null && up.tcpServer != null) up.tcpServer.closeAllConnections();
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (LocalGbUpperRuntime u : List.copyOf(upperRuntimes.values())) {
            stopPeer(u.peerId, "GB_UPPER", u.generation);
        }
        upperRuntimes.clear();
        stoppedUppers.clear();
        for (LocalGbLowerRuntime l : List.copyOf(lowerRuntimes.values())) {
            stopPeer(l.peerId, "GB_LOWER", l.generation);
        }
        lowerRuntimes.clear();
        onvifClients.keySet().forEach(registry::unregisterPeer);
        onvifClients.clear();
        scheduler.shutdownNow();
    }

    // ==================== Multi-Instance Local GB_UPPER Runtime ====================

    private final class LocalGbUpperRuntime implements LoopbackProtocolRegistry.GbUpperController, AutoCloseable {
        record DialogInfo(String dialogId, String callId, String channelGbId, RegisteredClient client,
                          String fromTag, String toTag, long cseq) {}
        record Transaction(RegisteredClient client, String recipient, CompletableFuture<Response> result) {}
        record Query(RegisteredClient client, String command, String target, CompletableFuture<LoopbackSipSupport.ParsedXml> result) {}

        final String peerId;
        final String serverId;
        final String bindIp;
        final String advertisedIp;
        final String transport;
        final int sipPort;
        final Launch launch;
        final long generation;
        final DatagramSocket socket;
        final SipTcpTransport.SipTcpServer tcpServer;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqSeq = new AtomicLong(1);
        private final AtomicLong snSeq = new AtomicLong(1000);
        private final AtomicLong catalogQuerySeq = new AtomicLong();
        private final UpperRegistrationTable registrations;
        private final Map<LoopbackSipSupport.TxKey, Transaction> pendingTx = new ConcurrentHashMap<>();
        private final Map<String, Query> pendingXmlBySn = new ConcurrentHashMap<>();
        private final Map<String, CatalogCollector> pendingCatalogBySn = new ConcurrentHashMap<>();
        private final Map<String, DialogInfo> activeDialogs = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<UpperEvent> events = new ConcurrentLinkedQueue<>();
        private final AtomicBoolean publishing = new AtomicBoolean();
        private ScheduledFuture<?> expiry;

        private record CatalogSnapshot(boolean receivedAny, boolean errorResult, boolean missingSumNum,
                                       Integer expectedSumNum, boolean complete, List<Map<String, String>> items) {}

        private final class CatalogCollector {
            final RegisteredClient client;
            final String targetGbId;
            final long querySeq;
            final CompletableFuture<Void> done = new CompletableFuture<>();
            final Map<String, Map<String, String>> itemsByDeviceId = new java.util.LinkedHashMap<>();
            Integer expectedSumNum;
            boolean receivedAny;
            boolean errorResult;
            boolean missingSumNum;
            boolean closed;

            CatalogCollector(RegisteredClient client, String targetGbId, long querySeq) {
                this.client = client;
                this.targetGbId = targetGbId;
                this.querySeq = querySeq;
            }

            synchronized boolean accept(RegisteredClient sender, LoopbackSipSupport.ParsedXml xml) {
                if (closed || !client.equals(sender) || !"Catalog".equals(xml.cmdType())
                        || !targetGbId.equals(xml.deviceId())) {
                    return false;
                }
                receivedAny = true;
                if ("ERROR".equalsIgnoreCase(xml.fields().getOrDefault("Result", ""))) {
                    errorResult = true;
                    closed = true;
                    done.complete(null);
                    return true;
                }
                String sumRaw = xml.fields().get("SumNum");
                if (sumRaw != null && !sumRaw.isBlank()) {
                    try {
                        int sum = Integer.parseInt(sumRaw.strip());
                        if (sum < 0) {
                            missingSumNum = true;
                            closed = true;
                            done.complete(null);
                            return true;
                        }
                        if (expectedSumNum == null) expectedSumNum = sum;
                    } catch (NumberFormatException invalid) {
                        missingSumNum = true;
                        closed = true;
                        done.complete(null);
                        return true;
                    }
                } else if (expectedSumNum == null && xml.items().isEmpty()) {
                    missingSumNum = true;
                    closed = true;
                    done.complete(null);
                    return true;
                }
                for (Map<String, String> item : xml.items()) {
                    String chGb = item.getOrDefault("DeviceID", "").strip();
                    if (chGb.matches("[0-9]{20}")) {
                        itemsByDeviceId.putIfAbsent(chGb, Map.copyOf(item));
                    }
                }
                if (expectedSumNum != null && (expectedSumNum == 0 || itemsByDeviceId.size() >= expectedSumNum)) {
                    closed = true;
                    done.complete(null);
                }
                return true;
            }

            synchronized void closeCollector() {
                closed = true;
                done.complete(null);
            }

            synchronized CatalogSnapshot snapshot() {
                closed = true;
                boolean complete = !errorResult && !missingSumNum && expectedSumNum != null
                        && (expectedSumNum == 0 || itemsByDeviceId.size() >= expectedSumNum);
                return new CatalogSnapshot(receivedAny, errorResult, missingSumNum, expectedSumNum,
                        complete, new ArrayList<>(itemsByDeviceId.values()));
            }
        }

        LocalGbUpperRuntime(String peerId, String serverId, String bindIp, String advertisedIp,
                            int requestedPort, ObjectNode config, Launch launch, long generation) {
            this.peerId = peerId;
            this.serverId = serverId;
            this.bindIp = bindIp;
            this.advertisedIp = advertisedIp;
            this.launch = launch;
            this.generation = generation;
            this.registrations = new UpperRegistrationTable(peerId, serverId, generation, config, launch,
                    registry, clock, events::add, this::retire, this::isTcpConnectionAlive);
            this.transport = registrations.transport();
            if ("TCP".equals(transport)) {
                this.socket = null;
                this.tcpServer = new SipTcpTransport.SipTcpServer(peerId, bindIp, requestedPort, generation,
                        registry, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES, this::onTcpFrame, this::onTcpDisconnect);
                this.sipPort = tcpServer.localPort();
            } else {
                this.tcpServer = null;
                DatagramSocket candidate = null;
                try {
                    candidate = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET).socket();
                    candidate.bind(new InetSocketAddress(InetAddress.getByName(bindIp), requestedPort));
                    candidate.setReceiveBufferSize(512 * 1024);
                    this.socket = candidate;
                    this.sipPort = socket.getLocalPort();
                    registry.onSocketOpened();
                } catch (IOException | RuntimeException ex) {
                    if (candidate != null) candidate.close();
                    throw new IllegalStateException("GB_UPPER UDP bind failed on " + bindIp + ":" + requestedPort, ex);
                }
            }
        }

        private boolean isTcpConnectionAlive(String connectionId) {
            return tcpServer != null && tcpServer.isConnectionOpen(connectionId);
        }

        void start() {
            expiry = scheduler.scheduleWithFixedDelay(() -> {
                registrations.expire();
                publishEvents();
            }, 1, 1, TimeUnit.SECONDS);
            if (tcpServer != null) {
                tcpServer.start();
            } else {
                Thread receiver = new Thread(this::receiveLoop, "v2-gb-upper-" + peerId);
                receiver.setDaemon(true);
                receiver.start();
            }
        }

        boolean inScene(String sceneId) {
            return launch.sceneId().equals(sceneId);
        }

        LoopbackProtocolRegistry.PeerEndpoint endpoint() {
            return new LoopbackProtocolRegistry.PeerEndpoint(peerId, "GB_UPPER", bindIp, advertisedIp, sipPort,
                    serverId, launch.secret(), generation, transport);
        }

        int registeredCount() { return registrations.registeredCount(); }
        int alarmCount() { return registrations.alarmCount(); }

        @Override
        public boolean isDeviceRegistered(String deviceGbId) {
            return registrations.route(deviceGbId) != null;
        }

        @Override
        public LeaseClient registeredClientByLease(String leaseId) {
            RegisteredClient rc = registrations.routeByLease(leaseId);
            return rc == null ? null : new LeaseClient(rc.deviceGbId(), rc.source(), rc.leaseId());
        }

        private RegisteredClient routeByLease(String leaseId) {
            return registrations.routeByLease(leaseId);
        }

        private RegisteredClient routeByTemporaryId(String tempId) {
            return registrations.routeByTemporaryId(tempId);
        }

        /** A local object cannot borrow a dynamic lease sharing only its GB ID. */
        private RegisteredClient registeredClient(String deviceId) {
            if (deviceId == null) return null;
            var device = registry.gbDevice(deviceId);
            if (device != null) {
                if ("TCP".equals(transport)) {
                    InetSocketAddress tcpSrc = registry.gbDeviceTcpSource(deviceId, peerId, device.generation());
                    return tcpSrc == null || tcpSrc.getAddress() == null ? null
                            : registeredAt(device.gbIdFor(peerId), tcpSrc.getAddress().getHostAddress(), tcpSrc.getPort());
                }
                return registeredAt(device.gbIdFor(peerId), device.bindIp(), device.sipPort());
            }
            var lower = registry.peer(deviceId);
            if (lower != null && "GB_LOWER".equals(lower.role())) {
                if ("TCP".equals(transport)) {
                    InetSocketAddress tcpSrc = registry.gbLowerTcpSource(deviceId, peerId, lower.generation());
                    return tcpSrc == null || tcpSrc.getAddress() == null ? null
                            : registeredAt(lower.serverId(), tcpSrc.getAddress().getHostAddress(), tcpSrc.getPort());
                }
                return registeredAt(lower.serverId(), lower.bindIp(), lower.sipPort());
            }
            return null;
        }

        private RegisteredClient registeredAt(String gbId, String ip, int port) {
            RegisteredClient route = registrations.route(gbId);
            return route != null && route.host().equals(ip) && route.port() == port ? route : null;
        }

        private void retire(RegisteredClient client) {
            activeDialogs.values().removeIf(d -> d.client().equals(client));
            pendingTx.values().forEach(t -> { if (t.client().equals(client)) t.result().complete(null); });
            pendingXmlBySn.values().forEach(q -> { if (q.client().equals(client)) q.result().complete(null); });
            pendingCatalogBySn.values().forEach(c -> { if (c.client.equals(client)) c.closeCollector(); });
        }

        private void publishEvents() {
            if (events.isEmpty() || !publishing.compareAndSet(false, true)) return;
            try {
                // A service callback may need a lock held by the caller waiting for the next SIP response.
                scheduler.execute(this::dispatchEvents);
            } catch (RejectedExecutionException shuttingDown) {
                publishing.set(false);
            }
        }

        private void dispatchEvents() {
            try {
                UpperEvent event;
                while ((event = events.poll()) != null) {
                    try {
                        upperObserver.accept(event);
                    } catch (RuntimeException ignored) {
                        registry.log("WARN", "上级协议事件观察失败", null, null);
                    }
                }
            } finally {
                publishing.set(false);
                publishEvents();
            }
        }

        private void onTcpFrame(SipTcpTransport.TcpConnection conn, byte[] frameBytes) {
            if (rtClosed.get() || conn == null || conn.generation() != this.generation || !conn.isOpen()) return;
            try {
                SIPMessage msg = LoopbackSipSupport.parseSip(frameBytes, frameBytes.length);
                if (msg instanceof Response resp && resp.getStatusCode() >= 200) {
                    Transaction tx = pendingTx.get(LoopbackSipSupport.TxKey.of(resp));
                    ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                    if (tx != null && via != null && "TCP".equalsIgnoreCase(via.getTransport())
                            && serverId.equals(LoopbackSipSupport.fromUser(resp))
                            && tx.recipient().equals(LoopbackSipSupport.toUser(resp))
                            && tx.client().source().equals(conn.remoteAddress())
                            && Objects.equals(tx.client().connectionId(), conn.connectionId())
                            && registrations.current(tx.client())) {
                        tx.result().complete(resp);
                    }
                } else if (msg instanceof Request req) {
                    String fingerprint = StrictJson.sha256Hex(frameBytes);
                    registrations.handle(req, conn.remoteAddress(), conn.connectionId(), fingerprint,
                            (resp, dest) -> sendTcpReply(conn, resp), this::acceptBusiness);
                }
            } catch (Exception ignored) {
                // Malformed SIP frame ignored safely without exposing wire payload to logs.
            } finally {
                publishEvents();
            }
        }

        private void onTcpDisconnect(SipTcpTransport.TcpConnection conn) {
            if (rtClosed.get() || conn == null || conn.generation() != this.generation) return;
            registrations.onConnectionClosed(conn.connectionId());
            publishEvents();
        }

        private void receiveLoop() {
            registry.onWorkerStarted();
            byte[] buf = new byte[65535];
            try {
                while (!rtClosed.get() && !socket.isClosed()) {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    InetSocketAddress src = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
                    try {
                        if (!LoopbackSipSupport.completeSipDatagram(pkt.getData(), pkt.getLength())) continue;
                        SIPMessage msg = LoopbackSipSupport.parseSip(pkt.getData(), pkt.getLength());
                        if (msg instanceof Response resp && resp.getStatusCode() >= 200) {
                            Transaction tx = pendingTx.get(LoopbackSipSupport.TxKey.of(resp));
                            ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                            if (tx != null && via != null && "UDP".equalsIgnoreCase(via.getTransport())
                                    && serverId.equals(LoopbackSipSupport.fromUser(resp))
                                    && tx.recipient().equals(LoopbackSipSupport.toUser(resp))
                                    && tx.client().source().equals(src) && registrations.current(tx.client())) {
                                tx.result().complete(resp);
                            }
                        } else if (msg instanceof Request req) {
                            // Re-encoding a received message with JAIN SIP changes Via.transport.
                            String fingerprint = StrictJson.sha256Hex(java.util.Arrays.copyOf(pkt.getData(), pkt.getLength()));
                            registrations.handle(req, src, fingerprint, this::sendReply, this::acceptBusiness);
                        }
                    } catch (Exception ignored) {
                        // Malformed UDP input and send failures never expose request material to the log.
                    } finally {
                        publishEvents();
                    }
                }
            } catch (IOException ignored) {
                // Socket closed.
            } finally {
                pendingTx.values().forEach(t -> t.result().complete(null));
                pendingTx.clear();
                pendingXmlBySn.values().forEach(q -> q.result().complete(null));
                pendingXmlBySn.clear();
                pendingCatalogBySn.values().forEach(CatalogCollector::closeCollector);
                pendingCatalogBySn.clear();
                registry.onWorkerStopped();
            }
        }

        private boolean acceptBusiness(RegisteredClient client, LoopbackSipSupport.ParsedXml xml) {
            if ("Catalog".equals(xml.cmdType())) {
                CatalogCollector collector = pendingCatalogBySn.get(xml.sn());
                return collector != null && collector.accept(client, xml);
            }
            Query q = pendingXmlBySn.get(xml.sn());
            return q != null && q.client().equals(client) && q.command().equals(xml.cmdType())
                    && q.target().equals(xml.deviceId()) && q.result().complete(xml);
        }

        private QueryOutcome executeCatalogQuery(String sceneId, String managedId, boolean isPeerManaged,
                                                 RegisteredClient rc, String targetGbId, ObjectNode queryBody) {
            int waitMs = queryBody != null && queryBody.has("timeoutMs")
                    ? Math.max(100, Math.min(queryBody.path("timeoutMs").asInt(SIP_TIMEOUT_MS), 10_000))
                    : SIP_TIMEOUT_MS;
            String sn = String.valueOf(snSeq.incrementAndGet());
            long qSeq = catalogQuerySeq.incrementAndGet();
            String xml = LoopbackSipSupport.manscdp("Query", "Catalog", sn, targetGbId, "");
            CatalogCollector collector = new CatalogCollector(rc, targetGbId, qSeq);
            pendingCatalogBySn.put(sn, collector);
            try {
                Response tx = sendMessage(rc, targetGbId, xml);
                if (tx == null) {
                    return QueryOutcome.failed("TIMEOUT",
                            "SIP QUERY Catalog 无应答超时",
                            true, "确认目标在线且已注册到当前本地上级");
                }
                if (tx.getStatusCode() >= 300) {
                    String code = tx.getStatusCode() == 403 ? "NOT_SHARED" : "PEER_REJECTED";
                    return QueryOutcome.failed(code,
                            "目标拒绝 Catalog 查询 (SIP " + tx.getStatusCode() + ")",
                            false, "核对上级绑定与通道授权后重试");
                }
                try {
                    collector.done.get(waitMs, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // Snapshot atomically closes the collector and retains any partial items received before timeout.
                }
                CatalogSnapshot snap = collector.snapshot();
                if (!snap.receivedAny()) {
                    return QueryOutcome.failed("TIMEOUT",
                            "等待目标 Catalog 业务响应超时（" + waitMs + "ms）",
                            true, "确认目标已注册到当前本地上级后重试");
                }
                if (snap.errorResult()) {
                    return QueryOutcome.failed("PEER_REJECTED",
                            "目标返回 Catalog 查询错误结果",
                            false, "检查目标状态及查询参数后重试");
                }
                if (snap.missingSumNum()) {
                    return QueryOutcome.failed("UNCONFIRMED",
                            "目标 Catalog 响应缺少有效 SumNum 与目录列表",
                            true, "检查目标侧 Catalog XML 响应报文");
                }
                String tempPeerId = isPeerManaged ? registrations.temporaryIdFor(rc) : null;
                List<ObjectNode> entries = new ArrayList<>();
                List<ObjectNode> cacheEntries = new ArrayList<>();
                for (Map<String, String> item : snap.items()) {
                    String chGb = item.get("DeviceID");
                    String rawName = item.getOrDefault("Name", "").strip();
                    String chName = rawName.isEmpty() ? chGb : (rawName.length() > 96 ? rawName.substring(0, 96) : rawName);
                    boolean online = !"OFF".equalsIgnoreCase(item.getOrDefault("Status", "ON"));
                    String targetId = isPeerManaged
                            ? chGb
                            : (!rawName.isEmpty() && rawName.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}") ? rawName : chGb);
                    ObjectNode e = StrictJson.obj()
                            .put("name", chName)
                            .put("online", online)
                            .put("sharedCode", chGb);
                    ObjectNode t = StrictJson.obj().put("kind", "CHANNEL").put("id", targetId).put("sceneId", sceneId);
                    if (isPeerManaged) t.put("peerId", managedId);
                    else t.put("deviceId", managedId);
                    e.set("target", t);
                    entries.add(e);

                    ObjectNode cached = e.deepCopy();
                    if (isPeerManaged && tempPeerId != null) {
                        ((ObjectNode) cached.path("target")).put("peerId", tempPeerId);
                    }
                    cacheEntries.add(cached);
                }
                registrations.updateCatalog(rc, qSeq, cacheEntries, snap.complete());
                if (!snap.complete()) {
                    String msg = snap.expectedSumNum() == null
                            ? "目录响应不完整，缺少 SumNum 或部分批次"
                            : "仅收到部分目录批次（已收 " + entries.size() + "/" + snap.expectedSumNum() + "）";
                    ObjectNode iss = StrictJson.obj().put("code", "TIMEOUT").put("message", msg)
                            .put("phase", "BUSINESS").put("retryable", true)
                            .put("next", "按当前租约重新查询，不能混入迟到批次");
                    return new QueryOutcome(entries, false, iss);
                }
                return QueryOutcome.ok(entries);
            } catch (Exception ex) {
                return QueryOutcome.failed("UNREACHABLE",
                        "执行 Catalog 查询失败",
                        true, "检查目标与本地上级链路后重试");
            } finally {
                pendingCatalogBySn.remove(sn, collector);
                collector.closeCollector();
            }
        }

        QueryOutcome executeQueryDetailed(String sceneId, String deviceId, boolean isPeerManaged, RegisteredClient rc,
                                          String channelId, String targetGbId, String queryType, ObjectNode queryBody) {
            if ("CATALOG".equals(queryType)) {
                return executeCatalogQuery(sceneId, deviceId, isPeerManaged, rc, targetGbId, queryBody);
            }
            String cmdType = switch (queryType) {
                case "DEVICE_INFO" -> "DeviceInfo";
                case "STATUS", "DEVICE_STATUS" -> "DeviceStatus";
                case "RECORDINGS" -> "RecordInfo";
                case "PRESETS" -> "PresetQuery";
                case "POSITION" -> "MobilePosition";
                default -> null;
            };
            if (cmdType == null) {
                String msg = "PTZ_STATUS".equals(queryType)
                        ? "GB/T 28181 标准未定义云台实时姿态查询（无 PTZPosition 协议报文），不以设备状态冒充；请使用「预置位」查询或在设备侧查看姿态"
                        : "当前本地 GB28181 上级暂不支持查询类型: " + queryType;
                return QueryOutcome.failed("UNSUPPORTED", msg, false,
                        "请改用 CATALOG、DEVICE_INFO、STATUS、PRESETS、POSITION 或 RECORDINGS");
            }
            int waitMs = queryBody != null && queryBody.has("timeoutMs")
                    ? Math.max(100, Math.min(queryBody.path("timeoutMs").asInt(SIP_TIMEOUT_MS), 10_000))
                    : SIP_TIMEOUT_MS;
            String sn = String.valueOf(snSeq.incrementAndGet());
            String extra = "";
            if ("RecordInfo".equals(cmdType) && queryBody != null && queryBody.has("window")) {
                extra = LoopbackSipSupport.xmlTag("StartTime", queryBody.path("window").path("start").asText())
                        + LoopbackSipSupport.xmlTag("EndTime", queryBody.path("window").path("end").asText());
            }
            String xml = LoopbackSipSupport.manscdp("Query", cmdType, sn, targetGbId, extra);
            CompletableFuture<LoopbackSipSupport.ParsedXml> respFut = new CompletableFuture<>();
            Query pending = new Query(rc, cmdType, targetGbId, respFut);
            pendingXmlBySn.put(sn, pending);
            try {
                Response tx = sendMessage(rc, targetGbId, xml);
                if (tx == null) {
                    return QueryOutcome.failed("TIMEOUT",
                            "SIP QUERY " + cmdType + " 无应答超时",
                            true, "确认设备在线且已注册到当前本地上级");
                }
                if (tx.getStatusCode() >= 300) {
                    String code = tx.getStatusCode() == 403 ? "NOT_SHARED" : "PEER_REJECTED";
                    return QueryOutcome.failed(code,
                            "设备拒绝 " + cmdType + " 查询 (SIP " + tx.getStatusCode() + ")",
                            false, "核对设备上级绑定与通道授权后重试");
                }
                LoopbackSipSupport.ParsedXml parsed = respFut.get(waitMs, TimeUnit.MILLISECONDS);
                if (parsed == null) {
                    return QueryOutcome.failed("TIMEOUT",
                            "等待设备 " + cmdType + " 业务响应超时",
                            true, "确认设备已绑定当前上级且处于在线状态后重试");
                }
                if ("ERROR".equalsIgnoreCase(parsed.fields().getOrDefault("Result", ""))) {
                    return QueryOutcome.failed("PEER_REJECTED",
                            "设备返回 " + cmdType + " 查询错误结果",
                            false, "检查设备状态及查询参数后重试");
                }
                boolean isChannelResp = "RecordInfo".equals(cmdType) || "PresetQuery".equals(cmdType);
                if (!targetGbId.equals(rc.deviceGbId()) || (isPeerManaged && isChannelResp)) {
                    if (!isPeerManaged) {
                        // Never relabel a reply after a grant changed, or an item naming another channel.
                        var grant = currentGrant(deviceId, peerId, rc, channelId, targetGbId);
                        if (grant == null || !registrations.current(rc)) return channelDenied();
                        channelId = grant.channelId();
                    } else {
                        if (!registrations.current(rc)
                                || registrations.confirmedChannelCode(rc, channelId, targetGbId) == null) {
                            return channelDenied();
                        }
                        if (channelId == null || channelId.isBlank()) channelId = targetGbId;
                    }
                    // Preset items inherit the top-level ID. RecordInfo identifies each segment separately.
                    String inherited = "PresetQuery".equals(cmdType) ? targetGbId : null;
                    if (parsed.items().stream().anyMatch(item -> !targetGbId.equals(item.getOrDefault("DeviceID", inherited)))) {
                        return QueryOutcome.failed("PEER_REJECTED", "无法确认查询结果的通道归属", false, "核对业务响应中的通道编码");
                    }
                }
                String ownerKind = isPeerManaged ? "PEER" : "DEVICE";
                String ownerField = isPeerManaged ? "peerId" : "deviceId";
                List<ObjectNode> entries = new ArrayList<>();
                if ("RecordInfo".equals(cmdType)) {
                    for (Map<String, String> item : parsed.items()) {
                        ObjectNode seg = StrictJson.obj()
                                .put("segmentId", item.getOrDefault("Name", "SEG-1"))
                                .put("channelId", channelId)
                                .put("simulated", true)
                                .put("bytes", 128_000L);
                        seg.set("window", StrictJson.obj()
                                .put("start", item.getOrDefault("StartTime", StrictJson.nowUtc()))
                                .put("end", item.getOrDefault("EndTime", StrictJson.nowUtc())));
                        ObjectNode e = StrictJson.obj().put("name", seg.path("segmentId").asText());
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                .put("sceneId", sceneId).put(ownerField, deviceId));
                        e.set("segment", seg);
                        entries.add(e);
                    }
                } else if ("PresetQuery".equals(cmdType)) {
                    for (Map<String, String> item : parsed.items()) {
                        String pid = item.getOrDefault("PresetID", "");
                        String pname = item.getOrDefault("PresetName", pid.isBlank() ? "Preset" : pid);
                        ObjectNode e = StrictJson.obj().put("name", pname);
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                .put("sceneId", sceneId).put(ownerField, deviceId));
                        var fArr = e.putArray("fields");
                        if (!pid.isBlank()) fArr.add(StrictJson.obj().put("key", "presetId").put("value", pid));
                        if (!pname.isBlank()) fArr.add(StrictJson.obj().put("key", "presetName").put("value", pname));
                        entries.add(e);
                    }
                    if (!parsed.fields().containsKey("SumNum") && entries.isEmpty()) {
                        return QueryOutcome.failed("UNCONFIRMED",
                                "设备 PresetQuery 响应缺少 SumNum 与预置位列表",
                                true, "检查设备侧 PresetQuery XML 响应报文");
                    }
                } else if ("MobilePosition".equals(cmdType)) {
                    String lonRaw = parsed.fields().get("Longitude");
                    String latRaw = parsed.fields().get("Latitude");
                    if (lonRaw == null || latRaw == null) {
                        return QueryOutcome.failed("UNSUPPORTED",
                                "设备未返回有效经纬度位置（非移动位置设备或无 GPS 数据）",
                                false, "为设备配置移动轨迹/位置后再查询 POSITION");
                    }
                    double lon = Double.parseDouble(lonRaw);
                    double lat = Double.parseDouble(latRaw);
                    ObjectNode pos = StrictJson.obj().put("longitude", lon).put("latitude", lat);
                    String altRaw = parsed.fields().get("Altitude");
                    if (altRaw != null) pos.put("altitudeM", Double.parseDouble(altRaw));
                    ObjectNode e = StrictJson.obj().put("name", deviceId + " position");
                    e.set("target", StrictJson.obj().put("kind", ownerKind).put("id", deviceId).put("sceneId", sceneId));
                    e.set("position", pos);
                    var fArr = e.putArray("fields");
                    fArr.add(StrictJson.obj().put("key", "longitude").put("value", lonRaw));
                    fArr.add(StrictJson.obj().put("key", "latitude").put("value", latRaw));
                    if (altRaw != null) fArr.add(StrictJson.obj().put("key", "altitudeM").put("value", altRaw));
                    entries.add(e);
                } else if ("DeviceInfo".equals(cmdType)) {
                    ObjectNode e = StrictJson.obj()
                            .put("name", parsed.fields().getOrDefault("DeviceName", deviceId))
                            .put("online", true);
                    e.set("target", StrictJson.obj().put("kind", ownerKind).put("id", deviceId).put("sceneId", sceneId));
                    var fArr = e.putArray("fields");
                    for (String k : List.of("DeviceName", "Manufacturer", "Model", "Firmware", "Channel")) {
                        String v = parsed.fields().get(k);
                        if (v != null && !v.isBlank()) fArr.add(StrictJson.obj().put("key", k).put("value", v));
                    }
                    entries.add(e);
                } else if ("DeviceStatus".equals(cmdType)) {
                    String onlineVal = parsed.fields().getOrDefault("Online", "ONLINE");
                    ObjectNode e = StrictJson.obj()
                            .put("name", deviceId)
                            .put("online", !"OFFLINE".equalsIgnoreCase(onlineVal));
                    e.set("target", StrictJson.obj().put("kind", ownerKind).put("id", deviceId).put("sceneId", sceneId));
                    var fArr = e.putArray("fields");
                    for (String k : List.of("Online", "Status", "DeviceTime")) {
                        String v = parsed.fields().get(k);
                        if (v != null && !v.isBlank()) fArr.add(StrictJson.obj().put("key", k).put("value", v));
                    }
                    entries.add(e);
                } else {
                    ObjectNode e = StrictJson.obj()
                            .put("name", parsed.fields().getOrDefault("DeviceName", deviceId))
                            .put("online", !"OFFLINE".equalsIgnoreCase(parsed.fields().getOrDefault("Online", "ONLINE")));
                    e.set("target", StrictJson.obj().put("kind", ownerKind).put("id", deviceId).put("sceneId", sceneId));
                    entries.add(e);
                }
                return QueryOutcome.ok(entries);
            } catch (java.util.concurrent.TimeoutException ex) {
                return QueryOutcome.failed("TIMEOUT",
                        "等待设备 " + cmdType + " 业务响应超时（" + waitMs + "ms）",
                        true, "确认设备已绑定并注册到当前本地上级后重试");
            } catch (Exception ex) {
                return QueryOutcome.failed("UNREACHABLE",
                        "执行 " + cmdType + " 查询失败",
                        true, "检查设备与本地上级链路后重试");
            } finally {
                pendingXmlBySn.remove(sn, pending);
            }
        }

        boolean sendPtz(RegisteredClient rc, String channelGbId, ObjectNode command) {
            String hex = LoopbackSipSupport.encodeGbPtzHex(command);
            String xml = LoopbackSipSupport.manscdp("Control", "DeviceControl",
                    String.valueOf(snSeq.incrementAndGet()), channelGbId,
                    LoopbackSipSupport.xmlTag("PTZCmd", hex));
            Response resp = sendMessage(rc, channelGbId, xml);
            return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
        }

        boolean sendReboot(RegisteredClient rc) {
            String devGbId = rc.deviceGbId();
            String xml = LoopbackSipSupport.manscdp("Control", "DeviceControl",
                    String.valueOf(snSeq.incrementAndGet()), devGbId,
                    LoopbackSipSupport.xmlTag("TeleBoot", "Boot"));
            Response resp = sendMessage(rc, devGbId, xml);
            return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
        }

        @Override
        public InviteHandle inviteLive(String deviceGbId, String channelGbId, int localRtpPort,
                                       long ssrc, String transport, String mediaType, int timeoutMs) {
            return inviteLive(deviceGbId, channelGbId, localRtpPort, ssrc, transport, mediaType, timeoutMs, null);
        }

        @Override
        public InviteHandle inviteLive(String deviceGbId, String channelGbId, int localRtpPort,
                                       long ssrc, String transport, String mediaType, int timeoutMs,
                                       java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteTarget(null, deviceGbId, channelGbId, null, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace);
        }

        @Override
        public InviteHandle inviteLease(String leaseId, String deviceGbId, String channelGbId, int localRtpPort,
                                        long ssrc, String transport, String mediaType, int timeoutMs,
                                        java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteTarget(leaseId, deviceGbId, channelGbId, null, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace);
        }

        @Override
        public InviteHandle inviteMedia(String leaseId, String deviceGbId, String channelGbId,
                                        String offerMediaIp, int localRtpPort, long ssrc,
                                        String transport, String mediaType, int timeoutMs,
                                        java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteTarget(leaseId, deviceGbId, channelGbId, offerMediaIp, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace);
        }

        private InviteHandle inviteTarget(String leaseId, String deviceGbId, String channelGbId, String offerMediaIp,
                                          int localRtpPort, long ssrc, String transport, String mediaType, int timeoutMs,
                                          java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            var device = deviceGbId == null ? null : registry.findGbDeviceByGbId(deviceGbId, peerId);
            RegisteredClient rc;
            if (device != null) {
                rc = registeredClient(device.deviceId());
                if (rc != null && leaseId != null && !leaseId.equals(rc.leaseId())) rc = null;
            } else if (leaseId != null && !leaseId.isBlank()) {
                rc = registrations.routeByLease(leaseId);
                if (rc != null && deviceGbId != null && !deviceGbId.isBlank() && !deviceGbId.equals(rc.deviceGbId())) rc = null;
            } else {
                rc = deviceGbId == null ? null : registrations.route(deviceGbId);
            }
            if (rc == null) {
                return new InviteHandle(null, null, null, 0, 0, ssrc, 404, "目标国标设备未在本地上级注册或不可达");
            }
            java.util.function.BooleanSupplier stillValid = device != null
                    ? () -> device.equals(registry.gbDevice(device.deviceId()))
                    : () -> true;
            return sendInvite(rc, channelGbId, offerMediaIp, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace, stillValid);
        }

        @Override
        public InviteHandle inviteLiveForLease(String leaseId, String channelGbId, int localRtpPort,
                                               long ssrc, String transport, String mediaType, int timeoutMs,
                                               java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            RegisteredClient rc = registrations.routeByLease(leaseId);
            if (rc == null) {
                return new InviteHandle(null, null, null, 0, 0, ssrc, 404, "目标注册租约不存在或已失效");
            }
            if (channelGbId == null || !channelGbId.matches("[0-9]{20}")) {
                return new InviteHandle(null, null, null, 0, 0, ssrc, 400, "通道国标编码无效");
            }
            return sendInvite(rc, channelGbId, null, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace, () -> true);
        }

        private InviteHandle sendInvite(RegisteredClient rc, String channelGbId, String offerMediaIp, int localRtpPort,
                                        long ssrc, String transport, String mediaType, int timeoutMs,
                                        java.util.function.Consumer<MediaSessionGateway.WireStep> trace,
                                        java.util.function.BooleanSupplier stillValid) {
            long startNs = System.nanoTime();
            boolean isAudio = "TALK".equals(mediaType) || "BROADCAST".equals(mediaType);
            boolean isSubStream = mediaType != null && mediaType.endsWith(":SUB");
            String pureMediaType = isSubStream ? mediaType.substring(0, mediaType.length() - 4)
                    : (mediaType != null && mediaType.endsWith(":MAIN") ? mediaType.substring(0, mediaType.length() - 5) : mediaType);
            int pt = isAudio || "TALK".equals(pureMediaType) || "BROADCAST".equals(pureMediaType)
                    ? SyntheticMediaCodec.PCMA_PAYLOAD_TYPE : SyntheticMediaCodec.PS_PAYLOAD_TYPE;
            String sName = "REPLAY".equals(pureMediaType) ? "Playback"
                    : ("DOWNLOAD".equals(pureMediaType) ? "Download"
                    : ("BROADCAST".equals(pureMediaType) ? "Broadcast"
                    : (pt == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE ? "Talk" : "Play")));
            int bwKbps = isSubStream ? 512 : 1500;
            String sdpIp = (offerMediaIp != null && !offerMediaIp.isBlank()) ? offerMediaIp.strip() : advertisedIp;
            boolean tcpPassive = "TCP_PASSIVE".equalsIgnoreCase(transport);
            boolean tcpActive = "TCP_ACTIVE".equalsIgnoreCase(transport);
            boolean tcpMedia = tcpPassive || tcpActive;
            String protoToken = tcpMedia ? "TCP/RTP/AVP" : "RTP/AVP";
            StringBuilder sdpBuilder = new StringBuilder(256)
                    .append("v=0\r\n")
                    .append("o=").append(serverId).append(" 0 0 IN IP4 ").append(sdpIp).append("\r\n")
                    .append("s=").append(sName).append("\r\n")
                    .append("c=IN IP4 ").append(sdpIp).append("\r\n")
                    .append("b=AS:").append(bwKbps).append("\r\n")
                    .append("t=0 0\r\n")
                    .append("m=").append(pt == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE ? "audio " : "video ")
                    .append(localRtpPort).append(' ').append(protoToken).append(' ').append(pt).append("\r\n")
                    .append("a=").append(pt == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE ? "sendrecv" : "recvonly").append("\r\n")
                    .append("a=rtpmap:").append(pt)
                    .append(pt == SyntheticMediaCodec.PCMA_PAYLOAD_TYPE ? " PCMA/8000" : " PS/90000").append("\r\n");
            if (tcpMedia) {
                sdpBuilder.append("a=setup:").append(tcpPassive ? "passive" : "active").append("\r\n")
                        .append("a=connection:new\r\n");
            }
            sdpBuilder.append("y=").append(String.format("%010d", ssrc)).append("\r\n");
            String sdp = sdpBuilder.toString();
            try {
                String callId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
                FromDevice from = FromDevice.getInstance(serverId, advertisedIp, sipPort, this.transport);
                ToDevice to = ToDevice.getInstance(channelGbId, rc.host(), rc.port(), this.transport);
                Request invite = SipRequestBuilderFactory.createInviteRequest(from, to, sdp,
                        channelGbId + ":" + ssrc + "," + serverId + ":0", callId);
                long seq = cseqSeq.incrementAndGet();
                LoopbackSipSupport.assignSequenceAndBranch(invite, seq);
                LoopbackSipSupport.applyTransport(invite, this.transport);
                String label = "INVITE (" + sName + (pt == SyntheticMediaCodec.PS_PAYLOAD_TYPE
                        ? (isSubStream ? " SUB" : " MAIN") : "") + " SDP)";
                Response reply = sendAndAwait(invite, rc, Math.max(1000, timeoutMs),
                        () -> recordSent(trace, invite, label, startNs));
                if (reply == null) {
                    return new InviteHandle(null, callId, rc.host(), 0, pt, ssrc, 408, "SIP INVITE 超时无应答");
                }
                if (trace != null) {
                    trace.accept(new MediaSessionGateway.WireStep("DEVICE", "PEER",
                            reply.getStatusCode() == Response.OK ? "CONFIRMED" : "RECEIVED", "SIP",
                            reply.getStatusCode() + " " + (reply.getReasonPhrase() == null ? "" : reply.getReasonPhrase()).strip()
                                    + (reply.getRawContent() != null && reply.getRawContent().length > 0 ? " (SDP)" : ""),
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
                            LoopbackSipSupport.redactSipMessage(reply)));
                }
                if (reply.getStatusCode() != Response.OK) {
                    return new InviteHandle(null, callId, rc.host(), 0, pt, ssrc, reply.getStatusCode(),
                            "SIP INVITE 被拒绝 (" + reply.getStatusCode() + ")");
                }
                String answerRaw = reply.getRawContent() == null ? "" : new String(reply.getRawContent(), StandardCharsets.US_ASCII);
                LoopbackSipSupport.SimpleSdp ans = null;
                if (!answerRaw.isBlank()) {
                    try {
                        ans = LoopbackSipSupport.parseSimpleSdp(answerRaw);
                    } catch (IllegalArgumentException ignored) {
                        ans = null;
                    }
                }

                // Per RFC 3261 & rc4-wire/media.md: 2xx MUST still be ACKed so any subsequent rejection cleanly sends BYE.
                Request ack = (Request) invite.clone();
                ack.setMethod(Request.ACK);
                ((CSeqHeader) ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
                String toTag = ((ToHeader) reply.getHeader(ToHeader.NAME)).getTag();
                if (toTag != null) ((ToHeader) ack.getHeader(ToHeader.NAME)).setTag(toTag);
                ((ViaHeader) ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
                ack.removeContent();
                sendOnly(ack, rc);
                recordSent(trace, ack, "ACK", startNs);

                String fromTag = ((FromHeader) invite.getHeader(FromHeader.NAME)).getTag();
                String dialogId = "DLG-" + callId;
                synchronized (registrations) {
                    if (rtClosed.get() || !registrations.current(rc) || !stillValid.getAsBoolean()) {
                        return new InviteHandle(null, callId, null, 0, pt, ssrc, reply.getStatusCode(), "设备或上级注册租约已失效");
                    }
                    activeDialogs.put(dialogId, new DialogInfo(dialogId, callId, channelGbId, rc, fromTag, toTag, seq));
                }
                if (ans == null) {
                    return new InviteHandle(dialogId, callId, null, 0, -1, -1L, 200, "应答缺少合法 SDP",
                            null, null, false, null, false, false);
                }
                long answerSsrc = ans.hasSsrc() ? ans.ssrc() : -1L;
                return new InviteHandle(dialogId, callId, ans.host(), ans.port(), ans.payloadType(), answerSsrc, 200, null,
                        ans.mediaProto(), ans.singleSetup(), ans.connectionNew(), ans.direction(), ans.rtpmapPs96(), ans.hasConnectionHost());
            } catch (Exception ex) {
                return new InviteHandle(null, null, null, 0, pt, ssrc, 500, "SIP INVITE 处理失败");
            }
        }

        @Override
        public boolean sendBye(String dialogId, int timeoutMs) {
            return sendBye(dialogId, timeoutMs, null);
        }

        @Override
        public boolean sendBye(String dialogId, int timeoutMs,
                               java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            long startNs = System.nanoTime();
            DialogInfo dlg = activeDialogs.remove(dialogId);
            if (dlg == null || rtClosed.get() || !registrations.current(dlg.client())) return false;
            try {
                FromDevice from = FromDevice.getInstance(serverId, advertisedIp, sipPort, this.transport);
                from.setFromTag(dlg.fromTag());
                ToDevice to = ToDevice.getInstance(dlg.channelGbId(), dlg.client().host(), dlg.client().port(), this.transport);
                Request bye = SipRequestBuilderFactory.createByeRequest(from, to, dlg.callId());
                if (dlg.fromTag() != null) ((FromHeader) bye.getHeader(FromHeader.NAME)).setTag(dlg.fromTag());
                if (dlg.toTag() != null) ((ToHeader) bye.getHeader(ToHeader.NAME)).setTag(dlg.toTag());
                LoopbackSipSupport.assignSequenceAndBranch(bye, cseqSeq.incrementAndGet());
                LoopbackSipSupport.applyTransport(bye, this.transport);
                Response resp = sendAndAwait(bye, dlg.client(), Math.max(500, timeoutMs),
                        () -> recordSent(trace, bye, "BYE", startNs));
                if (trace != null && resp != null) {
                    trace.accept(new MediaSessionGateway.WireStep("DEVICE", "PEER",
                            resp.getStatusCode() >= 200 && resp.getStatusCode() < 300 ? "CONFIRMED" : "RECEIVED", "SIP",
                            resp.getStatusCode() + " " + (resp.getReasonPhrase() == null ? "BYE" : resp.getReasonPhrase()).strip() + " (BYE)",
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs),
                            LoopbackSipSupport.redactSipMessage(resp)));
                }
                return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
            } catch (Exception ex) {
                return false;
            }
        }

        @Override
        public boolean sendManSrtsp(String dialogId, String method, String extraHeader, int timeoutMs) {
            DialogInfo dlg = activeDialogs.get(dialogId);
            if (dlg == null || rtClosed.get() || !registrations.current(dlg.client())) return false;
            try {
                String body = method + " RTSP/1.0\r\nCSeq: " + cseqSeq.incrementAndGet() + "\r\n"
                        + (extraHeader == null || extraHeader.isBlank() ? "" : extraHeader + "\r\n") + "\r\n";
                FromDevice from = FromDevice.getInstance(serverId, advertisedIp, sipPort, this.transport);
                ToDevice to = ToDevice.getInstance(dlg.channelGbId(), dlg.client().host(), dlg.client().port(), this.transport);
                Request info = SipRequestBuilderFactory.createInfoRequest(from, to, body, dlg.callId());
                if (dlg.fromTag() != null) ((FromHeader) info.getHeader(FromHeader.NAME)).setTag(dlg.fromTag());
                if (dlg.toTag() != null) ((ToHeader) info.getHeader(ToHeader.NAME)).setTag(dlg.toTag());
                info.setContent(body.getBytes(StandardCharsets.US_ASCII),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSRTSP"));
                LoopbackSipSupport.assignSequenceAndBranch(info, cseqSeq.incrementAndGet());
                LoopbackSipSupport.applyTransport(info, this.transport);
                Response resp = sendAndAwait(info, dlg.client(), Math.max(500, timeoutMs));
                return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
            } catch (Exception ex) {
                return false;
            }
        }

        private Response sendMessage(RegisteredClient rc, String targetGbId, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(serverId, advertisedIp, sipPort, this.transport);
                ToDevice to = ToDevice.getInstance(targetGbId, rc.host(), rc.port(), this.transport);
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                LoopbackSipSupport.applyTransport(req, this.transport);
                return sendAndAwait(req, rc, SIP_TIMEOUT_MS);
            } catch (Exception ex) {
                return null;
            }
        }

        private void recordSent(Consumer<MediaSessionGateway.WireStep> trace, Request request, String label, long startNs) {
            if (trace != null) {
                trace.accept(new MediaSessionGateway.WireStep("PEER", "DEVICE", "SENT", "SIP", label,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs), LoopbackSipSupport.redactSipMessage(request)));
            }
        }

        private Response sendAndAwait(Request req, RegisteredClient client, int timeoutMs) throws Exception {
            return sendAndAwait(req, client, timeoutMs, null);
        }

        private Response sendAndAwait(Request req, RegisteredClient client, int timeoutMs, Runnable onSent) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            Transaction tx = new Transaction(client, LoopbackSipSupport.toUser(req), new CompletableFuture<>());
            pendingTx.put(key, tx);
            try {
                sendOnly(req, client);
                if (onSent != null) onSent.run();
                return tx.result().get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return null;
            } catch (java.util.concurrent.TimeoutException timeout) {
                return null;
            } finally {
                pendingTx.remove(key, tx);
            }
        }

        private void sendOnly(Request req, RegisteredClient client) throws Exception {
            req.setHeader(LoopbackSipSupport.createContactHeader(serverId, advertisedIp + ":" + sipPort, transport));
            LoopbackSipSupport.applyTransport(req, transport);
            byte[] bytes = LoopbackSipSupport.encodeSip(req);
            synchronized (registrations) {
                if (rtClosed.get() || !registrations.current(client)) throw new IOException("GB lease expired");
                if ("TCP".equals(transport)) {
                    tcpServer.sendTo(client.connectionId(), bytes);
                } else {
                    socket.send(new DatagramPacket(bytes, bytes.length, client.source()));
                }
            }
        }

        private void sendReply(Response resp, InetSocketAddress dest) throws IOException {
            byte[] bytes = LoopbackSipSupport.encodeSip(resp);
            socket.send(new DatagramPacket(bytes, bytes.length, dest));
        }

        private void sendTcpReply(SipTcpTransport.TcpConnection conn, Response resp) throws IOException {
            byte[] bytes = LoopbackSipSupport.encodeSip(resp);
            tcpServer.sendOn(conn, bytes);
        }

        @Override
        public void close() { stop(); }

        private List<ObjectNode> stop() {
            if (!rtClosed.compareAndSet(false, true)) return List.of();
            if (expiry != null) expiry.cancel(false);
            List<ObjectNode> terminal = registrations.stop();
            activeDialogs.clear();
            pendingTx.values().forEach(t -> t.result().complete(null));
            pendingTx.clear();
            pendingXmlBySn.values().forEach(q -> q.result().complete(null));
            pendingXmlBySn.clear();
            pendingCatalogBySn.values().forEach(CatalogCollector::closeCollector);
            pendingCatalogBySn.clear();
            if (tcpServer != null) {
                tcpServer.close();
            } else if (socket != null) {
                if (!socket.isClosed()) socket.close();
                registry.onSocketClosed();
            }
            publishEvents();
            return terminal;
        }
    }

    // ==================== Cascade Local GB_LOWER Runtime ====================

    private final class LocalGbLowerRuntime implements AutoCloseable {
        final String peerId;
        final String lowerGbId;
        final Launch launch;
        private record PendingLower(InetSocketAddress source, CompletableFuture<Response> reply) {}
        final String bindIp;
        final String advertisedIp;
        final int sipPort;
        final ObjectNode activeConfig;
        final long generation;
        final DatagramSocket socket;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqSeq = new AtomicLong(1);
        private final AtomicLong snSeq = new AtomicLong(2000);
        private final Map<LoopbackSipSupport.TxKey, PendingLower> pendingTx = new ConcurrentHashMap<>();
        private final Map<String, LowerBinding> bindings = new ConcurrentHashMap<>();
        private final Thread rxThread;

        private final class LowerBinding {
            final String bindingId;
            final String upperPeerId;
            final String host;
            final int port;
            final String serverId;
            final String credentialRef;
            final String identity;
            final String callId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
            volatile boolean registered;
            volatile boolean manualOff;
            volatile boolean heartbeatPaused;
            volatile ScheduledFuture<?> keepaliveTask;

            LowerBinding(String bindingId, String upperPeerId, String host, int port, String serverId, String credentialRef, String identity) {
                this.bindingId = bindingId;
                this.upperPeerId = upperPeerId;
                this.host = host;
                this.port = port;
                this.serverId = serverId;
                this.credentialRef = credentialRef;
                this.identity = identity;
            }

            void cancelKeepalive() {
                ScheduledFuture<?> f = keepaliveTask;
                keepaliveTask = null;
                if (f != null) f.cancel(false);
            }
        }

        LocalGbLowerRuntime(String peerId, String lowerGbId, String bindIp, String advertisedIp,
                            ObjectNode activeConfig, long generation, Launch launch) {
            this.launch = launch;
            this.peerId = peerId;
            this.lowerGbId = lowerGbId;
            this.bindIp = bindIp;
            this.advertisedIp = advertisedIp;
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            int requestedPort = activeConfig.path("network").path("sipPort").asInt(0);
            DatagramSocket candidate = null;
            try {
                candidate = java.nio.channels.DatagramChannel.open(java.net.StandardProtocolFamily.INET).socket();
                candidate.bind(new InetSocketAddress(InetAddress.getByName(bindIp), requestedPort));
                this.socket = candidate;
                this.sipPort = socket.getLocalPort();
                registry.onSocketOpened();
            } catch (IOException | RuntimeException ex) {
                if (candidate != null) candidate.close();
                throw new IllegalStateException("GB_LOWER UDP bind failed on " + bindIp + ":" + requestedPort, ex);
            }
            this.rxThread = new Thread(this::receiveLoop, "v2-gb-lower-" + peerId);
            this.rxThread.setDaemon(true);
            this.rxThread.start();
        }

        LoopbackProtocolRegistry.PeerEndpoint endpoint() {
            return new LoopbackProtocolRegistry.PeerEndpoint(peerId, "GB_LOWER", bindIp, sipPort, lowerGbId, "", generation);
        }

        DeviceProtocolGateway.RegistrationResult registerUpper(String bindingId, ObjectNode upper, long gen) {
            String upperPeerId = upper == null ? null : upper.path("peerId").asText(null);
            JsonNode configured = null;
            for (JsonNode candidate : activeConfig.path("uppers")) {
                if (candidate.path("peerId").asText().equals(upperPeerId)) configured = candidate;
            }
            if (configured == null || !configured.equals(upper) || rtClosed.get() || generation != gen) {
                return rejected("TARGET_DENIED", "下级未配置该上级或代次失效");
            }
            var up = upperRuntimes.get(upperPeerId);
            var target = registry.peer(upperPeerId);
            if (up == null || target == null || target.sipPort() <= 0 || !"GB_UPPER".equals(target.role())
                    || launch == null || !up.inScene(launch.sceneId()) || !launch.runId().equals(up.launch.runId())) {
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "本场景无运行中的本地上级")
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级角色和运行状态");
                return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
            }
            String alias = configured.path("credentialRef").asText(null);
            String identity = configured.path("gbId").asText(lowerGbId);
            LowerBinding lb = bindings.get(bindingId);
            if (lb != null && !upperPeerId.equals(lb.upperPeerId)) return rejected("TARGET_DENIED", "绑定与上级不符");
            if (lb == null || !lb.host.equals(target.bindIp()) || lb.port != target.sipPort()
                    || !lb.serverId.equals(target.serverId()) || !lb.identity.equals(identity)) {
                if (lb != null) lb.cancelKeepalive();
                lb = new LowerBinding(bindingId, upperPeerId, target.bindIp(), target.sipPort(), target.serverId(), alias, identity);
                bindings.put(bindingId, lb);
            }
            lb.manualOff = false;
            return doRegister(lb, 3600);
        }

        void unregisterUpper(String bindingId) {
            LowerBinding lb = bindings.get(bindingId);
            if (lb == null) return;
            lb.manualOff = true;
            lb.cancelKeepalive();
            if (lb.registered && !rtClosed.get()) {
                doRegister(lb, 0);
            }
            lb.registered = false;
        }

        void setHeartbeatPaused(String bindingId, boolean paused) {
            LowerBinding lb = bindings.get(bindingId);
            if (lb != null) lb.heartbeatPaused = paused;
        }

        private DeviceProtocolGateway.RegistrationResult rejected(String code, String message) {
            return new DeviceProtocolGateway.RegistrationResult("REJECTED", "NONE",
                    StrictJson.obj().put("code", code).put("message", message).put("phase", "REGISTER")
                            .put("retryable", false).put("next", "检查上级准入策略、绑定及下级凭据"));
        }

        private DeviceProtocolGateway.RegistrationResult doRegister(LowerBinding lb, int expires) {
            try {
                // Use the sender's credential. Reading the registrar's password here bypasses authentication.
                String password = lb.credentialRef == null ? launch.secret()
                        : registry.policy().requireCredential(lb.credentialRef, "GB28181", "LOCAL");
                Request req = buildReg(lb, expires);
                Response resp = sendAndAwait(req, lb.host, lb.port);
                if (resp != null && (resp.getStatusCode() == Response.UNAUTHORIZED
                        || resp.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    Request authReq = buildReg(lb, expires);
                    Header auth = LoopbackSipSupport.buildDigestAuthorization(authReq, resp, lb.identity, password);
                    if (auth != null) {
                        authReq.addHeader(auth);
                        resp = sendAndAwait(authReq, lb.host, lb.port);
                    }
                }
                if (resp == null) {
                    lb.registered = false;
                    return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE",
                            StrictJson.obj().put("code", "TIMEOUT").put("message", "下级 REGISTER 超时")
                                    .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级监听"));
                }
                if (resp.getStatusCode() >= 200 && resp.getStatusCode() < 300) {
                    if (expires == 0) {
                        lb.registered = false;
                        lb.cancelKeepalive();
                        return new DeviceProtocolGateway.RegistrationResult("MANUAL_OFF", "NONE", null);
                    }
                    lb.registered = true;
                    lb.cancelKeepalive();
                    lb.keepaliveTask = scheduler.scheduleAtFixedRate(() -> {
                        if (rtClosed.get() || lb.manualOff || !lb.registered || lb.heartbeatPaused) return;
                        String xml = LoopbackSipSupport.manscdp("Notify", "Keepalive",
                                String.valueOf(snSeq.incrementAndGet()), lb.identity, LoopbackSipSupport.xmlTag("Status", "OK"));
                        sendXml(lb, xml);
                    }, 500, 3000, TimeUnit.MILLISECONDS);
                    return new DeviceProtocolGateway.RegistrationResult("REGISTERED", lb.heartbeatPaused ? "PAUSED" : "FRESH", null);
                }
                lb.registered = false;
                int status = resp.getStatusCode();
                return rejected(status == 401 || status == 403 || status == 407 ? "AUTH_FAILED" : "PEER_REJECTED",
                        "上级拒绝下级注册 (" + status + ")");
            } catch (V2Exception ex) {
                lb.registered = false;
                return new DeviceProtocolGateway.RegistrationResult("REJECTED", "NONE", ex.toIssueNode());
            } catch (Exception ex) {
                lb.registered = false;
                return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE",
                        StrictJson.obj().put("code", "UNREACHABLE").put("message", "下级注册通信失败")
                                .put("phase", "SIGNAL").put("retryable", true).put("next", "重试注册"));
            }
        }

        private Request buildReg(LowerBinding lb, int expires) throws Exception {
            FromDevice from = FromDevice.getInstance(lb.identity, advertisedIp, sipPort, "UDP");
            ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, "UDP");
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, lb.callId);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(lb.identity, lb.host + ":" + lb.port));
            ContactHeader ch = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (ch != null) ch.setExpires(expires);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
            return req;
        }

        private void sendXml(LowerBinding lb, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(lb.identity, advertisedIp, sipPort, "UDP");
                ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, "UDP");
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                sendAndAwait(req, lb.host, lb.port);
            } catch (Exception ignored) {}
        }

        private Response sendAndAwait(Request req, String host, int port) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            CompletableFuture<Response> fut = new CompletableFuture<>();
            var pending = new PendingLower(new InetSocketAddress(host, port), fut);
            if (pendingTx.putIfAbsent(key, pending) != null) return null;
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(req);
                socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(host), port));
                return fut.get(SIP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                return null;
            } finally {
                pendingTx.remove(key, pending);
            }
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
                                var key = LoopbackSipSupport.TxKey.of(resp);
                                var pending = pendingTx.get(key);
                                if (pending != null && src.equals(pending.source()) && pendingTx.remove(key, pending)) {
                                    pending.reply().complete(resp);
                                }
                            }
                        } else if (msg instanceof Request req) {
                            handleInbound(req, src);
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException ignored) {
            } finally {
                pendingTx.values().forEach(f -> f.reply().complete(null));
                pendingTx.clear();
                registry.onWorkerStopped();
            }
        }

        private void handleInbound(Request req, InetSocketAddress src) throws Exception {
            byte[] okBytes = LoopbackSipSupport.encodeSip(SipRequestUtils.createResponse(200, req));
            socket.send(new DatagramPacket(okBytes, okBytes.length, src));
            if (Request.MESSAGE.equals(req.getMethod()) && req.getRawContent() != null) {
                LoopbackSipSupport.ParsedXml xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
                if ("Query".equals(xml.root()) && "Catalog".equals(xml.cmdType())) {
                    LowerBinding lb = bindings.values().stream()
                            .filter(b -> b.port == src.getPort()).findFirst().orElse(null);
                    if (lb != null) {
                        StringBuilder items = new StringBuilder();
                        int count = 0;
                        for (JsonNode ss : activeConfig.path("sharedSources")) {
                            count++;
                            String chId = ss.path("channelId").asText("C" + count);
                            String sharedCode = ss.path("gbId").asText(String.format("3402000000131%07d", count));
                            items.append("<Item>")
                                    .append(LoopbackSipSupport.xmlTag("DeviceID", sharedCode))
                                    .append(LoopbackSipSupport.xmlTag("Name", chId))
                                    .append(LoopbackSipSupport.xmlTag("Status", "ON"))
                                    .append("</Item>");
                        }
                        String respXml = LoopbackSipSupport.manscdp("Response", "Catalog", xml.sn(), xml.deviceId(),
                                LoopbackSipSupport.xmlTag("SumNum", count)
                                        + "<DeviceList Num=\"" + count + "\">" + items + "</DeviceList>");
                        scheduler.execute(() -> sendXml(lb, respXml));
                    }
                }
            }
        }

        @Override
        public void close() {
            if (rtClosed.get()) return;
            for (LowerBinding lb : List.copyOf(bindings.values())) unregisterUpper(lb.bindingId);
            if (!rtClosed.compareAndSet(false, true)) return;
            bindings.clear();
            if (!socket.isClosed()) {
                socket.close();
                registry.onSocketClosed();
            }
        }
    }

    // ==================== Local ONVIF_CLIENT Runtime (Onvif-Proxy 0.1.4) ====================

    private final class LocalOnvifClientRuntime implements LoopbackProtocolRegistry.OnvifClientRuntime {
        private final LocalOnvifProfiles profiles;

        @Override public LocalOnvifProfiles profiles() { return profiles; }

        private record ActiveEventSub(
                io.github.lunasaw.onvif.client.EventClient client,
                io.github.lunasaw.onvif.client.EventClient.Subscription subscription,
                OnvifClient.Credentials creds
        ) {}
        private final Map<String, ActiveEventSub> activeEventSubs = new ConcurrentHashMap<>();

        LocalOnvifClientRuntime(LocalOnvifProfiles profiles) {
            this.profiles = profiles;
        }

        SubscriptionHandle subscribeEvents(String deviceId, int leaseSeconds) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            if (ep == null || registry.isNetworkDown(deviceId)) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "目标 ONVIF 设备未启动或不可达");
            }
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            try {
                Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                URI evUri = svcs.get(io.github.lunasaw.onvif.client.EventClient.SERVICE);
                if (evUri == null) {
                    return new SubscriptionHandle(null, null, "UNSUPPORTED", "目标 ONVIF 设备未暴露 PullPoint 事件服务");
                }
                var evClient = new io.github.lunasaw.onvif.client.EventClient(client, evUri);
                var sub = evClient.subscribe(Duration.ofSeconds(Math.max(10, Math.min(leaseSeconds, 3600))), creds);
                String ref = "PP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                activeEventSubs.put(ref, new ActiveEventSub(evClient, sub, creds));
                return new SubscriptionHandle(ref, sub.terminationTime(), null, null);
            } catch (Exception ex) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "ONVIF PullPoint 订阅失败: " + ex.getMessage());
            }
        }

        List<EventNotificationRecord> pullEvents(String subscriptionRef, int timeoutMs) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.get(subscriptionRef);
            if (active == null) return List.of();
            try {
                var res = active.client().pullDetailed(active.subscription(),
                        Duration.ofMillis(Math.max(100, Math.min(timeoutMs, 1500))), 32, active.creds());
                List<EventNotificationRecord> out = new ArrayList<>();
                for (var n : res.notifications()) {
                    out.add(new EventNotificationRecord(n.topic(), n.utc(), n.propertyOperation(),
                            n.source() == null ? Map.of() : Map.copyOf(n.source()),
                            n.data() == null ? Map.of() : Map.copyOf(n.data())));
                }
                return out;
            } catch (Exception ex) {
                return List.of();
            }
        }

        SubscriptionHandle renewEvents(String subscriptionRef, int leaseSeconds) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.get(subscriptionRef);
            if (active == null) {
                return new SubscriptionHandle(null, null, "EXPIRED", "ONVIF PullPoint 订阅不存在或已退订");
            }
            try {
                var renewed = active.client().renew(active.subscription(),
                        Duration.ofSeconds(Math.max(10, Math.min(leaseSeconds, 3600))), active.creds());
                activeEventSubs.put(subscriptionRef, new ActiveEventSub(active.client(), renewed, active.creds()));
                return new SubscriptionHandle(subscriptionRef, renewed.terminationTime(), null, null);
            } catch (Exception ex) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "ONVIF PullPoint 续订失败: " + ex.getMessage());
            }
        }

        boolean unsubscribeEvents(String subscriptionRef) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.remove(subscriptionRef);
            if (active == null) return false;
            try {
                active.client().unsubscribe(active.subscription(), active.creds());
                return true;
            } catch (Exception ex) {
                return false;
            }
        }

        List<ObjectNode> discover(String targetRef, int timeoutMs) {
            int boundedTimeout = Math.max(250, Math.min(timeoutMs, 4000));
            List<ObjectNode> results = new ArrayList<>();
            Discovery discovery = new Discovery();
            for (LoopbackProtocolRegistry.OnvifDeviceEndpoint ep : registry.allOnvifDevices()) {
                if (registry.isNetworkDown(ep.deviceId())) continue;
                try {
                    var replies = discovery.unicast(ep.discoveryAddress(), Duration.ofMillis(boundedTimeout));
                    for (Discovery.Camera cam : replies) {
                        ObjectNode node = StrictJson.obj()
                                .put("targetRef", "disc-" + ep.deviceId())
                                .put("alias", ep.model() + " (" + ep.deviceId() + ")")
                                .put("role", "ONVIF_DEVICE")
                                .put("address", cam.deviceService().toASCIIString())
                                .put("reachable", true)
                                .put("authenticated", false)
                                .put("credentialReady", true)
                                .put("discoveredAt", StrictJson.nowUtc());
                        node.putArray("detectedProfiles").add("S");
                        results.add(node);
                    }
                } catch (IOException ignored) {}
            }
            // Also check explicitly approved targetRef if no local match or explicit external targetRef requested
            if (results.isEmpty() && targetRef != null && !"loopback".equals(targetRef)) {
                ObjectNode approved = registry.policy().endpoint(targetRef);
                if (approved != null) {
                    ObjectNode node = StrictJson.obj()
                            .put("targetRef", "disc-" + targetRef)
                            .put("alias", approved.path("alias").asText(targetRef))
                            .put("role", "ONVIF_DEVICE")
                            .put("address", approved.path("address").asText())
                            .put("reachable", false)
                            .put("authenticated", false)
                            .put("credentialReady", approved.path("credentialReady").asBoolean(false))
                            .put("discoveredAt", StrictJson.nowUtc());
                    node.putArray("detectedProfiles").add("S");
                    results.add(node);
                }
            }
            return results;
        }

        List<ObjectNode> profileRows(String sceneId, String deviceId, List<LocalOnvifProfiles.Binding> bindings) {
            List<ObjectNode> entries = new ArrayList<>();
            for (var binding : bindings) {
                var p = binding.profile();
                var row = StrictJson.obj().put("name", p.name() == null || p.name().isBlank() ? p.token() : p.name())
                        .put("online", true).put("profileToken", p.token());
                row.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", binding.channel())
                        .put("sceneId", sceneId).put("deviceId", deviceId));
                var fields = row.putArray("fields");
                addNonBlankField(fields, "profileToken", p.token());
                addNonBlankField(fields, "codec", p.codec());
                addNonBlankField(fields, "width", p.width());
                addNonBlankField(fields, "height", p.height());
                addNonBlankField(fields, "fps", p.fps());
                entries.add(row);
            }
            return entries;
        }

        private static QueryOutcome missingProfile() {
            return QueryOutcome.failed("PRECONDITION", "未能确认当前设备的通道与 Profile 映射",
                    false, "请重新查询 Profile，选择当前通道与码流");
        }

        QueryOutcome executeQueryDetailed(String sceneId, String deviceId, String channelId, String queryType, ObjectNode queryBody) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            if (!profiles.current(sceneId, ep)) {
                return QueryOutcome.failed("UNREACHABLE",
                        "目标 ONVIF 设备未启动或不可达",
                        true, "先启动目标 ONVIF 设备后再重试查询");
            }
            var selected = LocalOnvifProfiles.select(profiles.confirmed(sceneId, ep), channelId, queryBody);
            if (Set.of("STREAM_URI", "PTZ_STATUS", "PRESETS", "RECORDINGS").contains(queryType) && selected == null) {
                return missingProfile();
            }
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            List<ObjectNode> entries = new ArrayList<>();
            try {
                switch (queryType) {
                    case "PROFILES", "CATALOG" -> {
                        var bindings = profiles.refresh(sceneId, ep, client, creds);
                        if (bindings.isEmpty()) return missingProfile();
                        return QueryOutcome.ok(profileRows(sceneId, deviceId, bindings));
                    }
                    case "DEVICE_INFO" -> {
                        OnvifClient.DeviceInfo info = client.deviceInformation(ep.soapUri(), creds);
                        ObjectNode e = StrictJson.obj()
                                .put("name", (info.model() == null || info.model().isBlank()) ? deviceId : info.model())
                                .put("online", true);
                        e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "manufacturer", info.manufacturer());
                        addNonBlankField(fArr, "model", info.model());
                        addNonBlankField(fArr, "firmware", info.firmware());
                        addNonBlankField(fArr, "serial", info.serial());
                        addNonBlankField(fArr, "hardware", info.hardware());
                        entries.add(e);
                    }
                    case "SERVICES" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        for (var entry : svcs.entrySet()) {
                            String ns = entry.getKey();
                            String xaddr = entry.getValue() == null ? "" : entry.getValue().toASCIIString();
                            String shortName = ns.contains("/") ? ns.substring(ns.lastIndexOf('/') + 1) : ns;
                            if (shortName.isBlank()) shortName = "service";
                            ObjectNode e = StrictJson.obj().put("name", shortName).put("online", true);
                            if (!xaddr.isBlank()) e.put("uri", xaddr);
                            e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "namespace", ns);
                            addNonBlankField(fArr, "xaddr", xaddr);
                            entries.add(e);
                        }
                    }
                    case "CAPABILITIES" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        var mediaCap = client.mediaCapability(ep.soapUri(), creds);
                        if (mediaCap.isPresent()) {
                            String mUri = mediaCap.get().toASCIIString();
                            ObjectNode e = StrictJson.obj().put("name", "Media").put("online", true).put("uri", mUri);
                            e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "capability", "Media");
                            addNonBlankField(fArr, "xaddr", mUri);
                            addNonBlankField(fArr, "source", "GetCapabilities");
                            entries.add(e);
                        }
                        for (var entry : svcs.entrySet()) {
                            String ns = entry.getKey();
                            String xaddr = entry.getValue() == null ? "" : entry.getValue().toASCIIString();
                            String shortName = ns.contains("/") ? ns.substring(ns.lastIndexOf('/') + 1) : ns;
                            ObjectNode e = StrictJson.obj().put("name", shortName).put("online", true);
                            if (!xaddr.isBlank()) e.put("uri", xaddr);
                            e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "namespace", ns);
                            addNonBlankField(fArr, "xaddr", xaddr);
                            addNonBlankField(fArr, "source", "GetServices");
                            entries.add(e);
                        }
                    }
                    case "STREAM_URI" -> {
                        URI mediaUri = client.mediaService(ep.soapUri(), creds);
                        if (!LocalOnvifProfiles.sameDevice(ep, mediaUri, "media_service")
                                || !profiles.confirms(sceneId, ep, selected)) return missingProfile();
                        String token = selected.token();
                        URI rtspUri = client.streamUri(mediaUri, token, creds);
                        if (!selected.uri().equals(rtspUri) || !profiles.confirms(sceneId, ep, selected)) {
                            return missingProfile();
                        }
                        ObjectNode e = StrictJson.obj()
                                .put("name", token + " stream URI")
                                .put("online", true)
                                .put("profileToken", token)
                                .put("uri", rtspUri.toASCIIString());
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                .put("sceneId", sceneId).put("deviceId", deviceId));
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "profileToken", token);
                        addNonBlankField(fArr, "stream", selected.stream());
                        addNonBlankField(fArr, "scheme", rtspUri.getScheme());
                        entries.add(e);
                    }
                    case "TIME" -> {
                        String utc = client.deviceUtcTime(ep.soapUri());
                        if (utc == null || utc.isBlank()) {
                            return QueryOutcome.failed("UNCONFIRMED", "GetSystemDateAndTime 未返回 UTC 时间", true,
                                    "检查设备时间服务响应");
                        }
                        ObjectNode e = StrictJson.obj().put("name", "Device UTC Time").put("online", true);
                        e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "utcTime", utc);
                        entries.add(e);
                    }
                    case "PTZ_STATUS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI ptzUri = svcs.get(PtzClient.SERVICE);
                        if (ptzUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该 ONVIF 设备未暴露 PTZ 服务", false,
                                    "请选用支持云台的通道或设备");
                        }
                        if (!LocalOnvifProfiles.sameDevice(ep, ptzUri, "ptz_service")
                                || !profiles.confirms(sceneId, ep, selected)) return missingProfile();
                        PtzClient ptzClient = new PtzClient(client, ptzUri);
                        String token = selected.token();
                        PtzClient.Status st = ptzClient.status(token, creds);
                        if (!profiles.confirms(sceneId, ep, selected)) return missingProfile();
                        double panDeg = Math.max(0.0, Math.min(360.0, (st.position().pan() + 1.0) * 180.0));
                        double tiltDeg = Math.max(-90.0, Math.min(90.0, st.position().tilt() * 90.0));
                        double zoom = Math.max(1.0, Math.min(40.0, 1.0 + st.position().zoom() * 39.0));
                        ObjectNode e = StrictJson.obj().put("name", deviceId).put("online", true).put("profileToken", token);
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                .put("sceneId", sceneId).put("deviceId", deviceId));
                        ObjectNode ptzNode = StrictJson.obj()
                                .put("moving", !"IDLE".equalsIgnoreCase(st.panTiltState()))
                                .put("direction", "STOP")
                                .put("speed", 0.0);
                        ptzNode.set("pose", StrictJson.obj().put("panDeg", panDeg).put("tiltDeg", tiltDeg).put("zoom", zoom));
                        var presetArr = ptzNode.putArray("presets");
                        for (PtzClient.Preset pr : ptzClient.presets(token, creds)) {
                            double pp = Math.max(0.0, Math.min(360.0, (pr.position().pan() + 1.0) * 180.0));
                            double pt = Math.max(-90.0, Math.min(90.0, pr.position().tilt() * 90.0));
                            double pz = Math.max(1.0, Math.min(40.0, 1.0 + pr.position().zoom() * 39.0));
                            ObjectNode pn = StrictJson.obj()
                                    .put("presetId", pr.token())
                                    .put("name", (pr.name() == null || pr.name().isBlank()) ? pr.token() : pr.name());
                            pn.set("pose", StrictJson.obj().put("panDeg", pp).put("tiltDeg", pt).put("zoom", pz));
                            presetArr.add(pn);
                        }
                        e.set("pose", ptzNode);
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "panDeg", String.valueOf(panDeg));
                        addNonBlankField(fArr, "tiltDeg", String.valueOf(tiltDeg));
                        addNonBlankField(fArr, "zoom", String.valueOf(zoom));
                        addNonBlankField(fArr, "panTiltState", st.panTiltState());
                        addNonBlankField(fArr, "zoomState", st.zoomState());
                        addNonBlankField(fArr, "presetCount", String.valueOf(presetArr.size()));
                        entries.add(e);
                    }
                    case "PRESETS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI ptzUri = svcs.get(PtzClient.SERVICE);
                        if (ptzUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该 ONVIF 设备未暴露 PTZ 服务，无法查询预置位", false,
                                    "请选用支持云台的通道或设备");
                        }
                        if (!LocalOnvifProfiles.sameDevice(ep, ptzUri, "ptz_service")
                                || !profiles.confirms(sceneId, ep, selected)) return missingProfile();
                        PtzClient ptzClient = new PtzClient(client, ptzUri);
                        String token = selected.token();
                        for (PtzClient.Preset pr : ptzClient.presets(token, creds)) {
                            double pp = Math.max(0.0, Math.min(360.0, (pr.position().pan() + 1.0) * 180.0));
                            double pt = Math.max(-90.0, Math.min(90.0, pr.position().tilt() * 90.0));
                            double pz = Math.max(1.0, Math.min(40.0, 1.0 + pr.position().zoom() * 39.0));
                            ObjectNode e = StrictJson.obj()
                                    .put("name", (pr.name() == null || pr.name().isBlank()) ? pr.token() : pr.name())
                                    .put("profileToken", token);
                            e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                    .put("sceneId", sceneId).put("deviceId", deviceId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "presetId", pr.token());
                            addNonBlankField(fArr, "presetName", pr.name());
                            addNonBlankField(fArr, "panDeg", String.valueOf(pp));
                            addNonBlankField(fArr, "tiltDeg", String.valueOf(pt));
                            addNonBlankField(fArr, "zoom", String.valueOf(pz));
                            entries.add(e);
                        }
                    }
                    case "EVENTS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI evUri = svcs.get(io.github.lunasaw.onvif.client.EventClient.SERVICE);
                        if (evUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该 ONVIF 设备未暴露 PullPoint 事件服务", false,
                                    "核对设备 ONVIF 事件扩展配置");
                        }
                        ObjectNode e = StrictJson.obj()
                                .put("name", "ONVIF Event Service")
                                .put("online", true)
                                .put("uri", evUri.toASCIIString());
                        e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "namespace", io.github.lunasaw.onvif.client.EventClient.SERVICE);
                        addNonBlankField(fArr, "xaddr", evUri.toASCIIString());
                        addNonBlankField(fArr, "pullPointSupported", "true");
                        entries.add(e);
                    }
                    case "RECORDINGS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI recUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.RECORDING_SERVICE);
                        URI searchUri = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.SEARCH_SERVICE);
                        URI replayUriSvc = svcs.get(io.github.lunasaw.onvif.client.RecordingClient.REPLAY_SERVICE);
                        if (recUri == null || searchUri == null || replayUriSvc == null) {
                            return QueryOutcome.failed("UNSUPPORTED",
                                    "该 ONVIF 设备未启用模拟录像或未暴露 Profile G Recording/Search/Replay 服务",
                                    false, "在设备配置中启用模拟存储（archive.enabled=true）后重试");
                        }
                        if (!LocalOnvifProfiles.recordingServices(ep, recUri, searchUri, replayUriSvc)
                                || !profiles.confirms(sceneId, ep, selected)) return missingProfile();
                        java.time.Instant from = queryBody != null && queryBody.has("window")
                                ? java.time.Instant.parse(queryBody.path("window").path("start").asText())
                                : java.time.Instant.now().minusSeconds(3600);
                        java.time.Instant to = queryBody != null && queryBody.has("window")
                                ? java.time.Instant.parse(queryBody.path("window").path("end").asText())
                                : java.time.Instant.now();
                        var rc = new io.github.lunasaw.onvif.client.RecordingClient(client, recUri, replayUriSvc);
                        var coverages = rc.search(searchUri, from, to, creds);
                        for (var cov : coverages) {
                            if (!LocalOnvifProfiles.ownsRecording(channelId, cov.token())) continue;
                            if (cov.earliest() == null || cov.latest() == null) continue;
                            java.time.Instant cs = cov.earliest().isAfter(from) ? cov.earliest() : from;
                            java.time.Instant ce = cov.latest().isBefore(to) ? cov.latest() : to;
                            if (!cs.isBefore(ce)) continue;
                            if (!profiles.confirms(sceneId, ep, selected)) return missingProfile();
                            URI repUri = rc.replayUri(cov.token(), creds);
                            if (!LocalOnvifProfiles.sameReplay(ep, channelId, cov.token(), repUri)) return missingProfile();
                            long secs = Math.max(1, java.time.Duration.between(cs, ce).getSeconds());
                            ObjectNode seg = StrictJson.obj()
                                    .put("segmentId", cov.token())
                                    .put("channelId", channelId)
                                    .put("simulated", true)
                                    .put("bytes", secs * 128_000L);
                            seg.set("window", StrictJson.obj()
                                    .put("start", StrictJson.formatUtc(cs))
                                    .put("end", StrictJson.formatUtc(ce)));
                            ObjectNode e = StrictJson.obj()
                                    .put("name", cov.token())
                                    .put("profileToken", selected.token())
                                    .put("online", true)
                                    .put("uri", repUri.toASCIIString());
                            e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                    .put("sceneId", sceneId).put("deviceId", deviceId));
                            e.set("segment", seg);
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "recordingToken", cov.token());
                            addNonBlankField(fArr, "status", cov.status());
                            addNonBlankField(fArr, "replayUri", repUri.toASCIIString());
                            addNonBlankField(fArr, "source", "ONVIF_ProfileG_Search");
                            entries.add(e);
                        }
                    }
                    default -> {
                        return QueryOutcome.failed("UNSUPPORTED",
                                "当前 onvif-client:0.1.4 适配器不支持查询类型: " + queryType + "（不以设备信息对象冒充）",
                                false, "请改用 DEVICE_INFO、SERVICES、CAPABILITIES、PROFILES、STREAM_URI、TIME、PTZ_STATUS、PRESETS 或 EVENTS");
                    }
                }
                if (selected != null && !profiles.confirms(sceneId, ep, selected)) return missingProfile();
                return QueryOutcome.ok(entries);
            } catch (Exception ex) {
                return QueryOutcome.failed("UNREACHABLE",
                        "ONVIF " + queryType + " 查询失败",
                        true, "检查 ONVIF 服务状态与认证凭据后重试");
            }
        }

        private static void addNonBlankField(com.fasterxml.jackson.databind.node.ArrayNode arr, String key, String value) {
            if (value != null && !value.isBlank()) {
                arr.add(StrictJson.obj().put("key", key).put("value", value));
            }
        }

        boolean sendPtz(String sceneId, String deviceId, String channelId, ObjectNode command) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            var selected = LocalOnvifProfiles.select(profiles.confirmed(sceneId, ep), channelId, command);
            if (selected == null) return false;
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            try {
                Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                URI ptzUri = svcs.get(PtzClient.SERVICE);
                if (!LocalOnvifProfiles.sameDevice(ep, ptzUri, "ptz_service")
                        || !profiles.confirms(sceneId, ep, selected)) return false;
                PtzClient ptzClient = new PtzClient(client, ptzUri);
                String token = selected.token();
                String action = command.path("action").asText("STOP");
                switch (action) {
                    case "MOVE" -> ptzClient.continuousMove(token,
                            new PtzClient.Vector(command.path("pan").asDouble(0.0),
                                    command.path("tilt").asDouble(0.0),
                                    command.path("zoom").asDouble(0.0)),
                            Duration.ofMillis(Math.max(200, command.path("timeoutMs").asInt(1000))), creds);
                    case "STOP" -> ptzClient.stop(token, true, true, creds);
                    case "GOTO" -> {
                        JsonNode pose = command.path("pose");
                        double normPan = Math.max(-1.0, Math.min(1.0, (pose.path("panDeg").asDouble(180.0) - 180.0) / 180.0));
                        double normTilt = Math.max(-1.0, Math.min(1.0, pose.path("tiltDeg").asDouble(0.0) / 90.0));
                        double normZoom = Math.max(0.0, Math.min(1.0, (pose.path("zoom").asDouble(1.0) - 1.0) / 39.0));
                        ptzClient.absoluteMove(token, new PtzClient.Vector(normPan, normTilt, normZoom), creds);
                    }
                    case "SAVE_PRESET" -> ptzClient.setPreset(token,
                            command.path("name").asText("Preset"), command.path("presetId").asText("P1"), creds);
                    case "CALL_PRESET" -> ptzClient.gotoPreset(token, command.path("presetId").asText("P1"), creds);
                    case "DELETE_PRESET" -> ptzClient.removePreset(token, command.path("presetId").asText("P1"), creds);
                    default -> ptzClient.stop(token, true, true, creds);
                }
                return profiles.confirms(sceneId, ep, selected);
            } catch (Exception ex) {
                return false;
            }
        }
    }
}
