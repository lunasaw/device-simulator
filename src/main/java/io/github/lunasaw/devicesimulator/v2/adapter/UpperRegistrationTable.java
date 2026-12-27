package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackSipSupport.ParsedXml;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackSipSupport.TxKey;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway.Launch;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway.UpperEvent;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.address.SipURI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ContentTypeHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.ExtensionHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * One local GB upper, one generation. A route is a capability for a specific lease, never just a GB code.
 * The receiver, expiry task and readers share the same lock. Observations are queued by the runtime and
 * dispatched outside this lock, so a caller waiting for a SIP reply cannot block that reply.
 */
final class UpperRegistrationTable {
    record RegisteredClient(String deviceGbId, InetSocketAddress source, String leaseId, String connectionId) {
        RegisteredClient(String deviceGbId, InetSocketAddress source, String leaseId) {
            this(deviceGbId, source, leaseId, null);
        }
        String host() { return source.getAddress().getHostAddress(); }
        int port() { return source.getPort(); }
    }

    @FunctionalInterface
    interface Reply {
        void send(Response response, InetSocketAddress source) throws IOException;
    }

    private record Transaction(TxKey key, InetSocketAddress source, String connectionId) {}
    private record CachedReply(String fingerprint, Response response, long deadline) {}
    private record Challenge(Transaction issuedFor, String device, String requestUri, String leaseId, long deadline) {}
    private record Alarm(String leaseId, String sn, String channel) {}

    private static final int MAX_RECENT = 2048;
    private static final long TRANSACTION_MS = 32_000;
    private static final long NONCE_MS = 60_000;

    private final String peerId;
    private final String serverId;
    private final long generation;
    private final Launch launch;
    private final Clock clock;
    private final DeploymentPolicy policy;
    private final String transport;
    private final String realm;
    private final String responsePolicy;
    private final boolean digest;
    private final boolean allowlist;
    private final boolean allowRemoteOpen;
    private final Consumer<UpperEvent> observations;
    private final Consumer<RegisteredClient> retired;
    private final Predicate<String> connectionAlive;
    private final Map<String, Lease> byDevice = new LinkedHashMap<>();
    private final Map<Transaction, CachedReply> replies = new LinkedHashMap<>();
    private final Map<String, Challenge> challenges = new LinkedHashMap<>();
    private final Map<Alarm, Long> alarms = new LinkedHashMap<>();
    private int alarmCount;
    private boolean closed;

    UpperRegistrationTable(String peerId, String serverId, long generation, ObjectNode config, Launch launch,
                           LoopbackProtocolRegistry registry, Clock clock, Consumer<UpperEvent> observations,
                           Consumer<RegisteredClient> retired) {
        this(peerId, serverId, generation, config, launch, registry, clock, observations, retired, id -> true);
    }

