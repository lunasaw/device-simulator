package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Per-V2Application shared loopback registry coordinating real Device, Peer, Media, and Preview adapters
 * on 127.0.0.1 without static globals or cross-instance leakage.
 */
public final class LoopbackProtocolRegistry {
    public static final String DEFAULT_LOCAL_GB_PASSWORD = "ds2-loopback-gb-secret";
    public static final String DEFAULT_LOCAL_ONVIF_USER = "admin";
    public static final String DEFAULT_LOCAL_ONVIF_PASS = "ds2-loopback-onvif";

    public record GbDeviceEndpoint(
            String deviceId,
            String gbId,
            String bindIp,
            String advertisedIp,
            int sipPort,
            long generation,
            Map<String, String> bindingIdentities
    ) {
        public GbDeviceEndpoint {
            advertisedIp = advertisedIp == null || advertisedIp.isBlank() ? bindIp : advertisedIp;
            bindingIdentities = Map.copyOf(bindingIdentities);
        }

        public GbDeviceEndpoint(String deviceId, String gbId, String bindIp, int sipPort, long generation,
                                Map<String, String> bindingIdentities) {
            this(deviceId, gbId, bindIp, bindIp, sipPort, generation, bindingIdentities);
        }

        public GbDeviceEndpoint(String deviceId, String gbId, String bindIp, int sipPort, long generation) {
            this(deviceId, gbId, bindIp, bindIp, sipPort, generation, Map.of());
        }

        public String gbIdFor(String upperPeerId) {
            return bindingIdentities.getOrDefault(upperPeerId, gbId);
        }
    }

    public record OnvifDeviceEndpoint(
            String deviceId,
            String model,
            String epr,
            URI soapUri,
            InetSocketAddress discoveryAddress,
            String username,
            @com.fasterxml.jackson.annotation.JsonIgnore String password,
            boolean digestAuth,
            Map<String, URI> mainRtspByChannel,
            Map<String, URI> subRtspByChannel,
            long generation,
            String primaryChannel
    ) {
        public OnvifDeviceEndpoint {
            mainRtspByChannel = Map.copyOf(mainRtspByChannel);
            subRtspByChannel = Map.copyOf(subRtspByChannel);
        }

        /** An unordered set of routes can only identify the bare main/sub tokens for a single channel. */
        public OnvifDeviceEndpoint(String deviceId, String model, String epr, URI soapUri,
                                   InetSocketAddress discoveryAddress, String username, String password,
                                   boolean digestAuth, Map<String, URI> main, Map<String, URI> sub, long generation) {
            this(deviceId, model, epr, soapUri, discoveryAddress, username, password, digestAuth, main, sub, generation,
                    main.size() == 1 ? main.keySet().iterator().next() : null);
        }

        @Override public String toString() {
            return "OnvifDeviceEndpoint[" + deviceId + ", generation=" + generation + "]";
        }
    }

    public record PeerEndpoint(
            String peerId,
            String role,
            String bindIp,
            String advertisedIp,
            int sipPort,
            String serverId,
            @com.fasterxml.jackson.annotation.JsonIgnore String password,
            long generation,
            String transport
    ) {
        public PeerEndpoint {
            advertisedIp = (advertisedIp == null || advertisedIp.isBlank()) ? bindIp : advertisedIp;
            transport = (transport == null || transport.isBlank()) ? "UDP" : transport;
        }

        public PeerEndpoint(String peerId, String role, String bindIp, String advertisedIp,
                            int sipPort, String serverId, String password, long generation) {
            this(peerId, role, bindIp, advertisedIp, sipPort, serverId, password, generation, "UDP");
        }

        public PeerEndpoint(String peerId, String role, String bindIp, int sipPort,
                            String serverId, String password, long generation) {
            this(peerId, role, bindIp, bindIp, sipPort, serverId, password, generation, "UDP");
        }

        @Override public String toString() {
            return "PeerEndpoint[" + peerId + ", generation=" + generation + "]";
        }
    }

