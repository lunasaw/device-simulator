package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import gov.nist.javax.sip.message.SIPMessage;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.mockito.MockedStatic;

import javax.sip.header.ContactHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.DatagramSocketImpl;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** SIP messages cross the real gateway codec. Only the datagram transport is replaced. */
final class UpperSipFixture implements AutoCloseable {
    static final String SERVER = "34020000002000000001";
    static final String DEVICE = "34020000001320000007";
    static final String OTHER = "34020000001320000008";
    static final String SECRET = "synthetic-upper-only";
    static final InetSocketAddress SOURCE = new InetSocketAddress("127.0.0.1", 5062);
    static final String ROLE = "GB_UPPER";
    static final String CALL = "reg-1@127.0.0.1";

    private final MockedStatic<DatagramChannel> channels = mockStatic(DatagramChannel.class);
    final LoopbackProtocolRegistry registry;
    final LoopbackPeerProtocolGateway gateway;
    final BlockingQueue<PeerProtocolGateway.UpperEvent> events = new LinkedBlockingQueue<>();
    final Udp udp;

    UpperSipFixture() throws Exception { this(Clock.systemUTC()); }

    UpperSipFixture(Clock clock) throws Exception {
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        props.setProperty("v2.allowPrivate", "true");
        registry = new LoopbackProtocolRegistry(new DeploymentPolicy(props), props, null);
        gateway = new LoopbackPeerProtocolGateway(registry, clock);
        gateway.onUpperEvent(events::add);
        udp = useSocket(5060);
    }

    Udp useSocket(int port) throws Exception {
        Udp udp = new Udp(port);
        channels.when(() -> DatagramChannel.open(StandardProtocolFamily.INET)).thenReturn(udp.channel);
        return udp;
    }

    static ObjectNode config() {
        return StrictJson.obj().put("role", ROLE).put("source", "LOCAL").put("gbId", SERVER);
    }

    static PeerProtocolGateway.Launch launch(String password, String... allowedIds) {
        return new PeerProtocolGateway.Launch("S1", "run-1", password, Set.of(allowedIds));
    }

    void start(ObjectNode config, PeerProtocolGateway.Launch launch) {
        gateway.startPeer("U1", ROLE, config, 3, launch);
    }

    void startNone() {
        start(config().put("authMode", "NONE"), launch(null));
    }

    static Request register(int seq, int expires) throws Exception {
        return register(DEVICE, SERVER, seq, expires, CALL);
    }

    static Request register(String fromId, String toId, int seq, int expires, String callId) throws Exception {
        FromDevice from = FromDevice.getInstance(fromId, "127.0.0.1", 5062, "UDP");
        ToDevice to = ToDevice.getInstance(toId, "127.0.0.1", 5060, "UDP");
        Request req = SipRequestBuilderFactory.createRegisterRequest(from, to, expires, callId);
        ((ToHeader) req.getHeader(ToHeader.NAME)).setAddress(SipRequestUtils.createAddress(fromId, "127.0.0.1:5060"));
        ((ContactHeader) req.getHeader(ContactHeader.NAME)).setExpires(expires);
        LoopbackSipSupport.assignSequenceAndBranch(req, seq);
        return req;
    }

    static Request authorize(Request req, Response challenge, String username, String password) throws Exception {
        req.addHeader(LoopbackSipSupport.buildDigestAuthorization(req, challenge, username, password));
        return req;
    }

    static Request message(String fromId, String xml, int seq) throws Exception {
        FromDevice from = FromDevice.getInstance(fromId, "127.0.0.1", 5062, "UDP");
        ToDevice to = ToDevice.getInstance(SERVER, "127.0.0.1", 5060, "UDP");
        Request msg = SipRequestBuilderFactory.createMessageRequest(from, to, xml, "notify-" + seq + "@127.0.0.1");
        msg.setContent(xml.getBytes(StandardCharsets.UTF_8),
                SipRequestUtils.createContentTypeHeader("Application", "MANSCDP+xml"));
        LoopbackSipSupport.assignSequenceAndBranch(msg, seq);
        return msg;
    }

    PeerProtocolGateway.UpperEvent event() throws InterruptedException {
        var event = events.poll(3, TimeUnit.SECONDS);
        assertThat(event).as("a sanitized protocol event").isNotNull();
        return event;
    }

    @Override public void close() {
        try {
            gateway.close();
        } finally {
            channels.close();
        }
    }

    static final class Udp {
        @FunctionalInterface
        interface SendHandler {
            void send(DatagramPacket packet) throws Exception;
        }

