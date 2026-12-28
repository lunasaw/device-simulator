package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.devicesimulator.gb.media.LabLiveDispatcher;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipDigestUtils;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import java.io.IOException;
import gov.nist.javax.sip.message.SIPMessage;
import gov.nist.javax.sip.parser.StringMsgParser;
import javax.sip.header.FromHeader;
import javax.sip.header.EventHeader;
import javax.sip.message.Message;
import java.io.StringReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Properties;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import javax.sip.SipFactory;
import javax.sip.address.SipURI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.ContentTypeHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.Header;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.header.WWWAuthenticateHeader;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import javax.sip.message.Response;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;

/**
 * Shared UDP and optional per-binding TCP dispatcher for the Sip-Proxy public message-building APIs. The
 * default Spring GB client has one identity; this dispatcher owns the
 * per-device CSeq, authorization input, negotiated expiry and reply futures.
 * The connected socket pins one resolved lab peer and never follows redirects.
 */
public final class GbEngine implements ProtocolEngine {
    private static final String DEFAULT_SERVER_ID = "34020000002000000001";
    private static final int EXPIRES = 240;
    private static final int TRANSACTION_MS = 2300;
    private static final DateTimeFormatter POSITION_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");
    private final DatagramSocket socket;
    private final java.util.function.LongSupplier clock;
    private volatile SingleGbMonitor monitor;
    private final GbSettings settings;
    private final GbTcp tcp;
    private volatile java.util.function.BiConsumer<Request,Integer> handler;
    volatile String challengeVersion, responseVersion;
    private volatile Runnable expired;
    private volatile boolean disconnected;

    void route(GbService service) {
        handler=service::receive;
        expired=service::withdraw;
    }
    boolean disconnected() { return disconnected; }
    int pendingCount() { return pending.size(); }
    String localIp() { return localIp; }

    record Upstream(String host, int port, int commandPort, String serverId, boolean authConfigured) {}

    Upstream observe(String id, SingleGbMonitor monitor) {
        this.monitor = monitor;
        String password = passwords.apply(id);
        return new Upstream(remoteIp,port,commandPort,serverId,password != null && !password.isEmpty());
    }

    private final LabLiveDispatcher liveMedia;
    private final MessageFactory parser;
    private final XMLInputFactory xmlFactory;
    private final String localIp;
    private final String remoteIp;
    private final InetAddress remoteAddress;
    private final int commandPort;
    private final int port;
    private final String serverId;
    private final Function<String, String> passwords;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Thread receiver;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Semaphore slots = new Semaphore(1024);
    private final Semaphore renewalSlots = new Semaphore(64);
    private final ConcurrentHashMap<String, Device> devices = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TransactionKey, CompletableFuture<Response>> pending = new ConcurrentHashMap<>();
    private final LongAdder renewals = new LongAdder();
    private final ConcurrentHashMap<Integer, LongAdder> responseCodes = new ConcurrentHashMap<>();
    private final LongAdder uncorrelatedResponses = new LongAdder();
    private final LongAdder receiveErrors = new LongAdder();
    private final LongAdder timeouts = new LongAdder();
    private final LongAdder authenticationErrors = new LongAdder();

    public GbEngine(String host, int port) {
        this(host, port, configuredServerId(), configuredPasswords(),
                "true".equals(System.getenv("DEVICE_SIMULATOR_SIP_ALLOW_PRIVATE")));
    }

    /** Media is disabled unless the embedding isolated lab explicitly supplies a fixed-fixture provider. */
    public GbEngine(String host, int port, LabLiveDispatcher.Configuration liveMedia) {
        this(host,port,configuredServerId(),configuredPasswords(),false,Objects.requireNonNull(liveMedia));
    }

    GbEngine(String host, int port, String serverId, Function<String, String> passwords, boolean allowPrivate) {
        this(host,port,serverId,passwords,allowPrivate,null);
    }

    GbEngine(String host, int port, String serverId, Function<String, String> passwords, boolean allowPrivate,
            LabLiveDispatcher.Configuration mediaConfig) {
        this(host,port,serverId,passwords,allowPrivate,mediaConfig,port);
    }

    GbEngine(String host, int port, String serverId, Function<String, String> passwords, boolean allowPrivate,
            LabLiveDispatcher.Configuration mediaConfig, int commandPort) {
        this(host,port,serverId,passwords,allowPrivate,mediaConfig,commandPort,null);
    }

    GbEngine(GbSettings settings) {
        this(settings.host,settings.port,settings.serverId,key -> settings.password,true,null,settings.commandPort,settings);
    }

    private GbEngine(String host, int port, String serverId, Function<String,String> passwords, boolean allowPrivate,
                     LabLiveDispatcher.Configuration mediaConfig, int commandPort, GbSettings settings) {
        this(host,port,serverId,passwords,allowPrivate,mediaConfig,commandPort,settings,null,System::nanoTime);
    }

    /** An embedding owns inbound dispatch via acceptFrame when supplying its own datagram endpoint. */
    GbEngine(GbSettings settings, Function<String,String> passwords, DatagramSocket endpoint,
             java.util.function.LongSupplier clock) {
        this(settings.host,settings.port,settings.serverId,passwords,true,null,settings.commandPort,
            settings,Objects.requireNonNull(endpoint),clock);
    }