    /** Active ZLM-backed session metadata used for live fMP4 preview and recording export. */
    public record ZlmStreamSource(
            String sessionId,
            String deviceId,
            String channelId,
            URI apiBaseUri,
            String app,
            String streamId,
            long generation,
            byte[] initialFmp4Clip
    ) {
        public URI liveFmp4Uri() {
            return apiBaseUri.resolve("/" + app + "/" + streamId + ".live.mp4");
        }

        public byte[] cachedInitialClip() {
            return initialFmp4Clip == null ? null : initialFmp4Clip.clone();
        }
    }

    /** Per-session observations. Preview and export use encoded access units, independently of decoder output. */
    public static final class SessionMediaBuffer {
        public final String sessionId;
        public final String deviceId;
        public final String channelId;
        public final String protocol;
        public final AtomicLong sentPackets = new AtomicLong();
        public final AtomicLong sentBytes = new AtomicLong();
        public final AtomicLong recvPackets = new AtomicLong();
        public final AtomicLong recvBytes = new AtomicLong();
        public final AtomicLong decodedFrames = new AtomicLong();
        private volatile boolean observedEmptyWindow;
        private volatile boolean readerInterrupted;
        private volatile long firstPacketNs;
        public final AtomicLong reverseSentPackets = new AtomicLong();
        public final AtomicLong reverseSentBytes = new AtomicLong();
        public final AtomicLong reverseRecvPackets = new AtomicLong();
        public final AtomicLong reverseRecvBytes = new AtomicLong();
        private static final int MAX_RECENT_FRAMES = 12;
        private volatile SyntheticMediaCodec.DecodedFrame lastDecodedVideo;
        private final java.util.Deque<byte[]> recentVideoFrames = new java.util.ArrayDeque<>();
        private volatile byte[] lastDecodedAudioPcma;
        private volatile byte[] lastReverseAudioPcma;
        private volatile boolean active = true;

        public SessionMediaBuffer(String sessionId, String deviceId, String channelId, String protocol) {
            this.sessionId = sessionId;
            this.deviceId = deviceId;
            this.channelId = channelId;
            this.protocol = protocol;
        }

        void recordReceivedPacket(int bytes, long receivedNs) {
            if (recvPackets.get() == 0) firstPacketNs = receivedNs;
            recvBytes.addAndGet(bytes);
            recvPackets.incrementAndGet();
        }

        long firstPacketNs() { return firstPacketNs; }

        void finishReceiveWindow() { observedEmptyWindow = recvPackets.get() == 0; }
        boolean observedEmptyWindow() { return observedEmptyWindow; }
        void markReaderInterrupted() { readerInterrupted = true; }
        boolean readerInterrupted() { return readerInterrupted; }

        /** Legacy name retained for preview callers. Parsed Annex B data is never decoder output. */
        public void recordDecodedVideo(SyntheticMediaCodec.DecodedFrame frame) {
            recordDemuxedVideo(frame);
        }

        boolean recordDemuxedVideo(SyntheticMediaCodec.DecodedFrame frame) {
            if (frame != null && frame.validVideoFrame() && frame.hasSps() && frame.hasPps()
                    && frame.nalCount() >= 3 && frame.annexB() != null && frame.annexB().length > 0) {
                this.lastDecodedVideo = frame;
                synchronized (recentVideoFrames) {
                    if (recentVideoFrames.size() >= MAX_RECENT_FRAMES) recentVideoFrames.removeFirst();
                    recentVideoFrames.addLast(frame.annexB().clone());
                }
                return true;
            }
            return false;
        }

        public List<byte[]> recentDecodedVideoFrames() {
            synchronized (recentVideoFrames) {
                return List.copyOf(recentVideoFrames);
            }
        }

        public void recordDecodedAudio(byte[] pcma, boolean reverse) {
            if (pcma != null && pcma.length > 0) {
                if (reverse) this.lastReverseAudioPcma = pcma.clone();
                else this.lastDecodedAudioPcma = pcma.clone();
            }
        }

        public SyntheticMediaCodec.DecodedFrame lastDecodedVideo() { return lastDecodedVideo; }
        public byte[] lastDecodedAudioPcma(boolean reverse) { return reverse ? lastReverseAudioPcma : lastDecodedAudioPcma; }
        public boolean isActive() { return active; }
        public void markClosed() { this.active = false; }
    }

