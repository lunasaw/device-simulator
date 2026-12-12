package io.github.lunasaw.devicesimulator.peer;

import com.alibaba.fastjson2.JSON;
import com.sun.net.httpserver.HttpServer;
import gov.nist.javax.sip.message.SIPRequest;
import io.github.lunasaw.gb28181.common.entity.notify.DeviceKeepLiveNotify;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerLifecycleEvent;
import io.github.lunasaw.gbproxy.server.transmit.event.ServerNotifyEvent;
import io.github.lunasaw.gbproxy.server.transmit.request.message.ServerMessageRequestProcessor;
import io.github.lunasaw.gbproxy.server.transmit.request.message.notify.MobilePositionNotifyMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.message.notify.KeepaliveNotifyMessageHandler;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.gbproxy.server.transmit.request.register.ServerRegisterRequestProcessor;
import io.github.lunasaw.sip.common.entity.Device;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.RemoteAddressInfo;
import io.github.lunasaw.sip.common.layer.SipLayer;
import io.github.lunasaw.sip.common.service.ServerDeviceSupplier;
import io.github.lunasaw.sip.common.transmit.CustomerSipListener;
import io.github.lunasaw.sip.common.transmit.ResponseCmd;
import io.github.lunasaw.sip.common.transmit.event.request.SipRequestProcessor;
import io.github.lunasaw.sip.common.utils.SipUtils;
import org.springframework.context.ApplicationEventPublisher;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Unmarshaller;

import javax.sip.RequestEvent;
import javax.sip.ServerTransaction;
import javax.sip.address.SipURI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.WWWAuthenticateHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.StringReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/** Loopback-only SIP/GB28181 verification peer. Run in a separate JVM from the simulator. */
public final class SipLabPeer {
    private static final String HOST = "127.0.0.1";
    private static final String REALM = "3402000000"; // Published 1.8.10 REGISTER challenge realm.
    private static final long NONCE_VALID_NANOS = Duration.ofSeconds(45).toNanos();
    private static final long NONCE_SWEEP_NANOS = Duration.ofSeconds(15).toNanos();

