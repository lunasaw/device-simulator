package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.adapter.UpperRegistrationTable.RegisteredClient;
import io.github.lunasaw.devicesimulator.v2.domain.AuthorityChange;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerConfiguration;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.CSeqHeader;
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
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
import java.util.concurrent.atomic.AtomicReference;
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
        return port == peer.sipPort()
                && ("0.0.0.0".equals(peer.bindIp()) || remote.equals(peer.bindIp()) || remote.equals(peer.advertisedIp()));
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
        LocalOnvifClientRuntime oc = onvifClients.remove(peerId);
        if (oc != null) oc.close();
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
    public DeviceProtocolGateway.RegistrationResult releaseLowerBinding(String peerId, String bindingId, long generation) {
        var lo = lowerRuntimes.get(peerId);
        return lo == null || lo.generation != generation ? null : lo.unregisterUpper(bindingId);
    }

    @Override
    public DeviceProtocolGateway.BindingTraffic lowerTraffic(String peerId, String bindingId, long generation) {
        var lo = lowerRuntimes.get(peerId);
        var binding = lo == null || lo.generation != generation ? null : lo.bindings.get(bindingId);
        return binding == null ? new DeviceProtocolGateway.BindingTraffic(false, 0, 0)
                : new DeviceProtocolGateway.BindingTraffic(binding.registered && !binding.manualOff,
                        binding.heartbeatAcks.get(), binding.heartbeatFailures.get());
    }

    @Override
    public boolean lowerBusy(String peerId, String bindingId, long generation) {
        var lo = lowerRuntimes.get(peerId);
        return lo == null || lo.generation != generation || lo.dialogs.values().stream().anyMatch(d -> bindingId.equals(d.bindingId))
                || lo.subscriptions.values().stream().anyMatch(s -> bindingId.equals(s.bindingId()));
    }

    @Override
    public Integer sendLowerReport(String peerId, String bindingId, long generation, String action, String channelId) {
        var lo = lowerRuntimes.get(peerId);
        if (lo == null || lo.generation != generation) return null;
        var b = lo.bindings.get(bindingId);
        if (b == null || !b.registered || b.manualOff || !lo.isCurrentUpperSession(b)) return null;
        if ("HEARTBEAT".equals(action)) return lo.keepalive(b);
        var grant = lo.resolveGrant(b.upperPeerId, channelId, null);
        var bridge = registry.stateBridge();
        if (grant == null || bridge == null || !"POSITION".equals(action)) return null;
        var device = bridge.deviceView(grant.sourceDeviceId());
        if (device == null) return null;
        var location = device.at("/status/position");
        if (!location.has("longitude") || !location.has("latitude")) return null;
        return lo.sendXml(b, LoopbackSipSupport.manscdp("Notify", "MobilePosition", String.valueOf(lo.snSeq.incrementAndGet()),
                grant.sharedCode(), LoopbackSipSupport.xmlTag("Time", device.at("/status/deviceTime").asText(Instant.now().toString()))
                        + LoopbackSipSupport.xmlTag("Longitude", location.path("longitude").asDouble())
                        + LoopbackSipSupport.xmlTag("Latitude", location.path("latitude").asDouble())));
    }

    @Override
    public void setLowerHeartbeatPaused(String peerId, String bindingId, boolean paused, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null && lo.generation == generation) lo.setHeartbeatPaused(bindingId, paused);
    }

    @Override
    public void updateLowerConfig(String peerId, ObjectNode activeConfig, long generation, Launch launch) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null && lo.generation == generation) {
            lo.updateConfig(activeConfig, generation, launch);
        }
    }

    @Override
    public void onAuthorityChange(AuthorityChange change) {
        if (change == null) return;
        if (change.controller() != null) {
            LocalGbUpperRuntime up = upperRuntimes.get(change.controller());
            if (up != null && up.inScene(change.scene()) && change.managed() != null) {
                RegisteredClient rc = up.registeredClient(change.managed());
                if (rc != null) up.registrations.clearCatalog(rc);
            }
        }
        if (change.managed() != null) {
            LocalGbLowerRuntime lo = lowerRuntimes.get(change.managed());
            if (lo != null) lo.revokeAuthority(change);
        }
    }

    @Override
    public boolean stopLowerInboundDialog(String peerId, String dialogKey, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo == null || lo.generation != generation) return false;
        return lo.stopInboundDialog(dialogKey);
    }

    @Override
    public List<DeviceProtocolGateway.AlarmDeliveryEvidence> deliverLowerAlarm(
            String sceneId, String peerId, String channelId, ObjectNode alarm, List<ObjectNode> registeredBindings) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo == null || lo.launch == null || !sceneId.equals(lo.launch.sceneId())) return List.of();
        return lo.deliverAlarm(channelId, alarm, registeredBindings);
    }

    static String buildLowerAlarmXml(String sn, String sharedCode, ObjectNode alarm) {
        Instant occurred = alarm != null && alarm.hasNonNull("changedAt")
                ? Instant.parse(alarm.path("changedAt").asText()) : Instant.now();
        return GbDeviceDetails.alarmNotifyXml(sn, sharedCode, alarm, occurred, "4");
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
        var localEp = registry.onvifDevice(managedId);
        if (localEp != null) {
            var entries = client.profiles.confirmed(sceneId, localEp);
            return client.profileRows(sceneId, managedId, entries);
        }
        try {
            var extEp = registry.resolveExternalOnvif(sceneId, managedId);
            if (extEp != null) {
                var entries = client.profiles.confirmedExternal(sceneId, extEp);
                return client.externalProfileRows(sceneId, managedId, entries);
            }
        } catch (RuntimeException ignored) {
            return List.of();
        }
        return List.of();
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
            boolean channelScoped = "RECORDINGS".equals(queryType) || "PRESETS".equals(queryType)
                    || "PTZ_STATUS".equals(queryType);
            if (channelScoped) {
                if (localDevice) {
                    var grant = currentGrant(deviceId, peerId, client, channelId, sharedCode);
                    if (grant == null) return channelDenied();
                    targetGbId = grant.sharedCode();
                } else if (localLower) {
                    var grant = currentLowerGrant(deviceId, peerId, client, channelId, sharedCode);
                    if (grant == null) return channelDenied();
                    targetGbId = grant.sharedCode();
                } else {
                    String confirmedCode = up.registrations.confirmedChannelCode(client, channelId, sharedCode);
                    if (confirmedCode == null) return channelDenied();
                    targetGbId = confirmedCode;
                }
            }
            return up.executeQueryDetailed(sceneId, deviceId, !localDevice, localLower, client, channelId, targetGbId, queryType, queryBody);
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
                ? registry.matchesActiveGbDeviceTcpSource(deviceId, peerId, device.generation(), client.host(), client.port())
                : (device.sipPort() == client.port() && device.bindIp().equals(client.host()));
        if (!sourceMatch) return null;
        var grant = ChannelGrant.resolve(bridge.grantedChannels(deviceId, peerId),
                device.gbIdFor(peerId), channelId, sharedCode);
        // Reading grants may call back into the service and replace the device or its bridge.
        return device.equals(registry.gbDevice(deviceId)) && bridge == registry.stateBridge() ? grant : null;
    }

    private PeerConfiguration.LowerSharedChannel currentLowerGrant(String lowerPeerId, String upperPeerId,
                                                                   RegisteredClient client, String channelId,
                                                                   String sharedCode) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(lowerPeerId);
        if (lo == null || client == null) return null;
        if (!lo.identityForUpper(upperPeerId).equals(client.deviceGbId())) return null;
        if (client.connectionId() != null) {
            if (!"TCP".equals(lo.transport)) return null;
            if (!registry.matchesActiveGbLowerTcpSource(lowerPeerId, upperPeerId, lo.generation, client.host(), client.port())) {
                return null;
            }
        } else {
            if (!"UDP".equals(lo.transport)) return null;
            if (lo.sipPort != client.port()
                    || (!"0.0.0.0".equals(lo.bindIp) && !lo.bindIp.equals(client.host()) && !lo.advertisedIp.equals(client.host()))) {
                return null;
            }
        }
        return lo.resolveGrant(upperPeerId, channelId, sharedCode);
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
            boolean localLower = deviceId != null && lowerRuntimes.containsKey(deviceId);
            if (localLower) {
                RegisteredClient client = up.registeredClient(deviceId);
                if (client == null || (leaseId != null && !leaseId.isBlank() && !leaseId.equals(client.leaseId()))) {
                    return false;
                }
                var grant = currentLowerGrant(deviceId, peerId, client, channelId, sharedCode);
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
            return oc.sendPtzDetailed(sceneId, deviceId, channelId, command).confirmed();
        }
        return false;
    }

    @Override
    public ControlOutcome sendRemotePtzDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                                String sharedCode, String leaseId, String protocol, ObjectNode command) {
        if ("ONVIF".equals(protocol)) {
            LocalOnvifClientRuntime oc = onvifClients.get(peerId);
            if (oc == null) {
                return ControlOutcome.failed("UNREACHABLE", "本地 ONVIF 客户端未启动", true, "先启动本地 ONVIF 客户端");
            }
            return oc.sendPtzDetailed(sceneId, deviceId, channelId, command);
        }
        boolean ok = sendRemotePtz(sceneId, peerId, deviceId, channelId, sharedCode, leaseId, protocol, command);
        return ok ? ControlOutcome.ok()
                : ControlOutcome.failed("UNREACHABLE", "控制请求未取得确认", true, "核对协议连接并回读目标状态");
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
    public SubscriptionHandle subscribeGb(String sceneId, String upperPeerId, String managedId,
                                          String channelId, String sharedCode, String leaseId,
                                          String type, int leaseSeconds) {
        LocalGbUpperRuntime up = upperRuntimes.get(upperPeerId);
        if (up == null || !up.inScene(sceneId)) {
            return new SubscriptionHandle(null, null, "UNREACHABLE", "本地上级未启动或不属于当前场景");
        }
        boolean localDevice = managedId != null && registry.gbDevice(managedId) != null;
        boolean localLower = !localDevice && managedId != null && lowerRuntimes.containsKey(managedId);
        RegisteredClient client;
        if (localDevice || localLower) {
            client = up.registeredClient(managedId);
            if (client != null && leaseId != null && !leaseId.isBlank() && !leaseId.equals(client.leaseId())) {
                client = null;
            }
        } else {
            client = (leaseId != null && !leaseId.isBlank())
                    ? up.routeByLease(leaseId)
                    : (managedId != null && managedId.startsWith("dyn-") ? up.routeByTemporaryId(managedId) : null);
        }
        if (client == null) {
            return new SubscriptionHandle(null, null, "UNREACHABLE", "目标国标端未在当前本地上级有效注册");
        }
        String targetGbId = client.deviceGbId();
        if (channelId != null && !channelId.isBlank()) {
            if (localDevice) {
                var grant = currentGrant(managedId, upperPeerId, client, channelId, sharedCode);
                if (grant == null) return new SubscriptionHandle(null, null, "NOT_SHARED", "通道未授权给当前上级");
                targetGbId = grant.sharedCode();
            } else if (localLower) {
                var grant = currentLowerGrant(managedId, upperPeerId, client, channelId, sharedCode);
                if (grant == null) return new SubscriptionHandle(null, null, "NOT_SHARED", "下级通道未授权给当前上级");
                targetGbId = grant.sharedCode();
            } else {
                String code = up.registrations.confirmedChannelCode(client, channelId, sharedCode);
                if (code == null) return new SubscriptionHandle(null, null, "NOT_SHARED", "通道未在目录中确认");
                targetGbId = code;
            }
        }
        return up.subscribeGb(client, targetGbId, type, leaseSeconds);
    }

    @Override
    public SubscriptionHandle subscribeGb(String sceneId, String upperPeerId, String managedId, String type, int leaseSeconds) {
        return subscribeGb(sceneId, upperPeerId, managedId, null, null, null, type, leaseSeconds);
    }

    @Override
    public SubscriptionHandle renewGb(String upperPeerId, String managedId, String subscriptionRef, int leaseSeconds) {
        LocalGbUpperRuntime up = upperRuntimes.get(upperPeerId);
        if (up == null) return new SubscriptionHandle(null, null, "EXPIRED", "本地上级已停止");
        return up.renewGb(subscriptionRef, leaseSeconds);
    }

    @Override
    public boolean unsubscribeGb(String upperPeerId, String managedId, String subscriptionRef) {
        LocalGbUpperRuntime up = upperRuntimes.get(upperPeerId);
        if (up == null) return true;
        return up.unsubscribeGb(subscriptionRef);
    }

    @Override
    public SubscriptionHandle subscribeOnvifEvents(String sceneId, String peerId, String deviceId, int leaseSeconds) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return new SubscriptionHandle(null, null, "UNREACHABLE", "本地 ONVIF 客户端未启动");
        return oc.subscribeEvents(sceneId, deviceId, leaseSeconds);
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
        for (LocalOnvifClientRuntime oc : List.copyOf(onvifClients.values())) {
            try { oc.close(); } catch (RuntimeException ignored) {}
        }
        onvifClients.keySet().forEach(registry::unregisterPeer);
        onvifClients.clear();
        scheduler.shutdownNow();
    }

    // ==================== Multi-Instance Local GB_UPPER Runtime ====================

    private final class LocalGbUpperRuntime implements LoopbackProtocolRegistry.GbUpperController, AutoCloseable {
        record DialogInfo(String dialogId, String callId, String channelGbId, RegisteredClient client,
                          String fromTag, String toTag, long cseq) {}
        record GbSubDialog(String ref, RegisteredClient client, String targetGbId, String eventName,
                           String cmdType, String callId, String fromTag, String toTag) {}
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
        private final Map<String, GbSubDialog> activeSubscriptions = new ConcurrentHashMap<>();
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
            var lo = lowerRuntimes.get(deviceId);
            if (lo != null) {
                if (!this.transport.equals(lo.transport)) return null;
                String id = lo.identityForUpper(peerId);
                if ("TCP".equals(this.transport)) {
                    InetSocketAddress tcpSrc = registry.gbLowerTcpSource(deviceId, peerId, lo.generation);
                    return tcpSrc == null || tcpSrc.getAddress() == null ? null
                            : registeredAt(id, tcpSrc.getAddress().getHostAddress(), tcpSrc.getPort());
                }
                RegisteredClient r = registeredAt(id, lo.bindIp, lo.sipPort);
                if (r == null && !lo.advertisedIp.equals(lo.bindIp)) {
                    r = registeredAt(id, lo.advertisedIp, lo.sipPort);
                }
                if (r == null && "0.0.0.0".equals(lo.bindIp)) {
                    RegisteredClient byGb = registrations.route(id);
                    if (byGb != null && byGb.port() == lo.sipPort) r = byGb;
                }
                return r;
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
            activeSubscriptions.values().removeIf(s -> s.client().equals(client));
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

        private QueryOutcome executeCatalogQuery(String sceneId, String managedId, boolean isPeerManaged, boolean localLower,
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
                    String targetId = (isPeerManaged && !localLower)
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

        QueryOutcome executeQueryDetailed(String sceneId, String deviceId, boolean isPeerManaged, boolean localLower,
                                          RegisteredClient rc, String channelId, String targetGbId,
                                          String queryType, ObjectNode queryBody) {
            if ("CATALOG".equals(queryType)) {
                return executeCatalogQuery(sceneId, deviceId, isPeerManaged, localLower, rc, targetGbId, queryBody);
            }
            String cmdType = switch (queryType) {
                case "DEVICE_INFO" -> "DeviceInfo";
                case "STATUS", "DEVICE_STATUS" -> "DeviceStatus";
                case "RECORDINGS" -> "RecordInfo";
                case "PRESETS" -> "PresetQuery";
                case "POSITION" -> "MobilePosition";
                // GB/T 28181-2022 A.2.4.13 / A.2.6.15.
                case "PTZ_STATUS" -> "PTZPosition";
                default -> null;
            };
            if (cmdType == null) {
                String msg = "当前本地 GB28181 上级暂不支持查询类型: " + queryType;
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
                    } else if (localLower) {
                        var grant = currentLowerGrant(deviceId, peerId, rc, channelId, targetGbId);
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
                } else if ("PTZPosition".equals(cmdType)) {
                    String panRaw = parsed.fields().get("Pan");
                    String tiltRaw = parsed.fields().get("Tilt");
                    String zoomRaw = parsed.fields().get("Zoom");
                    if (panRaw == null || tiltRaw == null || zoomRaw == null) {
                        return QueryOutcome.failed("UNCONFIRMED",
                                "设备未返回完整 PTZPosition 姿态",
                                true, "检查设备侧 PTZPosition Response 是否包含 Pan、Tilt、Zoom");
                    }
                    ObjectNode e = StrictJson.obj().put("name", deviceId).put("online", true);
                    e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                            .put("sceneId", sceneId).put(ownerField, deviceId));
                    ObjectNode pose = StrictJson.obj().put("moving", false).put("direction", "STOP").put("speed", 0.0);
                    pose.set("pose", StrictJson.obj().put("panDeg", Double.parseDouble(panRaw))
                            .put("tiltDeg", Double.parseDouble(tiltRaw)).put("zoom", Double.parseDouble(zoomRaw)));
                    e.set("pose", pose);
                    var fArr = e.putArray("fields");
                    fArr.add(StrictJson.obj().put("key", "panDeg").put("value", panRaw));
                    fArr.add(StrictJson.obj().put("key", "tiltDeg").put("value", tiltRaw));
                    fArr.add(StrictJson.obj().put("key", "zoom").put("value", zoomRaw));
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

        SubscriptionHandle subscribeGb(RegisteredClient rc, String targetGbId, String type, int leaseSeconds) {
            int expires = Math.max(10, Math.min(leaseSeconds, 3600));
            String cmdType = switch (type == null ? "CATALOG" : type) {
                case "ALARM" -> "Alarm";
                case "POSITION" -> "MobilePosition";
                default -> "Catalog";
            };
            String eventName = switch (cmdType) {
                case "Alarm" -> "Alarm";
                case "MobilePosition" -> "MobilePosition";
                default -> "Catalog";
            };
            String callId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
            String fromTag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            try {
                Response resp = sendSubscribe(rc, targetGbId, eventName, cmdType, expires, callId, fromTag, null);
                if (resp == null) {
                    return new SubscriptionHandle(null, null, "TIMEOUT", "SIP SUBSCRIBE 超时无应答");
                }
                if (resp.getStatusCode() >= 300) {
                    String code = resp.getStatusCode() == 403 ? "NOT_SHARED" : "PEER_REJECTED";
                    return new SubscriptionHandle(null, null, code, "目标拒绝 SIP SUBSCRIBE (" + resp.getStatusCode() + ")");
                }
                ExpiresHeader expHdr = (ExpiresHeader) resp.getHeader(ExpiresHeader.NAME);
                int accepted = expHdr != null && expHdr.getExpires() > 0 ? expHdr.getExpires() : expires;
                ToHeader toHdr = (ToHeader) resp.getHeader(ToHeader.NAME);
                String toTag = toHdr == null ? null : toHdr.getTag();
                String ref = "GBSUB-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
                synchronized (registrations) {
                    if (rtClosed.get() || !registrations.current(rc)) {
                        return new SubscriptionHandle(null, null, "EXPIRED", "目标注册租约已失效");
                    }
                    activeSubscriptions.put(ref, new GbSubDialog(ref, rc, targetGbId, eventName, cmdType, callId, fromTag, toTag));
                }
                return new SubscriptionHandle(ref, StrictJson.formatUtc(clock.instant().plusSeconds(accepted)), null, null);
            } catch (Exception ex) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "SIP SUBSCRIBE 发送失败");
            }
        }

        SubscriptionHandle renewGb(String ref, int leaseSeconds) {
            GbSubDialog sub = ref == null ? null : activeSubscriptions.get(ref);
            if (sub == null || rtClosed.get() || !registrations.current(sub.client())) {
                return new SubscriptionHandle(null, null, "EXPIRED", "国标订阅不存在或注册租约已失效");
            }
            int expires = Math.max(10, Math.min(leaseSeconds, 3600));
            try {
                Response resp = sendSubscribe(sub.client(), sub.targetGbId(), sub.eventName(), sub.cmdType(),
                        expires, sub.callId(), sub.fromTag(), sub.toTag());
                if (resp == null) return new SubscriptionHandle(null, null, "TIMEOUT", "SIP SUBSCRIBE 续订超时");
                if (resp.getStatusCode() >= 300) {
                    String code = resp.getStatusCode() == 403 ? "NOT_SHARED" : "PEER_REJECTED";
                    return new SubscriptionHandle(null, null, code, "目标拒绝续订 (" + resp.getStatusCode() + ")");
                }
                ExpiresHeader expHdr = (ExpiresHeader) resp.getHeader(ExpiresHeader.NAME);
                int accepted = expHdr != null && expHdr.getExpires() > 0 ? expHdr.getExpires() : expires;
                return new SubscriptionHandle(ref, StrictJson.formatUtc(clock.instant().plusSeconds(accepted)), null, null);
            } catch (Exception ex) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "SIP SUBSCRIBE 续订失败");
            }
        }

        boolean unsubscribeGb(String ref) {
            GbSubDialog sub = ref == null ? null : activeSubscriptions.remove(ref);
            if (sub == null) return true;
            if (rtClosed.get() || !registrations.current(sub.client())) return true;
            try {
                Response resp = sendSubscribe(sub.client(), sub.targetGbId(), sub.eventName(), sub.cmdType(),
                        0, sub.callId(), sub.fromTag(), sub.toTag());
                return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
            } catch (Exception ex) {
                return false;
            }
        }

        private Response sendSubscribe(RegisteredClient rc, String targetGbId, String eventName, String cmdType,
                                       int expires, String callId, String fromTag, String toTag) throws Exception {
            String xml = LoopbackSipSupport.manscdp("Query", cmdType,
                    String.valueOf(snSeq.incrementAndGet()), targetGbId, "");
            FromDevice from = FromDevice.getInstance(serverId, advertisedIp, sipPort, this.transport);
            from.setFromTag(fromTag);
            ToDevice to = ToDevice.getInstance(targetGbId, rc.host(), rc.port(), this.transport);
            Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml, callId);
            req.setMethod(Request.SUBSCRIBE);
            ((CSeqHeader) req.getHeader(CSeqHeader.NAME)).setMethod(Request.SUBSCRIBE);
            ((FromHeader) req.getHeader(FromHeader.NAME)).setTag(fromTag);
            if (toTag != null && !toTag.isBlank()) ((ToHeader) req.getHeader(ToHeader.NAME)).setTag(toTag);
            req.setHeader(SipRequestUtils.createExpiresHeader(expires));
            req.setHeader(SipRequestUtils.createHeader("Event", eventName));
            req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                    SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
            LoopbackSipSupport.applyTransport(req, this.transport);
            return sendAndAwait(req, rc, SIP_TIMEOUT_MS);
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
            activeSubscriptions.clear();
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
        volatile Launch launch;
        final String bindIp;
        final String advertisedIp;
        final String transport;
        final int sipPort;
        volatile ObjectNode activeConfig;
        final long generation;
        final DatagramSocket socket;

        private record PendingLower(InetSocketAddress source, String connectionId, String fromUser, String toUser,
                                    String fromTag, CompletableFuture<Response> reply) {}
        private record InviteTxScope(String bindingId, long generation, String callId, long cseq, String method, String branch) {}
        private record CachedInviteTx(Response response, String dialogKey, String fingerprint) {}
        private record TerminatedDialogKey(String bindingId, long generation, String callId, String fromTag, String toTag,
                                           String remoteHost, int remotePort) {}
        private record LowerSubscription(String key, String bindingId, String upperPeerId, long generation,
                                         String callId, String fromTag, String toTag, String eventType,
                                         String channelId, String targetGbId, long expiresAtMs) {}

        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqSeq = new AtomicLong(1);
        private final AtomicLong snSeq = new AtomicLong(2000);
        private final Object dialogLock = new Object();
        private final Map<LoopbackSipSupport.TxKey, PendingLower> pendingTx = new ConcurrentHashMap<>();
        private final Map<String, LowerBinding> bindings = new ConcurrentHashMap<>();
        private final Map<String, LowerMediaDialog> dialogs = new ConcurrentHashMap<>();
        private final Map<InviteTxScope, CachedInviteTx> inviteTxs = new LinkedHashMap<>();
        private final Set<InviteTxScope> cancelledTxs = new LinkedHashSet<>();
        private final Set<TerminatedDialogKey> terminatedDialogs = new LinkedHashSet<>();
        private final Map<String, LowerSubscription> subscriptions = new ConcurrentHashMap<>();
        private final Set<String> terminatedSubKeys = ConcurrentHashMap.newKeySet();
        private final Thread rxThread;

        private final class LowerBinding {
            final String bindingId;
            final String upperPeerId;
            final boolean external;
            final String host;
            final int port;
            final String serverId;
            final String realm;
            final String targetRef;
            final String credentialRef;
            final String identity;
            final String externalSecret;
            final long upperGeneration;
            final String transport;
            final SipTcpTransport.SipTcpClient tcpClient;
            volatile String activeConnectionId;
            volatile InetSocketAddress activeTcpLocalAddress;
            volatile String callId;
            volatile boolean registered;
            volatile boolean manualOff;
            volatile boolean heartbeatPaused;
            final AtomicLong heartbeatAcks = new AtomicLong();
            final AtomicLong heartbeatFailures = new AtomicLong();
            volatile ScheduledFuture<?> keepaliveTask;

            LowerBinding(String bindingId, String upperPeerId, boolean external, String host, int port,
                         String serverId, String realm, String targetRef, String credentialRef,
                         String identity, String externalSecret, long upperGeneration, String transport) {
                this.bindingId = bindingId;
                this.upperPeerId = upperPeerId;
                this.external = external;
                this.host = host;
                this.port = port;
                this.serverId = serverId;
                this.realm = realm;
                this.targetRef = targetRef;
                this.credentialRef = credentialRef;
                this.identity = identity;
                this.externalSecret = externalSecret;
                this.upperGeneration = upperGeneration;
                this.transport = LoopbackSipSupport.normalizeTransport(transport);
                this.callId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
                // Match the single-upper camera path: reuse the reserved endpoint so a
                // repeat registration cannot look like a change of channel ownership.
                int sourcePort = external && activeConfig.path("uppers").size() == 1 ? sipPort : 0;
                this.tcpClient = "TCP".equals(this.transport)
                        ? new SipTcpTransport.SipTcpClient(peerId + "-" + bindingId, bindIp, sourcePort, host, port,
                                LocalGbLowerRuntime.this.generation, registry, SipTcpTransport.DEFAULT_MAX_FRAME_BYTES,
                                SIP_TIMEOUT_MS,
                                (conn, frame) -> onTcpFrame(this, conn, frame),
                                conn -> onTcpDisconnect(this, conn))
                        : null;
            }

            boolean tcp() { return "TCP".equals(transport); }

            int localSipPort() {
                if (tcp()) {
                    InetSocketAddress addr = activeTcpLocalAddress;
                    return addr != null ? addr.getPort() : Math.max(1, sipPort);
                }
                return sipPort;
            }

            void cancelKeepalive() {
                ScheduledFuture<?> f = keepaliveTask;
                keepaliveTask = null;
                if (f != null) f.cancel(false);
            }

            void disconnectTcp() {
                InetSocketAddress prevAddr = activeTcpLocalAddress;
                activeConnectionId = null;
                activeTcpLocalAddress = null;
                if (prevAddr != null) {
                    registry.unregisterGbLowerTcpSource(peerId, upperPeerId, LocalGbLowerRuntime.this.generation, prevAddr);
                } else {
                    registry.unregisterGbLowerTcpSource(peerId, upperPeerId, LocalGbLowerRuntime.this.generation);
                }
                if (tcpClient != null) tcpClient.disconnectCurrent();
            }

            void closeTransport() {
                cancelKeepalive();
                InetSocketAddress prevAddr = activeTcpLocalAddress;
                activeConnectionId = null;
                activeTcpLocalAddress = null;
                if (prevAddr != null) {
                    registry.unregisterGbLowerTcpSource(peerId, upperPeerId, LocalGbLowerRuntime.this.generation, prevAddr);
                } else {
                    registry.unregisterGbLowerTcpSource(peerId, upperPeerId, LocalGbLowerRuntime.this.generation);
                }
                if (tcpClient != null) tcpClient.close();
            }
        }

        private final class LowerMediaDialog {
            final String dialogKey;
            final String bindingId;
            final String upperPeerId;
            final boolean external;
            final long lowerGeneration;
            final InviteTxScope inviteTxScope;
            final String callId;
            final String fromTag;
            final String toTag = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            final String sipRemoteHost;
            final int sipRemotePort;
            final String channelId;
            final String sharedCode;
            final String sourceDeviceId;
            final String sourceChannelId;
            final String mediaType;
            final String remoteHost;
            final int remoteRtpPort;
            final int payloadType;
            final long ssrc;
            final boolean audioOnly;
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

            LowerMediaDialog(String dialogKey, String bindingId, String upperPeerId, boolean external, long lowerGeneration,
                             InviteTxScope inviteTxScope, String callId, String fromTag,
                             String sipRemoteHost, int sipRemotePort, PeerConfiguration.LowerSharedChannel snapshot,
                             String mediaType, String remoteHost, int remoteRtpPort, int payloadType, long ssrc,
                             boolean audioOnly, boolean signalOnly, String streamProfile, DatagramSocket rtpSocket) {
                this.dialogKey = dialogKey;
                this.bindingId = bindingId;
                this.upperPeerId = upperPeerId;
                this.external = external;
                this.lowerGeneration = lowerGeneration;
                this.inviteTxScope = inviteTxScope;
                this.callId = callId;
                this.fromTag = fromTag;
                this.sipRemoteHost = sipRemoteHost;
                this.sipRemotePort = sipRemotePort;
                this.channelId = snapshot.channelId();
                this.sharedCode = snapshot.sharedCode();
                this.sourceDeviceId = snapshot.sourceDeviceId();
                this.sourceChannelId = snapshot.sourceChannelId();
                this.mediaType = mediaType;
                this.remoteHost = remoteHost;
                this.remoteRtpPort = remoteRtpPort;
                this.payloadType = payloadType;
                this.ssrc = ssrc;
                this.audioOnly = audioOnly;
                this.signalOnly = signalOnly;
                this.streamProfile = (streamProfile == null || streamProfile.isBlank()) ? "MAIN" : streamProfile;
                this.rtpSocket = rtpSocket;
            }

            boolean isAcknowledged() { return acknowledged.get(); }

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
                return new TerminatedDialogKey(bindingId, lowerGeneration, callId, fromTag, toTag,
                        sipRemoteHost, sipRemotePort);
            }

            long elapsedSendMs() {
                long started = sendStartNs.get();
                return started == 0L ? 0L : Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }

            void startSending() {
                if (stopped.get() || signalOnly || rtpSocket == null || sendTask != null) return;
                sendTask = scheduler.scheduleAtFixedRate(() -> {
                    if (rtClosed.get() || stopped.get() || paused || rtpSocket.isClosed()) return;
                    if (registry.isStreamLossActive(sourceDeviceId, sourceChannelId)) return;
                    try {
                        long seq = frameSeq.incrementAndGet();
                        List<byte[]> pkts;
                        if (audioOnly) {
                            byte[] pcma = SyntheticMediaCodec.encodePcmaTone(seq * 160L, 160);
                            pkts = SyntheticMediaCodec.packetizeRtp(pcma, SyntheticMediaCodec.PCMA_PAYLOAD_TYPE,
                                    (int) ssrc, rtpSeq.get(), (int) (seq * 160L), false);
                        } else {
                            byte[] h264 = SyntheticMediaCodec.buildH264AccessUnit(
                                    sourceDeviceId + ":" + sourceChannelId + ":" + streamProfile, seq, System.currentTimeMillis());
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
                                bridge.onInboundSenderProgress(new DeviceProtocolGateway.InboundSenderStats(
                                        peerId, dialogKey, lowerGeneration, pktsNow, sentBytes.get(), elapsedSendMs()));
                            }
                        }
                    } catch (IOException ignored) {
                        stop();
                    }
                }, 0, 40, TimeUnit.MILLISECONDS);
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

        LocalGbLowerRuntime(String peerId, String lowerGbId, String bindIp, String advertisedIp,
                            ObjectNode activeConfig, long generation, Launch launch) {
            this.launch = launch;
            this.peerId = peerId;
            this.lowerGbId = lowerGbId;
            this.bindIp = bindIp;
            this.advertisedIp = advertisedIp;
            this.transport = LoopbackSipSupport.normalizeTransport(activeConfig.at("/network/transport").asText("UDP"));
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            int requestedPort = activeConfig.path("network").path("sipPort").asInt(0);
            if ("UDP".equals(this.transport)) {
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
            } else {
                this.socket = null;
                this.sipPort = requestedPort;
                this.rxThread = null;
            }
        }

        LoopbackProtocolRegistry.PeerEndpoint endpoint() {
            return new LoopbackProtocolRegistry.PeerEndpoint(peerId, "GB_LOWER", bindIp, advertisedIp, sipPort, lowerGbId, "", generation, transport);
        }

        String identityForUpper(String upperPeerId) {
            JsonNode up = findConfiguredUpper(activeConfig, upperPeerId);
            return up == null ? lowerGbId : up.path("gbId").asText(lowerGbId);
        }

        List<PeerConfiguration.LowerSharedChannel> grantedChannels(String upperPeerId) {
            JsonNode cfg = this.activeConfig;
            JsonNode up = findConfiguredUpper(cfg, upperPeerId);
            return up == null ? List.of() : PeerConfiguration.resolveLowerSharedChannels(peerId, cfg, up);
        }

        PeerConfiguration.LowerSharedChannel resolveGrant(String upperPeerId, String channelId, String sharedCode) {
            List<PeerConfiguration.LowerSharedChannel> list = grantedChannels(upperPeerId);
            String identity = identityForUpper(upperPeerId);
            PeerConfiguration.LowerSharedChannel match = null;
            for (var sc : list) {
                boolean selected = channelId != null ? channelId.equals(sc.channelId()) : sc.sharedCode().equals(sharedCode);
                if (!selected) continue;
                if (sc.channelId().isBlank() || !sc.sharedCode().matches("[0-9]{20}")
                        || sc.sharedCode().equals(identity)
                        || (sharedCode != null && !sc.sharedCode().equals(sharedCode))) {
                    return null;
                }
                long same = list.stream().filter(o -> sc.channelId().equals(o.channelId())
                        || sc.sharedCode().equals(o.sharedCode())).count();
                if (same != 1 || match != null) return null;
                match = sc;
            }
            return match;
        }

        private static JsonNode findConfiguredUpper(JsonNode cfg, String upperPeerId) {
            if (cfg == null || upperPeerId == null) return null;
            for (JsonNode up : cfg.path("uppers")) {
                if (upperPeerId.equals(up.path("peerId").asText())) return up;
            }
            return null;
        }

        void updateConfig(ObjectNode nextConfig, long gen, Launch nextLaunch) {
            if (rtClosed.get() || this.generation != gen) return;
            ObjectNode prevConfig = this.activeConfig;
            Map<String, List<PeerConfiguration.LowerSharedChannel>> prevByUpper = new LinkedHashMap<>();
            for (JsonNode up : prevConfig.path("uppers")) {
                String uid = up.path("peerId").asText();
                prevByUpper.put(uid, PeerConfiguration.resolveLowerSharedChannels(peerId, prevConfig, up));
            }
            this.activeConfig = nextConfig.deepCopy();
            if (nextLaunch != null) this.launch = nextLaunch;

            Set<String> keepUppers = new HashSet<>();
            for (JsonNode up : nextConfig.path("uppers")) keepUppers.add(up.path("peerId").asText());

            for (LowerBinding lb : List.copyOf(bindings.values())) {
                JsonNode nextUp = findConfiguredUpper(nextConfig, lb.upperPeerId);
                if (!keepUppers.contains(lb.upperPeerId) || nextUp == null) {
                    unregisterUpper(lb.bindingId);
                    lb.closeTransport();
                    bindings.remove(lb.bindingId, lb);
                    continue;
                }
                String nextIdentity = nextUp.path("gbId").asText(lowerGbId);
                String nextCred = nextUp.path("credentialRef").asText(null);
                String nextTransport = LoopbackSipSupport.normalizeTransport(nextUp.path("transport").asText(this.transport));
                if (!lb.identity.equals(nextIdentity) || !Objects.equals(lb.credentialRef, nextCred)
                        || !lb.transport.equals(nextTransport)) {
                    unregisterUpper(lb.bindingId);
                    lb.closeTransport();
                    bindings.remove(lb.bindingId, lb);
                    continue;
                }
                List<PeerConfiguration.LowerSharedChannel> oldGrants = prevByUpper.getOrDefault(lb.upperPeerId, List.of());
                List<PeerConfiguration.LowerSharedChannel> newGrants = PeerConfiguration.resolveLowerSharedChannels(peerId, nextConfig, nextUp);
                for (var oldGrant : oldGrants) {
                    boolean retained = newGrants.stream().anyMatch(ng -> ng.equals(oldGrant));
                    if (!retained) {
                        stopDialogsForBindingChannel(lb.bindingId, oldGrant.channelId(), "REVOKED");
                        removeSubscriptionsForBindingChannel(lb.bindingId, oldGrant.channelId());
                    }
                }
            }
        }

        void revokeAuthority(AuthorityChange change) {
            if (change == null || rtClosed.get()) return;
            for (LowerBinding lb : List.copyOf(bindings.values())) {
                if (change.controller() != null && !change.controller().equals(lb.upperPeerId)) continue;
                if (change.channel() == null) {
                    stopDialogsForBinding(lb.bindingId, "REVOKED");
                    removeSubscriptionsForBinding(lb.bindingId);
                } else {
                    stopDialogsForBindingChannel(lb.bindingId, change.channel(), "REVOKED");
                    removeSubscriptionsForBindingChannel(lb.bindingId, change.channel());
                }
            }
        }

        DeviceProtocolGateway.RegistrationResult registerUpper(String bindingId, ObjectNode upper, long gen) {
            String upperPeerId = upper == null ? null : upper.path("peerId").asText(null);
            JsonNode configured = findConfiguredUpper(activeConfig, upperPeerId);
            if (configured == null || !configured.equals(upper) || rtClosed.get() || generation != gen) {
                return rejected("TARGET_DENIED", "下级未配置该上级或代次失效");
            }
            if (launch == null || launch.sceneId() == null || launch.sceneId().isBlank()) {
                return rejected("TARGET_DENIED", "下级缺少运行上下文");
            }
            String alias = configured.path("credentialRef").asText(null);
            String identity = configured.path("gbId").asText(lowerGbId);
            LowerBinding existing = bindings.get(bindingId);
            if (existing != null && !upperPeerId.equals(existing.upperPeerId)) {
                return rejected("TARGET_DENIED", "绑定与上级不符");
            }

            LowerBinding resolved;
            var up = upperRuntimes.get(upperPeerId);
            var localTarget = registry.peer(upperPeerId);
            if (up != null && localTarget != null && localTarget.sipPort() > 0 && "GB_UPPER".equals(localTarget.role())) {
                if (!up.inScene(launch.sceneId()) || !launch.runId().equals(up.launch.runId())) {
                    ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "本场景无运行中的本地上级")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级角色和运行状态");
                    return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
                }
                String bindTransport = LoopbackSipSupport.normalizeTransport(configured.path("transport").asText(this.transport));
                if (!this.transport.equals(bindTransport) || !this.transport.equals(localTarget.transport())) {
                    return rejected("UNSUPPORTED",
                            "下级传输 (" + this.transport + ") 与本地上级传输 (" + localTarget.transport() + ") 不匹配，不会静默降级");
                }
                String host = "0.0.0.0".equals(localTarget.bindIp()) ? localTarget.advertisedIp() : localTarget.bindIp();
                String realm = localTarget.serverId().length() >= 10 ? localTarget.serverId().substring(0, 10) : "";
                resolved = reuseOrCreateBinding(bindingId, upperPeerId, false, host, localTarget.sipPort(),
                        localTarget.serverId(), realm, null, alias, identity, null, localTarget.generation(), this.transport);
            } else {
                LoopbackProtocolRegistry.GbUpper extTarget;
                try {
                    extTarget = registry.resolveGbUpperInScene(launch.sceneId(), upperPeerId, alias);
                } catch (V2Exception denied) {
                    LowerBinding removed = bindings.remove(bindingId);
                    if (removed != null) removed.closeTransport();
                    return new DeviceProtocolGateway.RegistrationResult("REJECTED", "NONE", denied.toIssueNode());
                }
                if (extTarget == null || !extTarget.external()) {
                    ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "本场景无运行中的本地上级")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级角色和运行状态");
                    return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
                }
                String bindTransport = LoopbackSipSupport.normalizeTransport(configured.path("transport").asText(this.transport));
                if (!this.transport.equals(bindTransport) || !this.transport.equals(extTarget.transport())) {
                    return rejected("UNSUPPORTED",
                            "下级传输 (" + this.transport + ") 与外部上级传输 (" + extTarget.transport() + ") 不匹配，不会静默降级");
                }
                String host;
                int port;
                String serverId;
                String realm;
                String targetRef = extTarget.targetRef();
                if (targetRef != null) {
                    ObjectNode ep = registry.policy().endpoint(targetRef);
                    if (ep == null || !"GB_UPPER".equals(ep.path("role").asText())) {
                        return rejected("TARGET_DENIED", "外部上级目标别名不可用");
                    }
                    String[] hp = ep.path("address").asText().split(":", 2);
                    if (hp.length != 2 || !registry.policy().isHostAllowed(hp[0])) {
                        return rejected("TARGET_DENIED", "外部上级地址未获部署授权");
                    }
                    host = hp[0];
                    port = Integer.parseInt(hp[1]);
                    serverId = firstNonBlank(extTarget.gbId(),
                            registry.deploymentProps().getProperty("gb." + targetRef + ".serverId"),
                            "34020000002000000001");
                    realm = firstNonBlank(extTarget.realm(), serverId.substring(0, 10));
                } else if (extTarget.directHost() != null && extTarget.directPort() >= 1 && extTarget.directPort() <= 65535) {
                    if (!registry.policy().isHostAllowed(extTarget.directHost())) {
                        return rejected("TARGET_DENIED", "外部上级直连地址未获部署授权");
                    }
                    host = extTarget.directHost();
                    port = extTarget.directPort();
                    serverId = firstNonBlank(extTarget.gbId(), "34020000002000000001");
                    realm = firstNonBlank(extTarget.realm(), serverId.substring(0, 10));
                } else {
                    ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "外部上级缺少有效地址")
                            .put("phase", "SIGNAL").put("retryable", true).put("next", "检查外部上级配置");
                    return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
                }
                resolved = reuseOrCreateBinding(bindingId, upperPeerId, true, host, port, serverId, realm,
                        targetRef, alias, identity, extTarget.secret(), -1L, this.transport);
            }
            resolved.manualOff = false;
            bindings.put(bindingId, resolved);
            return doRegister(resolved, 3600);
        }

        private LowerBinding reuseOrCreateBinding(String bindingId, String upperPeerId, boolean external,
                                                  String host, int port, String serverId, String realm,
                                                  String targetRef, String alias, String identity,
                                                  String externalSecret, long upperGeneration, String bindTransport) {
            LowerBinding lb = bindings.get(bindingId);
            if (lb != null && lb.upperPeerId.equals(upperPeerId) && lb.external == external
                    && lb.host.equals(host) && lb.port == port && lb.serverId.equals(serverId)
                    && Objects.equals(lb.realm, realm) && Objects.equals(lb.targetRef, targetRef)
                    && Objects.equals(lb.credentialRef, alias) && lb.identity.equals(identity)
                    && Objects.equals(lb.externalSecret, externalSecret) && lb.upperGeneration == upperGeneration
                    && lb.transport.equals(bindTransport)) {
                return lb;
            }
            if (lb != null) {
                lb.closeTransport();
                stopDialogsForBinding(bindingId, "REBIND");
                removeSubscriptionsForBinding(bindingId);
            }
            return new LowerBinding(bindingId, upperPeerId, external, host, port, serverId, realm,
                    targetRef, alias, identity, externalSecret, upperGeneration, bindTransport);
        }

        DeviceProtocolGateway.RegistrationResult unregisterUpper(String bindingId) {
            LowerBinding lb = bindings.get(bindingId);
            if (lb == null) return null;
            lb.manualOff = true;
            lb.cancelKeepalive();
            stopDialogsForBinding(bindingId, "UNREGISTER");
            removeSubscriptionsForBinding(bindingId);
            DeviceProtocolGateway.RegistrationResult result = null;
            if (lb.registered && !rtClosed.get()) {
                result = doRegister(lb, 0);
            } else if (lb.tcp()) {
                lb.disconnectTcp();
            }
            lb.registered = false;
            return result;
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

        private boolean ensureTcpReadyForRegister(LowerBinding lb) throws IOException {
            SipTcpTransport.TcpConnection conn = lb.tcpClient.ensureConnected();
            boolean changed = !conn.connectionId().equals(lb.activeConnectionId);
            if (changed) {
                lb.activeConnectionId = conn.connectionId();
                lb.activeTcpLocalAddress = conn.localAddress();
                lb.callId = UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp;
                registry.registerGbLowerTcpSource(peerId, lb.upperPeerId, this.generation, conn.localAddress());
            }
            return changed;
        }

        private DeviceProtocolGateway.RegistrationResult doRegister(LowerBinding lb, int expires) {
            try {
                boolean reusedTcp = false;
                if (lb.tcp()) {
                    if (expires > 0) {
                        reusedTcp = !ensureTcpReadyForRegister(lb);
                    } else if (lb.tcpClient.currentConnection() == null) {
                        lb.registered = false;
                        lb.cancelKeepalive();
                        lb.disconnectTcp();
                        return new DeviceProtocolGateway.RegistrationResult("MANUAL_OFF", "NONE", null);
                    }
                }
                // Local upper uses the lower's own credential (never borrows registrar password);
                // external upper uses the resolved external upper credential.
                String password = lb.external
                        ? lb.externalSecret
                        : (lb.credentialRef == null ? launch.secret()
                        : registry.policy().requireCredential(lb.credentialRef, "GB28181", "LOCAL"));
                Request req = buildReg(lb, expires);
                Response resp;
                try {
                    resp = sendAndAwaitStrict(lb, req, null);
                } catch (IOException ioEx) {
                    if (lb.tcp() && expires > 0 && reusedTcp) {
                        ensureTcpReadyForRegister(lb);
                        req = buildReg(lb, expires);
                        resp = sendAndAwaitStrict(lb, req, null);
                    } else {
                        throw ioEx;
                    }
                }
                if (password != null && resp != null && (resp.getStatusCode() == Response.UNAUTHORIZED
                        || resp.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    Request authReq = buildReg(lb, expires);
                    Header auth = LoopbackSipSupport.buildDigestAuthorization(authReq, resp, lb.identity, password);
                    if (auth != null) {
                        authReq.addHeader(auth);
                        resp = sendAndAwait(lb, authReq);
                    }
                }
                if (resp == null) {
                    lb.registered = false;
                    if (expires == 0) {
                        lb.cancelKeepalive();
                        if (lb.tcp()) lb.disconnectTcp();
                    }
                    return new DeviceProtocolGateway.RegistrationResult(expires == 0 ? "MANUAL_OFF" : "RECONNECTING", "NONE",
                            StrictJson.obj().put("code", "TIMEOUT").put("message", "下级 REGISTER 超时")
                                    .put("phase", "SIGNAL").put("retryable", true).put("next", "检查上级监听"));
                }
                if (resp.getStatusCode() >= 200 && resp.getStatusCode() < 300) {
                    if (expires == 0) {
                        lb.registered = false;
                        lb.cancelKeepalive();
                        if (lb.tcp()) lb.disconnectTcp();
                        return new DeviceProtocolGateway.RegistrationResult("MANUAL_OFF", "NONE", null);
                    }
                    lb.registered = true;
                    lb.cancelKeepalive();
                    lb.keepaliveTask = scheduler.scheduleAtFixedRate(() -> keepalive(lb), 500, 3000, TimeUnit.MILLISECONDS);
                    return new DeviceProtocolGateway.RegistrationResult("REGISTERED", lb.heartbeatPaused ? "PAUSED" : "FRESH", null);
                }
                lb.registered = false;
                if (expires == 0 && lb.tcp()) lb.disconnectTcp();
                int status = resp.getStatusCode();
                return rejected(status == 401 || status == 403 || status == 407 ? "AUTH_FAILED" : "PEER_REJECTED",
                        "上级拒绝下级注册 (" + status + ")");
            } catch (V2Exception ex) {
                lb.registered = false;
                if (lb.tcp()) lb.disconnectTcp();
                return new DeviceProtocolGateway.RegistrationResult("REJECTED", "NONE", ex.toIssueNode());
            } catch (Exception ex) {
                lb.registered = false;
                if (lb.tcp()) lb.disconnectTcp();
                return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE",
                        StrictJson.obj().put("code", "UNREACHABLE").put("message", "下级注册通信失败")
                                .put("phase", "SIGNAL").put("retryable", true).put("next", "重试注册"));
            }
        }

        List<DeviceProtocolGateway.AlarmDeliveryEvidence> deliverAlarm(String lowerChannelId, ObjectNode alarm,
                                                                       List<ObjectNode> eligibleBindings) {
            if (rtClosed.get() || lowerChannelId == null || lowerChannelId.isBlank() || eligibleBindings == null) {
                return List.of();
            }
            List<DeviceProtocolGateway.AlarmDeliveryEvidence> results = new ArrayList<>();
            for (ObjectNode snap : eligibleBindings) {
                if (snap == null) continue;
                String bindingId = snap.path("bindingId").asText("");
                String upperPeerId = snap.path("peerId").asText("");
                String expectedGbId = snap.path("gbId").asText("");
                if (snap.path("generation").asLong(-1L) != this.generation) continue;
                LowerBinding lb = bindings.get(bindingId);
                if (lb == null || !lb.registered || lb.manualOff
                        || !lb.upperPeerId.equals(upperPeerId)
                        || !lb.identity.equals(expectedGbId)
                        || !isCurrentUpperSession(lb)) {
                    continue;
                }
                PeerConfiguration.LowerSharedChannel grant = resolveGrant(lb.upperPeerId, lowerChannelId, null);
                if (grant == null) continue;
                long startNs = System.nanoTime();
                String xml = buildLowerAlarmXml(String.valueOf(snSeq.incrementAndGet()), grant.sharedCode(), alarm);
                StringBuilder transcript = new StringBuilder(1024);
                AtomicReference<String> sentAt = new AtomicReference<>();
                try {
                    FromDevice from = FromDevice.getInstance(lb.identity, advertisedIp, lb.localSipPort(), lb.transport);
                    ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, lb.transport);
                    Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                            UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                    req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                            SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                    LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                    LoopbackSipSupport.applyTransport(req, lb.transport);
                    Response reply = sendAndAwaitStrict(lb, req, sentAt);
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                    appendTranscript(transcript, ">>> " + lb.host + ":" + lb.port, LoopbackSipSupport.redactSipMessage(req));
                    if (reply == null) {
                        appendTranscript(transcript, "<<< " + lb.host + ":" + lb.port, "(TIMEOUT: no SIP response)");
                        results.add(new DeviceProtocolGateway.AlarmDeliveryEvidence(
                                upperPeerId, bindingId, "GB28181", "UNCONFIRMED", null, elapsedMs,
                                capTranscript(transcript), sentAt.get()));
                    } else {
                        appendTranscript(transcript, "<<< " + lb.host + ":" + lb.port, LoopbackSipSupport.redactSipMessage(reply));
                        int code = reply.getStatusCode();
                        results.add(new DeviceProtocolGateway.AlarmDeliveryEvidence(
                                upperPeerId, bindingId, "GB28181", code >= 200 && code < 300 ? "CONFIRMED" : "FAILED",
                                code, elapsedMs, capTranscript(transcript), sentAt.get()));
                    }
                } catch (Exception ex) {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
                    results.add(new DeviceProtocolGateway.AlarmDeliveryEvidence(
                            upperPeerId, bindingId, "GB28181", "FAILED", null, elapsedMs,
                            capTranscript(transcript), sentAt.get()));
                }
            }
            return results;
        }

        private boolean isCurrentUpperSession(LowerBinding lb) {
            if (lb.external) return registry.policy().isHostAllowed(lb.host);
            if (lb.upperGeneration < 0) return false;
            var upper = registry.peer(lb.upperPeerId);
            var ctrl = registry.upperController(lb.upperPeerId);
            String expectedHost = upper == null ? null
                    : ("0.0.0.0".equals(upper.bindIp()) ? upper.advertisedIp() : upper.bindIp());
            return upper != null && upper.generation() == lb.upperGeneration
                    && this.transport.equals(upper.transport())
                    && Objects.equals(expectedHost, lb.host)
                    && upper.sipPort() == lb.port
                    && upper.serverId().equals(lb.serverId)
                    && ctrl != null && ctrl.isDeviceRegistered(lb.identity);
        }

        private Request buildReg(LowerBinding lb, int expires) throws Exception {
            int localPort = lb.localSipPort();
            FromDevice from = FromDevice.getInstance(lb.identity, advertisedIp, localPort, lb.transport);
            ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, lb.transport);
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, lb.callId);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(lb.identity, lb.host + ":" + lb.port));
            ContactHeader ch = LoopbackSipSupport.createContactHeader(lb.identity, advertisedIp + ":" + localPort, lb.transport);
            ch.setExpires(expires);
            req.setHeader(ch);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
            LoopbackSipSupport.applyTransport(req, lb.transport);
            return req;
        }

        private Integer keepalive(LowerBinding lb) {
            if (rtClosed.get() || lb.manualOff || !lb.registered || lb.heartbeatPaused) return null;
            Integer code = sendXml(lb, LoopbackSipSupport.manscdp("Notify", "Keepalive",
                    String.valueOf(snSeq.incrementAndGet()), lb.identity, LoopbackSipSupport.xmlTag("Status", "OK")));
            if (code != null && code / 100 == 2) lb.heartbeatAcks.incrementAndGet();
            else lb.heartbeatFailures.incrementAndGet();
            return code;
        }

        private Integer sendXml(LowerBinding lb, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(lb.identity, advertisedIp, lb.localSipPort(), lb.transport);
                ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, lb.transport);
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + advertisedIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                LoopbackSipSupport.applyTransport(req, lb.transport);
                var response = sendAndAwait(lb, req);
                return response == null ? null : response.getStatusCode();
            } catch (Exception ignored) { return null; }
        }

        private Response sendAndAwait(LowerBinding lb, Request req) {
            try {
                return sendAndAwaitStrict(lb, req, null);
            } catch (Exception ex) {
                return null;
            }
        }

        private Response sendAndAwaitStrict(LowerBinding lb, Request req, AtomicReference<String> sentAt) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            InetSocketAddress dest = new InetSocketAddress(InetAddress.getByName(lb.host), lb.port);
            SipTcpTransport.TcpConnection activeConn = null;
            String connId = null;
            if (lb.tcp()) {
                activeConn = lb.tcpClient == null ? null : lb.tcpClient.currentConnection();
                if (activeConn == null || !activeConn.connectionId().equals(lb.activeConnectionId)) {
                    throw new IOException("GB_LOWER TCP connection is not active");
                }
                connId = activeConn.connectionId();
            }
            CompletableFuture<Response> fut = new CompletableFuture<>();
            var pending = new PendingLower(dest, connId, LoopbackSipSupport.fromUser(req), LoopbackSipSupport.toUser(req),
                    fromTag(req), fut);
            if (pendingTx.putIfAbsent(key, pending) != null) return null;
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(req);
                if (lb.tcp()) {
                    activeConn.send(bytes);
                } else {
                    if (socket == null || socket.isClosed()) throw new IOException("GB_LOWER UDP socket closed");
                    socket.send(new DatagramPacket(bytes, bytes.length, dest));
                }
                if (sentAt != null) sentAt.set(StrictJson.nowUtc());
                try {
                    return fut.get(SIP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException | InterruptedException ex) {
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    return null;
                }
            } finally {
                pendingTx.remove(key, pending);
            }
        }

        private void sendReply(Response resp, InetSocketAddress dest, SipTcpTransport.TcpConnection tcpConn) {
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(resp);
                if (tcpConn != null) {
                    tcpConn.send(bytes);
                } else if (socket != null && !socket.isClosed()) {
                    socket.send(new DatagramPacket(bytes, bytes.length, dest));
                }
            } catch (IOException ignored) {}
        }

        private void onTcpFrame(LowerBinding lb, SipTcpTransport.TcpConnection conn, byte[] raw) {
            if (rtClosed.get() || conn == null || !conn.connectionId().equals(lb.activeConnectionId)) return;
            try {
                SIPMessage msg = LoopbackSipSupport.parseSip(raw, raw.length);
                InetSocketAddress src = conn.remoteAddress();
                if (msg instanceof Response resp) {
                    if (resp.getStatusCode() >= 200) {
                        var key = LoopbackSipSupport.TxKey.of(resp);
                        var pending = pendingTx.get(key);
                        ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                        if (pending != null && via != null && "TCP".equalsIgnoreCase(via.getTransport())
                                && Objects.equals(pending.connectionId(), conn.connectionId())
                                && src.equals(pending.source())
                                && Objects.equals(pending.fromUser(), LoopbackSipSupport.fromUser(resp))
                                && Objects.equals(pending.toUser(), LoopbackSipSupport.toUser(resp))
                                && Objects.equals(pending.fromTag(), fromTag(resp))
                                && pendingTx.remove(key, pending)) {
                            pending.reply().complete(resp);
                        }
                    }
                } else if (msg instanceof Request req) {
                    handleInbound(req, src, conn);
                }
            } catch (Exception ignored) {}
        }

        private void onTcpDisconnect(LowerBinding lb, SipTcpTransport.TcpConnection conn) {
            if (conn == null || !conn.connectionId().equals(lb.activeConnectionId)) return;
            lb.registered = false;
            lb.cancelKeepalive();
            lb.activeConnectionId = null;
            lb.activeTcpLocalAddress = null;
            registry.unregisterGbLowerTcpSource(peerId, lb.upperPeerId, this.generation, conn.localAddress());
            stopDialogsForBinding(lb.bindingId, "TCP_DISCONNECTED");
            removeSubscriptionsForBinding(lb.bindingId);
            String closedConnId = conn.connectionId();
            pendingTx.forEach((k, p) -> {
                if (Objects.equals(closedConnId, p.connectionId()) && pendingTx.remove(k, p)) {
                    p.reply().complete(null);
                }
            });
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
                                var key = LoopbackSipSupport.TxKey.of(resp);
                                var pending = pendingTx.get(key);
                                ViaHeader via = (ViaHeader) resp.getHeader(ViaHeader.NAME);
                                if (pending != null && pending.connectionId() == null
                                        && via != null && "UDP".equalsIgnoreCase(via.getTransport())
                                        && src.equals(pending.source())
                                        && Objects.equals(pending.fromUser(), LoopbackSipSupport.fromUser(resp))
                                        && Objects.equals(pending.toUser(), LoopbackSipSupport.toUser(resp))
                                        && Objects.equals(pending.fromTag(), fromTag(resp))
                                        && pendingTx.remove(key, pending)) {
                                    pending.reply().complete(resp);
                                }
                            }
                        } else if (msg instanceof Request req) {
                            handleInbound(req, src, null);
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

        /** Strict binding match by registered state, matching Via transport, From/serverId, authorized source ip:port, and valid generation. */
        private LowerBinding matchInboundBinding(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) {
            if (rtClosed.get() || req == null || src == null || src.getAddress() == null) return null;
            ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
            if (via == null || !this.transport.equalsIgnoreCase(via.getTransport())) return null;
            if (("TCP".equals(this.transport)) != (tcpConn != null)) return null;
            String fromUser = LoopbackSipSupport.fromUser(req);
            if (fromUser == null || fromUser.isBlank()) return null;
            String srcIp = src.getAddress().getHostAddress();
            int srcPort = src.getPort();
            LowerBinding match = null;
            for (LowerBinding lb : bindings.values()) {
                if (!lb.registered || lb.manualOff) continue;
                if (tcpConn != null && (!lb.tcp() || !tcpConn.connectionId().equals(lb.activeConnectionId))) continue;
                if (tcpConn == null && lb.tcp()) continue;
                if (!lb.serverId.equals(fromUser)) continue;
                if (!lb.host.equals(srcIp) || lb.port != srcPort) continue;
                if (match != null) return null;
                match = lb;
            }
            if (match == null || !isCurrentUpperSession(match)) return null;
            return match;
        }

        private void handleInbound(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            switch (req.getMethod()) {
                case Request.MESSAGE -> handleInboundMessage(req, src, tcpConn);
                case Request.SUBSCRIBE -> handleInboundSubscribe(req, src, tcpConn);
                case Request.INVITE -> handleInboundInvite(req, src, tcpConn);
                case Request.ACK -> handleInboundAck(req, src, tcpConn);
                case Request.BYE -> handleInboundBye(req, src, tcpConn);
                case Request.CANCEL -> handleInboundCancel(req, src, tcpConn);
                case Request.INFO -> handleInboundInfo(req, src, tcpConn);
                default -> sendReply(SipRequestUtils.createResponse(501, req), src, tcpConn);
            }
        }

        private void handleInboundMessage(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null || req.getRawContent() == null) {
                sendReply(SipRequestUtils.createResponse(lb == null ? 403 : 400, req), src, tcpConn);
                return;
            }
            LoopbackSipSupport.ParsedXml xml;
            try {
                xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
            } catch (Exception malformed) {
                sendReply(SipRequestUtils.createResponse(400, req), src, tcpConn);
                return;
            }
            String target = xml.deviceId();
            if (target == null || target.isBlank()
                    || !target.equals(LoopbackSipSupport.requestUser(req))
                    || !target.equals(LoopbackSipSupport.toUser(req))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }
            boolean query = "Query".equals(xml.root());
            boolean control = "Control".equals(xml.root()) && "DeviceControl".equals(xml.cmdType());
            if (!query && !control) {
                sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
                return;
            }

            var bridge = registry.stateBridge();
            boolean ptz = control && xml.fields().containsKey("PTZCmd");
            boolean channelQuery = query && ("RecordInfo".equals(xml.cmdType()) || "PresetQuery".equals(xml.cmdType())
                    || "PTZPosition".equals(xml.cmdType()));
            PeerConfiguration.LowerSharedChannel mapping = null;
            if (channelQuery || ptz) {
                mapping = resolveGrant(lb.upperPeerId, null, target);
                if (mapping == null) {
                    sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                    return;
                }
                if (bridge != null && bridge.deviceView(mapping.sourceDeviceId()) == null) {
                    sendReply(SipRequestUtils.createResponse(404, req), src, tcpConn);
                    return;
                }
            } else if (!lb.identity.equals(target)) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }

            String redactedReq = LoopbackSipSupport.redactSipMessage(req);
            if (query) {
                if (bridge != null) {
                    bridge.onInboundMessage(new DeviceProtocolGateway.InboundMessageEvent(
                            peerId, lb.bindingId, lb.upperPeerId, this.generation, lb.external,
                            xml.root(), xml.cmdType(), xml.sn(), target,
                            mapping == null ? null : mapping.channelId(), 200,
                            src.getAddress().getHostAddress(), src.getPort(), redactedReq));
                }
                sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
                PeerConfiguration.LowerSharedChannel snap = mapping;
                String respXml = buildQueryResponseXml(xml, lb, bridge, snap);
                scheduler.execute(() -> sendXml(lb, respXml));
                return;
            }

            if (ptz && !xml.fields().containsKey("TeleBoot")) {
                if (bridge == null || mapping == null) {
                    sendReply(SipRequestUtils.createResponse(503, req), src, tcpConn);
                    return;
                }
                ObjectNode command;
                try {
                    command = LoopbackSipSupport.decodeGbPtzHex(xml.fields().get("PTZCmd"));
                } catch (IllegalArgumentException invalid) {
                    sendReply(SipRequestUtils.createResponse(400, req), src, tcpConn);
                    return;
                }
                ObjectNode srcView = bridge.deviceView(mapping.sourceDeviceId());
                if (!sourceChannelSupportsPtz(srcView, mapping.sourceChannelId())) {
                    sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                    return;
                }
                bridge.applyProtocolPtz(mapping.sourceDeviceId(), mapping.sourceChannelId(), command);
                bridge.onInboundMessage(new DeviceProtocolGateway.InboundMessageEvent(
                        peerId, lb.bindingId, lb.upperPeerId, this.generation, lb.external,
                        xml.root(), xml.cmdType(), xml.sn(), target, mapping.channelId(), 200,
                        src.getAddress().getHostAddress(), src.getPort(), redactedReq));
                sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
                String ackXml = LoopbackSipSupport.manscdp("Response", "DeviceControl", xml.sn(), target,
                        LoopbackSipSupport.xmlTag("Result", "OK"));
                scheduler.execute(() -> sendXml(lb, ackXml));
                return;
            }
            sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
        }

        private String buildQueryResponseXml(LoopbackSipSupport.ParsedXml xml, LowerBinding lb,
                                             DeviceProtocolGateway.DeviceStateBridge bridge,
                                             PeerConfiguration.LowerSharedChannel mapping) {
            String sn = xml.sn();
            String targetId = xml.deviceId();
            return switch (xml.cmdType()) {
                case "Catalog" -> {
                    List<PeerConfiguration.LowerSharedChannel> granted = grantedChannels(lb.upperPeerId);
                    StringBuilder items = new StringBuilder();
                    for (var ch : granted) {
                        boolean online = sourceChannelOnline(bridge, ch.sourceDeviceId(), ch.sourceChannelId());
                        items.append("<Item>")
                                .append(LoopbackSipSupport.xmlTag("DeviceID", ch.sharedCode()))
                                .append(LoopbackSipSupport.xmlTag("Name", ch.channelId()))
                                .append(LoopbackSipSupport.xmlTag("Manufacturer", "DeviceSimulator"))
                                .append(LoopbackSipSupport.xmlTag("Model", "GB_LOWER"))
                                .append(LoopbackSipSupport.xmlTag("Owner", "V2"))
                                .append(LoopbackSipSupport.xmlTag("Status", online ? "ON" : "OFF"))
                                .append("</Item>");
                    }
                    yield LoopbackSipSupport.manscdp("Response", "Catalog", sn, targetId,
                            LoopbackSipSupport.xmlTag("SumNum", granted.size())
                                    + "<DeviceList Num=\"" + granted.size() + "\">" + items + "</DeviceList>");
                }
                case "DeviceInfo" -> {
                    int channelCount = grantedChannels(lb.upperPeerId).size();
                    yield LoopbackSipSupport.manscdp("Response", "DeviceInfo", sn, targetId,
                            LoopbackSipSupport.xmlTag("Result", "OK")
                                    + LoopbackSipSupport.xmlTag("DeviceName", activeConfig.path("name").asText(peerId))
                                    + LoopbackSipSupport.xmlTag("Manufacturer", "DeviceSimulator")
                                    + LoopbackSipSupport.xmlTag("Model", "GB_LOWER")
                                    + LoopbackSipSupport.xmlTag("Firmware", "2.0.0")
                                    + LoopbackSipSupport.xmlTag("Channel", channelCount));
                }
                case "DeviceStatus" -> LoopbackSipSupport.manscdp("Response", "DeviceStatus", sn, targetId,
                        LoopbackSipSupport.xmlTag("Result", "OK")
                                + LoopbackSipSupport.xmlTag("Online", "ONLINE")
                                + LoopbackSipSupport.xmlTag("Status", "OK")
                                + LoopbackSipSupport.xmlTag("DeviceTime", Instant.now().toString()));
                case "RecordInfo" -> {
                    String start = xml.fields().getOrDefault("StartTime", Instant.now().minusSeconds(3600).toString());
                    String end = xml.fields().getOrDefault("EndTime", Instant.now().toString());
                    List<ObjectNode> segs = (bridge == null || mapping == null) ? List.of()
                            : bridge.archiveSegments(mapping.sourceDeviceId(), mapping.sourceChannelId(), start, end);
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
                case "PresetQuery" -> {
                    ObjectNode srcView = (bridge == null || mapping == null) ? null : bridge.deviceView(mapping.sourceDeviceId());
                    StringBuilder items = new StringBuilder();
                    int count = 0;
                    if (srcView != null && mapping != null) {
                        for (JsonNode ch : srcView.path("status").path("channels")) {
                            if (!mapping.sourceChannelId().equals(ch.path("channelId").asText())) continue;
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
                case "MobilePosition" -> LoopbackSipSupport.manscdp("Response", "MobilePosition", sn, targetId,
                        LoopbackSipSupport.xmlTag("Result", "ERROR"));
                case "PTZPosition" -> {
                    ObjectNode srcView = (bridge == null || mapping == null) ? null : bridge.deviceView(mapping.sourceDeviceId());
                    JsonNode pose = null;
                    if (srcView != null && mapping != null) {
                        for (JsonNode ch : srcView.path("status").path("channels")) {
                            if (mapping.sourceChannelId().equals(ch.path("channelId").asText())) {
                                pose = ch.path("ptz").path("pose");
                                break;
                            }
                        }
                    }
                    yield LoopbackSipSupport.manscdp("Response", "PTZPosition", sn, targetId,
                            LoopbackSipSupport.xmlTag("Pan", pose == null ? 180.0 : pose.path("panDeg").asDouble(180.0))
                                    + LoopbackSipSupport.xmlTag("Tilt", pose == null ? 0.0 : pose.path("tiltDeg").asDouble(0.0))
                                    + LoopbackSipSupport.xmlTag("Zoom", pose == null ? 1.0 : pose.path("zoom").asDouble(1.0)));
                }
                default -> LoopbackSipSupport.manscdp("Response", xml.cmdType(), sn, targetId,
                        LoopbackSipSupport.xmlTag("Result", "OK"));
            };
        }

        private static boolean sourceChannelOnline(DeviceProtocolGateway.DeviceStateBridge bridge,
                                                   String sourceDeviceId, String sourceChannelId) {
            if (bridge == null) return true;
            ObjectNode view = bridge.deviceView(sourceDeviceId);
            if (view == null) return false;
            if (!"ON".equals(view.at("/status/power").asText("ON"))) return false;
            for (JsonNode ch : view.at("/status/channels")) {
                if (sourceChannelId.equals(ch.path("channelId").asText())) {
                    return ch.path("online").asBoolean(true);
                }
            }
            return false;
        }

        private static boolean sourceChannelSupportsPtz(ObjectNode srcView, String sourceChannelId) {
            if (srcView == null) return false;
            for (JsonNode ch : srcView.at("/status/channels")) {
                if (sourceChannelId.equals(ch.path("channelId").asText())) {
                    return ch.has("ptz");
                }
            }
            return false;
        }

        private void handleInboundSubscribe(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            String target = LoopbackSipSupport.requestUser(req);
            if (lb == null || target == null || !target.equals(LoopbackSipSupport.toUser(req))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }
            ExpiresHeader expHdr = (ExpiresHeader) req.getHeader(ExpiresHeader.NAME);
            int expires = expHdr == null ? 300 : Math.max(0, expHdr.getExpires());
            Header evHdr = req.getHeader("Event");
            String eventType = evHdr == null ? "Catalog" : evHdr.toString().replaceFirst("(?i)^Event\\s*:\\s*", "").strip();
            String callId = LoopbackSipSupport.callId(req);
            String subKey = lb.bindingId + ":" + this.generation + ":" + callId;

            if (expires == 0) {
                LowerSubscription removed = subscriptions.remove(subKey);
                if (removed == null && !terminatedSubKeys.remove(subKey)) {
                    boolean authorized = lb.identity.equals(target) || resolveGrant(lb.upperPeerId, null, target) != null;
                    if (!authorized) {
                        sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                        return;
                    }
                }
                Response ok = SipRequestUtils.createResponse(200, req);
                ok.setHeader(SipRequestUtils.createExpiresHeader(0));
                if (removed != null && removed.toTag() != null) {
                    ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(removed.toTag());
                }
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    bridge.onInboundSubscribe(new DeviceProtocolGateway.InboundSubscribeEvent(
                            peerId, lb.bindingId, lb.upperPeerId, this.generation, lb.external,
                            callId, eventType, 0, 200,
                            src.getAddress().getHostAddress(), src.getPort(), LoopbackSipSupport.redactSipMessage(req)));
                }
                sendReply(ok, src, tcpConn);
                return;
            }

            String channelId = null;
            if (!lb.identity.equals(target)) {
                PeerConfiguration.LowerSharedChannel grant = resolveGrant(lb.upperPeerId, null, target);
                if (grant == null) {
                    sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                    return;
                }
                channelId = grant.channelId();
            }
            LowerSubscription existing = subscriptions.get(subKey);
            String toTag = existing != null && existing.toTag() != null
                    ? existing.toTag()
                    : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            LowerSubscription sub = new LowerSubscription(subKey, lb.bindingId, lb.upperPeerId, this.generation,
                    callId, fromTag(req), toTag, eventType, channelId, target, clock.millis() + expires * 1000L);
            subscriptions.put(subKey, sub);
            Response ok = SipRequestUtils.createResponse(200, req);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(toTag);
            ok.setHeader(SipRequestUtils.createExpiresHeader(expires));
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundSubscribe(new DeviceProtocolGateway.InboundSubscribeEvent(
                        peerId, lb.bindingId, lb.upperPeerId, this.generation, lb.external,
                        callId, eventType, expires, 200,
                        src.getAddress().getHostAddress(), src.getPort(), LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(ok, src, tcpConn);
        }

        private void removeSubscriptionsForBinding(String bindingId) {
            subscriptions.values().removeIf(s -> {
                if (bindingId.equals(s.bindingId())) {
                    terminatedSubKeys.add(s.key());
                    return true;
                }
                return false;
            });
        }

        private void removeSubscriptionsForBindingChannel(String bindingId, String channelId) {
            subscriptions.values().removeIf(s -> {
                if (bindingId.equals(s.bindingId()) && channelId.equals(s.channelId())) {
                    terminatedSubKeys.add(s.key());
                    return true;
                }
                return false;
            });
        }

        private void handleInboundInvite(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            var bridge = registry.stateBridge();
            ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
            CSeqHeader cs = (CSeqHeader) req.getHeader(CSeqHeader.NAME);
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            String fromUser = LoopbackSipSupport.fromUser(req);
            String targetGb = LoopbackSipSupport.requestUser(req);
            if (via == null || via.getBranch() == null || via.getBranch().isBlank()
                    || !this.transport.equalsIgnoreCase(via.getTransport())
                    || cs == null || !Request.INVITE.equals(cs.getMethod())
                    || callId.isBlank() || fromTag == null || fromTag.isBlank()) {
                sendReply(SipRequestUtils.createResponse(400, req), src, tcpConn);
                return;
            }
            if (toTag != null && !toTag.isBlank()) {
                sendReply(SipRequestUtils.createResponse(488, req), src, tcpConn);
                return;
            }
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null || targetGb == null || !targetGb.equals(LoopbackSipSupport.toUser(req))) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }

            String sdpText = req.getRawContent() == null ? "" : new String(req.getRawContent(), StandardCharsets.US_ASCII);
            String reqFingerprint = StrictJson.sha256Hex(String.join("|",
                    lb.bindingId, Long.toString(this.generation), fromUser, targetGb, fromTag, sdpText));
            InviteTxScope txScope = new InviteTxScope(lb.bindingId, this.generation, callId,
                    cs.getSeqNumber(), cs.getMethod(), via.getBranch());

            synchronized (dialogLock) {
                CachedInviteTx cached = inviteTxs.get(txScope);
                if (cached != null) {
                    sendReply(cached.fingerprint().equals(reqFingerprint)
                            ? cached.response()
                            : SipRequestUtils.createResponse(403, req), src, tcpConn);
                    return;
                }
                if (cancelledTxs.contains(txScope)) {
                    sendReply(SipRequestUtils.createResponse(487, req), src, tcpConn);
                    return;
                }
                for (LowerMediaDialog existing : dialogs.values()) {
                    if (existing.bindingId.equals(lb.bindingId) && existing.lowerGeneration == this.generation
                            && existing.callId.equals(callId) && Objects.equals(existing.fromTag, fromTag)) {
                        sendReply(SipRequestUtils.createResponse(491, req), src, tcpConn);
                        return;
                    }
                }
            }

            PeerConfiguration.LowerSharedChannel mapping = resolveGrant(lb.upperPeerId, null, targetGb);
            if (mapping == null) {
                int code = isKnownLowerCode(targetGb, lb.identity) ? 403 : 404;
                sendReply(SipRequestUtils.createResponse(code, req), src, tcpConn);
                return;
            }
            if (bridge != null && bridge.deviceView(mapping.sourceDeviceId()) == null) {
                sendReply(SipRequestUtils.createResponse(404, req), src, tcpConn);
                return;
            }

            if (sdpText.isBlank() || !sdpText.contains("c=IN IP4 ")) {
                sendReply(SipRequestUtils.createResponse(488, req), src, tcpConn);
                return;
            }
            LoopbackSipSupport.SimpleSdp offer;
            try {
                offer = LoopbackSipSupport.parseSimpleSdp(sdpText);
            } catch (IllegalArgumentException badSdp) {
                sendReply(SipRequestUtils.createResponse(400, req), src, tcpConn);
                return;
            }
            if (!"UDP".equalsIgnoreCase(offer.transport()) || offer.port() < 0 || offer.port() > 65535
                    || !registry.policy().isHostAllowed(offer.host())) {
                sendReply(SipRequestUtils.createResponse(488, req), src, tcpConn);
                return;
            }

            boolean signalOnly = offer.port() == 0;
            boolean audio = "audio".equalsIgnoreCase(offer.mediaType())
                    || "Talk".equalsIgnoreCase(offer.sessionName())
                    || "Broadcast".equalsIgnoreCase(offer.sessionName());
            String mediaType = mediaTypeFromSessionName(offer.sessionName(), audio);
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
                    sendReply(SipRequestUtils.createResponse(488, req), src, tcpConn);
                    return;
                }
            }
            String streamProfile = audio ? null : ((offer.bandwidthKbps() > 0 && offer.bandwidthKbps() <= 768) ? "SUB" : "MAIN");
            String dialogKey = "LDLG-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            LowerMediaDialog dlg = new LowerMediaDialog(dialogKey, lb.bindingId, lb.upperPeerId, lb.external,
                    this.generation, txScope, callId, fromTag, src.getAddress().getHostAddress(), src.getPort(),
                    mapping, mediaType, offer.host(), offer.port(), offer.payloadType(), offer.ssrc(),
                    audio, signalOnly, streamProfile, rtpSock);

            String answerSdp = "v=0\r\n"
                    + "o=" + targetGb + " 0 0 IN IP4 " + answerIp + "\r\n"
                    + "s=" + offer.sessionName() + "\r\n"
                    + "c=IN IP4 " + answerIp + "\r\n"
                    + "b=AS:" + ("SUB".equals(streamProfile) ? 512 : 1500) + "\r\n"
                    + "t=0 0\r\n"
                    + "m=" + (audio ? "audio " : "video ") + localRtpPort + " RTP/AVP " + offer.payloadType() + "\r\n"
                    + "a=" + (audio ? "sendrecv" : "sendonly") + "\r\n"
                    + "a=rtpmap:" + offer.payloadType() + (audio ? " PCMA/8000" : " PS/90000") + "\r\n"
                    + "y=" + String.format("%010d", offer.ssrc()) + "\r\n";

            Response ok = SipRequestUtils.createResponse(200, req);
            ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(dlg.toTag);
            ok.setHeader(LoopbackSipSupport.createContactHeader(targetGb, advertisedIp + ":" + lb.localSipPort(), lb.transport));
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

            if (bridge != null) {
                bridge.onInboundInvite(new DeviceProtocolGateway.InboundInviteEvent(
                        peerId, lb.bindingId, lb.upperPeerId, this.generation, lb.external,
                        dialogKey, callId, fromTag, dlg.toTag, mapping.channelId(), targetGb, mediaType, streamProfile,
                        "UDP", signalOnly, offer.ssrc(), src.getAddress().getHostAddress(), src.getPort(),
                        offer.host(), offer.port(), false, LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(ok, src, tcpConn);
        }

        private void onAckTimeout(LowerMediaDialog dlg) {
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
                bridge.onInboundCancel(new DeviceProtocolGateway.InboundCancelEvent(
                        peerId, dlg.bindingId, dlg.upperPeerId, dlg.lowerGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, "ACK_TIMEOUT", null));
            }
        }

        private void handleInboundAck(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null) return;
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            LowerMediaDialog dlg;
            synchronized (dialogLock) {
                dlg = findDialogLocked(lb.bindingId, this.generation, callId, fromTag, toTag, src);
            }
            if (dlg == null) return;
            if (!dlg.markAcknowledged()) return;
            var currentGrant = resolveGrant(lb.upperPeerId, dlg.channelId, dlg.sharedCode);
            var bridge = registry.stateBridge();
            if (currentGrant == null) {
                synchronized (dialogLock) {
                    dialogs.remove(dlg.dialogKey, dlg);
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                }
                dlg.stop();
                if (bridge != null) {
                    bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                            peerId, dlg.bindingId, dlg.upperPeerId, dlg.lowerGeneration, dlg.external,
                            dlg.dialogKey, dlg.callId, false, "REVOKED",
                            dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(), null));
                }
                return;
            }
            if (bridge != null) {
                bridge.onInboundAck(new DeviceProtocolGateway.InboundAckEvent(
                        peerId, dlg.bindingId, dlg.upperPeerId, dlg.lowerGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, dlg.fromTag, dlg.toTag, dlg.channelId,
                        LoopbackSipSupport.redactSipMessage(req)));
            }
            dlg.startSending();
        }

        private void handleInboundBye(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            LowerMediaDialog dlg;
            boolean alreadyTerminated = false;
            synchronized (dialogLock) {
                dlg = findDialogLocked(lb.bindingId, this.generation, callId, fromTag, toTag, src);
                if (dlg != null) {
                    dialogs.remove(dlg.dialogKey, dlg);
                    inviteTxs.remove(dlg.inviteTxScope);
                    rememberTerminated(dlg.terminatedKey());
                } else {
                    alreadyTerminated = terminatedDialogs.contains(new TerminatedDialogKey(
                            lb.bindingId, this.generation, callId, fromTag, toTag,
                            src.getAddress().getHostAddress(), src.getPort()));
                }
            }
            if (dlg == null) {
                sendReply(SipRequestUtils.createResponse(alreadyTerminated ? 200 : 481, req), src, tcpConn);
                return;
            }
            dlg.stop();
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                        peerId, dlg.bindingId, dlg.upperPeerId, dlg.lowerGeneration, dlg.external,
                        dlg.dialogKey, dlg.callId, true, "BYE",
                        dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(),
                        LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
        }

        private void handleInboundCancel(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }
            ViaHeader via = (ViaHeader) req.getHeader(ViaHeader.NAME);
            CSeqHeader cs = (CSeqHeader) req.getHeader(CSeqHeader.NAME);
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String branch = via == null ? "" : via.getBranch();
            long cseqNum = cs == null ? -1L : cs.getSeqNumber();

            LowerMediaDialog toCancel = null;
            boolean alreadyConfirmed = false;
            boolean alreadyCancelled = false;
            synchronized (dialogLock) {
                InviteTxScope txScope = new InviteTxScope(lb.bindingId, this.generation, callId, cseqNum, Request.INVITE, branch);
                if (cancelledTxs.contains(txScope)) {
                    alreadyCancelled = true;
                } else {
                    for (LowerMediaDialog candidate : dialogs.values()) {
                        if (!candidate.bindingId.equals(lb.bindingId) || candidate.lowerGeneration != this.generation
                                || !candidate.callId.equals(callId) || !Objects.equals(candidate.fromTag, fromTag)
                                || !candidate.sipRemoteHost.equals(src.getAddress().getHostAddress())
                                || candidate.sipRemotePort != src.getPort()) continue;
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
                sendReply(SipRequestUtils.createResponse(481, req), src, tcpConn);
                return;
            }
            if (alreadyCancelled) {
                sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
                return;
            }
            if (toCancel == null) {
                sendReply(SipRequestUtils.createResponse(481, req), src, tcpConn);
                return;
            }
            toCancel.stop();
            var bridge = registry.stateBridge();
            if (bridge != null) {
                bridge.onInboundCancel(new DeviceProtocolGateway.InboundCancelEvent(
                        peerId, toCancel.bindingId, toCancel.upperPeerId, toCancel.lowerGeneration, toCancel.external,
                        toCancel.dialogKey, toCancel.callId, "CANCEL", LoopbackSipSupport.redactSipMessage(req)));
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
        }

        private void handleInboundInfo(Request req, InetSocketAddress src, SipTcpTransport.TcpConnection tcpConn) throws Exception {
            LowerBinding lb = matchInboundBinding(req, src, tcpConn);
            if (lb == null) {
                sendReply(SipRequestUtils.createResponse(403, req), src, tcpConn);
                return;
            }
            String callId = LoopbackSipSupport.callId(req);
            String fromTag = fromTag(req);
            String toTag = toTag(req);
            LowerMediaDialog dlg;
            synchronized (dialogLock) {
                dlg = findDialogLocked(lb.bindingId, this.generation, callId, fromTag, toTag, src);
            }
            if (dlg == null) {
                sendReply(SipRequestUtils.createResponse(481, req), src, tcpConn);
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
                    bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                            peerId, dlg.bindingId, dlg.upperPeerId, dlg.lowerGeneration, dlg.external,
                            dlg.dialogKey, dlg.callId, true, "TEARDOWN",
                            dlg.sentPackets.get(), dlg.sentBytes.get(), dlg.elapsedSendMs(),
                            LoopbackSipSupport.redactSipMessage(req)));
                }
            }
            sendReply(SipRequestUtils.createResponse(200, req), src, tcpConn);
        }

        private LowerMediaDialog findDialogLocked(String bindingId, long gen, String callId,
                                                  String fromTag, String toTag, InetSocketAddress src) {
            if (callId == null || callId.isBlank() || src == null || src.getAddress() == null) return null;
            String host = src.getAddress().getHostAddress();
            int port = src.getPort();
            for (LowerMediaDialog d : dialogs.values()) {
                if (d.bindingId.equals(bindingId) && d.lowerGeneration == gen && d.callId.equals(callId)
                        && Objects.equals(d.fromTag, fromTag) && Objects.equals(d.toTag, toTag)
                        && d.sipRemoteHost.equals(host) && d.sipRemotePort == port) {
                    return d;
                }
            }
            return null;
        }

        boolean stopInboundDialog(String dialogKey) {
            LowerMediaDialog dlg;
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
            List<LowerMediaDialog> removed = new ArrayList<>();
            synchronized (dialogLock) {
                for (var it = dialogs.entrySet().iterator(); it.hasNext(); ) {
                    LowerMediaDialog d = it.next().getValue();
                    if (bindingId.equals(d.bindingId)) {
                        it.remove();
                        inviteTxs.remove(d.inviteTxScope);
                        rememberTerminated(d.terminatedKey());
                        removed.add(d);
                    }
                }
            }
            var bridge = registry.stateBridge();
            for (LowerMediaDialog d : removed) {
                d.stop();
                if (bridge != null) {
                    bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                            peerId, d.bindingId, d.upperPeerId, d.lowerGeneration, d.external,
                            d.dialogKey, d.callId, false, reason,
                            d.sentPackets.get(), d.sentBytes.get(), d.elapsedSendMs(), null));
                }
            }
        }

        private void stopDialogsForBindingChannel(String bindingId, String channelId, String reason) {
            List<LowerMediaDialog> removed = new ArrayList<>();
            synchronized (dialogLock) {
                for (var it = dialogs.entrySet().iterator(); it.hasNext(); ) {
                    LowerMediaDialog d = it.next().getValue();
                    if (bindingId.equals(d.bindingId) && channelId.equals(d.channelId)) {
                        it.remove();
                        inviteTxs.remove(d.inviteTxScope);
                        rememberTerminated(d.terminatedKey());
                        removed.add(d);
                    }
                }
            }
            var bridge = registry.stateBridge();
            for (LowerMediaDialog d : removed) {
                d.stop();
                if (bridge != null) {
                    bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                            peerId, d.bindingId, d.upperPeerId, d.lowerGeneration, d.external,
                            d.dialogKey, d.callId, false, reason,
                            d.sentPackets.get(), d.sentBytes.get(), d.elapsedSendMs(), null));
                }
            }
        }

        private boolean isKnownLowerCode(String targetGb, String bindingIdentity) {
            if (targetGb == null) return false;
            if (lowerGbId.equals(targetGb) || Objects.equals(bindingIdentity, targetGb)) return true;
            for (JsonNode ss : activeConfig.path("sharedSources")) {
                if (targetGb.equals(ss.path("gbId").asText())
                        || targetGb.equals(PeerConfiguration.stableLowerSharedCode(peerId, ss.path("channelId").asText()))) {
                    return true;
                }
            }
            for (JsonNode up : activeConfig.path("uppers")) {
                for (JsonNode g : up.path("grants")) {
                    if (targetGb.equals(g.path("gbId").asText())) return true;
                }
            }
            return false;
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

        private static String fromTag(Message msg) {
            FromHeader h = (FromHeader) msg.getHeader(FromHeader.NAME);
            return h == null ? null : h.getTag();
        }

        private static String toTag(Message msg) {
            ToHeader h = (ToHeader) msg.getHeader(ToHeader.NAME);
            return h == null ? null : h.getTag();
        }

        private static String firstNonBlank(String... values) {
            for (String v : values) {
                if (v != null && !v.isBlank()) return v.strip();
            }
            return null;
        }

        private static void appendTranscript(StringBuilder sb, String header, String body) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(header).append('\n').append(body);
        }

        private static String capTranscript(StringBuilder sb) {
            if (sb.isEmpty()) return null;
            return sb.length() <= 16_000 ? sb.toString() : sb.substring(0, 16_000);
        }

        @Override
        public void close() {
            if (rtClosed.get()) return;
            for (LowerBinding lb : List.copyOf(bindings.values())) unregisterUpper(lb.bindingId);
            if (!rtClosed.compareAndSet(false, true)) return;
            List<LowerMediaDialog> remaining;
            synchronized (dialogLock) {
                remaining = new ArrayList<>(dialogs.values());
                dialogs.clear();
                inviteTxs.clear();
            }
            var bridge = registry.stateBridge();
            for (LowerMediaDialog d : remaining) {
                d.stop();
                if (bridge != null) {
                    try {
                        bridge.onInboundBye(new DeviceProtocolGateway.InboundByeEvent(
                                peerId, d.bindingId, d.upperPeerId, d.lowerGeneration, d.external,
                                d.dialogKey, d.callId, false, "LOWER_STOPPED",
                                d.sentPackets.get(), d.sentBytes.get(), d.elapsedSendMs(), null));
                    } catch (RuntimeException ignored) {}
                }
            }
            for (LowerBinding lb : List.copyOf(bindings.values())) lb.closeTransport();
            pendingTx.values().forEach(p -> p.reply().complete(null));
            pendingTx.clear();
            subscriptions.clear();
            bindings.clear();
            registry.unregisterAllGbLowerTcpSources(peerId, this.generation);
            if (socket != null && !socket.isClosed()) {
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
                OnvifClient.Credentials creds,
                URI deviceSoapUri,
                String localDeviceId
        ) {}
        private final Map<String, ActiveEventSub> activeEventSubs = new ConcurrentHashMap<>();

        LocalOnvifClientRuntime(LocalOnvifProfiles profiles) {
            this.profiles = profiles;
        }

        void close() {
            for (String ref : List.copyOf(activeEventSubs.keySet())) {
                unsubscribeEvents(ref);
            }
            activeEventSubs.clear();
        }

        private OnvifClient.Credentials resolveExternalCredentials(LoopbackProtocolRegistry.ExternalOnvif ep) {
            if (ep.password() != null && !ep.password().isBlank()) {
                String u = ep.username() == null || ep.username().isBlank() ? "admin" : ep.username();
                return new OnvifClient.Credentials(u, ep.password());
            }
            ObjectNode clientCfg = registry.lookupPeerConfig(profiles.client().peerId());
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

        SubscriptionHandle subscribeEvents(String sceneId, String deviceId, int leaseSeconds) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint localEp = registry.onvifDevice(deviceId);
            if (localEp != null) {
                if (registry.isNetworkDown(deviceId) || !LocalOnvifProfiles.allowedEndpoint(registry.policy(), localEp)) {
                    return new SubscriptionHandle(null, null, "UNREACHABLE", "目标 ONVIF 设备未启动或不可达");
                }
                OnvifClient client = new OnvifClient(Duration.ofSeconds(2), localEp.digestAuth());
                OnvifClient.Credentials creds = new OnvifClient.Credentials(localEp.username(), localEp.password());
                registry.enterInternalOnvifSoap(deviceId);
                try {
                    Map<String, URI> svcs = client.services(localEp.soapUri(), creds);
                    URI evUri = svcs.get(io.github.lunasaw.onvif.client.EventClient.SERVICE);
                    if (evUri == null) {
                        return new SubscriptionHandle(null, null, "UNSUPPORTED", "目标 ONVIF 设备未暴露 PullPoint 事件服务");
                    }
                    if (!LocalOnvifProfiles.sameDevice(localEp, evUri, "events_service")
                            || !LocalOnvifProfiles.allowedServiceUri(registry.policy(), localEp.soapUri(), evUri)) {
                        return new SubscriptionHandle(null, null, "TARGET_DENIED", "ONVIF 事件服务地址未经授权");
                    }
                    var evClient = new io.github.lunasaw.onvif.client.EventClient(client, evUri);
                    var sub = evClient.subscribe(Duration.ofSeconds(Math.max(10, Math.min(leaseSeconds, 3600))), creds);
                    if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), localEp.soapUri(), sub.endpoint())) {
                        return new SubscriptionHandle(null, null, "TARGET_DENIED", "ONVIF PullPoint 订阅端点未经授权");
                    }
                    String ref = "PP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    activeEventSubs.put(ref, new ActiveEventSub(evClient, sub, creds, localEp.soapUri(), deviceId));
                    return new SubscriptionHandle(ref, sub.terminationTime(), null, null);
                } catch (Exception ex) {
                    var err = LocalOnvifProfiles.classifyOnvifError(ex, "PullPoint 订阅");
                    return new SubscriptionHandle(null, null, err.code(), err.message());
                } finally {
                    registry.leaveInternalOnvifSoap(deviceId);
                }
            }
            LoopbackProtocolRegistry.ExternalOnvif extEp;
            try {
                extEp = registry.resolveExternalOnvif(sceneId, deviceId);
            } catch (V2Exception v2) {
                return new SubscriptionHandle(null, null, v2.code, v2.getMessage());
            }
            if (extEp == null) {
                return new SubscriptionHandle(null, null, "UNREACHABLE", "目标 ONVIF 设备未启动或不可达");
            }
            if (!LocalOnvifProfiles.allowedExternalUri(registry.policy(), extEp.soapUri())) {
                return new SubscriptionHandle(null, null, "TARGET_DENIED", "外部 ONVIF 设备地址未获部署授权");
            }
            try {
                OnvifClient client = new OnvifClient(Duration.ofSeconds(2), extEp.digestAuth());
                OnvifClient.Credentials creds = resolveExternalCredentials(extEp);
                Map<String, URI> svcs = client.services(extEp.soapUri(), creds);
                URI evUri = svcs.get(io.github.lunasaw.onvif.client.EventClient.SERVICE);
                if (evUri == null) {
                    return new SubscriptionHandle(null, null, "UNSUPPORTED", "目标外部 ONVIF 设备未暴露 PullPoint 事件服务");
                }
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), extEp.soapUri(), evUri)) {
                    return new SubscriptionHandle(null, null, "TARGET_DENIED", "外部 ONVIF 事件服务地址未获部署授权");
                }
                var evClient = new io.github.lunasaw.onvif.client.EventClient(client, evUri);
                var sub = evClient.subscribe(Duration.ofSeconds(Math.max(10, Math.min(leaseSeconds, 3600))), creds);
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), extEp.soapUri(), sub.endpoint())) {
                    return new SubscriptionHandle(null, null, "TARGET_DENIED", "外部 ONVIF PullPoint 订阅端点未获部署授权");
                }
                String ref = "PP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                activeEventSubs.put(ref, new ActiveEventSub(evClient, sub, creds, extEp.soapUri(), null));
                return new SubscriptionHandle(ref, sub.terminationTime(), null, null);
            } catch (Exception ex) {
                var err = LocalOnvifProfiles.classifyOnvifError(ex, "PullPoint 订阅");
                return new SubscriptionHandle(null, null, err.code(), err.message());
            }
        }

        List<EventNotificationRecord> pullEvents(String subscriptionRef, int timeoutMs) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.get(subscriptionRef);
            if (active == null) return List.of();
            if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), active.deviceSoapUri(), active.subscription().endpoint())) {
                return List.of();
            }
            if (active.localDeviceId() != null) registry.enterInternalOnvifSoap(active.localDeviceId());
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
            } finally {
                if (active.localDeviceId() != null) registry.leaveInternalOnvifSoap(active.localDeviceId());
            }
        }

        SubscriptionHandle renewEvents(String subscriptionRef, int leaseSeconds) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.get(subscriptionRef);
            if (active == null) {
                return new SubscriptionHandle(null, null, "EXPIRED", "ONVIF PullPoint 订阅不存在或已退订");
            }
            if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), active.deviceSoapUri(), active.subscription().endpoint())) {
                return new SubscriptionHandle(null, null, "TARGET_DENIED", "ONVIF PullPoint 订阅端点未获部署授权");
            }
            if (active.localDeviceId() != null) registry.enterInternalOnvifSoap(active.localDeviceId());
            try {
                var renewed = active.client().renew(active.subscription(),
                        Duration.ofSeconds(Math.max(10, Math.min(leaseSeconds, 3600))), active.creds());
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), active.deviceSoapUri(), renewed.endpoint())) {
                    return new SubscriptionHandle(null, null, "TARGET_DENIED", "ONVIF PullPoint 续订端点未获部署授权");
                }
                activeEventSubs.put(subscriptionRef, new ActiveEventSub(
                        active.client(), renewed, active.creds(), active.deviceSoapUri(), active.localDeviceId()));
                return new SubscriptionHandle(subscriptionRef, renewed.terminationTime(), null, null);
            } catch (Exception ex) {
                var err = LocalOnvifProfiles.classifyOnvifError(ex, "PullPoint 续订");
                return new SubscriptionHandle(null, null, err.code(), err.message());
            } finally {
                if (active.localDeviceId() != null) registry.leaveInternalOnvifSoap(active.localDeviceId());
            }
        }

        boolean unsubscribeEvents(String subscriptionRef) {
            ActiveEventSub active = subscriptionRef == null ? null : activeEventSubs.remove(subscriptionRef);
            if (active == null) return false;
            if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), active.deviceSoapUri(), active.subscription().endpoint())) {
                return false;
            }
            if (active.localDeviceId() != null) registry.enterInternalOnvifSoap(active.localDeviceId());
            try {
                active.client().unsubscribe(active.subscription(), active.creds());
                return true;
            } catch (Exception ex) {
                return false;
            } finally {
                if (active.localDeviceId() != null) registry.leaveInternalOnvifSoap(active.localDeviceId());
            }
        }

        List<ObjectNode> discover(String targetRef, int timeoutMs) {
            int boundedTimeout = Math.max(250, Math.min(timeoutMs, 4000));
            List<ObjectNode> results = new ArrayList<>();
            Discovery discovery = new Discovery();
            boolean explicitExternal = targetRef != null && !targetRef.isBlank() && !"loopback".equals(targetRef);
            if (explicitExternal) {
                registry.policy().validateTargetRef(targetRef);
                ObjectNode approved = registry.policy().endpoint(targetRef);
                if (approved != null) {
                    URI epUri;
                    try {
                        epUri = URI.create(approved.path("address").asText(""));
                    } catch (IllegalArgumentException invalid) {
                        throw V2Exception.targetDenied("发现目标地址格式非法");
                    }
                    if (!LocalOnvifProfiles.allowedExternalUri(registry.policy(), epUri)) {
                        throw V2Exception.targetDenied("发现目标地址未获部署授权");
                    }
                    Integer discPort = registry.policy().endpointDiscoveryPort(targetRef);
                    boolean sawDisallowedReply = false;
                    if (discPort != null) {
                        try {
                            var replies = discovery.unicast(new InetSocketAddress(epUri.getHost(), discPort),
                                    Duration.ofMillis(boundedTimeout));
                            for (Discovery.Camera cam : replies) {
                                URI xaddr = cam.deviceService();
                                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), epUri, xaddr)) {
                                    sawDisallowedReply = true;
                                    continue;
                                }
                                ObjectNode node = StrictJson.obj()
                                        .put("targetRef", "disc-" + targetRef)
                                        .put("alias", approved.path("alias").asText(targetRef))
                                        .put("role", "ONVIF_DEVICE")
                                        .put("address", xaddr.toASCIIString())
                                        .put("reachable", true)
                                        .put("authenticated", false)
                                        .put("credentialReady", approved.path("credentialReady").asBoolean(false))
                                        .put("discoveredAt", StrictJson.nowUtc());
                                node.putArray("detectedProfiles").add("S");
                                results.add(node);
                            }
                        } catch (IOException ignored) {}
                    }
                    if (results.isEmpty() && !sawDisallowedReply) {
                        boolean reachable = false;
                        try {
                            String utc = new OnvifClient(Duration.ofMillis(Math.min(boundedTimeout, 1500)), false)
                                    .deviceUtcTime(epUri);
                            reachable = utc != null && !utc.isBlank();
                        } catch (Exception ignored) {}
                        ObjectNode node = StrictJson.obj()
                                .put("targetRef", "disc-" + targetRef)
                                .put("alias", approved.path("alias").asText(targetRef))
                                .put("role", "ONVIF_DEVICE")
                                .put("address", epUri.toASCIIString())
                                .put("reachable", reachable)
                                .put("authenticated", false)
                                .put("credentialReady", approved.path("credentialReady").asBoolean(false))
                                .put("discoveredAt", StrictJson.nowUtc());
                        node.putArray("detectedProfiles").add("S");
                        results.add(node);
                    }
                }
                return results;
            }
            for (LoopbackProtocolRegistry.OnvifDeviceEndpoint ep : registry.allOnvifDevices()) {
                if (registry.isNetworkDown(ep.deviceId())
                        || !LocalOnvifProfiles.allowedEndpoint(registry.policy(), ep)) continue;
                registry.enterInternalOnvifSoap(ep.deviceId());
                try {
                    var replies = discovery.unicast(ep.discoveryAddress(), Duration.ofMillis(boundedTimeout));
                    for (Discovery.Camera cam : replies) {
                        URI xaddr = cam.deviceService();
                        if (!LocalOnvifProfiles.allowedExternalUri(registry.policy(), xaddr)) continue;
                        ObjectNode node = StrictJson.obj()
                                .put("targetRef", "disc-" + ep.deviceId())
                                .put("alias", ep.model() + " (" + ep.deviceId() + ")")
                                .put("role", "ONVIF_DEVICE")
                                .put("address", xaddr.toASCIIString())
                                .put("reachable", true)
                                .put("authenticated", false)
                                .put("credentialReady", true)
                                .put("discoveredAt", StrictJson.nowUtc());
                        node.putArray("detectedProfiles").add("S");
                        results.add(node);
                    }
                } catch (IOException ignored) {
                } finally {
                    registry.leaveInternalOnvifSoap(ep.deviceId());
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

        List<ObjectNode> externalProfileRows(String sceneId, String peerId, List<LocalOnvifProfiles.ExternalBinding> bindings) {
            List<ObjectNode> entries = new ArrayList<>();
            for (var binding : bindings) {
                var p = binding.profile();
                var row = StrictJson.obj().put("name", p.name() == null || p.name().isBlank() ? p.token() : p.name())
                        .put("online", true).put("profileToken", p.token());
                row.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", binding.channel())
                        .put("sceneId", sceneId).put("peerId", peerId));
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
            if (ep == null) {
                return executeExternalQueryDetailed(sceneId, deviceId, channelId, queryType, queryBody);
            }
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
            registry.enterInternalOnvifSoap(deviceId);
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
                            URI svcUri = entry.getValue();
                            if (svcUri != null && !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), svcUri)) {
                                return QueryOutcome.failed("TARGET_DENIED", "ONVIF 服务地址未获部署授权", false, "检查部署访问策略");
                            }
                            String xaddr = svcUri == null ? "" : svcUri.toASCIIString();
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
                            if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), mediaCap.get())) {
                                return QueryOutcome.failed("TARGET_DENIED", "ONVIF 媒体能力地址未获部署授权", false, "检查部署访问策略");
                            }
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
                            URI svcUri = entry.getValue();
                            if (svcUri != null && !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), svcUri)) {
                                return QueryOutcome.failed("TARGET_DENIED", "ONVIF 服务地址未获部署授权", false, "检查部署访问策略");
                            }
                            String xaddr = svcUri == null ? "" : svcUri.toASCIIString();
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
                        entries.add(buildPtzStatusEntry(sceneId, deviceId, true, channelId, token, st, ptzClient.presets(token, creds)));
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
                        entries.addAll(buildPresetEntries(sceneId, deviceId, true, channelId, token, ptzClient.presets(token, creds)));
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
                            entries.add(buildRecordingEntry(sceneId, deviceId, true, channelId, selected.token(), cov, cs, ce, repUri));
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
                var err = LocalOnvifProfiles.classifyOnvifError(ex, queryType);
                return QueryOutcome.failed(err.code(), err.message(), err.retryable(), err.next());
            } finally {
                registry.leaveInternalOnvifSoap(deviceId);
            }
        }

        private QueryOutcome executeExternalQueryDetailed(String sceneId, String peerId, String channelId,
                                                          String queryType, ObjectNode queryBody) {
            LoopbackProtocolRegistry.ExternalOnvif ep;
            try {
                ep = registry.resolveExternalOnvif(sceneId, peerId);
            } catch (V2Exception v2) {
                return QueryOutcome.failed(v2.code, v2.getMessage(), v2.retryable, v2.next);
            }
            if (ep == null) {
                return QueryOutcome.failed("UNREACHABLE",
                        "目标 ONVIF 设备未启动或不可达",
                        true, "核对目标 ONVIF 设备配置与网络连通性后重试");
            }
            if (!LocalOnvifProfiles.allowedExternalUri(registry.policy(), ep.soapUri())) {
                return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 设备地址未获部署授权", false, "检查部署访问范围");
            }
            if (!profiles.currentExternal(sceneId, ep)) {
                return QueryOutcome.failed("UNREACHABLE", "本地 ONVIF 客户端或外部设备端点已变更", true, "重新确认端点状态");
            }
            var selected = LocalOnvifProfiles.selectExternal(profiles.confirmedExternal(sceneId, ep), channelId, queryBody);
            if (Set.of("STREAM_URI", "PTZ_STATUS", "PRESETS", "RECORDINGS").contains(queryType) && selected == null) {
                return missingProfile();
            }
            List<ObjectNode> entries = new ArrayList<>();
            try {
                OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
                OnvifClient.Credentials creds = resolveExternalCredentials(ep);
                switch (queryType) {
                    case "PROFILES" -> {
                        var bindings = profiles.refreshExternal(sceneId, ep, client, creds);
                        if (bindings.isEmpty()) return missingProfile();
                        return QueryOutcome.ok(externalProfileRows(sceneId, peerId, bindings));
                    }
                    case "DEVICE_INFO" -> {
                        OnvifClient.DeviceInfo info = client.deviceInformation(ep.soapUri(), creds);
                        ObjectNode e = StrictJson.obj()
                                .put("name", (info.model() == null || info.model().isBlank()) ? peerId : info.model())
                                .put("online", true);
                        e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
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
                            URI svcUri = entry.getValue();
                            if (svcUri != null && !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), svcUri)) {
                                return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 服务地址未获部署授权", false, "检查设备返回 XAddr");
                            }
                            String xaddr = svcUri == null ? "" : svcUri.toASCIIString();
                            String shortName = ns.contains("/") ? ns.substring(ns.lastIndexOf('/') + 1) : ns;
                            if (shortName.isBlank()) shortName = "service";
                            ObjectNode e = StrictJson.obj().put("name", shortName).put("online", true);
                            if (!xaddr.isBlank()) e.put("uri", xaddr);
                            e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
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
                            if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), mediaCap.get())) {
                                return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 媒体能力地址未获部署授权", false, "检查设备返回 XAddr");
                            }
                            String mUri = mediaCap.get().toASCIIString();
                            ObjectNode e = StrictJson.obj().put("name", "Media").put("online", true).put("uri", mUri);
                            e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "capability", "Media");
                            addNonBlankField(fArr, "xaddr", mUri);
                            addNonBlankField(fArr, "source", "GetCapabilities");
                            entries.add(e);
                        }
                        for (var entry : svcs.entrySet()) {
                            String ns = entry.getKey();
                            URI svcUri = entry.getValue();
                            if (svcUri != null && !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), svcUri)) {
                                return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 服务地址未获部署授权", false, "检查设备返回 XAddr");
                            }
                            String xaddr = svcUri == null ? "" : svcUri.toASCIIString();
                            String shortName = ns.contains("/") ? ns.substring(ns.lastIndexOf('/') + 1) : ns;
                            ObjectNode e = StrictJson.obj().put("name", shortName).put("online", true);
                            if (!xaddr.isBlank()) e.put("uri", xaddr);
                            e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
                            var fArr = e.putArray("fields");
                            addNonBlankField(fArr, "namespace", ns);
                            addNonBlankField(fArr, "xaddr", xaddr);
                            addNonBlankField(fArr, "source", "GetServices");
                            entries.add(e);
                        }
                    }
                    case "STREAM_URI" -> {
                        URI mediaUri = client.mediaService(ep.soapUri(), creds);
                        if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), mediaUri)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 媒体服务地址未获部署授权", false, "检查设备返回 XAddr");
                        }
                        if (!profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                        String token = selected.token();
                        URI rtspUri = client.streamUri(mediaUri, token, creds);
                        if (!LocalOnvifProfiles.allowedRtspUri(registry.policy(), ep.soapUri(), rtspUri)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF GetStreamUri 返回的 RTSP 地址未获部署授权",
                                    false, "核对设备 RTSP 地址与部署允许访问范围");
                        }
                        if (!profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                        ObjectNode e = StrictJson.obj()
                                .put("name", token + " stream URI")
                                .put("online", true)
                                .put("profileToken", token)
                                .put("uri", rtspUri.toASCIIString());
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                .put("sceneId", sceneId).put("peerId", peerId));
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
                        e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
                        var fArr = e.putArray("fields");
                        addNonBlankField(fArr, "utcTime", utc);
                        entries.add(e);
                    }
                    case "PTZ_STATUS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI ptzUri = svcs.get(PtzClient.SERVICE);
                        if (ptzUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该外部 ONVIF 设备未暴露 PTZ 服务", false,
                                    "请选用支持云台的外部设备");
                        }
                        if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), ptzUri)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF PTZ 服务地址未获部署授权", false, "检查设备返回 XAddr");
                        }
                        if (!profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                        PtzClient ptzClient = new PtzClient(client, ptzUri);
                        String token = selected.token();
                        PtzClient.Status st = ptzClient.status(token, creds);
                        if (!profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                        entries.add(buildPtzStatusEntry(sceneId, peerId, false, channelId, token, st, ptzClient.presets(token, creds)));
                    }
                    case "PRESETS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI ptzUri = svcs.get(PtzClient.SERVICE);
                        if (ptzUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该外部 ONVIF 设备未暴露 PTZ 服务，无法查询预置位", false,
                                    "请选用支持云台的外部设备");
                        }
                        if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), ptzUri)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF PTZ 服务地址未获部署授权", false, "检查设备返回 XAddr");
                        }
                        if (!profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                        PtzClient ptzClient = new PtzClient(client, ptzUri);
                        String token = selected.token();
                        entries.addAll(buildPresetEntries(sceneId, peerId, false, channelId, token, ptzClient.presets(token, creds)));
                    }
                    case "EVENTS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI evUri = svcs.get(io.github.lunasaw.onvif.client.EventClient.SERVICE);
                        if (evUri == null) {
                            return QueryOutcome.failed("UNSUPPORTED", "该外部 ONVIF 设备未暴露 PullPoint 事件服务", false,
                                    "核对外部设备 ONVIF 事件能力");
                        }
                        if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), evUri)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 事件服务地址未获部署授权", false, "检查设备返回 XAddr");
                        }
                        ObjectNode e = StrictJson.obj()
                                .put("name", "ONVIF Event Service")
                                .put("online", true)
                                .put("uri", evUri.toASCIIString());
                        e.set("target", StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId));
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
                                    "该外部 ONVIF 设备未暴露 Profile G Recording/Search/Replay 服务",
                                    false, "确认外部设备是否支持 Profile G");
                        }
                        if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), recUri)
                                || !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), searchUri)
                                || !LocalOnvifProfiles.allowedServiceUri(registry.policy(), ep.soapUri(), replayUriSvc)) {
                            return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 录像服务地址未获部署授权", false, "检查设备返回 XAddr");
                        }
                        java.time.Instant from = queryBody != null && queryBody.has("window")
                                ? java.time.Instant.parse(queryBody.path("window").path("start").asText())
                                : java.time.Instant.now().minusSeconds(3600);
                        java.time.Instant to = queryBody != null && queryBody.has("window")
                                ? java.time.Instant.parse(queryBody.path("window").path("end").asText())
                                : java.time.Instant.now();
                        var rc = new io.github.lunasaw.onvif.client.RecordingClient(client, recUri, replayUriSvc);
                        for (var cov : rc.search(searchUri, from, to, creds)) {
                            if (cov.earliest() == null || cov.latest() == null) continue;
                            java.time.Instant cs = cov.earliest().isAfter(from) ? cov.earliest() : from;
                            java.time.Instant ce = cov.latest().isBefore(to) ? cov.latest() : to;
                            if (!cs.isBefore(ce)) continue;
                            URI repUri = rc.replayUri(cov.token(), creds);
                            if (!LocalOnvifProfiles.allowedRtspUri(registry.policy(), ep.soapUri(), repUri)) {
                                return QueryOutcome.failed("TARGET_DENIED", "外部 ONVIF 回放 RTSP 地址未获部署授权", false, "检查部署访问范围");
                            }
                            entries.add(buildRecordingEntry(sceneId, peerId, false, channelId, selected.token(), cov, cs, ce, repUri));
                        }
                    }
                    default -> {
                        return QueryOutcome.failed("UNSUPPORTED",
                                "当前 onvif-client:0.1.4 适配器不支持查询类型: " + queryType,
                                false, "请改用 DEVICE_INFO、SERVICES、CAPABILITIES、PROFILES、STREAM_URI、TIME、PTZ_STATUS、PRESETS 或 EVENTS");
                    }
                }
                if (selected != null && !profiles.confirmsExternal(sceneId, ep, selected)) return missingProfile();
                return QueryOutcome.ok(entries);
            } catch (Exception ex) {
                var err = LocalOnvifProfiles.classifyOnvifError(ex, queryType);
                return QueryOutcome.failed(err.code(), err.message(), err.retryable(), err.next());
            }
        }

        private ObjectNode buildPtzStatusEntry(String sceneId, String ownerId, boolean localDevice, String channelId,
                                               String token, PtzClient.Status st, List<PtzClient.Preset> presets) {
            double panDeg = Math.max(0.0, Math.min(360.0, (st.position().pan() + 1.0) * 180.0));
            double tiltDeg = Math.max(-90.0, Math.min(90.0, st.position().tilt() * 90.0));
            double zoom = Math.max(1.0, Math.min(40.0, 1.0 + st.position().zoom() * 39.0));
            ObjectNode e = StrictJson.obj().put("name", ownerId).put("online", true).put("profileToken", token);
            e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                    .put("sceneId", sceneId).put(localDevice ? "deviceId" : "peerId", ownerId));
            ObjectNode ptzNode = StrictJson.obj()
                    .put("moving", !"IDLE".equalsIgnoreCase(st.panTiltState()))
                    .put("direction", "STOP")
                    .put("speed", 0.0);
            ptzNode.set("pose", StrictJson.obj().put("panDeg", panDeg).put("tiltDeg", tiltDeg).put("zoom", zoom));
            var presetArr = ptzNode.putArray("presets");
            for (PtzClient.Preset pr : presets) {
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
            return e;
        }

        private List<ObjectNode> buildPresetEntries(String sceneId, String ownerId, boolean localDevice, String channelId,
                                                    String token, List<PtzClient.Preset> presets) {
            List<ObjectNode> out = new ArrayList<>();
            for (PtzClient.Preset pr : presets) {
                double pp = Math.max(0.0, Math.min(360.0, (pr.position().pan() + 1.0) * 180.0));
                double pt = Math.max(-90.0, Math.min(90.0, pr.position().tilt() * 90.0));
                double pz = Math.max(1.0, Math.min(40.0, 1.0 + pr.position().zoom() * 39.0));
                ObjectNode e = StrictJson.obj()
                        .put("name", (pr.name() == null || pr.name().isBlank()) ? pr.token() : pr.name())
                        .put("profileToken", token);
                e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                        .put("sceneId", sceneId).put(localDevice ? "deviceId" : "peerId", ownerId));
                var fArr = e.putArray("fields");
                addNonBlankField(fArr, "presetId", pr.token());
                addNonBlankField(fArr, "presetName", pr.name());
                addNonBlankField(fArr, "panDeg", String.valueOf(pp));
                addNonBlankField(fArr, "tiltDeg", String.valueOf(pt));
                addNonBlankField(fArr, "zoom", String.valueOf(pz));
                out.add(e);
            }
            return out;
        }

        private ObjectNode buildRecordingEntry(String sceneId, String ownerId, boolean localDevice, String channelId,
                                               String profileToken, io.github.lunasaw.onvif.client.RecordingClient.Coverage cov,
                                               java.time.Instant cs, java.time.Instant ce, URI repUri) {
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
                    .put("profileToken", profileToken)
                    .put("online", true)
                    .put("uri", repUri.toASCIIString());
            e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                    .put("sceneId", sceneId).put(localDevice ? "deviceId" : "peerId", ownerId));
            e.set("segment", seg);
            var fArr = e.putArray("fields");
            addNonBlankField(fArr, "recordingToken", cov.token());
            addNonBlankField(fArr, "status", cov.status());
            addNonBlankField(fArr, "replayUri", repUri.toASCIIString());
            addNonBlankField(fArr, "source", "ONVIF_ProfileG_Search");
            return e;
        }

        private static void addNonBlankField(com.fasterxml.jackson.databind.node.ArrayNode arr, String key, String value) {
            if (value != null && !value.isBlank()) {
                arr.add(StrictJson.obj().put("key", key).put("value", value));
            }
        }

        private static void invokePtzCommand(PtzClient ptzClient, String token, ObjectNode command,
                                             OnvifClient.Credentials creds) throws IOException, InterruptedException {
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
        }

        ControlOutcome sendPtzDetailed(String sceneId, String deviceId, String channelId, ObjectNode command) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            if (ep != null) {
                var selected = LocalOnvifProfiles.select(profiles.confirmed(sceneId, ep), channelId, command);
                if (selected == null) {
                    return ControlOutcome.failed("PRECONDITION", "未知或未确认的 ONVIF Profile token", false, "先查询并确认 Profile");
                }
                OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
                OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
                registry.enterInternalOnvifSoap(deviceId);
                try {
                    Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                    URI ptzUri = svcs.get(PtzClient.SERVICE);
                    if (ptzUri == null) {
                        return ControlOutcome.failed("UNSUPPORTED", "该 ONVIF 设备未暴露 PTZ 服务", false, "检查设备云台能力");
                    }
                    if (!LocalOnvifProfiles.sameDevice(ep, ptzUri, "ptz_service")
                            || !profiles.confirms(sceneId, ep, selected)) {
                        return ControlOutcome.failed("PRECONDITION", "PTZ 服务或 Profile 映射已变更", false, "重新查询 Profile");
                    }
                    PtzClient ptzClient = new PtzClient(client, ptzUri);
                    invokePtzCommand(ptzClient, selected.token(), command, creds);
                    return profiles.confirms(sceneId, ep, selected) ? ControlOutcome.ok()
                            : ControlOutcome.failed("PRECONDITION", "执行期间 ONVIF 端点已变更", false, "重新查询状态");
                } catch (Exception ex) {
                    var err = LocalOnvifProfiles.classifyOnvifError(ex, "PTZ");
                    return ControlOutcome.failed(err.code(), err.message(), err.retryable(), err.next());
                } finally {
                    registry.leaveInternalOnvifSoap(deviceId);
                }
            }
            LoopbackProtocolRegistry.ExternalOnvif extEp;
            try {
                extEp = registry.resolveExternalOnvif(sceneId, deviceId);
            } catch (V2Exception v2) {
                return ControlOutcome.failed(v2.code, v2.getMessage(), v2.retryable, v2.next);
            }
            if (extEp == null) {
                return ControlOutcome.failed("UNREACHABLE", "目标 ONVIF 设备未启动或不可达", true, "检查外部 ONVIF 设备配置");
            }
            var selected = LocalOnvifProfiles.selectExternal(profiles.confirmedExternal(sceneId, extEp), channelId, command);
            if (selected == null) {
                return ControlOutcome.failed("PRECONDITION", "未知或跨设备的 ONVIF Profile token", false, "先为当前外部设备查询并选择有效 Profile");
            }
            try {
                OnvifClient client = new OnvifClient(Duration.ofSeconds(2), extEp.digestAuth());
                OnvifClient.Credentials creds = resolveExternalCredentials(extEp);
                Map<String, URI> svcs = client.services(extEp.soapUri(), creds);
                URI ptzUri = svcs.get(PtzClient.SERVICE);
                if (ptzUri == null) {
                    return ControlOutcome.failed("UNSUPPORTED", "该外部 ONVIF 设备未暴露 PTZ 服务", false, "检查外部设备云台能力");
                }
                if (!LocalOnvifProfiles.allowedServiceUri(registry.policy(), extEp.soapUri(), ptzUri)) {
                    return ControlOutcome.failed("TARGET_DENIED", "外部 ONVIF PTZ 服务地址未获部署授权", false, "核对设备返回 XAddr");
                }
                if (!profiles.confirmsExternal(sceneId, extEp, selected)) {
                    return ControlOutcome.failed("PRECONDITION", "外部设备 Profile 映射已失效", false, "重新查询 Profile");
                }
                PtzClient ptzClient = new PtzClient(client, ptzUri);
                invokePtzCommand(ptzClient, selected.token(), command, creds);
                return profiles.confirmsExternal(sceneId, extEp, selected) ? ControlOutcome.ok()
                        : ControlOutcome.failed("PRECONDITION", "执行期间外部设备配置已变更", false, "重新查询状态");
            } catch (Exception ex) {
                var err = LocalOnvifProfiles.classifyOnvifError(ex, "PTZ");
                return ControlOutcome.failed(err.code(), err.message(), err.retryable(), err.next());
            }
        }
    }
}