    /** Callback contract allowing MediaSessionGateway to ask LocalGbUpperRuntime to drive real SIP INVITE/BYE. */
    public interface GbUpperController {
        record InviteHandle(String dialogId, String callId, String remoteIp, int remotePort,
                            int negotiatedPt, long ssrc, int sipStatus, String error,
                            String mediaProto, String setup, boolean connectionNew,
                            String direction, boolean rtpmapPs96, boolean hasSdpHost) {
            public InviteHandle(String dialogId, String callId, String remoteIp, int remotePort,
                                int negotiatedPt, long ssrc, int sipStatus, String error) {
                this(dialogId, callId, remoteIp, remotePort, negotiatedPt, ssrc, sipStatus, error,
                        "RTP/AVP", null, false, "sendonly", true, remoteIp != null && !remoteIp.isBlank());
            }
        }

        record LeaseClient(String deviceGbId, InetSocketAddress source, String leaseId) {
            public String host() { return source.getAddress().getHostAddress(); }
            public int port() { return source.getPort(); }
        }

        InviteHandle inviteLive(String deviceGbId, String channelGbId, int localRtpPort,
                                long ssrc, String transport, String mediaType, int timeoutMs);
        default InviteHandle inviteLive(String deviceGbId, String channelGbId, int localRtpPort,
                                        long ssrc, String transport, String mediaType, int timeoutMs,
                                        java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteLive(deviceGbId, channelGbId, localRtpPort, ssrc, transport, mediaType, timeoutMs);
        }
        default InviteHandle inviteLiveForLease(String leaseId, String channelGbId, int localRtpPort,
                                                long ssrc, String transport, String mediaType, int timeoutMs,
                                                java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return new InviteHandle(null, null, null, 0, 0, ssrc, 404, "未实现按租约点播");
        }
        default LeaseClient registeredClientByLease(String leaseId) {
            return null;
        }
        default InviteHandle inviteLease(String leaseId, String deviceGbId, String channelGbId, int localRtpPort,
                                         long ssrc, String transport, String mediaType, int timeoutMs,
                                         java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteLive(deviceGbId, channelGbId, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace);
        }
        default InviteHandle inviteMedia(String leaseId, String deviceGbId, String channelGbId,
                                         String offerMediaIp, int localRtpPort, long ssrc,
                                         String transport, String mediaType, int timeoutMs,
                                         java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return inviteLease(leaseId, deviceGbId, channelGbId, localRtpPort, ssrc, transport, mediaType, timeoutMs, trace);
        }
        boolean sendBye(String dialogId, int timeoutMs);
        default boolean sendBye(String dialogId, int timeoutMs,
                                java.util.function.Consumer<MediaSessionGateway.WireStep> trace) {
            return sendBye(dialogId, timeoutMs);
        }
        boolean sendManSrtsp(String dialogId, String method, String extraHeader, int timeoutMs);
        boolean isDeviceRegistered(String deviceGbId);
    }

    private final DeploymentPolicy policy;
    private final Properties deploymentProps;
    private final LogRingBuffer logBuffer;
    private final String instanceId;
    private final String runId;
    private volatile DeviceProtocolGateway.DeviceStateBridge stateBridge;

    private record TcpSourceKey(String ownerId, String upperPeerId, long generation) {}

    private final Map<String, GbDeviceEndpoint> gbDevices = new ConcurrentHashMap<>();
    private final Map<TcpSourceKey, InetSocketAddress> gbDeviceTcpSources = new ConcurrentHashMap<>();
    private final Map<TcpSourceKey, Set<InetSocketAddress>> gbDeviceTcpKnownSources = new ConcurrentHashMap<>();
    private final Map<TcpSourceKey, InetSocketAddress> gbLowerTcpSources = new ConcurrentHashMap<>();
    private final Map<TcpSourceKey, Set<InetSocketAddress>> gbLowerTcpKnownSources = new ConcurrentHashMap<>();
    private final Map<String, OnvifDeviceEndpoint> onvifDevices = new ConcurrentHashMap<>();
    private volatile Map<String, ? extends OnvifClientRuntime> onvifClients;
    private final Map<String, PeerEndpoint> peers = new ConcurrentHashMap<>();
    private final Map<String, GbUpperController> upperControllers = new ConcurrentHashMap<>();
    private final Map<String, SessionMediaBuffer> sessionBuffers = new ConcurrentHashMap<>();
    private final Map<String, ZlmStreamSource> zlmStreams = new ConcurrentHashMap<>();
    private final Map<String, Long> channelStreamLossUntil = new ConcurrentHashMap<>();
    private final AtomicInteger openSocketCount = new AtomicInteger();
    private final AtomicInteger activeWorkerThreads = new AtomicInteger();
    private volatile Function<String, ObjectNode> peerConfigLookup;
    private volatile GbUpperResolver gbUpperResolver;
    private volatile SceneGbUpperResolver sceneGbUpperResolver;
    private volatile ExternalOnvifResolver externalOnvifResolver;
    private final java.util.Set<InetSocketAddress> internalRtspClients = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> internalOnvifSoapCalls = new ConcurrentHashMap<>();