    private GbEngine(String host, int port, String serverId, Function<String,String> passwords, boolean allowPrivate,
                     LabLiveDispatcher.Configuration mediaConfig, int commandPort, GbSettings settings,
                     DatagramSocket endpoint, java.util.function.LongSupplier clock) {
        this.settings = settings;
        this.clock = Objects.requireNonNull(clock);
        if (port < 1 || port > 65535 || commandPort < 1 || commandPort > 65535)
            throw new IllegalArgumentException("Invalid lab SIP port");
        if (!validId(serverId)) throw new IllegalArgumentException("Invalid lab SIP server ID");
        InetAddress target = labAddress(host, allowPrivate);
        this.port = port;
        this.remoteIp = target.getHostAddress();
        this.remoteAddress = target;
        this.commandPort = commandPort;
        if (mediaConfig!=null && !"127.0.0.1".equals(remoteIp))
            throw new IllegalArgumentException("Media requires the fixed IPv4 loopback lab peer");
        this.serverId = serverId;
        this.passwords = Objects.requireNonNull(passwords);
        try {
            parser = SipFactory.getInstance().createMessageFactory();
        } catch (Exception e) {
            throw new IllegalStateException("Could not initialize Sip-Proxy message factory", e);
        }
        xmlFactory = XMLInputFactory.newFactory();
        xmlFactory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        xmlFactory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        if (endpoint != null && settings.tcp()) throw new IllegalArgumentException("Expected datagram policy");
        DatagramSocket opened = null;
        try {
            tcp = settings != null && settings.tcp() ? new GbTcp(new InetSocketAddress(target,port)) : null;
            if (endpoint != null) {
                opened = endpoint;
            } else if (tcp == null && commandPort == port) {
                opened = new DatagramSocket();
                opened.connect(new InetSocketAddress(target, port));
            } else if (tcp == null) {
                // Bind the same routed local address as the connected path so Contact stays reachable.
                // The peer IP remains fixed; only commands may arrive on the explicit second port.
                try (var route = new DatagramSocket()) {
                    route.connect(new InetSocketAddress(target, port));
                    opened = new DatagramSocket(null);
                    opened.bind(new InetSocketAddress(route.getLocalAddress(), 0));
                }
            }
            if (opened != null) opened.setReceiveBufferSize(1024 * 1024);
            socket = opened;
        } catch (IOException e) {
            if (opened != null) opened.close();
            throw new IllegalStateException("Could not open SIP lab socket", e);
        }
        localIp = (tcp == null ? socket.getLocalAddress() : tcp.socket.getLocalAddress()).getHostAddress();
        try {
            liveMedia=mediaConfig==null?null:new LabLiveDispatcher(serverId,port,commandPort,sipPort(),
                    mediaConfig,this::registered,this::sendMediaResponse);
        } catch (RuntimeException failure) {
            socket.close();
            throw failure;
        }
        deadlines = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "gb-lab-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        deadlines.setRemoveOnCancelPolicy(true);
        receiver = new Thread(this::receive, "gb-lab-receiver");
        receiver.setDaemon(true);
        if (endpoint == null) receiver.start();
    }

    private static String configuredServerId() {
        return System.getenv().getOrDefault("DEVICE_SIMULATOR_SIP_SERVER_ID", DEFAULT_SERVER_ID);
    }

    private static Function<String, String> configuredPasswords() {
        String path = System.getenv("DEVICE_SIMULATOR_SIP_PASSWORD_FILE");
        String mappingPath = System.getenv("DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE");
        try {
            String fallback = path == null || path.isBlank() ? null : Files.readString(Path.of(path)).stripTrailing();
            var byId = new HashMap<String, String>();
            if (mappingPath != null && !mappingPath.isBlank()) {
                var mapping = new Properties();
                try (var input = Files.newBufferedReader(Path.of(mappingPath), StandardCharsets.UTF_8)) {
                    mapping.load(input);
                }
                for (String id : mapping.stringPropertyNames()) {
                    if (!validId(id) || mapping.getProperty(id).isEmpty()) {
                        throw new IllegalArgumentException("Invalid lab SIP device secrets mapping");
                    }
                    byId.put(id, mapping.getProperty(id));
                }
            }
            return id -> byId.getOrDefault(id, fallback);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read lab SIP secret file");
        }
    }

    static InetAddress labAddress(String host, boolean allowPrivate) {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("A fixed lab SIP target is required");
        try {
            List<InetAddress> addresses = Arrays.asList(InetAddress.getAllByName(host));
            // Restrict to IPv4 loopback or explicitly enabled, operator-isolated RFC1918.
            if (addresses.isEmpty() || addresses.stream().anyMatch(a -> !(a instanceof Inet4Address)
                    || !(a.isLoopbackAddress() || (allowPrivate && a.isSiteLocalAddress())))) {
                throw new IllegalArgumentException("SIP target must be IPv4 loopback or an explicitly isolated private lab");
            }
            return addresses.get(0);
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not resolve fixed lab SIP target");
        }
    }