        @SuppressWarnings("deprecation")
        private static final DatagramSocketImpl NOOP_IMPL = new DatagramSocketImpl() {
            @Override protected void create() {}
            @Override protected void bind(int lport, InetAddress laddr) {}
            @Override protected void send(DatagramPacket p) {}
            @Override protected int peek(InetAddress i) { return 0; }
            @Override protected int peekData(DatagramPacket p) { return 0; }
            @Override protected void receive(DatagramPacket p) {}
            @Override protected void setTTL(byte ttl) {}
            @Override protected byte getTTL() { return 0; }
            @Override protected void setTimeToLive(int ttl) {}
            @Override protected int getTimeToLive() { return 0; }
            @Override protected void join(InetAddress inetaddr) {}
            @Override protected void leave(InetAddress inetaddr) {}
            @Override protected void joinGroup(SocketAddress mcastaddr, NetworkInterface netIf) {}
            @Override protected void leaveGroup(SocketAddress mcastaddr, NetworkInterface netIf) {}
            @Override protected void close() {}
            @Override public void setOption(int optID, Object value) {}
            @Override public Object getOption(int optID) { return null; }
        };

        final DatagramChannel channel = mock(DatagramChannel.class);
        final DatagramSocket socket;
        private final BlockingQueue<DatagramPacket> incoming = new LinkedBlockingQueue<>();
        final BlockingQueue<DatagramPacket> outgoing = new LinkedBlockingQueue<>();
        private final DatagramPacket stop = new DatagramPacket(new byte[0], 0);
        private volatile boolean closed;
        private final AtomicReference<IOException> sendFailure = new AtomicReference<>();
        private final AtomicReference<SocketException> bindFailure = new AtomicReference<>();
        private final AtomicReference<SocketAddress> boundAddress = new AtomicReference<>();
        private final AtomicReference<SendHandler> sendHandler = new AtomicReference<>();
        private final AtomicInteger sentCount = new AtomicInteger();

        // Thread-safe hooks: SIP worker threads invoke isClosed()/receive()/send() concurrently,
        // so socket is an in-memory DatagramSocket rather than a Mockito mock.
        void failNextSend(String detail) { sendFailure.set(new IOException(detail)); }
        void failBind(SocketException failure) { bindFailure.set(failure); }
        SocketAddress boundAddress() { return boundAddress.get(); }
        void onSend(SendHandler handler) { sendHandler.set(handler); }
        int sentCount() { return sentCount.get(); }
        void resetSentCount() { sentCount.set(0); }

        Udp(int port) throws Exception {
            this.socket = new DatagramSocket(NOOP_IMPL) {
                @Override
                public void bind(SocketAddress addr) throws SocketException {
                    SocketException error = bindFailure.get();
                    if (error != null) throw error;
                    boundAddress.set(addr);
                }

                @Override public void setReceiveBufferSize(int size) {}
                @Override public void setSendBufferSize(int size) {}
                @Override public void setSoTimeout(int timeout) {}
                @Override public void setReuseAddress(boolean on) {}
                @Override public boolean isBound() { return boundAddress.get() != null; }
                @Override public int getLocalPort() { return port; }
                @Override public SocketAddress getLocalSocketAddress() { return boundAddress.get(); }
                @Override public boolean isClosed() { return closed; }

                @Override
                public void close() {
                    closed = true;
                    incoming.offer(stop);
                }

                @Override
                public void receive(DatagramPacket dest) throws IOException {
                    if (closed && incoming.isEmpty()) throw new SocketException("closed");
                    DatagramPacket packet;
                    try {
                        packet = incoming.take();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new SocketException("interrupted");
                    }
                    if (packet == stop) throw new SocketException("closed");
                    dest.setSocketAddress(packet.getSocketAddress());
                    dest.setData(packet.getData(), 0, packet.getLength());
                }

                @Override
                public void send(DatagramPacket packet) throws IOException {
                    sentCount.incrementAndGet();
                    IOException error = sendFailure.getAndSet(null);
                    if (error != null) throw error;
                    SendHandler handler = sendHandler.get();
                    if (handler != null) {
                        try {
                            handler.send(packet);
                        } catch (IOException | RuntimeException | Error ex) {
                            throw ex;
                        } catch (Exception ex) {
                            throw new IOException(ex);
                        }
                        return;
                    }
                    outgoing.add(packet);
                }
            };
            when(channel.socket()).thenReturn(socket);
        }

        void receive(Message msg, InetSocketAddress source) {
            // JAIN SIP encodeAsBytes writes its argument back into the top Via. Preserve the declared transport.
            String transport = ((ViaHeader) msg.getHeader(ViaHeader.NAME)).getTransport();
            receiveWire(((SIPMessage) msg).encodeAsBytes(transport), source);
        }

        void receiveWire(byte[] data, InetSocketAddress source) {
            incoming.add(new DatagramPacket(data, data.length, source));
        }

        Message next(InetSocketAddress expectedDestination) throws Exception {
            DatagramPacket packet = outgoing.poll(3, TimeUnit.SECONDS);
            assertThat(packet).as("upper SIP output").isNotNull();
            assertThat(packet.getSocketAddress()).isEqualTo(expectedDestination);
            return LoopbackSipSupport.parseSip(packet.getData(), packet.getLength());
        }

        Response reply(Request req, InetSocketAddress source) throws Exception {
            receive(req, source);
            return (Response) next(source);
        }

        Response reply(Request req) throws Exception {
            return reply(req, SOURCE);
        }
    }
}