    /** Resolved external ONVIF_DEVICE peer endpoint + protected credentials (never logged or projected). */
    public record ExternalOnvif(
            String sceneId,
            String peerId,
            long revision,
            URI soapUri,
            InetSocketAddress discoveryAddress,
            String username,
            @com.fasterxml.jackson.annotation.JsonIgnore String password,
            boolean digestAuth
    ) {
        @Override public String toString() {
            return "ExternalOnvif[" + peerId + ", revision=" + revision + "]";
        }
    }

    @FunctionalInterface
    public interface ExternalOnvifResolver {
        ExternalOnvif resolve(String sceneId, String peerId);
    }

    public void setExternalOnvifResolver(ExternalOnvifResolver resolver) {
        this.externalOnvifResolver = resolver;
    }

    public ExternalOnvif resolveExternalOnvif(String sceneId, String peerId) {
        var resolver = externalOnvifResolver;
        return resolver == null ? null : resolver.resolve(sceneId, peerId);
    }

    void markInternalRtspClient(InetSocketAddress localAddress) {
        if (localAddress != null) internalRtspClients.add(localAddress);
    }

    void unmarkInternalRtspClient(InetSocketAddress localAddress) {
        if (localAddress != null) internalRtspClients.remove(localAddress);
    }

    boolean isInternalRtspClient(java.net.SocketAddress remoteAddress) {
        return remoteAddress instanceof InetSocketAddress isa && internalRtspClients.contains(isa);
    }

    void enterInternalOnvifSoap(String deviceId) {
        if (deviceId == null) return;
        internalOnvifSoapCalls.compute(deviceId, (k, existing) -> {
            if (existing == null) return new AtomicInteger(1);
            existing.incrementAndGet();
            return existing;
        });
    }

    void leaveInternalOnvifSoap(String deviceId) {
        if (deviceId == null) return;
        internalOnvifSoapCalls.computeIfPresent(deviceId, (k, existing) ->
                existing.decrementAndGet() <= 0 ? null : existing);
    }

    boolean isInternalOnvifSoap(String deviceId) {
        AtomicInteger cnt = deviceId == null ? null : internalOnvifSoapCalls.get(deviceId);
        return cnt != null && cnt.get() > 0;
    }

    /** A single active revision supplies both the destination and its private credential. */
    public record GbUpper(boolean external, String targetRef, String directHost, int directPort,
                          String gbId, String realm,
                          @com.fasterxml.jackson.annotation.JsonIgnore String secret,
                          String transport) {
        public GbUpper {
            transport = (transport == null || transport.isBlank()) ? "UDP" : transport;
        }

        public GbUpper(boolean external, String targetRef, String directHost, int directPort,
                       String gbId, String realm, String secret) {
            this(external, targetRef, directHost, directPort, gbId, realm, secret, "UDP");
        }

        public GbUpper(boolean external, String targetRef, String gbId, String secret) {
            this(external, targetRef, null, 0, gbId, null, secret, "UDP");
        }

        @Override public String toString() { return "GbUpper[credentials redacted]"; }
    }

    @FunctionalInterface
    public interface GbUpperResolver {
        GbUpper resolve(String deviceId, String peerId, String bindingCredentialRef);
    }

    @FunctionalInterface
    public interface SceneGbUpperResolver {
        GbUpper resolve(String sceneId, String upperPeerId, String bindingCredentialRef);
    }