    @Override public CompletableFuture<Boolean> start(String deviceId) {
        if (closed.get() || !validId(deviceId)) return no();
        var device = devices.computeIfAbsent(deviceId, id -> new Device(id, localIp, sipPort()));
        if (closed.get()) {
            devices.remove(deviceId, device);
            return no();
        }
        return device.exclusive(() -> {
            if (registered(deviceId)) return yes();
            return register(device, EXPIRES).thenApply(ok -> {
                if (ok) {
                    device.online = true;
                }
                return ok;
            });
        });
    }

    @Override public CompletableFuture<Boolean> tick(String deviceId) { return tick(deviceId,true); }

    CompletableFuture<Boolean> tick(String deviceId, boolean autoRenew) {
        var device = devices.get(deviceId);
        if (closed.get() || device == null) return no();
        return device.exclusive(() -> {
            if (!device.online || clock.getAsLong() >= device.expiresAt) return no();
            var heartbeat = message(device, "Keepalive", "<Notify><CmdType>Keepalive</CmdType><SN>" + device.sn()
                    + "</SN><DeviceID>" + device.id + "</DeviceID><Status>OK</Status></Notify>");
            return heartbeat.thenApply(ok -> {
                if (autoRenew && Boolean.TRUE.equals(ok)) maybeRenew(device);
                return ok;
            });
        });
    }

    private void maybeRenew(Device device) {
        if (closed.get() || clock.getAsLong() < device.renewAfter
                || !device.renewal.isDone() || !renewalSlots.tryAcquire()) return;
        device.renewal = register(device, EXPIRES).handle((ok, error) -> {
            try {
                if (error == null && Boolean.TRUE.equals(ok)) {
                    renewals.increment();
                } else {
                    device.renewAfter = clock.getAsLong() + TimeUnit.SECONDS.toNanos(1);
                }
                return error == null && Boolean.TRUE.equals(ok);
            } finally {
                renewalSlots.release();
            }
        });
    }

    @Override public CompletableFuture<Boolean> stop(String deviceId) {
        return manualUnregister(deviceId).thenApply(Outcome::accepted);
    }

    CompletableFuture<Outcome> manualRegister(String id) {
        return manualRegister(id, EXPIRES);
    }

    CompletableFuture<Outcome> manualRegister(String id,int expiration) {
        if (closed.get() || !validId(id)) return outcome("local_error");
        var device = devices.computeIfAbsent(id, key -> new Device(key,localIp,sipPort()));
        if (settings != null) device.from.setTransport(settings.transport);
        return device.exclusiveOutcome(() -> registerOutcome(device, expiration).thenApply(result -> {
            if (result.accepted()) {
                device.online=true;
            }
            return result;
        }));
    }

    CompletableFuture<Outcome> manualUnregister(String id) {
        var device = devices.get(id);
        if (closed.get() || device == null) return outcome("not_registered");
        // Even when REGISTER acknowledgement was lost, attempt Expires:0.
        return device.exclusiveOutcome(() -> {
            disconnect(id);
            return device.renewal.thenCompose(ignored -> registerOutcome(device,0)).thenApply(result -> {
                if (result.accepted()) {
                    device.online=false;
                    devices.remove(id,device);
                }
                return result;
            });
        });
    }

    void disconnect(String id) {
        var device = devices.get(id);
        if (device != null) device.online = false;
        if (liveMedia != null) liveMedia.withdraw(id);
    }

    long untilRenewalNanos(String id) {
        var device = devices.get(id);
        return device == null ? 0 : device.renewAfter - clock.getAsLong();
    }

    int sipPort() { return tcp == null ? socket.getLocalPort() : tcp.socket.getLocalPort(); }

    boolean playing() { return liveMedia != null && liveMedia.playing(); }

    static String positionTime(Clock stationClock) {
        return LocalDateTime.now(stationClock).format(POSITION_TIME);
    }

    CompletableFuture<Outcome> reportSyntheticPosition(String id, Clock stationClock) {
        var device=devices.get(id);
        if (device==null || !registered(id)) return outcome("not_registered");
        return device.exclusiveOutcome(() -> {
            if (!registered(id)) return outcome("not_registered");
            try {
                var notify=new io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify(
                        "MobilePosition",String.valueOf(device.sn()),id);
                notify.setTime(positionTime(stationClock));
                notify.setLongitude(-140.0);
                notify.setLatitude(0.0);
                var writer=new java.io.StringWriter();
                jakarta.xml.bind.JAXBContext.newInstance(notify.getClass()).createMarshaller().marshal(notify,writer);
                return messageOutcome(device,"MobilePosition",writer.toString());
            } catch (Exception e) {
                return outcome("local_error");
            }
        });
    }

    record Outcome(String result, Integer sipStatus) {
        boolean accepted() { return "ack".equals(result); }
        boolean authenticationRejected() {
            return sipStatus != null && (sipStatus == 401 || sipStatus == 403 || sipStatus == 407);
        }
    }

    private static CompletableFuture<Outcome> outcome(String result) {
        return CompletableFuture.completedFuture(new Outcome(result,null));
    }

    private static Outcome sipOutcome(Response reply, boolean ack) {
        if (reply==null) return new Outcome("no_final_response",null);
        return new Outcome(ack ? "ack" : ok(reply) ? "unconfirmed" : "rejected",reply.getStatusCode());
    }