    UpperRegistrationTable(String peerId, String serverId, long generation, ObjectNode config, Launch launch,
                           LoopbackProtocolRegistry registry, Clock clock, Consumer<UpperEvent> observations,
                           Consumer<RegisteredClient> retired, Predicate<String> connectionAlive) {
        this.peerId = peerId;
        this.serverId = serverId;
        this.generation = generation;
        this.launch = launch;
        this.clock = clock;
        this.observations = observations;
        this.retired = retired;
        this.connectionAlive = connectionAlive == null ? id -> true : connectionAlive;
        policy = registry.policy();
        if (generation < 1 || launch == null || launch.sceneId() == null || launch.sceneId().isBlank()
                || launch.runId() == null || launch.runId().isBlank()) {
            throw V2Exception.invalidInput("缺少上级运行身份或代次", "/");
        }
        this.transport = config.path("network").path("transport").asText("UDP");
        if (!"UDP".equals(transport) && !"TCP".equals(transport)) {
            throw V2Exception.unprocessable("UNSUPPORTED", "不支持的上级 SIP 传输: " + transport, "请选择 UDP 或 TCP");
        }
        realm = config.path("realm").asText(serverId.substring(0, 10));
        if (realm.isBlank() || realm.length() > 64 || realm.chars().anyMatch(c -> Character.isISOControl(c) || c == '"' || c == '\\')) {
            throw V2Exception.invalidInput("国标域不能包含控制字符或引号", "/realm");
        }
        responsePolicy = config.path("responsePolicy").asText("STANDARD");
        if (!Set.of("STANDARD", "REJECT_AUTH", "REJECT_BUSY").contains(responsePolicy)) {
            throw V2Exception.invalidInput("上级应答策略无效", "/responsePolicy");
        }
        String registrationPolicy = config.path("registrationPolicy").asText("OPEN");
        allowlist = "ALLOWLIST".equals(registrationPolicy);
        allowRemoteOpen = Boolean.parseBoolean(registry.deploymentProps().getProperty("v2.allowOpenRegistration"));
        if (allowlist) {
            if (config.path("allowlistRef").asText("").isBlank() || launch.allowedGbIds().isEmpty()
                    || !launch.allowedGbIds().stream().allMatch(UpperRegistrationTable::isGbId)) {
                throw V2Exception.unprocessable("MISSING_REFERENCE", "上级准入清单不可用", "检查准入清单");
            }
        } else if (!"OPEN".equals(registrationPolicy) || config.has("allowlistRef")) {
            throw V2Exception.invalidInput("上级注册准入策略无效", "/registrationPolicy");
        }
        String mode = config.path("authMode").asText("DIGEST");
        digest = "DIGEST".equals(mode);
        if (digest) {
            if (launch.secret() == null || launch.secret().isBlank()) {
                throw V2Exception.unprocessable("MISSING_REFERENCE", "缺少上级认证凭据", "检查本地凭据或凭据引用");
            }
        } else if (!"NONE".equals(mode) || launch.secret() != null || config.has("credentialRef")
                || config.has("password") || config.path("passwordConfigured").asBoolean()) {
            throw V2Exception.invalidInput("上级鉴权配置冲突", "/authMode");
        } else if (!Boolean.parseBoolean(registry.deploymentProps().getProperty("v2.allowNoAuth"))) {
            throw V2Exception.targetDenied("部署不允许免鉴权注册");
        }
    }

    private static final class Lease {
        final RegisteredClient route;
        final String bindingId;
        final String temporaryId = "dyn-" + UUID.randomUUID();
        final String callId;
        long sequence;
        long expiresAt;
        long lastInteraction;
        long lastHeartbeat;
        int alarms;
        String state = "REGISTERED";
        Boolean catalogComplete;
        List<ObjectNode> catalogChannels = List.of();
        long catalogQuerySeq;

        Lease(String device, String bindingId, Transaction tx) {
            this.route = new RegisteredClient(device, tx.source(), "lease-" + UUID.randomUUID(), tx.connectionId());
            this.bindingId = bindingId;
            this.callId = tx.key().callId();
        }

        boolean active() { return "REGISTERED".equals(state); }
    }

    String transport() { return transport; }

    synchronized void onConnectionClosed(String connectionId) {
        if (closed || connectionId == null || !"TCP".equals(transport)) return;
        long now = clock.millis();
        for (Lease row : byDevice.values()) {
            if (row.active() && connectionId.equals(row.route.connectionId())) {
                terminate(row, "EXPIRED");
                observe(row.route.deviceGbId(), row, "EXPIRED", 0, now, row.route.leaseId());
            }
        }
        challenges.values().removeIf(c -> connectionId.equals(c.issuedFor().connectionId()));
        replies.keySet().removeIf(tx -> connectionId.equals(tx.connectionId()));
    }

    synchronized RegisteredClient route(String device) {
        Lease row = byDevice.get(device);
        if (row == null || closed) return null;
        expire(row, clock.millis());
        return row.active() && allowed(row.route.source(), device) ? row.route : null;
    }

    synchronized RegisteredClient routeByLease(String leaseId) {
        if (closed || leaseId == null || leaseId.isBlank()) return null;
        long now = clock.millis();
        for (Lease row : byDevice.values()) {
            if (!leaseId.equals(row.route.leaseId())) continue;
            expire(row, now);
            return row.active() && allowed(row.route.source(), row.route.deviceGbId()) ? row.route : null;
        }
        return null;
    }

    synchronized RegisteredClient routeByTemporaryId(String temporaryId) {
        if (closed || temporaryId == null || temporaryId.isBlank()) return null;
        long now = clock.millis();
        for (Lease row : byDevice.values()) {
            if (!temporaryId.equals(row.temporaryId)) continue;
            expire(row, now);
            return row.active() && allowed(row.route.source(), row.route.deviceGbId()) ? row.route : null;
        }
        return null;
    }