    public void setGbUpperResolver(GbUpperResolver resolver) {
        gbUpperResolver = resolver;
    }

    public void setSceneGbUpperResolver(SceneGbUpperResolver resolver) {
        sceneGbUpperResolver = resolver;
    }

    GbUpper resolveGbUpper(String deviceId, String peerId, String bindingCredentialRef) {
        var resolver = gbUpperResolver;
        return resolver == null ? null : resolver.resolve(deviceId, peerId, bindingCredentialRef);
    }

    GbUpper resolveGbUpperInScene(String sceneId, String upperPeerId, String bindingCredentialRef) {
        var resolver = sceneGbUpperResolver;
        return resolver == null ? null : resolver.resolve(sceneId, upperPeerId, bindingCredentialRef);
    }

    public LoopbackProtocolRegistry(DeploymentPolicy policy, Properties deploymentProps, LogRingBuffer logBuffer) {
        this(policy, deploymentProps, logBuffer, null, null);
    }

    public LoopbackProtocolRegistry(DeploymentPolicy policy, Properties deploymentProps, LogRingBuffer logBuffer,
                                    String instanceId, String runId) {
        this.policy = policy;
        this.deploymentProps = deploymentProps == null ? new Properties() : deploymentProps;
        this.logBuffer = logBuffer;
        this.instanceId = (instanceId != null && !instanceId.isBlank())
                ? instanceId.strip()
                : this.deploymentProps.getProperty("v2.instanceId", "i1");
        this.runId = (runId != null && !runId.isBlank())
                ? runId.strip()
                : "r-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    public DeploymentPolicy policy() { return policy; }
    public Properties deploymentProps() { return deploymentProps; }
    public String instanceId() { return instanceId; }
    public String runId() { return runId; }

    public void attachStateBridge(DeviceProtocolGateway.DeviceStateBridge bridge) {
        this.stateBridge = bridge;
    }

    public DeviceProtocolGateway.DeviceStateBridge stateBridge() {
        return stateBridge;
    }

    public void setPeerConfigLookup(Function<String, ObjectNode> lookup) {
        this.peerConfigLookup = lookup;
    }

    public ObjectNode lookupPeerConfig(String peerId) {
        var fn = peerConfigLookup;
        return fn == null ? null : fn.apply(peerId);
    }

    public void log(String level, String message, ObjectNode target, String sessionId) {
        if (logBuffer != null) logBuffer.append(level, message, target, null, sessionId);
    }

    // ---- Device endpoint tracking ----

    public void registerGbDevice(GbDeviceEndpoint ep) { gbDevices.put(ep.deviceId(), ep); }
    public void unregisterGbDevice(String deviceId) { gbDevices.remove(deviceId); }
    void unregisterGbDevice(GbDeviceEndpoint expected) { gbDevices.remove(expected.deviceId(), expected); }
    public GbDeviceEndpoint gbDevice(String deviceId) { return gbDevices.get(deviceId); }

    void registerGbDeviceTcpSource(String deviceId, String upperPeerId, long generation, InetSocketAddress localAddr) {
        if (deviceId != null && upperPeerId != null && localAddr != null) {
            TcpSourceKey key = new TcpSourceKey(deviceId, upperPeerId, generation);
            gbDeviceTcpSources.put(key, localAddr);
            gbDeviceTcpKnownSources.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(localAddr);
        }
    }

    void unregisterGbDeviceTcpSource(String deviceId, String upperPeerId, long generation) {
        if (deviceId != null && upperPeerId != null) {
            gbDeviceTcpSources.remove(new TcpSourceKey(deviceId, upperPeerId, generation));
        }
    }

    void unregisterGbDeviceTcpSource(String deviceId, String upperPeerId, long generation, InetSocketAddress expected) {
        if (deviceId != null && upperPeerId != null && expected != null) {
            gbDeviceTcpSources.remove(new TcpSourceKey(deviceId, upperPeerId, generation), expected);
        }
    }

    void unregisterAllGbDeviceTcpSources(String deviceId, long generation) {
        gbDeviceTcpSources.keySet().removeIf(k -> k.ownerId().equals(deviceId) && k.generation() == generation);
        gbDeviceTcpKnownSources.keySet().removeIf(k -> k.ownerId().equals(deviceId) && k.generation() == generation);
    }

    InetSocketAddress gbDeviceTcpSource(String deviceId, String upperPeerId, long generation) {
        return (deviceId == null || upperPeerId == null) ? null
                : gbDeviceTcpSources.get(new TcpSourceKey(deviceId, upperPeerId, generation));
    }

    boolean matchesActiveGbDeviceTcpSource(String deviceId, String upperPeerId, long generation, String host, int port) {
        InetSocketAddress src = gbDeviceTcpSource(deviceId, upperPeerId, generation);
        return src != null && src.getAddress() != null && src.getPort() == port
                && src.getAddress().getHostAddress().equals(host);
    }

    boolean matchesGbDeviceTcpSource(String deviceId, String upperPeerId, long generation, String host, int port) {
        if (matchesActiveGbDeviceTcpSource(deviceId, upperPeerId, generation, host, port)) return true;
        if (deviceId == null || upperPeerId == null || host == null) return false;
        Set<InetSocketAddress> known = gbDeviceTcpKnownSources.get(new TcpSourceKey(deviceId, upperPeerId, generation));
        if (known == null) return false;
        for (InetSocketAddress src : known) {
            if (src != null && src.getAddress() != null && src.getPort() == port
                    && src.getAddress().getHostAddress().equals(host)) {
                return true;
            }
        }
        return false;
    }

    void registerGbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation, InetSocketAddress localAddr) {
        if (lowerPeerId != null && upperPeerId != null && localAddr != null) {
            TcpSourceKey key = new TcpSourceKey(lowerPeerId, upperPeerId, generation);
            gbLowerTcpSources.put(key, localAddr);
            gbLowerTcpKnownSources.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(localAddr);
        }
    }