    public long renewalsConfirmed() {
        return renewals.sum();
    }

    public Diagnostics diagnostics() {
        var counts = new java.util.TreeMap<Integer, Long>();
        responseCodes.forEach((code, count) -> counts.put(code, count.sum()));
        return new Diagnostics(java.util.Map.copyOf(counts), uncorrelatedResponses.sum(),
                receiveErrors.sum(), timeouts.sum(), authenticationErrors.sum(), renewals.sum());
    }

    public record Diagnostics(java.util.Map<Integer, Long> responses, long uncorrelatedResponses,
            long receiveErrors, long timeouts, long authenticationErrors, long renewals) { }

    private CompletableFuture<Boolean> register(Device device, int expiry) {
        return registerOutcome(device,expiry).thenApply(Outcome::accepted);
    }

    private CompletableFuture<Outcome> registerOutcome(Device device,int expiry) {
        try {
            return transact(registrationRequest(device,expiry),expiry==0?"logout":"register").thenCompose(reply -> {
                if (reply != null && (reply.getStatusCode() == Response.UNAUTHORIZED
                        || reply.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED)) {
                    try {
                        String password=passwords.apply(device.id);
                        Request authenticated=registrationRequest(device,expiry);
                        var header=(password==null || password.isEmpty())?null:
                                authorization(authenticated,reply,device.id,password);
                        if (header!=null) {
                            authenticated.addHeader(header);
                            return transact(authenticated,expiry==0?"logout":"register").thenApply(finalReply ->
                                    sipOutcome(finalReply,confirmedRegistration(device,finalReply,expiry)));
                        }
                    } catch (Exception ignored) { /* No usable Digest challenge. */ }
                    authenticationErrors.increment();
                }
                return CompletableFuture.completedFuture(sipOutcome(reply,confirmedRegistration(device,reply,expiry)));
            });
        } catch (Exception e) {
            return outcome("local_error");
        }
    }

    private Request registrationRequest(Device device, int expiry) throws Exception {
        var request = SipRequestBuilderFactory.createRegisterRequest(device.from, to(), expiry, device.regCallId);
        var aor = SipRequestUtils.createAddress(device.id, remoteIp + ":" + port);
        ((ToHeader) request.getHeader(ToHeader.NAME)).setAddress(aor);
        var contact = (ContactHeader) request.getHeader(ContactHeader.NAME);
        contact.setExpires(expiry);
        if (settings != null && settings.version() != null)
            request.setHeader(SipRequestUtils.createHeader("X-GB-Ver",settings.version()));
        return sequence(request, device);
    }

    private boolean confirmedRegistration(Device device, Response response, int desired) {
        if (!ok(response)) return false;
        int actual = desired;
        var expires = (ExpiresHeader) response.getHeader(ExpiresHeader.NAME);
        if (expires != null) actual = expires.getExpires();
        var contacts = response.getHeaders(ContactHeader.NAME);
        while (contacts != null && contacts.hasNext()) {
            var contact = (ContactHeader) contacts.next();
            if (contact.getAddress().getURI() instanceof SipURI uri
                    && device.id.equals(uri.getUser()) && contact.getExpires() >= 0) {
                actual = contact.getExpires();
                break;
            }
        }
        if (desired == 0) return actual == 0;
        if (actual <= 0) return false;
        long now = clock.getAsLong();
        // A late success must not carry an old dialog across a gap in registration.
        if (device.online && now>=device.expiresAt) {
            if (liveMedia!=null) liveMedia.withdraw(device.id);
            if (expired!=null) expired.run();
        }
        device.expiresAt = now + TimeUnit.SECONDS.toNanos(actual);
        device.renewAfter = now + TimeUnit.MILLISECONDS.toNanos(renewalDelayMillis(device.id, actual));
        return true;
    }

    /** Device-deterministic spread across 45%–78% of the negotiated lease. */
    static long renewalDelayMillis(String id, int expires) {
        int mixed = id.hashCode();
        mixed ^= mixed >>> 16;
        mixed *= 0x85ebca6b;
        mixed ^= mixed >>> 13;
        mixed *= 0xc2b2ae35;
        mixed ^= mixed >>> 16;
        int millisPerSecond = 450 + Math.floorMod(mixed, 330);
        return (long) millisPerSecond * expires;
    }