    synchronized String temporaryIdFor(RegisteredClient client) {
        if (client == null) return null;
        Lease row = byDevice.get(client.deviceGbId());
        return row != null && client.equals(row.route) ? row.temporaryId : null;
    }

    synchronized void updateCatalog(RegisteredClient client, long querySeq, List<ObjectNode> channels, boolean complete) {
        if (closed || client == null) return;
        Lease row = byDevice.get(client.deviceGbId());
        if (row == null) return;
        expire(row, clock.millis());
        if (!row.active() || !client.equals(row.route)) return;
        if (querySeq < row.catalogQuerySeq) return;
        row.catalogQuerySeq = querySeq;
        row.catalogComplete = complete;
        row.catalogChannels = channels == null ? List.of() : channels.stream().map(ObjectNode::deepCopy).toList();
    }

    synchronized void clearCatalog(RegisteredClient client) {
        if (closed || client == null) return;
        Lease row = byDevice.get(client.deviceGbId());
        if (row == null || !client.equals(row.route)) return;
        row.catalogChannels = List.of();
        row.catalogComplete = null;
    }

    synchronized String confirmedChannelCode(RegisteredClient client, String channelId, String sharedCode) {
        if (closed || client == null) return null;
        Lease row = byDevice.get(client.deviceGbId());
        if (row == null) return null;
        expire(row, clock.millis());
        if (!row.active() || !client.equals(row.route) || !allowed(row.route.source(), row.route.deviceGbId())) return null;
        String match = null;
        for (ObjectNode entry : row.catalogChannels) {
            String id = entry.at("/target/id").asText("");
            String code = entry.path("sharedCode").asText("");
            if (!isGbId(code)) continue;
            boolean byChannel = channelId != null && (channelId.equals(id) || channelId.equals(code));
            boolean byShared = sharedCode != null && sharedCode.equals(code);
            if (channelId != null && sharedCode != null) {
                if (!byChannel || !byShared) continue;
            } else if (channelId != null) {
                if (!byChannel) continue;
            } else if (sharedCode != null) {
                if (!byShared) continue;
            } else {
                continue;
            }
            if (match != null && !match.equals(code)) return null;
            match = code;
        }
        return match;
    }

    synchronized boolean current(RegisteredClient client) {
        return client != null && client.equals(route(client.deviceGbId()));
    }

    synchronized int registeredCount() {
        expire();
        return (int) byDevice.values().stream().filter(Lease::active).count();
    }

    synchronized int alarmCount() { return alarmCount; }

    synchronized List<ObjectNode> registrations() {
        expire();
        return byDevice.values().stream().map(this::snapshot).toList();
    }

    private ObjectNode snapshot(Lease row) {
        RegisteredClient client = row.route;
        String expiry = utc(row.expiresAt);
        int channelsCount = row.active() && row.catalogComplete != null ? row.catalogChannels.size() : 0;
        ObjectNode result = StrictJson.obj().put("origin", "DYNAMIC_EXTERNAL").put("runId", launch.runId())
                .put("upperGeneration", generation).put("upperPeerId", peerId).put("leaseId", client.leaseId())
                .put("deviceGbId", client.deviceGbId()).put("transport", transport).put("authenticated", digest)
                .put("expiresAt", expiry).put("lastInteractionAt", utc(row.lastInteraction))
                .put("channelCount", channelsCount).put("alarmCount", row.alarms);
        result.putObject("remoteAddress").put("ip", client.host()).put("port", client.port());
        result.putObject("target").put("kind", "PEER").put("id", row.temporaryId)
                .put("sceneId", launch.sceneId()).put("generation", generation).put("protocol", "GB28181")
                .put("bindingId", row.bindingId);
        String heartbeat = "EXPIRED".equals(row.state) ? "STALE" : row.active() && row.lastHeartbeat > 0 ? "FRESH" : "NONE";
        ObjectNode state = result.putObject("state").put("bindingId", row.bindingId).put("peerId", peerId)
                .put("generation", generation).put("upperGeneration", generation).put("gbId", client.deviceGbId())
                .put("state", row.state).put("heartbeat", heartbeat).put("leaseId", client.leaseId())
                .put("transport", transport).put("expiresAt", expiry).put("lastAckAt", utc(row.lastInteraction));
        state.putArray("sharedChannels");
        if (row.lastHeartbeat > 0) {
            result.put("lastHeartbeatAt", utc(row.lastHeartbeat));
            state.put("lastHeartbeatAt", utc(row.lastHeartbeat));
        }
        if (!row.active()) {
            result.put("catalogComplete", false).putArray("catalogChannels");
        } else if (row.catalogComplete != null) {
            result.put("catalogComplete", row.catalogComplete);
            var arr = result.putArray("catalogChannels");
            for (ObjectNode entry : row.catalogChannels) {
                arr.add(entry.deepCopy());
            }
        }
        if ("EXPIRED".equals(row.state)) {
            state.putObject("issue").put("code", "EXPIRED").put("phase", "REGISTER").put("retryable", true)
                    .put("message", "上级注册租约已过期").put("next", "重新注册后再操作");
        }
        return result;
    }

