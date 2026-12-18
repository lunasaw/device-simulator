package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sip.SipFactory;
import javax.sip.header.ViaHeader;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class SingleGbLifecycleIT {
    private static final String DEVICE = "34020000001320000001";
    private static final String HOST = "127.0.0.1";
    private DatagramSocket peer;
    private Process simulator;
    private MessageFactory parser;
    private Request registration;

    @BeforeEach void startCli(@TempDir Path scratch) throws Exception {
        parser = SipFactory.getInstance().createMessageFactory();
        var loop = InetAddress.getByName(HOST);
        peer = new DatagramSocket(0, loop);
        int receiver, source;
        try (var rtp = new DatagramSocket(0, loop); var spare = new DatagramSocket(0, loop)) {
            receiver = rtp.getLocalPort();
            source = spare.getLocalPort();
        }
        var cli = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", System.getProperty("simulator.jar"), DEVICE, Integer.toString(peer.getLocalPort()),
                Integer.toString(receiver), Integer.toString(source));
        cli.environment().keySet().removeIf(key -> key.startsWith("DEVICE_SIMULATOR_"));
        simulator = cli.redirectErrorStream(true).redirectOutput(scratch.resolve("cli.log").toFile()).start();
        registration = parser.createRequest(receive("REGISTER ", 6000));
        assertTrue(registration.getExpires().getExpires() > 0);
    }

    @AfterEach void close() throws Exception {
        if (simulator != null && simulator.isAlive()) simulator.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        if (peer != null) peer.close();
    }

    @Test void renewsBeforeShortLeaseExpiresAndReregistersAfterLostReplies() throws Exception {
        var accepted = SipRequestUtils.createResponse(200, registration);
        accepted.setHeader(SipFactory.getInstance().createHeaderFactory().createExpiresHeader(3));
        long start = System.nanoTime();
        send(accepted);
        var renewal = parser.createRequest(receive("REGISTER ", 3000));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3), "renewal arrived after expiry");
        assertTrue(renewal.getExpires().getExpires() > 0);
        assertNotEquals(branch(registration), branch(renewal), "initial REGISTER retransmission");

        // Blackhole this transaction, including its retransmissions, until the old lease has lapsed.
        TimeUnit.NANOSECONDS.sleep(start + TimeUnit.MILLISECONDS.toNanos(3300) - System.nanoTime());
        queryStatus(1);
        assertEquals(404, parser.createResponse(receive("SIP/2.0 ", 2000)).getStatusCode());

        Request reconnect;
        do {
            reconnect = parser.createRequest(receive("REGISTER ", 8000));
        } while (branch(renewal).equals(branch(reconnect)));
        assertTrue(reconnect.getExpires().getExpires() > 0);
        send(SipRequestUtils.createResponse(200, reconnect));
        queryStatus(2);
        assertEquals(200, parser.createResponse(receive("SIP/2.0 ", 2000)).getStatusCode());
        var status = parser.createRequest(receive("MESSAGE ", 2000));
        var xml = new String(status.getRawContent(), StandardCharsets.UTF_8);
        assertTrue(xml.contains("<SN>2</SN>") && xml.contains("<DeviceID>" + DEVICE + "</DeviceID>")
                && xml.contains("<Online>ONLINE</Online>"), xml);
        send(SipRequestUtils.createResponse(200, status));
    }

    @Test void sigtermWhileKeepaliveIsUnansweredStillUnregisters() throws Exception {
        send(SipRequestUtils.createResponse(200, registration));
        assertTrue(receive("MESSAGE ", 14000).contains("<CmdType>Keepalive</CmdType>"));
        simulator.destroy();
        var unregister = parser.createRequest(receive("REGISTER ", 5000));
        assertEquals(0, unregister.getExpires().getExpires());
        send(SipRequestUtils.createResponse(200, unregister));
        assertTrue(simulator.waitFor(5, TimeUnit.SECONDS));
    }

    private void queryStatus(int serial) throws Exception {
        send(SipRequestBuilderFactory.createMessageRequest(
                FromDevice.getInstance("34020000002000000001", HOST, peer.getLocalPort()),
                ToDevice.getInstance(DEVICE, HOST, peer.getPort()),
                "<Query><CmdType>DeviceStatus</CmdType><SN>" + serial + "</SN><DeviceID>" + DEVICE + "</DeviceID></Query>",
                "status-" + serial + "@localhost"));
    }

    private static String branch(Request request) {
        return ((ViaHeader) request.getHeader(ViaHeader.NAME)).getBranch();
    }

    private void send(Object message) throws Exception {
        byte[] bytes = message.toString().getBytes(StandardCharsets.UTF_8);
        peer.send(new DatagramPacket(bytes, bytes.length, peer.getRemoteSocketAddress()));
    }

    private String receive(String prefix, int timeoutMs) throws Exception {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < until) {
            peer.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())));
            var packet = new DatagramPacket(new byte[16384], 16384);
            try { peer.receive(packet); }
            catch (SocketTimeoutException timeout) { break; }
            if (!peer.isConnected()) peer.connect(packet.getSocketAddress());
            String wire = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
            if (wire.startsWith(prefix)) return wire;
        }
        return fail("CLI did not send " + prefix + "within " + timeoutMs + " ms");
    }
}