    private Header authorization(Request request, Response reply, String deviceId, String password) throws Exception {
        boolean proxy = reply.getStatusCode() == Response.PROXY_AUTHENTICATION_REQUIRED;
        var challenge = (WWWAuthenticateHeader) reply.getHeader(proxy ? ProxyAuthenticateHeader.NAME : WWWAuthenticateHeader.NAME);
        if (challenge == null || !"Digest".equalsIgnoreCase(challenge.getScheme())
                || challenge.getRealm() == null || challenge.getNonce() == null) return null;
        String algorithm = challenge.getAlgorithm() == null ? "MD5" : challenge.getAlgorithm();
        if (!"MD5".equalsIgnoreCase(algorithm) && !"SM3".equalsIgnoreCase(algorithm)) return null;
        String uri = request.getRequestURI().toString();
        String qop = selectQop(challenge.getQop());
        if (challenge.getQop() != null && qop == null) return null;
        String cnonce = qop == null ? null : UUID.randomUUID().toString();
        String a1 = SipDigestUtils.digestHex(algorithm, deviceId + ":" + challenge.getRealm() + ":" + password);
        String a2Input = Request.REGISTER + ":" + uri
                + ("auth-int".equals(qop) ? ":" + SipDigestUtils.digestHex(algorithm, "") : "");
        String a2 = SipDigestUtils.digestHex(algorithm, a2Input);
        String response = SipDigestUtils.digestHex(algorithm, a1 + ":" + challenge.getNonce()
                + (qop == null ? ":" : ":00000001:" + cnonce + ":" + qop + ":") + a2);
        AuthorizationHeader result = SipRequestUtils.createAuthorizationHeader("Digest", deviceId,
                request.getRequestURI(), challenge.getRealm(), challenge.getNonce(), qop, cnonce, response);
        result.setAlgorithm(algorithm);
        if (challenge.getOpaque() != null) result.setOpaque(challenge.getOpaque());
        if (proxy) {
            // Both headers share the Digest field grammar; preserve the library's serialization.
            var rendered = result.toString().stripTrailing();
            return SipRequestUtils.createHeader("Proxy-Authorization", rendered.substring(rendered.indexOf(':') + 1).strip());
        }
        return result;
    }

    private static String selectQop(String offered) {
        if (offered == null) return null;
        String alternate = null;
        for (String value : offered.split(",")) {
            if ("auth".equalsIgnoreCase(value.strip())) return "auth";
            if ("auth-int".equalsIgnoreCase(value.strip())) alternate = "auth-int";
        }
        return alternate;
    }

    private CompletableFuture<Boolean> message(Device device,String detail,String xml) {
        return messageOutcome(device,detail,xml.startsWith("<?xml") ? xml : declaration()+xml)
                .thenApply(Outcome::accepted);
    }

    private CompletableFuture<Outcome> messageOutcome(Device device,String detail,String xml) {
        try {
            var request=SipRequestBuilderFactory.createMessageRequest(device.from,to(),xml,UUID.randomUUID()+"@"+localIp);
            if (settings != null) encodeXml(request,xml);
            return transact(sequence(request,device),detail).thenApply(reply -> sipOutcome(reply,ok(reply)));
        } catch (Exception e) {
            return outcome("local_error");
        }
    }

    private String declaration() {
        String encoding = settings == null ? "UTF-8" : settings.charset.name();
        return "<?xml version=\"1.0\" encoding=\"" + encoding + "\"?>\r\n";
    }

    private void encodeXml(Request request,String xml) throws Exception {
        if (!settings.charset.newEncoder().canEncode(xml)) throw new IllegalArgumentException("GB encoding");
        request.setContent(xml.getBytes(settings.charset),SipRequestUtils.createContentTypeHeader("Application","MANSCDP+xml"));
    }

    CompletableFuture<Boolean> publish(String id,String kind,String xml) {
        return registered(id) ? message(devices.get(id),kind,xml) : no();
    }

    // GB/T 28181 §9.8 完成通知沿用接收 INVITE 形成的对话，不能另建 MESSAGE 会话。
    CompletableFuture<Boolean> mediaEnd(String id,Request invite,Response answer,String xml) {
        if (!registered(id)) return no();
        try {
            var device=devices.get(id);
            var local=(ToHeader)answer.getHeader(ToHeader.NAME);
            var peer=(FromHeader)invite.getHeader(FromHeader.NAME);
            String call=((CallIdHeader)invite.getHeader(CallIdHeader.NAME)).getCallId();
            var body=declaration()+xml;
            var request=SipRequestBuilderFactory.createMessageRequest(device.from,to(),body,call);
            var headers=SipFactory.getInstance().createHeaderFactory();
            request.setHeader(headers.createFromHeader(local.getAddress(),local.getTag()));
            request.setHeader(headers.createToHeader(peer.getAddress(),peer.getTag()));
            encodeXml(request,body);
            return transact(sequence(request,device),"MediaStatus").thenApply(GbEngine::ok);
        } catch (Exception e) {
            return no();
        }
    }

    String serial(String id) { return devices.get(id).sn(); }

    CompletableFuture<Response> notify(String id,String target,String call,String localTag,String remoteTag,
                                       EventHeader event,String state,String xml) throws Exception {
        Device device = devices.get(id);
        if (!registered(id)) return CompletableFuture.completedFuture(null);
        var from = FromDevice.getInstance(target,localIp,sipPort(),settings.transport);
        from.setFromTag(localTag);
        var request = SipRequestBuilderFactory.createNotifyRequest(from,to(),xml,call);
        ((FromHeader)request.getHeader(FromHeader.NAME)).setTag(localTag);
        ((ToHeader)request.getHeader(ToHeader.NAME)).setTag(remoteTag);
        request.setHeader((Header)event.clone());
        request.setHeader(SipRequestUtils.createHeader("Subscription-State",state));
        if (xml.isEmpty()) {
            request.removeContent();
            request.removeHeader(ContentTypeHeader.NAME);
        } else encodeXml(request,declaration()+xml);
        return transact(sequence(request,device),"notification");
    }