    synchronized void expire() {
        long now = clock.millis();
        byDevice.values().forEach(row -> expire(row, now));
        challenges.values().removeIf(challenge -> challenge.deadline() <= now);
        replies.values().removeIf(reply -> reply.deadline() <= now);
        alarms.values().removeIf(deadline -> deadline <= now);
    }

    private void expire(Lease row, long now) {
        if (!row.active()) return;
        boolean deadTcp = "TCP".equals(transport) && row.route.connectionId() != null
                && !connectionAlive.test(row.route.connectionId());
        if (row.expiresAt <= now || deadTcp) {
            terminate(row, "EXPIRED");
            observe(row.route.deviceGbId(), row, "EXPIRED", 0, deadTcp ? now : row.expiresAt, row.route.leaseId());
        }
    }

    private void terminate(Lease row, String state) {
        row.state = state;
        row.catalogChannels = List.of();
        row.catalogComplete = Boolean.FALSE;
        retired.accept(row.route);
        challenges.values().removeIf(c -> row.route.leaseId().equals(c.leaseId()));
        alarms.keySet().removeIf(a -> row.route.leaseId().equals(a.leaseId()));
    }

    private static String utc(long millis) { return Instant.ofEpochMilli(millis).toString(); }

    private void observe(String device, Lease row, String method, int status, long now, String correlation) {
        observations.accept(new UpperEvent(launch.sceneId(), launch.runId(), peerId, generation,
                isGbId(device) ? device : null, row == null ? null : row.route.leaseId(), row == null ? null : row.bindingId,
                method, status, status == 0 ? "LOCAL" : "SENT", utc(now), correlation, row == null ? null : row.temporaryId));
    }

    private static boolean coordinate(String value, int maximum) {
        if (value == null) return false;
        try { return Math.abs(Double.parseDouble(value)) <= maximum; }
        catch (NumberFormatException invalid) { return false; }
    }

    private static boolean isGbId(String value) {
        return value != null && value.matches("[0-9]{20}");
    }

    private boolean allowed(InetSocketAddress source, String device) {
        return source.getAddress() != null && source.getPort() > 0 && policy.isHostAllowed(source.getAddress().getHostAddress())
                && isGbId(device) && !serverId.equals(device)
                && (allowlist ? launch.allowedGbIds().contains(device) : source.getAddress().isLoopbackAddress() || allowRemoteOpen);
    }

    private static <K, V> void remember(Map<K, V> entries, K key, V value) {
        if (entries.size() >= MAX_RECENT) entries.remove(entries.keySet().iterator().next());
        entries.put(key, value);
    }

    /** Only an exact retransmission from the original socket/connection can reuse a response. */
    synchronized void handle(Request request, InetSocketAddress source, String fingerprint, Reply sender,
                             BiPredicate<RegisteredClient, ParsedXml> business) throws Exception {
        handle(request, source, null, fingerprint, sender, business);
    }

