package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.onvif.client.Discovery;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ExpiresHeader;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-instance loopback PeerProtocolGateway encapsulating:
 * - Local GB_UPPER (Sip-Proxy 1.8.12 Digest server + independent session table + active SIP Query/PTZ/INVITE/BYE)
 * - Local GB_LOWER (cascade lower registering to one or more GB_UPPER peers with sharedSources)
 * - Local ONVIF_CLIENT (Onvif-Proxy 0.1.4 Discovery.unicast + OnvifClient + PtzClient)
 */
public final class LoopbackPeerProtocolGateway implements PeerProtocolGateway {
    private static final String DEFAULT_REALM = "3402000000";
    private static final int SIP_TIMEOUT_MS = 2000;

    private final LoopbackProtocolRegistry registry;
    private final Map<String, LocalGbUpperRuntime> upperRuntimes = new ConcurrentHashMap<>();
    private final Map<String, LocalGbLowerRuntime> lowerRuntimes = new ConcurrentHashMap<>();
    private final Map<String, LocalOnvifClientRuntime> onvifClients = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger peerNumberSeq = new AtomicInteger(1);

    public LoopbackPeerProtocolGateway(LoopbackProtocolRegistry registry) {
        this.registry = Objects.requireNonNull(registry);
        this.scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "v2-peer-proto");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
    }

    @Override
    public synchronized void startPeer(String peerId, String role, ObjectNode activeConfig, long generation) {
        if (closed.get()) throw new IllegalStateException("PeerProtocolGateway is closed");
        stopPeer(peerId, role, generation);
        switch (role) {
            case "GB_UPPER" -> {
                String serverId = activeConfig.path("gbId").asText("");
                if (!serverId.matches("[0-9]{20}")) {
                    serverId = String.format("3402000000200%07d", peerNumberSeq.getAndIncrement());
                }
                String password = registry.resolveGbPassword(activeConfig.path("credentialRef").asText("gb-local-default"), null);
                int requestedPort = activeConfig.path("network").has("sipPort")
                        ? activeConfig.path("network").path("sipPort").asInt() : 0;
                LocalGbUpperRuntime up = new LocalGbUpperRuntime(peerId, serverId, "127.0.0.1", requestedPort, password, generation);
                upperRuntimes.put(peerId, up);
                registry.registerPeer(up.endpoint(), up);
            }
            case "GB_LOWER" -> {
                String lowerId = activeConfig.path("gbId").asText("");
                if (!lowerId.matches("[0-9]{20}")) {
                    lowerId = String.format("3402000000201%07d", peerNumberSeq.getAndIncrement());
                }
                LocalGbLowerRuntime lo = new LocalGbLowerRuntime(peerId, lowerId, "127.0.0.1", activeConfig, generation);
                lowerRuntimes.put(peerId, lo);
                registry.registerPeer(lo.endpoint(), null);
            }
            case "ONVIF_CLIENT" -> {
                LocalOnvifClientRuntime oc = new LocalOnvifClientRuntime(peerId, activeConfig, generation);
                onvifClients.put(peerId, oc);
                registry.registerPeer(new LoopbackProtocolRegistry.PeerEndpoint(
                        peerId, "ONVIF_CLIENT", "127.0.0.1", 0, "", "", generation), null);
            }
            default -> {
                // External or passive peer role
            }
        }
    }

    @Override
    public synchronized void stopPeer(String peerId, String role, long generation) {
        LocalGbUpperRuntime up = upperRuntimes.remove(peerId);
        if (up != null) up.close();
        LocalGbLowerRuntime lo = lowerRuntimes.remove(peerId);
        if (lo != null) lo.close();
        onvifClients.remove(peerId);
        registry.unregisterPeer(peerId);
    }

    @Override
    public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String peerId, String bindingId, ObjectNode upper, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo == null) {
            ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "本地模拟下级未启动")
                    .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动本地 GB_LOWER");
            return new DeviceProtocolGateway.RegistrationResult("IDLE", "NONE", iss);
        }
        return lo.registerUpper(bindingId, upper, generation);
    }

    @Override
    public void unregisterLowerBinding(String peerId, String bindingId, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null) lo.unregisterUpper(bindingId);
    }

    @Override
    public void setLowerHeartbeatPaused(String peerId, String bindingId, boolean paused, long generation) {
        LocalGbLowerRuntime lo = lowerRuntimes.get(peerId);
        if (lo != null) lo.setHeartbeatPaused(bindingId, paused);
    }

    @Override
    public List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs) {
        LocalOnvifClientRuntime oc = onvifClients.get(peerId);
        if (oc == null) return List.of();
        return oc.discover(targetRef, timeoutMs);
    }

    @Override
    public List<ObjectNode> queryPeer(String sceneId, String peerId, String deviceId, String channelId,
                                      String protocol, String queryType, ObjectNode queryBody) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            if (up == null) return null;
            String targetGbId = resolveGbId(deviceId);
            if (targetGbId == null) return null;
            return up.executeQuery(sceneId, deviceId, targetGbId, channelId, queryType, queryBody);
        }
        if ("ONVIF".equals(protocol)) {
            LocalOnvifClientRuntime oc = onvifClients.get(peerId);
            if (oc == null) return null;
            return oc.executeQuery(sceneId, deviceId, channelId, queryType);
        }
        return null;
    }

    @Override
    public boolean sendRemotePtz(String sceneId, String peerId, String deviceId, String channelId,
                                 String protocol, ObjectNode command) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            if (up == null) return false;
            String devGbId = resolveGbId(deviceId);
            String chGbId = resolveChannelGbId(deviceId, channelId, devGbId);
            if (devGbId == null) return false;
            return up.sendPtz(devGbId, chGbId, command);
        }
        if ("ONVIF".equals(protocol)) {
            LocalOnvifClientRuntime oc = onvifClients.get(peerId);
            if (oc == null) return false;
            return oc.sendPtz(deviceId, channelId, command);
        }
        return false;
    }

    @Override
    public boolean sendRemoteDevice(String sceneId, String peerId, String deviceId,
                                    String protocol, ObjectNode body) {
        if ("GB28181".equals(protocol)) {
            LocalGbUpperRuntime up = upperRuntimes.get(peerId);
            String devGbId = resolveGbId(deviceId);
            if (up == null || devGbId == null) return false;
            if ("REBOOT".equals(body.path("action").asText())) {
                return up.sendReboot(devGbId);
            }
            return true;
        }
        return false;
    }

    private String resolveGbId(String deviceId) {
        if (deviceId == null) return null;
        var ep = registry.gbDevice(deviceId);
        if (ep != null) return ep.gbId();
        var peer = registry.peer(deviceId);
        if (peer != null && !peer.serverId().isBlank()) return peer.serverId();
        return null;
    }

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

    /** Test/inspection helper returning live registration count observed on a local GB_UPPER. */
    public int upperRegisteredCount(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null ? 0 : up.registeredCount();
    }

    public int upperAlarmCount(String peerId) {
        LocalGbUpperRuntime up = upperRuntimes.get(peerId);
        return up == null ? 0 : up.alarmCount();
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (LocalGbUpperRuntime u : List.copyOf(upperRuntimes.values())) u.close();
        upperRuntimes.clear();
        for (LocalGbLowerRuntime l : List.copyOf(lowerRuntimes.values())) l.close();
        lowerRuntimes.clear();
        onvifClients.clear();
        scheduler.shutdownNow();
    }

    // ==================== Multi-Instance Local GB_UPPER Runtime ====================

    private final class LocalGbUpperRuntime implements LoopbackProtocolRegistry.GbUpperController, AutoCloseable {
        record RegisteredClient(String deviceGbId, String host, int port, long expiresAtMs, long lastHeartbeatMs) {}
        record DialogInfo(String dialogId, String callId, String channelGbId, String host, int port,
                          String fromTag, String toTag, long cseq) {}

        final String peerId;
        final String serverId;
        final String bindIp;
        final int sipPort;
        final String password;
        final long generation;
        final DatagramSocket socket;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqSeq = new AtomicLong(1);
        private final AtomicLong snSeq = new AtomicLong(1000);
        private final Map<String, String> issuedNonces = new ConcurrentHashMap<>();
        private final Map<String, RegisteredClient> registrations = new ConcurrentHashMap<>();
        private final Map<LoopbackSipSupport.TxKey, CompletableFuture<Response>> pendingTx = new ConcurrentHashMap<>();
        private final Map<String, CompletableFuture<LoopbackSipSupport.ParsedXml>> pendingXmlBySn = new ConcurrentHashMap<>();
        private final Map<String, DialogInfo> activeDialogs = new ConcurrentHashMap<>();
        private final AtomicInteger receivedAlarms = new AtomicInteger();
        private final Thread rxThread;

        LocalGbUpperRuntime(String peerId, String serverId, String bindIp, int requestedPort, String password, long generation) {
            this.peerId = peerId;
            this.serverId = serverId;
            this.bindIp = bindIp;
            this.password = password;
            this.generation = generation;
            try {
                this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(bindIp), requestedPort));
                this.socket.setReceiveBufferSize(512 * 1024);
                registry.onSocketOpened();
            } catch (IOException ex) {
                throw new IllegalStateException("GB_UPPER UDP bind failed: " + ex.getMessage(), ex);
            }
            this.sipPort = socket.getLocalPort();
            this.rxThread = new Thread(this::receiveLoop, "v2-gb-upper-" + peerId);
            this.rxThread.setDaemon(true);
            this.rxThread.start();
        }

        LoopbackProtocolRegistry.PeerEndpoint endpoint() {
            return new LoopbackProtocolRegistry.PeerEndpoint(peerId, "GB_UPPER", bindIp, sipPort, serverId, password, generation);
        }

        int registeredCount() { return registrations.size(); }
        int alarmCount() { return receivedAlarms.get(); }

        @Override
        public boolean isDeviceRegistered(String deviceGbId) {
            RegisteredClient rc = registrations.get(deviceGbId);
            return rc != null && rc.expiresAtMs() > System.currentTimeMillis();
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
                                CompletableFuture<Response> fut = pendingTx.remove(LoopbackSipSupport.TxKey.of(resp));
                                if (fut != null) fut.complete(resp);
                            }
                        } else if (msg instanceof Request req) {
                            handleRequest(req, src);
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException ignored) {
                // Socket closed.
            } finally {
                pendingTx.values().forEach(f -> f.complete(null));
                pendingTx.clear();
                pendingXmlBySn.values().forEach(f -> f.complete(null));
                pendingXmlBySn.clear();
                registry.onWorkerStopped();
            }
        }

        private void handleRequest(Request req, InetSocketAddress src) throws Exception {
            switch (req.getMethod()) {
                case Request.REGISTER -> handleRegister(req, src);
                case Request.MESSAGE -> handleMessage(req, src);
                default -> sendReply(SipRequestUtils.createResponse(200, req), src);
            }
        }

        private void handleRegister(Request req, InetSocketAddress src) throws Exception {
            String devGbId = LoopbackSipSupport.fromUser(req);
            if (devGbId == null || devGbId.isBlank()) {
                sendReply(SipRequestUtils.createResponse(400, req), src);
                return;
            }
            AuthorizationHeader auth = (AuthorizationHeader) req.getHeader(AuthorizationHeader.NAME);
            if (auth == null) {
                String nonce = DigestServerAuthenticationHelper.generateNonce();
                issuedNonces.put(nonce, devGbId);
                Response challenge = SipRequestUtils.createResponse(Response.UNAUTHORIZED, req);
                challenge.addHeader(SipRequestUtils.createHeader("WWW-Authenticate",
                        "Digest realm=\"" + DEFAULT_REALM + "\", nonce=\"" + nonce + "\", algorithm=MD5, qop=\"auth\""));
                sendReply(challenge, src);
                return;
            }
            String nonce = auth.getNonce();
            boolean validNonce = nonce != null && devGbId.equals(issuedNonces.remove(nonce));
            boolean validDigest = validNonce && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(req, password);
            if (!validDigest) {
                sendReply(SipRequestUtils.createResponse(Response.FORBIDDEN, req), src);
                return;
            }
            int expires = 3600;
            ExpiresHeader eh = (ExpiresHeader) req.getHeader(ExpiresHeader.NAME);
            if (eh != null) expires = eh.getExpires();
            ContactHeader ch = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (ch != null && ch.getExpires() >= 0) expires = ch.getExpires();

            if (expires == 0) {
                registrations.remove(devGbId);
            } else {
                long now = System.currentTimeMillis();
                registrations.put(devGbId, new RegisteredClient(
                        devGbId, src.getAddress().getHostAddress(), src.getPort(), now + expires * 1000L, now));
            }
            Response ok = SipRequestUtils.createResponse(Response.OK, req);
            ok.setHeader(SipRequestUtils.createExpiresHeader(expires));
            sendReply(ok, src);
        }

        private void handleMessage(Request req, InetSocketAddress src) throws Exception {
            sendReply(SipRequestUtils.createResponse(200, req), src);
            if (req.getRawContent() == null || req.getRawContent().length == 0) return;
            LoopbackSipSupport.ParsedXml xml = LoopbackSipSupport.parseManscdpXml(req.getRawContent());
            if ("Notify".equals(xml.root())) {
                if ("Keepalive".equals(xml.cmdType())) {
                    RegisteredClient rc = registrations.get(xml.deviceId());
                    if (rc != null) {
                        registrations.put(xml.deviceId(), new RegisteredClient(
                                rc.deviceGbId(), rc.host(), rc.port(), rc.expiresAtMs(), System.currentTimeMillis()));
                    }
                } else if ("Alarm".equals(xml.cmdType())) {
                    receivedAlarms.incrementAndGet();
                }
            } else if ("Response".equals(xml.root())) {
                CompletableFuture<LoopbackSipSupport.ParsedXml> fut = pendingXmlBySn.remove(xml.sn());
                if (fut != null) fut.complete(xml);
            }
        }

        List<ObjectNode> executeQuery(String sceneId, String deviceId, String targetGbId, String channelId,
                                      String queryType, ObjectNode queryBody) {
            RegisteredClient rc = resolveTargetEndpoint(deviceId, targetGbId);
            if (rc == null) return null;
            String cmdType = switch (queryType) {
                case "CATALOG" -> "Catalog";
                case "DEVICE_INFO" -> "DeviceInfo";
                case "DEVICE_STATUS" -> "DeviceStatus";
                case "RECORDINGS" -> "RecordInfo";
                case "PTZ_STATUS" -> "PTZPosition";
                default -> "DeviceInfo";
            };
            String sn = String.valueOf(snSeq.incrementAndGet());
            String extra = "";
            if ("RecordInfo".equals(cmdType) && queryBody != null && queryBody.has("window")) {
                extra = LoopbackSipSupport.xmlTag("StartTime", queryBody.path("window").path("start").asText())
                        + LoopbackSipSupport.xmlTag("EndTime", queryBody.path("window").path("end").asText());
            }
            String xml = LoopbackSipSupport.manscdp("Query", cmdType, sn, targetGbId, extra);
            CompletableFuture<LoopbackSipSupport.ParsedXml> respFut = new CompletableFuture<>();
            pendingXmlBySn.put(sn, respFut);
            try {
                Response tx = sendMessage(rc, targetGbId, xml);
                if (tx == null || tx.getStatusCode() >= 300) return List.of();
                LoopbackSipSupport.ParsedXml parsed = respFut.get(SIP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (parsed == null) return List.of();
                List<ObjectNode> entries = new ArrayList<>();
                if ("Catalog".equals(cmdType)) {
                    for (Map<String, String> item : parsed.items()) {
                        String chName = item.getOrDefault("Name", "C1");
                        String chGb = item.getOrDefault("DeviceID", targetGbId);
                        ObjectNode e = StrictJson.obj()
                                .put("name", chName)
                                .put("online", !"OFF".equalsIgnoreCase(item.getOrDefault("Status", "ON")))
                                .put("sharedCode", chGb);
                        e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", chName)
                                .put("sceneId", sceneId).put("deviceId", deviceId));
                        entries.add(e);
                    }
                } else if ("RecordInfo".equals(cmdType)) {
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
                                .put("sceneId", sceneId).put("deviceId", deviceId));
                        e.set("segment", seg);
                        entries.add(e);
                    }
                } else {
                    ObjectNode e = StrictJson.obj()
                            .put("name", parsed.fields().getOrDefault("DeviceName", deviceId))
                            .put("online", !"OFFLINE".equalsIgnoreCase(parsed.fields().getOrDefault("Online", "ONLINE")));
                    e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                    entries.add(e);
                }
                return entries;
            } catch (Exception ex) {
                return List.of();
            } finally {
                pendingXmlBySn.remove(sn, respFut);
            }
        }

        boolean sendPtz(String devGbId, String channelGbId, ObjectNode command) {
            RegisteredClient rc = resolveTargetEndpoint(null, devGbId);
            if (rc == null) return false;
            String hex = LoopbackSipSupport.encodeGbPtzHex(command);
            String xml = LoopbackSipSupport.manscdp("Control", "DeviceControl",
                    String.valueOf(snSeq.incrementAndGet()), channelGbId,
                    LoopbackSipSupport.xmlTag("PTZCmd", hex));
            Response resp = sendMessage(rc, channelGbId, xml);
            return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
        }

        boolean sendReboot(String devGbId) {
            RegisteredClient rc = resolveTargetEndpoint(null, devGbId);
            if (rc == null) return false;
            String xml = LoopbackSipSupport.manscdp("Control", "DeviceControl",
                    String.valueOf(snSeq.incrementAndGet()), devGbId,
                    LoopbackSipSupport.xmlTag("TeleBoot", "Boot"));
            Response resp = sendMessage(rc, devGbId, xml);
            return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
        }

        @Override
        public InviteHandle inviteLive(String deviceGbId, String channelGbId, int localRtpPort,
                                       long ssrc, String transport, String mediaType, int timeoutMs) {
            RegisteredClient rc = resolveTargetEndpoint(null, deviceGbId);
            if (rc == null) {
                return new InviteHandle(null, null, null, 0, 0, ssrc, 404, "目标国标设备未在本地上级注册或不可达");
            }
            boolean isAudio = "TALK".equals(mediaType) || "BROADCAST".equals(mediaType);
            int pt = isAudio ? SyntheticMediaCodec.PCMA_PAYLOAD_TYPE : SyntheticMediaCodec.PS_PAYLOAD_TYPE;
            String sName = "REPLAY".equals(mediaType) ? "Playback" : isAudio ? "Talk" : "Play";
            String sdp = "v=0\r\n"
                    + "o=" + serverId + " 0 0 IN IP4 127.0.0.1\r\n"
                    + "s=" + sName + "\r\n"
                    + "c=IN IP4 127.0.0.1\r\n"
                    + "t=0 0\r\n"
                    + "m=" + (isAudio ? "audio " : "video ") + localRtpPort + " RTP/AVP " + pt + "\r\n"
                    + "a=" + (isAudio ? "sendrecv" : "recvonly") + "\r\n"
                    + "a=rtpmap:" + pt + (isAudio ? " PCMA/8000" : " PS/90000") + "\r\n"
                    + "y=" + String.format("%010d", ssrc) + "\r\n";
            try {
                String callId = UUID.randomUUID().toString().replace("-", "") + "@" + bindIp;
                FromDevice from = FromDevice.getInstance(serverId, bindIp, sipPort, "UDP");
                ToDevice to = ToDevice.getInstance(channelGbId, rc.host(), rc.port(), "UDP");
                Request invite = SipRequestBuilderFactory.createInviteRequest(from, to, sdp,
                        channelGbId + ":" + ssrc + "," + serverId + ":0", callId);
                long seq = cseqSeq.incrementAndGet();
                LoopbackSipSupport.assignSequenceAndBranch(invite, seq);
                Response reply = sendAndAwait(invite, rc.host(), rc.port(), Math.max(1000, timeoutMs));
                if (reply == null) {
                    return new InviteHandle(null, callId, rc.host(), 0, pt, ssrc, 408, "SIP INVITE 超时无应答");
                }
                if (reply.getStatusCode() != Response.OK) {
                    return new InviteHandle(null, callId, rc.host(), 0, pt, ssrc, reply.getStatusCode(),
                            "SIP INVITE 被拒绝 (" + reply.getStatusCode() + ")");
                }
                String answerRaw = reply.getRawContent() == null ? "" : new String(reply.getRawContent(), StandardCharsets.US_ASCII);
                LoopbackSipSupport.SimpleSdp ans = answerRaw.isBlank()
                        ? new LoopbackSipSupport.SimpleSdp(rc.host(), 0, pt, ssrc, isAudio ? "audio" : "video", sName, "UDP")
                        : LoopbackSipSupport.parseSimpleSdp(answerRaw);

                // Send real SIP ACK to start media flow
                Request ack = (Request) invite.clone();
                ack.setMethod(Request.ACK);
                ((CSeqHeader) ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
                String toTag = ((ToHeader) reply.getHeader(ToHeader.NAME)).getTag();
                if (toTag != null) ((ToHeader) ack.getHeader(ToHeader.NAME)).setTag(toTag);
                ((ViaHeader) ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
                ack.removeContent();
                sendOnly(ack, rc.host(), rc.port());

                String fromTag = ((FromHeader) invite.getHeader(FromHeader.NAME)).getTag();
                String dialogId = "DLG-" + callId;
                activeDialogs.put(dialogId, new DialogInfo(dialogId, callId, channelGbId, rc.host(), rc.port(),
                        fromTag, toTag, seq));
                return new InviteHandle(dialogId, callId, ans.host(), ans.port(), ans.payloadType(), ssrc, 200, null);
            } catch (Exception ex) {
                return new InviteHandle(null, null, null, 0, pt, ssrc, 500, "SIP INVITE 异常: " + ex.getMessage());
            }
        }

        @Override
        public boolean sendBye(String dialogId, int timeoutMs) {
            DialogInfo dlg = activeDialogs.remove(dialogId);
            if (dlg == null || rtClosed.get()) return false;
            try {
                FromDevice from = FromDevice.getInstance(serverId, bindIp, sipPort, "UDP");
                from.setFromTag(dlg.fromTag());
                ToDevice to = ToDevice.getInstance(dlg.channelGbId(), dlg.host(), dlg.port(), "UDP");
                Request bye = SipRequestBuilderFactory.createByeRequest(from, to, dlg.callId());
                if (dlg.fromTag() != null) ((FromHeader) bye.getHeader(FromHeader.NAME)).setTag(dlg.fromTag());
                if (dlg.toTag() != null) ((ToHeader) bye.getHeader(ToHeader.NAME)).setTag(dlg.toTag());
                LoopbackSipSupport.assignSequenceAndBranch(bye, cseqSeq.incrementAndGet());
                Response resp = sendAndAwait(bye, dlg.host(), dlg.port(), Math.max(500, timeoutMs));
                return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
            } catch (Exception ex) {
                return false;
            }
        }

        @Override
        public boolean sendManSrtsp(String dialogId, String method, String extraHeader, int timeoutMs) {
            DialogInfo dlg = activeDialogs.get(dialogId);
            if (dlg == null || rtClosed.get()) return false;
            try {
                String body = method + " RTSP/1.0\r\nCSeq: " + cseqSeq.incrementAndGet() + "\r\n"
                        + (extraHeader == null || extraHeader.isBlank() ? "" : extraHeader + "\r\n") + "\r\n";
                FromDevice from = FromDevice.getInstance(serverId, bindIp, sipPort, "UDP");
                ToDevice to = ToDevice.getInstance(dlg.channelGbId(), dlg.host(), dlg.port(), "UDP");
                Request info = SipRequestBuilderFactory.createInfoRequest(from, to, body, dlg.callId());
                if (dlg.fromTag() != null) ((FromHeader) info.getHeader(FromHeader.NAME)).setTag(dlg.fromTag());
                if (dlg.toTag() != null) ((ToHeader) info.getHeader(ToHeader.NAME)).setTag(dlg.toTag());
                info.setContent(body.getBytes(StandardCharsets.US_ASCII),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSRTSP"));
                LoopbackSipSupport.assignSequenceAndBranch(info, cseqSeq.incrementAndGet());
                Response resp = sendAndAwait(info, dlg.host(), dlg.port(), Math.max(500, timeoutMs));
                return resp != null && resp.getStatusCode() >= 200 && resp.getStatusCode() < 300;
            } catch (Exception ex) {
                return false;
            }
        }

        private RegisteredClient resolveTargetEndpoint(String deviceId, String targetGbId) {
            RegisteredClient rc = registrations.get(targetGbId);
            if (rc != null) return rc;
            var ep = deviceId != null ? registry.gbDevice(deviceId) : registry.findGbDeviceByGbId(targetGbId);
            if (ep != null) {
                return new RegisteredClient(ep.gbId(), ep.bindIp(), ep.sipPort(),
                        System.currentTimeMillis() + 60_000L, System.currentTimeMillis());
            }
            return null;
        }

        private Response sendMessage(RegisteredClient rc, String targetGbId, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(serverId, bindIp, sipPort, "UDP");
                ToDevice to = ToDevice.getInstance(targetGbId, rc.host(), rc.port(), "UDP");
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + bindIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                return sendAndAwait(req, rc.host(), rc.port(), SIP_TIMEOUT_MS);
            } catch (Exception ex) {
                return null;
            }
        }

        private Response sendAndAwait(Request req, String host, int port, int timeoutMs) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            CompletableFuture<Response> fut = new CompletableFuture<>();
            pendingTx.put(key, fut);
            try {
                sendOnly(req, host, port);
                return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                return null;
            } finally {
                pendingTx.remove(key, fut);
            }
        }

        private void sendOnly(Request req, String host, int port) throws IOException {
            byte[] bytes = LoopbackSipSupport.encodeSip(req);
            socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(host), port));
        }

        private void sendReply(Response resp, InetSocketAddress dest) {
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(resp);
                socket.send(new DatagramPacket(bytes, bytes.length, dest));
            } catch (IOException ignored) {}
        }

        @Override
        public void close() {
            if (!rtClosed.compareAndSet(false, true)) return;
            activeDialogs.clear();
            registrations.clear();
            issuedNonces.clear();
            if (!socket.isClosed()) {
                socket.close();
                registry.onSocketClosed();
            }
        }
    }

    // ==================== Cascade Local GB_LOWER Runtime ====================

    private final class LocalGbLowerRuntime implements AutoCloseable {
        final String peerId;
        final String lowerGbId;
        final String bindIp;
        final int sipPort;
        final ObjectNode activeConfig;
        final long generation;
        final DatagramSocket socket;
        private final AtomicBoolean rtClosed = new AtomicBoolean();
        private final AtomicLong cseqSeq = new AtomicLong(1);
        private final AtomicLong snSeq = new AtomicLong(2000);
        private final Map<LoopbackSipSupport.TxKey, CompletableFuture<Response>> pendingTx = new ConcurrentHashMap<>();
        private final Map<String, LowerBinding> bindings = new ConcurrentHashMap<>();
        private final Thread rxThread;

        private final class LowerBinding {
            final String bindingId;
            final String upperPeerId;
            final String host;
            final int port;
            final String serverId;
            final String password;
            final String callId = UUID.randomUUID().toString().replace("-", "") + "@127.0.0.1";
            volatile boolean registered;
            volatile boolean manualOff;
            volatile boolean heartbeatPaused;
            volatile ScheduledFuture<?> keepaliveTask;

            LowerBinding(String bindingId, String upperPeerId, String host, int port, String serverId, String password) {
                this.bindingId = bindingId;
                this.upperPeerId = upperPeerId;
                this.host = host;
                this.port = port;
                this.serverId = serverId;
                this.password = password;
            }

            void cancelKeepalive() {
                ScheduledFuture<?> f = keepaliveTask;
                keepaliveTask = null;
                if (f != null) f.cancel(false);
            }
        }

        LocalGbLowerRuntime(String peerId, String lowerGbId, String bindIp, ObjectNode activeConfig, long generation) {
            this.peerId = peerId;
            this.lowerGbId = lowerGbId;
            this.bindIp = bindIp;
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
            try {
                this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(bindIp), 0));
                registry.onSocketOpened();
            } catch (IOException ex) {
                throw new IllegalStateException("GB_LOWER UDP bind failed: " + ex.getMessage(), ex);
            }
            this.sipPort = socket.getLocalPort();
            this.rxThread = new Thread(this::receiveLoop, "v2-gb-lower-" + peerId);
            this.rxThread.setDaemon(true);
            this.rxThread.start();
        }

        LoopbackProtocolRegistry.PeerEndpoint endpoint() {
            return new LoopbackProtocolRegistry.PeerEndpoint(peerId, "GB_LOWER", bindIp, sipPort, lowerGbId, "", generation);
        }

        DeviceProtocolGateway.RegistrationResult registerUpper(String bindingId, ObjectNode upper, long gen) {
            String upperPeerId = upper != null && upper.has("peerId") ? upper.path("peerId").asText() : findFirstUpperPeerId();
            LoopbackProtocolRegistry.PeerEndpoint target = upperPeerId == null ? null : registry.peer(upperPeerId);
            if (target == null || target.sipPort() <= 0) {
                ObjectNode iss = StrictJson.obj().put("code", "UNREACHABLE").put("message", "级联目标上级未运行: " + upperPeerId)
                        .put("phase", "SIGNAL").put("retryable", true).put("next", "先启动目标 GB_UPPER");
                return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE", iss);
            }
            String pwd = registry.resolveGbPassword(upper != null ? upper.path("credentialRef").asText(null) : null, upperPeerId);
            LowerBinding lb = bindings.computeIfAbsent(bindingId,
                    k -> new LowerBinding(bindingId, upperPeerId, target.bindIp(), target.sipPort(), target.serverId(), pwd));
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

        private String findFirstUpperPeerId() {
            JsonNode ups = activeConfig.path("uppers");
            return ups.isArray() && ups.size() > 0 ? ups.get(0).path("peerId").asText(null) : null;
        }

        private DeviceProtocolGateway.RegistrationResult doRegister(LowerBinding lb, int expires) {
            try {
                Request req = buildReg(lb, expires);
                Response resp = sendAndAwait(req, lb.host, lb.port);
                if (resp != null && (resp.getStatusCode() == Response.UNAUTHORIZED
                        || resp.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    Request authReq = buildReg(lb, expires);
                    Header auth = LoopbackSipSupport.buildDigestAuthorization(authReq, resp, lowerGbId, lb.password);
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
                                String.valueOf(snSeq.incrementAndGet()), lowerGbId, LoopbackSipSupport.xmlTag("Status", "OK"));
                        sendXml(lb, xml);
                    }, 500, 3000, TimeUnit.MILLISECONDS);
                    return new DeviceProtocolGateway.RegistrationResult("REGISTERED", lb.heartbeatPaused ? "PAUSED" : "FRESH", null);
                }
                lb.registered = false;
                return new DeviceProtocolGateway.RegistrationResult("REJECTED", "NONE",
                        StrictJson.obj().put("code", "AUTH_FAILED").put("message", "上级拒绝下级注册 (" + resp.getStatusCode() + ")")
                                .put("phase", "SIGNAL").put("retryable", false).put("next", "检查下级凭据"));
            } catch (Exception ex) {
                lb.registered = false;
                return new DeviceProtocolGateway.RegistrationResult("RECONNECTING", "NONE",
                        StrictJson.obj().put("code", "UNREACHABLE").put("message", ex.getMessage())
                                .put("phase", "SIGNAL").put("retryable", true).put("next", "重试注册"));
            }
        }

        private Request buildReg(LowerBinding lb, int expires) throws Exception {
            FromDevice from = FromDevice.getInstance(lowerGbId, bindIp, sipPort, "UDP");
            ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, "UDP");
            Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, lb.callId);
            ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(lowerGbId, lb.host + ":" + lb.port));
            ContactHeader ch = (ContactHeader) req.getHeader(ContactHeader.NAME);
            if (ch != null) ch.setExpires(expires);
            LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
            return req;
        }

        private void sendXml(LowerBinding lb, String xml) {
            try {
                FromDevice from = FromDevice.getInstance(lowerGbId, bindIp, sipPort, "UDP");
                ToDevice to = ToDevice.getInstance(lb.serverId, lb.host, lb.port, "UDP");
                Request req = SipRequestBuilderFactory.createMessageRequest(from, to, xml,
                        UUID.randomUUID().toString().replace("-", "") + "@" + bindIp);
                req.setContent(xml.getBytes(StandardCharsets.UTF_8),
                        SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
                LoopbackSipSupport.assignSequenceAndBranch(req, cseqSeq.incrementAndGet());
                sendAndAwait(req, lb.host, lb.port);
            } catch (Exception ignored) {}
        }

        private Response sendAndAwait(Request req, String host, int port) throws Exception {
            LoopbackSipSupport.TxKey key = LoopbackSipSupport.TxKey.of(req);
            CompletableFuture<Response> fut = new CompletableFuture<>();
            pendingTx.put(key, fut);
            try {
                byte[] bytes = LoopbackSipSupport.encodeSip(req);
                socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(host), port));
                return fut.get(SIP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                return null;
            } finally {
                pendingTx.remove(key, fut);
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
                                CompletableFuture<Response> fut = pendingTx.remove(LoopbackSipSupport.TxKey.of(resp));
                                if (fut != null) fut.complete(resp);
                            }
                        } else if (msg instanceof Request req) {
                            handleInbound(req, src);
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException ignored) {
            } finally {
                pendingTx.values().forEach(f -> f.complete(null));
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
            if (!rtClosed.compareAndSet(false, true)) return;
            for (LowerBinding lb : List.copyOf(bindings.values())) lb.cancelKeepalive();
            bindings.clear();
            if (!socket.isClosed()) {
                socket.close();
                registry.onSocketClosed();
            }
        }
    }

    // ==================== Local ONVIF_CLIENT Runtime (Onvif-Proxy 0.1.4) ====================

    private final class LocalOnvifClientRuntime {
        final String peerId;
        final ObjectNode activeConfig;
        final long generation;

        LocalOnvifClientRuntime(String peerId, ObjectNode activeConfig, long generation) {
            this.peerId = peerId;
            this.activeConfig = activeConfig.deepCopy();
            this.generation = generation;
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

        List<ObjectNode> executeQuery(String sceneId, String deviceId, String channelId, String queryType) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            if (ep == null || registry.isNetworkDown(deviceId)) return List.of();
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            List<ObjectNode> entries = new ArrayList<>();
            try {
                switch (queryType) {
                    case "PROFILES", "CATALOG" -> {
                        URI mediaUri = client.mediaService(ep.soapUri(), creds);
                        for (OnvifClient.Profile p : client.profiles(mediaUri, creds)) {
                            ObjectNode e = StrictJson.obj()
                                    .put("name", p.name())
                                    .put("online", true)
                                    .put("profileToken", p.token());
                            e.set("target", StrictJson.obj().put("kind", "CHANNEL").put("id", channelId)
                                    .put("sceneId", sceneId).put("deviceId", deviceId));
                            entries.add(e);
                        }
                    }
                    case "PTZ_STATUS" -> {
                        Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                        URI ptzUri = svcs.get(PtzClient.SERVICE);
                        if (ptzUri != null) {
                            PtzClient ptzClient = new PtzClient(client, ptzUri);
                            String token = profileTokenForChannel(ep, channelId);
                            PtzClient.Status st = ptzClient.status(token, creds);
                            double panDeg = Math.max(0.0, Math.min(360.0, (st.position().pan() + 1.0) * 180.0));
                            double tiltDeg = Math.max(-90.0, Math.min(90.0, st.position().tilt() * 90.0));
                            double zoom = Math.max(1.0, Math.min(40.0, 1.0 + st.position().zoom() * 39.0));
                            ObjectNode e = StrictJson.obj().put("name", deviceId).put("online", true);
                            e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                            ObjectNode ptzNode = StrictJson.obj()
                                    .put("moving", !"IDLE".equalsIgnoreCase(st.panTiltState()))
                                    .put("direction", "STOP")
                                    .put("speed", 0.0);
                            ptzNode.set("pose", StrictJson.obj().put("panDeg", panDeg).put("tiltDeg", tiltDeg).put("zoom", zoom));
                            ptzNode.putArray("presets");
                            e.set("pose", ptzNode);
                            entries.add(e);
                        }
                    }
                    default -> {
                        OnvifClient.DeviceInfo info = client.deviceInformation(ep.soapUri(), creds);
                        ObjectNode e = StrictJson.obj()
                                .put("name", info.model() + " (" + info.serial() + ")")
                                .put("online", true);
                        e.set("target", StrictJson.obj().put("kind", "DEVICE").put("id", deviceId).put("sceneId", sceneId));
                        entries.add(e);
                    }
                }
            } catch (Exception ignored) {}
            return entries;
        }

        boolean sendPtz(String deviceId, String channelId, ObjectNode command) {
            LoopbackProtocolRegistry.OnvifDeviceEndpoint ep = registry.onvifDevice(deviceId);
            if (ep == null || registry.isNetworkDown(deviceId)) return false;
            OnvifClient client = new OnvifClient(Duration.ofSeconds(2), ep.digestAuth());
            OnvifClient.Credentials creds = new OnvifClient.Credentials(ep.username(), ep.password());
            try {
                Map<String, URI> svcs = client.services(ep.soapUri(), creds);
                URI ptzUri = svcs.get(PtzClient.SERVICE);
                if (ptzUri == null) return false;
                PtzClient ptzClient = new PtzClient(client, ptzUri);
                String token = profileTokenForChannel(ep, channelId);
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
                            command.path("presetId").asText("P1"), command.path("name").asText("Preset"), creds);
                    case "CALL_PRESET" -> ptzClient.gotoPreset(token, command.path("presetId").asText("P1"), creds);
                    case "DELETE_PRESET" -> ptzClient.removePreset(token, command.path("presetId").asText("P1"), creds);
                    default -> ptzClient.stop(token, true, true, creds);
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }

        private String profileTokenForChannel(LoopbackProtocolRegistry.OnvifDeviceEndpoint ep, String channelId) {
            if (ep.mainRtspByChannel().isEmpty()) return "main";
            String first = ep.mainRtspByChannel().keySet().iterator().next();
            return first.equals(channelId) ? "main" : channelId + "_main";
        }
    }
}