    Request invitation(String id,String channel,String source,String call,String sdp) throws Exception {
        var from = FromDevice.getInstance(channel,localIp,sipPort(),settings.transport);
        var recipient=ToDevice.getInstance(source,remoteIp,port,settings.transport);
        return sequence(SipRequestBuilderFactory.createInviteRequest(from,recipient,sdp,source+":0,"+channel+":0",call),devices.get(id));
    }

    CompletableFuture<Response> invite(Request request) { return transact(request,"broadcast"); }

    void outbound(String id,Request invitation,Response answer,boolean bye) throws Exception {
        String channel = ((SipURI) ((FromHeader) invitation.getHeader(FromHeader.NAME)).getAddress().getURI()).getUser();
        var from = FromDevice.getInstance(channel,localIp,sipPort(),settings.transport);
        String call = ((CallIdHeader)invitation.getHeader(CallIdHeader.NAME)).getCallId();
        var recipient=ToDevice.getInstance(settings.audioSourceId,remoteIp,port,settings.transport);
        Request message = bye ? SipRequestBuilderFactory.createByeRequest(from,recipient,call)
                : SipRequestBuilderFactory.createAckRequest(from,recipient,call);
        message.setHeader((Header)invitation.getHeader(FromHeader.NAME).clone());
        message.setHeader((Header)answer.getHeader(ToHeader.NAME).clone());
        if (bye) transact(sequence(message,devices.get(id)),"broadcast-stop");
        else {
            message.setHeader(SipRequestUtils.createCSeqHeader(((CSeqHeader)invitation.getHeader(CSeqHeader.NAME)).getSeqNumber(),Request.ACK));
            if (answer.getStatusCode()>=300) message.setHeader((Header)invitation.getHeader(ViaHeader.NAME).clone());
            sendMessage(message,port);
        }
    }

    private static Request sequence(Request request, Device device) throws Exception {
        ((CSeqHeader) request.getHeader(CSeqHeader.NAME)).setSeqNumber(device.sequence.incrementAndGet());
        var via = (ViaHeader) request.getHeader(ViaHeader.NAME);
        via.setBranch("z9hG4bK-" + UUID.randomUUID());
        via.setRPort();
        return request;
    }

    private ToDevice to() {
        var target = ToDevice.getInstance(serverId,remoteIp,port);
        if (settings != null) target.setTransport(settings.transport);
        return target;
    }

    private static boolean ok(Response response) {
        return response != null && response.getStatusCode() >= 200 && response.getStatusCode() < 300;
    }

    private CompletableFuture<Response> transact(Request request, String detail) {
        var history = monitor;
        if (history == null) return transact(request);
        long start = System.nanoTime();
        return transact(request).thenApply(reply -> {
            history.record(request.getMethod(),detail,"out",reply == null ? null : reply.getStatusCode(),
                    SingleGbMonitor.elapsed(start));
            return reply;
        });
    }

    private CompletableFuture<Response> transact(Request request) {
        if (closed.get() || !slots.tryAcquire()) return CompletableFuture.completedFuture(null);
        final TransactionKey key;
        try {
            key = TransactionKey.of(request);
        } catch (RuntimeException e) {
            slots.release();
            return CompletableFuture.completedFuture(null);
        }
        var result = new CompletableFuture<Response>();
        if (pending.putIfAbsent(key, result) != null) {
            slots.release();
            return CompletableFuture.completedFuture(null);
        }
        try {
            var timeout = deadlines.schedule(() -> {
                if (finish(key, result, null)) timeouts.increment();
            }, TRANSACTION_MS, TimeUnit.MILLISECONDS);
            var retryOne = tcp == null ? deadlines.schedule(() -> retry(request, result), 500, TimeUnit.MILLISECONDS) : null;
            var retryTwo = tcp == null ? deadlines.schedule(() -> retry(request, result), 1500, TimeUnit.MILLISECONDS) : null;
            result.whenComplete((unused, error) -> {
                timeout.cancel(false);
                if (retryOne != null) retryOne.cancel(false);
                if (retryTwo != null) retryTwo.cancel(false);
            });
            sendMessage(request,port);
        } catch (Exception e) {
            finish(key, result, null);
        }
        return result;
    }

    private boolean finish(TransactionKey key, CompletableFuture<Response> future, Response response) {
        if (!pending.remove(key, future)) return false;
        slots.release();
        future.complete(response);
        return true;
    }

    private void retry(Request request, CompletableFuture<Response> result) {
        if (result.isDone()) return;
        try {
            sendMessage(request,port);
        } catch (IOException ignored) {
            // The transaction deadline, rather than a single failed retransmission, decides the outcome.
        }
    }

    void sendMessage(Message message,int target) throws IOException {
        if (target != port && target != commandPort) throw new IOException("Unexpected GB port");
        if (settings == null) {
            sendTo(message.toString(),new InetSocketAddress(remoteAddress,target));
            return;
        }
        byte[] bytes = ((SIPMessage) message).encodeAsBytes(settings.transport);
        if (tcp != null) tcp.send(bytes);
        else socket.send(new DatagramPacket(bytes,bytes.length,remoteAddress,target));
    }