    synchronized void handle(Request request, InetSocketAddress source, String connectionId, String fingerprint,
                             Reply sender, BiPredicate<RegisteredClient, ParsedXml> business) throws Exception {
        if (closed || Request.ACK.equals(request.getMethod())) return;
        long now = clock.millis();
        Transaction tx = new Transaction(TxKey.of(request), source, connectionId);
        Inbound in = new Inbound(request, tx, fingerprint, sender, now);
        CachedReply cached = replies.get(tx);
        if (cached != null && cached.deadline() > now) {
            if (cached.fingerprint().equals(in.fingerprint)) {
                sender.send(cached.response(), source);
            } else {
                sender.send(SipRequestUtils.createResponse(Response.FORBIDDEN, request), source);
            }
            return;
        }
        if (Request.REGISTER.equals(request.getMethod())) {
            in.register();
        } else if (Request.MESSAGE.equals(request.getMethod())) {
            in.message(business);
        } else if (Request.NOTIFY.equals(request.getMethod())) {
            in.notifyEvent();
        } else {
            in.reply(Response.NOT_IMPLEMENTED);
        }
    }

    private final class Inbound {
        private final Request request;
        private final Transaction tx;
        private final Reply sender;
        private final long now;
        private final String fingerprint;
        private final String device;
        private final String correlation;
        private final Lease previous;

        Inbound(Request request, Transaction tx, String fingerprint, Reply sender, long now) {
            this.request = request;
            this.tx = tx;
            this.sender = sender;
            this.now = now;
            this.fingerprint = fingerprint;
            device = LoopbackSipSupport.fromUser(request);
            // Correlate the challenge and authenticated retry without projecting raw Call-ID or authorization.
            correlation = "sip-" + StrictJson.sha256Hex(String.join("|", launch.runId(), launch.sceneId(), peerId,
                    Long.toString(generation), transport, device, tx.source().toString(),
                    tx.connectionId() == null ? "" : tx.connectionId(), tx.key().callId()));
            previous = byDevice.get(device);
            if (previous != null) expire(previous, now);
        }

        private boolean addressed() {
            ViaHeader via = (ViaHeader) request.getHeader(ViaHeader.NAME);
            return allowed(tx.source(), device) && serverId.equals(LoopbackSipSupport.requestUser(request))
                    && tx.key().method().equals(request.getMethod()) && !tx.key().callId().isBlank()
                    && tx.key().branch() != null && !tx.key().branch().isBlank()
                    && via != null && transport.equalsIgnoreCase(via.getTransport()) && !"0.0.0.0".equals(via.getHost())
                    && (!"TCP".equals(transport) || tx.connectionId() != null)
                    && request.getRequestURI() instanceof SipURI uri && transportAddress(uri);
        }

        private boolean transportAddress(SipURI uri) {
            if (uri.isSecure() || uri.getUserPassword() != null || "0.0.0.0".equals(uri.getHost())) return false;
            String param = uri.getTransportParam();
            if ("TCP".equals(transport)) {
                return "tcp".equalsIgnoreCase(param);
            }
            return param == null || "udp".equalsIgnoreCase(param);
        }

        private boolean validContact(ContactHeader contact) {
            return contact != null && !contact.isWildCard() && contact.getAddress().getURI() instanceof SipURI uri
                    && device.equals(uri.getUser()) && transportAddress(uri);
        }