    private SipLabPeer() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 4 || args.length > 5) {
            throw new IllegalArgumentException(
                    "Usage: SipLabPeer <sip-port> <evidence-port> <server-id> <lab-password-file> [heartbeat-timeout-seconds]");
        }
        int sipPort = Integer.parseInt(args[0]);
        int webPort = Integer.parseInt(args[1]);
        String platform = args[2];
        Path passwordFile = Path.of(args[3]);
        if (!Files.isRegularFile(passwordFile) || Files.size(passwordFile) > 4096) {
            throw new IllegalArgumentException("Lab password file must be a regular file no larger than 4 KiB");
        }
        String password = Files.readString(passwordFile).stripTrailing();
        int heartbeatSeconds = args.length == 5 ? Integer.parseInt(args[4]) : 15;
        if (sipPort < 1024 || sipPort > 65535 || webPort < 1024 || webPort > 65535
                || sipPort == webPort || !platform.matches("[0-9]{20}") || password.isBlank()
                || heartbeatSeconds < 1 || heartbeatSeconds > 3600) {
            throw new IllegalArgumentException("Invalid loopback lab configuration");
        }

        // Suppress per-packet INFO/debug from the upstream protocol processor during load tests.
        if (org.slf4j.LoggerFactory.getILoggerFactory() instanceof ch.qos.logback.classic.LoggerContext logs) {
            var level = "true".equals(System.getenv("SIP_LAB_LOG_INFO"))
                    ? ch.qos.logback.classic.Level.INFO : ch.qos.logback.classic.Level.ERROR;
            logs.getLogger("io.github.lunasaw").setLevel(level);
            logs.getLoggerList().stream().filter(logger -> logger.getName().startsWith("io.github.lunasaw."))
                    .forEach(logger -> logger.setLevel(level));
        }

        LabSessions sessions = new LabSessions(Duration.ofSeconds(heartbeatSeconds), System::nanoTime);
        // Sip-Proxy publishes the registration event after its 200 response. Serialize
        // only handlers for the same device stripe so a fast MESSAGE cannot overtake it.
        Object[] deviceOrder = new Object[256];
        java.util.Arrays.setAll(deviceOrder, i -> new Object());
        PeerSupplier supplier = new PeerSupplier(FromDevice.getInstance(platform, HOST, sipPort), password, sessions);

        ApplicationEventPublisher registrationEvents = object -> {
            if (object instanceof ServerLifecycleEvent event) {
                switch (event.getType()) {
                    case REGISTER -> {
                        var info = event.getRegisterInfo();
                        sessions.register(event.getDeviceId(), info.getRemoteIp(), info.getRemotePort(),
                                info.getTransport(), info.getExpire());
                    }
                    case OFFLINE -> sessions.unregister(event.getDeviceId());
                    case CHALLENGE -> sessions.challenge();
                    default -> { /* ONLINE upstream follows REGISTER; this peer requires actual keepalive. */ }
                }
            }
        };
        ServerRegisterRequestProcessor registrar = new ServerRegisterRequestProcessor();
        registrar.setPublisher(registrationEvents);
        registrar.setServerDeviceSupplier(supplier);

        JAXBContext heartbeatContext = JAXBContext.newInstance(DeviceKeepLiveNotify.class);
        ThreadLocal<Unmarshaller> heartbeatUnmarshallers = ThreadLocal.withInitial(() -> {
            try {
                return heartbeatContext.createUnmarshaller();
            } catch (JAXBException e) {
                throw new IllegalStateException("Cannot initialize lab heartbeat parser", e);
            }
        });
        ThreadLocal<SIPRequest> inboundMessage = new ThreadLocal<>();
        ApplicationEventPublisher keepaliveEvents = object -> {
            if (object instanceof ServerNotifyEvent event && event.getPayload() instanceof DeviceKeepLiveNotify) {
                SIPRequest request = inboundMessage.get();
                RemoteAddressInfo remote = actualSource(request);
                sessions.heartbeat(event.getDeviceId(), remote.getIp(), remote.getPort(),
                        request.getTopmostViaHeader().getTransport());
            }
        };
        var keepalive = new KeepaliveNotifyMessageHandler(keepaliveEvents, supplier) {
            private final ThreadLocal<DeviceKeepLiveNotify> decoded = new ThreadLocal<>();

            // Keep upstream parsing/dispatch semantics without constructing two JAXB contexts per packet.
            @Override
            public <T> T parseXml(Class<T> type) {
                if (type == DeviceKeepLiveNotify.class && decoded.get() != null) return type.cast(decoded.get());
                return super.parseXml(type);
            }

            @Override
            public void handForEvt(RequestEvent event) {
                SIPRequest request = (SIPRequest) event.getRequest();
                String id = SipUtils.getUserIdFromFromHeader(request);
                if (id == null) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST, event);
                    return;
                }
                synchronized (stripe(deviceOrder, id)) {
                    receiveHeartbeat(event, request, id);
                }
            }

            private void receiveHeartbeat(RequestEvent event, SIPRequest request, String id) {
                RemoteAddressInfo source = actualSource(request);
                if (!sessions.matchesEndpoint(id, source.getIp(), source.getPort(),
                        request.getTopmostViaHeader().getTransport())) {
                    ResponseCmd.sendResponse(Response.NOT_FOUND, event);
                    return;
                }
                DeviceKeepLiveNotify body;
                try {
                    body = (DeviceKeepLiveNotify) heartbeatUnmarshallers.get()
                            .unmarshal(new StringReader(getXmlStr().replaceFirst("^\uFEFF", "").strip()));
                } catch (JAXBException | ClassCastException e) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST, event);
                    return;
                }
                if (body == null || !id.equals(body.getDeviceId()) || !"OK".equals(body.getStatus())) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST, event);
                    return;
                }
                inboundMessage.set(request);
                decoded.set(body);
                try {
                    super.handForEvt(event);
                } finally {
                    decoded.remove();
                    inboundMessage.remove();
                }
            }
        };
        keepalive.afterPropertiesSet();
        var position=new MobilePositionNotifyMessageHandler(keepaliveEvents,supplier) {
            @Override public void handForEvt(RequestEvent event) {
                SIPRequest request=(SIPRequest)event.getRequest();
                String id=SipUtils.getUserIdFromFromHeader(request);
                var remote=actualSource(request);
                if (id==null || !sessions.matchesEndpoint(id,remote.getIp(),remote.getPort(),request.getTopmostViaHeader().getTransport())) {
                    ResponseCmd.sendResponse(Response.NOT_FOUND,event);
                    return;
                }
                var body=parseXml(io.github.lunasaw.gb28181.common.entity.notify.MobilePositionNotify.class);
                if (body==null || !id.equals(body.getDeviceId())) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST,event);
                    return;
                }
                super.handForEvt(event);
                ResponseCmd.sendResponse(Response.OK,event);
            }
        };
        position.afterPropertiesSet();
        var message = new ServerMessageRequestProcessor();
        message.setServerDeviceSupplier(supplier);

        var listener = CustomerSipListener.getInstance();
        listener.addRequestProcessor(Request.REGISTER, new SipRequestProcessor() {
            @Override
            public void process(RequestEvent event) { process(event, event.getServerTransaction()); }

            @Override
            public void process(RequestEvent event, ServerTransaction transaction) {
                SIPRequest request = (SIPRequest) event.getRequest();
                // REGISTER To is the registering device's address-of-record, not the platform.
                String id = SipUtils.getUserIdFromFromHeader(request);
                if (id == null || !id.equals(SipUtils.getUserIdFromToHeader(request))
                        || !(request.getRequestURI() instanceof SipURI uri) || !platform.equals(uri.getUser())
                        || request.getExpires() == null
                        || request.getHeader("Contact") == null || transaction == null) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST, event, transaction);
                    return;
                }
                // Observe the exact genuine 401 challenge produced by Sip-Proxy, not one we fabricate.
                ServerTransaction observed = (ServerTransaction) Proxy.newProxyInstance(
                        ServerTransaction.class.getClassLoader(), new Class<?>[] {ServerTransaction.class},
                        (proxy, method, arguments) -> {
                            if (method.getName().equals("sendResponse") && arguments[0] instanceof Response response
                                    && response.getStatusCode() == Response.UNAUTHORIZED
                                    && response.getHeader(WWWAuthenticateHeader.NAME) instanceof WWWAuthenticateHeader header) {
                                supplier.issuedChallenge(request, header.getNonce());
                            }
                            try {
                                return method.invoke(transaction, arguments);
                            } catch (InvocationTargetException ex) {
                                throw ex.getCause();
                            }
                        });
                synchronized (stripe(deviceOrder, id)) {
                    registrar.process(new RequestEvent(event.getSource(), observed, event.getDialog(), request));
                }
            }
        });
        listener.addRequestProcessor(Request.MESSAGE, new SipRequestProcessor() {
            @Override
            public void process(RequestEvent event) { process(event, event.getServerTransaction()); }

            @Override
            public void process(RequestEvent event, ServerTransaction transaction) {
                byte[] body = event.getRequest().getRawContent();
                if (body == null || body.length == 0 || body.length > 8_192
                        || new String(body, StandardCharsets.UTF_8).contains("<!DOCTYPE")) {
                    ResponseCmd.sendResponse(Response.BAD_REQUEST, event, transaction);
                    return;
                }
                message.process(event, transaction);
            }
        });

        var http = HttpServer.create(new InetSocketAddress(HOST, webPort), 16);
        var layer = new SipLayer();
        try {
            layer.addListeningPoint(HOST, sipPort, listener, false);
            var udp = SipLayer.getUdpSipProvider(HOST);
            if (udp == null || udp.getListeningPoint("UDP").getPort() != sipPort) {
                throw new IllegalStateException("Sip-Proxy failed to bind the UDP lab target");
            }
            http.createContext("/api/evidence", exchange -> {
                try (exchange) {
                    if (!exchange.getRequestURI().getPath().equals("/api/evidence")) {
                        exchange.sendResponseHeaders(404, -1);
                    } else if (!exchange.getRequestMethod().equals("GET")) {
                        exchange.sendResponseHeaders(405, -1);
                    } else {
                        byte[] body = JSON.toJSONBytes(sessions.evidence());
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.getResponseHeaders().set("Cache-Control", "no-store");
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                }
            });
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                http.stop(0);
                layer.destroy();
            }, "sip-peer-shutdown"));
            http.start();
            System.out.printf("GB28181 lab peer listening on %s:%d; evidence http://%s:%d/api/evidence%n",
                    HOST, sipPort, HOST, webPort);
            new CountDownLatch(1).await();
        } catch (Exception ex) {
            http.stop(0);
            layer.destroy();
            throw ex;
        }
    }

    private static Object stripe(Object[] stripes, String id) {
        return stripes[id.hashCode() & (stripes.length - 1)];
    }

    private static RemoteAddressInfo actualSource(SIPRequest request) {
        return SipUtils.getRemoteAddressFromRequest(request, true);
    }

    private record Challenge(String id, String host, int port, String transport, long issuedAt) {
        boolean valid(String device, RemoteAddressInfo remote, String protocol, long now) {
            return id.equals(device) && host.equals(remote.getIp()) && port == remote.getPort()
                    && transport.equalsIgnoreCase(protocol) && now - issuedAt < NONCE_VALID_NANOS;
        }
    }

    private static final class PeerSupplier implements ServerDeviceSupplier {
        private volatile FromDevice platform;
        private final String password;
        private final LabSessions sessions;
        private final ConcurrentHashMap<String, Challenge> nonces = new ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicLong nextSweep = new java.util.concurrent.atomic.AtomicLong();

        PeerSupplier(FromDevice platform, String password, LabSessions sessions) {
            this.platform = platform;
            this.password = password;
            this.sessions = sessions;
            nextSweep.set(System.nanoTime() + NONCE_SWEEP_NANOS);
        }

        @Override public Device getDevice(String id) { return sessions.lookup(id); }
        @Override public FromDevice getServerFromDevice() { return platform; }
        @Override public void setServerFromDevice(FromDevice fromDevice) { this.platform = fromDevice; }

        @Override
        public boolean checkDevice(RequestEvent evt) {
            return platform.getUserId().equals(SipUtils.getUserIdFromToHeader((SIPRequest) evt.getRequest()));
        }

        void issuedChallenge(SIPRequest request, String nonce) {
            long now = System.nanoTime();
            long sweep = nextSweep.get();
            if (now - sweep >= 0 && nextSweep.compareAndSet(sweep, now + NONCE_SWEEP_NANOS)) {
                nonces.values().removeIf(c -> now - c.issuedAt() >= NONCE_VALID_NANOS);
            }
            RemoteAddressInfo remote = actualSource(request);
            nonces.put(nonce, new Challenge(SipUtils.getUserIdFromFromHeader(request),
                    remote.getIp(), remote.getPort(), request.getTopmostViaHeader().getTransport(), now));
        }

        @Override
        public boolean authenticate(String device, SIPRequest request) {
            var header = (AuthorizationHeader) request.getHeader(AuthorizationHeader.NAME);
            boolean accepted = false;
            if (device != null && device.matches("[0-9]{20}") && header != null && header.getNonce() != null
                    && device.equals(header.getUsername()) && REALM.equals(header.getRealm())
                    && "Digest".equalsIgnoreCase(header.getScheme()) && header.getURI() != null
                    // JAIN decodes the digest URI as GenericURI, so compare the signed wire value.
                    && request.getRequestURI().toString().equals(header.getURI().toString())
                    && (header.getAlgorithm() == null || "MD5".equalsIgnoreCase(header.getAlgorithm()))) {
                String nonce = header.getNonce();
                Challenge challenge = nonces.get(nonce);
                accepted = challenge != null
                        && challenge.valid(device, actualSource(request), request.getTopmostViaHeader().getTransport(), System.nanoTime())
                        && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(request, password)
                        && nonces.remove(nonce, challenge);
            }
            if (!accepted) sessions.authFailure();
            return accepted;
        }
    }
}