    void unregisterGbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation) {
        if (lowerPeerId != null && upperPeerId != null) {
            gbLowerTcpSources.remove(new TcpSourceKey(lowerPeerId, upperPeerId, generation));
        }
    }

    void unregisterGbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation, InetSocketAddress expected) {
        if (lowerPeerId != null && upperPeerId != null && expected != null) {
            gbLowerTcpSources.remove(new TcpSourceKey(lowerPeerId, upperPeerId, generation), expected);
        }
    }

    void unregisterAllGbLowerTcpSources(String lowerPeerId, long generation) {
        gbLowerTcpSources.keySet().removeIf(k -> k.ownerId().equals(lowerPeerId) && k.generation() == generation);
        gbLowerTcpKnownSources.keySet().removeIf(k -> k.ownerId().equals(lowerPeerId) && k.generation() == generation);
    }

    InetSocketAddress gbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation) {
        return (lowerPeerId == null || upperPeerId == null) ? null
                : gbLowerTcpSources.get(new TcpSourceKey(lowerPeerId, upperPeerId, generation));
    }

    boolean matchesActiveGbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation, String host, int port) {
        InetSocketAddress src = gbLowerTcpSource(lowerPeerId, upperPeerId, generation);
        return src != null && src.getAddress() != null && src.getPort() == port
                && src.getAddress().getHostAddress().equals(host);
    }

    boolean matchesGbLowerTcpSource(String lowerPeerId, String upperPeerId, long generation, String host, int port) {
        if (matchesActiveGbLowerTcpSource(lowerPeerId, upperPeerId, generation, host, port)) return true;
        if (lowerPeerId == null || upperPeerId == null || host == null) return false;
        Set<InetSocketAddress> known = gbLowerTcpKnownSources.get(new TcpSourceKey(lowerPeerId, upperPeerId, generation));
        if (known == null) return false;
        for (InetSocketAddress src : known) {
            if (src != null && src.getAddress() != null && src.getPort() == port
                    && src.getAddress().getHostAddress().equals(host)) {
                return true;
            }
        }
        return false;
    }

    public GbDeviceEndpoint findGbDeviceByGbId(String gbId) {
        return findGbDeviceByGbId(gbId, null);
    }

    public GbDeviceEndpoint findGbDeviceByGbId(String gbId, String upperPeerId) {
        if (gbId == null) return null;
        GbDeviceEndpoint found = null;
        for (GbDeviceEndpoint ep : gbDevices.values()) {
            if (upperPeerId != null && !ep.bindingIdentities().isEmpty() && !ep.bindingIdentities().containsKey(upperPeerId)) continue;
            if (!gbId.equals(upperPeerId == null ? ep.gbId() : ep.gbIdFor(upperPeerId))) continue;
            if (found != null) return null;
            found = ep;
        }
        return found;
    }

    public void registerOnvifDevice(OnvifDeviceEndpoint ep) {
        var previous = onvifDevices.put(ep.deviceId(), ep);
        if (previous != ep) forgetProfiles(previous);
    }

    public void unregisterOnvifDevice(String deviceId) {
        forgetProfiles(onvifDevices.remove(deviceId));
    }

    void unregisterOnvifDevice(OnvifDeviceEndpoint expected) {
        onvifDevices.computeIfPresent(expected.deviceId(), (id, current) -> current == expected ? null : current);
        forgetProfiles(expected);
    }

    private void forgetProfiles(OnvifDeviceEndpoint ep) {
        var clients = onvifClients;
        if (ep != null && clients != null) clients.values().forEach(client -> client.profiles().forget(ep));
    }

    public OnvifDeviceEndpoint onvifDevice(String deviceId) { return onvifDevices.get(deviceId); }
    public List<OnvifDeviceEndpoint> allOnvifDevices() { return new ArrayList<>(onvifDevices.values()); }

    // ---- Peer endpoint tracking ----

    public void registerPeer(PeerEndpoint ep, GbUpperController upperController) {
        peers.put(ep.peerId(), ep);
        if (upperController != null) upperControllers.put(ep.peerId(), upperController);
    }

    interface OnvifClientRuntime {
        LocalOnvifProfiles profiles();
    }

    // The media adapter can also run independently. Once attached, only the peer gateway owns client lifetime.
    void attachOnvifClients(Map<String, ? extends OnvifClientRuntime> clients) {
        onvifClients = java.util.Collections.unmodifiableMap(clients);
    }

    boolean hasOnvifGateway() { return onvifClients != null; }

    LocalOnvifProfiles onvifProfiles(String clientId) {
        var clients = onvifClients;
        var client = clients == null ? null : clients.get(clientId);
        return client == null ? null : client.profiles();
    }

    public void unregisterPeer(String peerId) {
        peers.remove(peerId);
        upperControllers.remove(peerId);
    }

    public PeerEndpoint peer(String peerId) { return peers.get(peerId); }
    public GbUpperController upperController(String peerId) { return upperControllers.get(peerId); }

    // ---- Media session buffers ----

    public SessionMediaBuffer registerSessionBuffer(SessionMediaBuffer buf) {
        sessionBuffers.put(buf.sessionId, buf);
        return buf;
    }

    public SessionMediaBuffer sessionBuffer(String sessionId) {
        return sessionId == null ? null : sessionBuffers.get(sessionId);
    }

    public void removeSessionBuffer(String sessionId) {
        SessionMediaBuffer buf = sessionBuffers.remove(sessionId);
        if (buf != null) buf.markClosed();
    }

    void removeSessionBuffer(SessionMediaBuffer expected) {
        sessionBuffers.remove(expected.sessionId, expected);
        expected.markClosed();
    }

    public void registerZlmStream(ZlmStreamSource source) {
        if (source != null && source.sessionId() != null) {
            zlmStreams.put(source.sessionId(), source);
        }
    }

    public ZlmStreamSource zlmStream(String sessionId) {
        return sessionId == null ? null : zlmStreams.get(sessionId);
    }

    public void removeZlmStream(String sessionId) {
        if (sessionId != null) {
            zlmStreams.remove(sessionId);
        }
    }

    // ---- Fault signals ----

    public void markChannelStreamLoss(String deviceId, String channelId, boolean active) {
        String key = deviceId + "/" + (channelId == null ? "*" : channelId);
        if (active) channelStreamLossUntil.put(key, Long.MAX_VALUE);
        else channelStreamLossUntil.remove(key);
    }

    public boolean isStreamLossActive(String deviceId, String channelId) {
        if (channelStreamLossUntil.containsKey(deviceId + "/*")
                || (channelId != null && channelStreamLossUntil.containsKey(deviceId + "/" + channelId))) {
            return true;
        }
        var bridge = stateBridge;
        if (bridge == null) return false;
        return bridge.isFaultActive(deviceId, channelId, "STREAM_LOSS")
                || bridge.isFaultActive(deviceId, channelId, "NETWORK_LOSS")
                || bridge.isFaultActive(deviceId, channelId, "POWER_LOSS");
    }

    public boolean isNetworkDown(String deviceId) {
        var bridge = stateBridge;
        return bridge != null && (bridge.isFaultActive(deviceId, null, "NETWORK_LOSS")
                || bridge.isFaultActive(deviceId, null, "POWER_LOSS"));
    }

    // ---- Credential secret resolution (never logged) ----

    public String resolveGbPassword(String credentialRef, String targetPeerId) {
        PeerEndpoint localPeer = targetPeerId == null ? null : peers.get(targetPeerId);
        if (localPeer != null && credentialRef == null) return localPeer.password();
        if (policy.isLegacyGbCredential(credentialRef)
                && (targetPeerId == null || localPeer != null && DEFAULT_LOCAL_GB_PASSWORD.equals(localPeer.password()))) {
            return DEFAULT_LOCAL_GB_PASSWORD;
        }
        if (credentialRef != null) {
            return policy.requireCredential(credentialRef, "GB28181", localPeer == null ? "EXTERNAL" : "LOCAL");
        }
        throw V2Exception.unprocessable("MISSING_REFERENCE", "国标上级凭据不可用", "检查上级和绑定凭据");
    }

    public String[] resolveOnvifCredentials(String credentialRef) {
        if (credentialRef == null || credentialRef.isBlank() || "onvif-local-default".equals(credentialRef)) {
            return new String[]{DEFAULT_LOCAL_ONVIF_USER, DEFAULT_LOCAL_ONVIF_PASS};
        }
        String user = deploymentProps.getProperty("v2.credential." + credentialRef + ".username");
        String pass = readPasswordFromProps("v2.credential." + credentialRef + ".passwordFile");
        if (credentialRef.startsWith("onvif-")) {
            String alias = credentialRef.substring(6);
            if (user == null || user.isBlank()) user = deploymentProps.getProperty("onvif." + alias + ".username");
            if (pass == null) pass = readPasswordFromProps("onvif." + alias + ".passwordFile");
        }
        return new String[]{user == null || user.isBlank() ? DEFAULT_LOCAL_ONVIF_USER : user.strip(),
                pass != null ? pass : DEFAULT_LOCAL_ONVIF_PASS};
    }

    private String readPasswordFromProps(String propKey) {
        String path = deploymentProps.getProperty(propKey);
        if (path == null || path.isBlank()) return null;
        try {
            Path p = Path.of(path);
            if (Files.isRegularFile(p) && Files.size(p) <= 4096) {
                return Files.readString(p).stripTrailing();
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ---- Resource accounting for leak-free shutdown verification ----

    public void onSocketOpened() { openSocketCount.incrementAndGet(); }
    public void onSocketClosed() { openSocketCount.updateAndGet(v -> Math.max(0, v - 1)); }
    public int openSocketCount() { return openSocketCount.get(); }

    public void onWorkerStarted() { activeWorkerThreads.incrementAndGet(); }
    public void onWorkerStopped() { activeWorkerThreads.updateAndGet(v -> Math.max(0, v - 1)); }
    public int activeWorkerThreads() { return activeWorkerThreads.get(); }

    public int activeGbDeviceCount() { return gbDevices.size(); }
    public int activeOnvifDeviceCount() { return onvifDevices.size(); }
    public int activePeerCount() { return peers.size(); }
    public int activeSessionBufferCount() { return sessionBuffers.size(); }

    public void clearAll() {
        gbDevices.clear();
        gbDeviceTcpSources.clear();
        gbDeviceTcpKnownSources.clear();
        gbLowerTcpSources.clear();
        gbLowerTcpKnownSources.clear();
        onvifDevices.clear();
        peers.clear();
        upperControllers.clear();
        sessionBuffers.values().forEach(SessionMediaBuffer::markClosed);
        sessionBuffers.clear();
        zlmStreams.clear();
        channelStreamLossUntil.clear();
        internalRtspClients.clear();
        internalOnvifSoapCalls.clear();
    }
}