        private void register() throws Exception {
            ContactHeader contact = (ContactHeader) request.getHeader(ContactHeader.NAME);
            ExpiresHeader header = (ExpiresHeader) request.getHeader(ExpiresHeader.NAME);
            int expires = header == null ? 3600 : header.getExpires();
            if (contact != null && contact.getExpires() >= 0) expires = contact.getExpires();
            String method = expires == 0 ? "UNREGISTER" : "REGISTER";
            boolean active = previous != null && previous.active();
            boolean sameRegistration = previous != null && tx.key().callId().equals(previous.callId)
                    && tx.source().equals(previous.route.source())
                    && Objects.equals(tx.connectionId(), previous.route.connectionId());
            if (!addressed() || !device.equals(LoopbackSipSupport.toUser(request)) || !validContact(contact)
                    || expires < 0 || (active && !sameRegistration)
                    || (sameRegistration && tx.key().cseq() <= previous.sequence) || (expires == 0 && !active)
                    || "REJECT_AUTH".equals(responsePolicy)) {
                reject(method, Response.FORBIDDEN);
                return;
            }
            if ("REJECT_BUSY".equals(responsePolicy)) {
                reject(method, Response.BUSY_HERE);
                return;
            }

            AuthorizationHeader auth = (AuthorizationHeader) request.getHeader(AuthorizationHeader.NAME);
            String lease = active ? previous.route.leaseId() : null;
            if (digest && auth == null) {
                String nonce = DigestServerAuthenticationHelper.generateNonce();
                Response challenge = response(Response.UNAUTHORIZED);
                challenge.addHeader(SipRequestUtils.createHeader("WWW-Authenticate",
                        "Digest realm=\"" + realm + "\", nonce=\"" + nonce + "\", algorithm=MD5, qop=\"auth\""));
                send(challenge);
                remember(challenges, nonce, new Challenge(tx, device, request.getRequestURI().toString(), lease, now + NONCE_MS));
                observe(device, null, method, Response.UNAUTHORIZED, now, correlation);
                return;
            }
            if (digest && !authenticated(auth, lease)) {
                reject(method, Response.FORBIDDEN);
                return;
            }

            Response ok = response(Response.OK);
            ok.setHeader(SipRequestUtils.createExpiresHeader(expires));
            ContactHeader accepted = (ContactHeader) contact.clone();
            accepted.setExpires(expires);
            ok.setHeader(accepted);
            send(ok);
            // Do not publish a lease, a refreshed deadline or a lastAckAt when the datagram send failed.
            Lease row = active ? previous : new Lease(device, previous == null ? "bind-" + UUID.randomUUID() : previous.bindingId, tx);
            row.sequence = tx.key().cseq();
            row.expiresAt = now + expires * 1000L;
            row.lastInteraction = now;
            if (expires == 0) terminate(row, "MANUAL_OFF");
            byDevice.put(device, row);
            observe(device, row, method, Response.OK, now, correlation);
        }