    private void sendTo(String wire, InetSocketAddress peer) throws IOException {
        byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(bytes, bytes.length, peer));
    }

    private void receive() {
        var buffer = new byte[16384];
        while (!closed.get()) {
            try {
                if (settings != null) {
                    if (tcp != null) acceptFrame(tcp.read(),port);
                    else {
                        var datagram = new DatagramPacket(buffer,buffer.length);
                        socket.receive(datagram);
                        int source = datagram.getPort();
                        if (datagram.getLength()<buffer.length && remoteAddress.equals(datagram.getAddress())
                                && (source==port || source==commandPort))
                            acceptFrame(Arrays.copyOf(buffer,datagram.getLength()),source);
                    }
                    continue;
                }
                var packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                if (packet.getLength() == buffer.length || !remoteAddress.equals(packet.getAddress())) continue;
                int sourcePort = packet.getPort();
                if (sourcePort != port && sourcePort != commandPort) continue;
                var wire = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                if (wire.startsWith("SIP/2.0 ")) {
                    if (sourcePort != port) continue;
                    var response = parser.createResponse(wire);
                    if (response.getStatusCode() >= 200) {
                        var key = TransactionKey.of(response);
                        var future = pending.get(key);
                        if (future == null) {
                            uncorrelatedResponses.increment();
                        } else {
                            responseCodes.computeIfAbsent(response.getStatusCode(), code -> new LongAdder()).increment();
                            finish(key, future, response);
                        }
                    }
                } else if (wire.startsWith("MESSAGE ")) {
                    handleQuery(parser.createRequest(wire), new InetSocketAddress(remoteAddress, sourcePort));
                } else if (liveMedia!=null && (wire.startsWith("INVITE ") || wire.startsWith("ACK ")
                        || wire.startsWith("CANCEL ") || wire.startsWith("BYE "))) {
                    var request = parser.createRequest(wire);
                    if (monitor != null) monitor.record(request.getMethod(),"media","in",null,null);
                    liveMedia.handle(request, sourcePort);
                }
            } catch (Exception ignored) {
                if (closed.get()) break;
                receiveErrors.increment();
                if (tcp != null) {
                    disconnected = true;
                    tcp.close();
                    pending.forEach((key,future) -> finish(key,future,null));
                    break;
                }
                // A malformed/out-of-scope packet never completes a valid transaction.
            }
        }
    }

    void acceptFrame(byte[] bytes,int source) throws Exception {
        var message = new StringMsgParser().parseSIPMessage(bytes,true,true,null);
        if (message == null) return;
        if (message instanceof Request request) {
            var current = handler;
            if (current != null) current.accept(request,source);
            return;
        }
        if (!(message instanceof Response reply) || source!=port || reply.getStatusCode()<200) return;
        var key = TransactionKey.of(reply);
        var future = pending.get(key);
        if (future == null) {
            uncorrelatedResponses.increment();
            return;
        }
        if (Request.REGISTER.equals(key.method)) {
            Header version = reply.getHeader("X-GB-Ver");
            String value = version == null ? "unknown" : version.toString().split(":",2)[1].strip();
            if (!value.matches("[1-3]\\.[0-9]")) value = "unknown";
            if (reply.getStatusCode()==401 || reply.getStatusCode()==407) challengeVersion=value;
            else responseVersion=value;
        }
        responseCodes.computeIfAbsent(reply.getStatusCode(),code -> new LongAdder()).increment();
        finish(key,future,reply);
    }

    boolean registered(String deviceId) {
        var device=devices.get(deviceId);
        return !closed.get() && !disconnected && device!=null && device.online && clock.getAsLong()<device.expiresAt;
    }

    private void sendMediaResponse(Response response) {
        if (closed.get()) return;
        // The dispatcher has already matched the top Via to the pinned datagram source.
        int viaPort = ((ViaHeader) response.getHeader(ViaHeader.NAME)).getPort();
        if (viaPort != port && viaPort != commandPort) return;
        try {
            sendTo(response.toString(), new InetSocketAddress(remoteAddress, viaPort));
            if (monitor != null) monitor.record(((CSeqHeader)response.getHeader(CSeqHeader.NAME)).getMethod(),
                    "media","reply",response.getStatusCode(),null);
        }
        catch(IOException cause) { throw new java.io.UncheckedIOException(cause); }
    }

    private void handleQuery(Request request, InetSocketAddress sender) throws Exception {
        var contentType = (ContentTypeHeader) request.getHeader(ContentTypeHeader.NAME);
        var bytes = request.getRawContent();
        if (contentType == null || !"Application".equalsIgnoreCase(contentType.getContentType())
                || !"MANSCDP+xml".equalsIgnoreCase(contentType.getContentSubType())
                || bytes == null || bytes.length > 8192) return;
        if (!(request.getRequestURI() instanceof SipURI uri)) return;
        var device = devices.get(uri.getUser());
        if (device == null || !registered(device.id)) {
            sendTo(SipRequestUtils.createResponse(Response.NOT_FOUND, request).toString(), sender);
            return;
        }
        var query = parseQuery(bytes);
        if (query == null || !device.id.equals(query.id)) return;
        String body = switch (query.command) {
            case "Catalog" -> "<SumNum>1</SumNum><DeviceList Num=\"1\"><Item><DeviceID>"
                    + device.id.substring(0, 10) + "131" + device.id.substring(13)
                    + "</DeviceID><Name>Simulator Channel</Name><Manufacturer>lunasaw</Manufacturer>"
                    + "<Model>GB Lab</Model><Owner>Lab</Owner><CivilCode>" + device.id.substring(0, 6)
                    + "</CivilCode><Address>Lab</Address><Parental>0</Parental><ParentID>"
                    + device.id + "</ParentID><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay>"
                    + "<Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList>";
            case "DeviceStatus" -> "<Result>OK</Result><Online>ONLINE</Online><Status>OK</Status>";
            default -> null;
        };
        if (body == null) {
            sendTo(SipRequestUtils.createResponse(Response.NOT_IMPLEMENTED, request).toString(), sender);
            return;
        }
        sendTo(SipRequestUtils.createResponse(Response.OK, request).toString(), sender);
        if (monitor != null) monitor.record(Request.MESSAGE,query.command,"in",Response.OK,null);
        message(device, query.command, "<Response><CmdType>" + query.command + "</CmdType><SN>" + query.serial
                + "</SN><DeviceID>" + device.id + "</DeviceID>" + body + "</Response>");
    }

    private Query parseQuery(byte[] bytes) throws Exception {
        var reader = xmlFactory.createXMLStreamReader(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
        try {
            String command = null, serial = null, id = null;
            if (reader.nextTag() != XMLStreamConstants.START_ELEMENT || !"Query".equals(reader.getLocalName())) {
                return null;
            }
            for (int event = reader.nextTag(); event == XMLStreamConstants.START_ELEMENT; event = reader.nextTag()) {
                switch (reader.getLocalName()) {
                    case "CmdType" -> {
                        if (command != null) return null;
                        command = reader.getElementText().strip();
                    }
                    case "SN" -> {
                        if (serial != null) return null;
                        serial = reader.getElementText().strip();
                    }
                    case "DeviceID" -> {
                        if (id != null) return null;
                        id = reader.getElementText().strip();
                    }
                    default -> reader.getElementText();
                }
            }
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT || event == XMLStreamConstants.DTD) return null;
            }
            return command != null && serial != null && serial.matches("[0-9]{1,10}") && validId(id)
                    ? new Query(command, serial, id) : null;
        } finally {
            reader.close();
        }
    }

    private static boolean validId(String id) {
        return id != null && id.length() == 20 && id.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static CompletableFuture<Boolean> yes() { return CompletableFuture.completedFuture(true); }
    private static CompletableFuture<Boolean> no() { return CompletableFuture.completedFuture(false); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if(liveMedia!=null) liveMedia.close();
        if (tcp != null) tcp.close(); else socket.close();
        deadlines.shutdownNow();
        pending.forEach((key, future) -> finish(key, future, null));
        devices.clear();
        if (Thread.currentThread() != receiver) {
            try {
                receiver.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record Query(String command, String serial, String id) { }

    private record TransactionKey(String callId, long sequence, String method, String branch) {
        static TransactionKey of(javax.sip.message.Message message) {
            var callId = (CallIdHeader) message.getHeader(CallIdHeader.NAME);
            var seq = (CSeqHeader) message.getHeader(CSeqHeader.NAME);
            var via = (ViaHeader) message.getHeader(ViaHeader.NAME);
            return new TransactionKey(callId.getCallId(), seq.getSeqNumber(), seq.getMethod(), via.getBranch());
        }
    }

    private static final class Device {
        private final String id;
        private final FromDevice from;
        private final String regCallId;
        private final AtomicInteger sequence = new AtomicInteger();
        private final AtomicInteger serial = new AtomicInteger();
        private final AtomicBoolean busy = new AtomicBoolean();
        private volatile boolean online;
        private volatile long renewAfter;
        private volatile long expiresAt;
        private volatile CompletableFuture<Boolean> renewal = CompletableFuture.completedFuture(false);

        Device(String id, String ip, int port) {
            this.id = id;
            from = FromDevice.getInstance(id, ip, port);
            regCallId = UUID.randomUUID() + "@" + ip;
        }

        String sn() {
            return Integer.toString(serial.updateAndGet(previous -> previous == 999999 ? 1 : previous + 1));
        }

        CompletableFuture<Outcome> exclusiveOutcome(java.util.function.Supplier<CompletableFuture<Outcome>> action) {
            return exclusive(action,new Outcome("busy",null),new Outcome("local_error",null));
        }

        CompletableFuture<Boolean> exclusive(java.util.function.Supplier<CompletableFuture<Boolean>> action) {
            return exclusive(action,false,false);
        }

        private <T> CompletableFuture<T> exclusive(java.util.function.Supplier<CompletableFuture<T>> action,
                T occupied,T failure) {
            if (!busy.compareAndSet(false,true)) return CompletableFuture.completedFuture(occupied);
            try {
                return action.get().handle((value,error) -> {
                    busy.set(false);
                    return error == null ? value : failure;
                });
            } catch (RuntimeException e) {
                busy.set(false);
                return CompletableFuture.completedFuture(failure);
            }
        }
    }
}
