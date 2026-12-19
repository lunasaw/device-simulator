package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.SipFactory;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Private, unauthenticated demonstration peer. Each UDP socket only accepts its paired sender. */
final class SingleGbDemoPeer implements AutoCloseable {
    private static final String HOST = "127.0.0.1";
    private static final String PLATFORM = "34020000002000000001";
    private static final String DEVICE = "34020000001320000001";
    private static final String CHANNEL = "34020000001310000001";
    private final DatagramSocket sip, rtp;
    private final AtomicLong packets = new AtomicLong(-1);
    private Request invite;

    SingleGbDemoPeer() throws IOException {
        var loopback = InetAddress.getByName(HOST);
        sip = new DatagramSocket(0, loopback);
        try {
            rtp = new DatagramSocket(0, loopback);
        } catch (IOException e) {
            sip.close();
            throw e;
        }
    }

    SingleGbSession openSession() throws IOException {
        var loopback = sip.getLocalAddress();
        // Hold the chosen RTP source port while the session allocates its own SIP socket.
        try (var source = new DatagramSocket(0, loopback)) {
            int port = sip.getLocalPort();
            var options = new SingleGbMain.Options(DEVICE, port, rtp.getLocalPort(), source.getLocalPort());
            var config = new ManagedSipBundle(HOST, port, port, PLATFORM, DEVICE, null);
            var session = SingleGbSession.open(options, config);
            try {
                sip.connect(loopback, session.sipPort());
                rtp.connect(loopback, source.getLocalPort());
                start("gb-demo-sip", () -> serve(session));
                start("gb-demo-rtp", this::receiveMedia);
                return session;
            } catch (RuntimeException e) {
                session.close();
                throw e;
            }
        }
    }

    private static void start(String name, Runnable target) {
        var thread = new Thread(target,name);
        thread.setDaemon(true);
        thread.start();
    }

    long packets() { return Math.max(0,packets.get()); }

    private void receiveMedia() {
        var packet = new DatagramPacket(new byte[1500],1500);
        try {
            while (!rtp.isClosed()) {
                packet.setLength(packet.getData().length);
                rtp.receive(packet);
                if (packet.getLength() > 12 && packet.getData()[0] == (byte)0x80 && packet.getData()[1] == 96)
                    packets.updateAndGet(n -> n < 0 ? n : n + 1);
            }
        } catch (IOException e) {
            if (!rtp.isClosed()) System.err.println("Demo RTP receiver stopped");
        }
    }

    private void serve(SingleGbSession session) {
        try {
            var parser = SipFactory.getInstance().createMessageFactory();
            var packet = new DatagramPacket(new byte[16384],16384);
            while (!sip.isClosed()) {
                packet.setLength(packet.getData().length);
                sip.receive(packet);
                String wire = new String(packet.getData(),0,packet.getLength(),StandardCharsets.UTF_8);
                if (wire.startsWith("SIP/2.0 ")) {
                    acknowledge(parser.createResponse(wire));
                    continue;
                }
                var request = parser.createRequest(wire);
                if (Request.MESSAGE.equals(request.getMethod())) {
                    send(SipRequestUtils.createResponse(200,request));
                } else if (Request.REGISTER.equals(request.getMethod())) {
                    boolean logout = request.getExpires().getExpires() == 0;
                    if (logout) {
                        invite = null;
                        packets.set(-1);
                    }
                    send(SipRequestUtils.createResponse(200,request));
                    if (!logout) {
                        // Wait for the device's REGISTER completion before the first INVITE.
                        // A renewal must not replace a live dialog.
                        for (int i=0; i<100 && "offline".equals(session.media()); i++) Thread.sleep(5);
                        if ("ready".equals(session.media())) play();
                    }
                }
            }
        } catch (Exception e) {
            if (!sip.isClosed()) System.err.println("Demo SIP peer stopped: " + e.getClass().getSimpleName());
        }
    }

    private void play() throws Exception {
        String sdp = "v=0\r\no="+PLATFORM+" 0 0 IN IP4 "+HOST+"\r\ns=Play\r\nc=IN IP4 "+HOST+
                "\r\nt=0 0\r\nm=video "+rtp.getLocalPort()+" RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny=0010000001\r\n";
        invite = SipRequestBuilderFactory.createInviteRequest(FromDevice.getInstance(PLATFORM,HOST,sip.getLocalPort()),
                ToDevice.getInstance(CHANNEL,HOST,sip.getPort()),sdp,CHANNEL+":10000001,"+PLATFORM+":0",
                UUID.randomUUID()+"@localhost");
        // Each new Call-ID starts a fresh dialog. The SDK's clock-based CSeq can be zero.
        ((CSeqHeader)invite.getHeader(CSeqHeader.NAME)).setSeqNumber(1);
        ((ViaHeader)invite.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-"+UUID.randomUUID());
        packets.set(0);
        send(invite);
    }

    private void acknowledge(Response answer) throws Exception {
        if (invite == null || !invite.getHeader(CallIdHeader.NAME).equals(answer.getHeader(CallIdHeader.NAME))) return;
        if (answer.getStatusCode() >= 300) {
            invite = null;
            return;
        }
        if (answer.getStatusCode() != Response.OK) return;
        var ack = (Request) invite.clone();
        ack.setMethod(Request.ACK);
        ((CSeqHeader)ack.getHeader(CSeqHeader.NAME)).setMethod(Request.ACK);
        ((ToHeader)ack.getHeader(ToHeader.NAME)).setTag(((ToHeader)answer.getHeader(ToHeader.NAME)).getTag());
        ((ViaHeader)ack.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-"+UUID.randomUUID());
        ack.removeContent();
        send(ack);
    }

    private void send(javax.sip.message.Message message) throws IOException {
        byte[] bytes = message.toString().getBytes(StandardCharsets.UTF_8);
        sip.send(new DatagramPacket(bytes,bytes.length));
    }

    @Override public void close() {
        sip.close();
        rtp.close();
    }
}