        private boolean authenticated(AuthorizationHeader auth, String leaseId) {
            Challenge challenge = challenges.get(auth.getNonce());
            if (challenge == null || challenge.deadline() <= now || !challenge.device().equals(device)
                    || !challenge.issuedFor().source().equals(tx.source())
                    || !Objects.equals(challenge.issuedFor().connectionId(), tx.connectionId())
                    || !Objects.equals(challenge.leaseId(), leaseId)
                    || !challenge.requestUri().equals(request.getRequestURI().toString())) return false;
            TxKey initial = challenge.issuedFor().key();
            if (!initial.callId().equals(tx.key().callId()) || initial.cseq() >= tx.key().cseq()
                    || initial.branch().equals(tx.key().branch())) return false;
            challenges.remove(auth.getNonce());
            if (!"Digest".equalsIgnoreCase(auth.getScheme()) || !device.equals(auth.getUsername())
                    || !realm.equals(auth.getRealm()) || auth.getURI() == null
                    || !challenge.requestUri().equals(auth.getURI().toString()) || !"auth".equalsIgnoreCase(auth.getQop())
                    || auth.getCNonce() == null || auth.getCNonce().isBlank() || auth.getNonceCount() != 1
                    || (auth.getAlgorithm() != null && !"MD5".equalsIgnoreCase(auth.getAlgorithm()))) return false;
            try {
                return DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(request, launch.secret());
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private void message(BiPredicate<RegisteredClient, ParsedXml> business) throws Exception {
            ContentTypeHeader type = (ContentTypeHeader) request.getHeader(ContentTypeHeader.NAME);
            if (type == null || !"Application".equalsIgnoreCase(type.getContentType())
                    || !"MANSCDP+xml".equalsIgnoreCase(type.getContentSubType())) {
                reply(Response.UNSUPPORTED_MEDIA_TYPE);
                return;
            }
            ParsedXml xml;
            try {
                xml = LoopbackSipSupport.parseManscdpXml(request.getRawContent());
            } catch (Exception malformed) {
                reply(Response.BAD_REQUEST);
                return;
            }
            boolean notify = "Notify".equals(xml.root());
            String method = notify ? switch (xml.cmdType()) {
                case "Keepalive" -> "KEEPALIVE";
                case "Alarm" -> "ALARM";
                case "MobilePosition" -> "POSITION";
                default -> null;
            } : null;
            if (!addressed() || !serverId.equals(LoopbackSipSupport.toUser(request)) || previous == null
                    || !previous.active() || !previous.route.source().equals(tx.source())
                    || !Objects.equals(previous.route.connectionId(), tx.connectionId())) {
                reject(method, Response.FORBIDDEN);
                return;
            }
            if (!xml.sn().matches("[0-9]{1,10}") || !isGbId(xml.deviceId())) {
                reply(Response.BAD_REQUEST);
                return;
            }
            if ("Response".equals(xml.root())) {
                reply(business.test(previous.route, xml) ? Response.OK : Response.CALL_OR_TRANSACTION_DOES_NOT_EXIST);
                return;
            }
            if (method == null) {
                reply(Response.NOT_IMPLEMENTED);
                return;
            }
            if ("KEEPALIVE".equals(method)) {
                if (!device.equals(xml.deviceId()) || !"OK".equalsIgnoreCase(xml.fields().get("Status"))) {
                    reject(method, Response.FORBIDDEN);
                    return;
                }
                reply(Response.OK);
                previous.lastHeartbeat = now;
            } else {
                // Alarm and position notifications can reference shared channels. Attribute
                // both only to the authenticated registration that sent the MESSAGE.
                Lease other = byDevice.get(xml.deviceId());
                if (other != null && other != previous) expire(other, now);
                if (serverId.equals(xml.deviceId()) || (other != null && other != previous && other.active())) {
                    reject(method, Response.FORBIDDEN);
                    return;
                }
                if ("POSITION".equals(method)) {
                    if (!xml.fields().containsKey("Time") || !coordinate(xml.fields().get("Longitude"), 180)
                            || !coordinate(xml.fields().get("Latitude"), 90)) {
                        reject(method, Response.BAD_REQUEST);
                        return;
                    }
                    reply(Response.OK);
                    previous.lastInteraction = now;
                    observe(device, previous, method, Response.OK, now, correlation);
                    return;
                }
                Alarm alarm = new Alarm(previous.route.leaseId(), xml.sn(), xml.deviceId());
                reply(Response.OK);
                if (alarms.getOrDefault(alarm, 0L) > now) return;
                remember(alarms, alarm, now + TRANSACTION_MS);
                previous.alarms++;
                alarmCount++;
            }
            previous.lastInteraction = now;
            observe(device, previous, method, Response.OK, now, correlation);
        }

        private void notifyEvent() throws Exception {
            if (!addressed() || !serverId.equals(LoopbackSipSupport.toUser(request)) || previous == null
                    || !previous.active() || !previous.route.source().equals(tx.source())
                    || !Objects.equals(previous.route.connectionId(), tx.connectionId())) {
                reply(Response.FORBIDDEN);
                return;
            }
            reply(Response.OK);
            previous.lastInteraction = now;
        }

        private void reject(String method, int status) throws Exception {
            reply(status);
            if (method != null) observe(device, null, method, status, now, correlation);
        }

        private Response response(int status) throws Exception {
            Response result = SipRequestUtils.createResponse(status, request);
            if (Request.REGISTER.equals(request.getMethod()) && request.getHeader("X-GB-Ver") instanceof ExtensionHeader version
                    && ("2.0".equals(version.getValue()) || "3.0".equals(version.getValue()))) {
                result.setHeader(SipRequestUtils.createHeader("X-GB-Ver", version.getValue()));
            }
            ToHeader to = (ToHeader) result.getHeader(ToHeader.NAME);
            if (to != null && to.getTag() == null) to.setTag(UUID.randomUUID().toString());
            return result;
        }

        private void reply(int status) throws Exception { send(response(status)); }

        private void send(Response response) throws IOException {
            sender.send(response, tx.source());
            remember(replies, tx, new CachedReply(fingerprint, response, now + TRANSACTION_MS));
        }
    }

    /** Return a detached final view. No credentials, callbacks or executable routes survive in it. */
    synchronized List<ObjectNode> stop() {
        if (closed) return List.of();
        closed = true;
        long now = clock.millis();
        for (Lease row : byDevice.values()) {
            if (row.active()) {
                row.expiresAt = Math.min(row.expiresAt, now);
                expire(row, now);
            }
        }
        var terminal = byDevice.values().stream().map(this::snapshot).toList();
        byDevice.clear();
        challenges.clear();
        replies.clear();
        alarms.clear();
        return terminal;
    }
}
