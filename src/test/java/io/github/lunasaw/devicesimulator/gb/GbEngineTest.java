package io.github.lunasaw.devicesimulator.gb;

import static org.junit.jupiter.api.Assertions.*;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class GbEngineTest {
    private static final String ID = "34020000001320000001";

    @Test void rejectsNonLabAddressBeforeOpeningSocket() {
        assertThrows(IllegalArgumentException.class, () -> new GbEngine("192.0.2.1", 5060));
    }

    @Test void registerAndKeepaliveAndUnregisterRequireActualMatchingReceipts() throws Exception {
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort())) {
            peer.setSoTimeout(4000);
            var register = engine.start(ID);
            var request = read(peer);
            assertTrue(request.wire.startsWith("REGISTER "));
            assertTrue(request.wire.contains(ID));
            assertFalse(register.isDone());
            request.answer(peer, "200 OK", true);
            assertTrue(register.get(4, TimeUnit.SECONDS));

            var heartbeat = engine.tick(ID);
            request = read(peer);
            assertTrue(request.wire.startsWith("MESSAGE "));
            assertTrue(request.wire.contains("<CmdType>Keepalive</CmdType>"));
            assertFalse(heartbeat.isDone());
            request.answer(peer, "200 OK", true);
            assertTrue(heartbeat.get(4, TimeUnit.SECONDS));

            var unregister = engine.stop(ID);
            request = read(peer);
            assertTrue(request.wire.startsWith("REGISTER "));
            assertEquals("0", request.header("Expires"));
            request.answer(peer, "200 OK", false);
            assertThrows(TimeoutException.class, () -> unregister.get(100, TimeUnit.MILLISECONDS));
            request.answer(peer, "200 OK", true);
            assertTrue(unregister.get(4, TimeUnit.SECONDS));
        }
    }

    @Test void sameSocketUsesIndependentDeviceCredentialsAndAuthenticatedUnregister() throws Exception {
        String second = "34020000001320000002";
        var secrets = Map.of(ID, "first-secret", second, "second-secret");
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort(), "34020000002000000001", secrets::get, false)) {
            peer.setSoTimeout(4000);
            var first = engine.start(ID);
            var last = engine.start(second);
            var firstRequest = read(peer);
            var secondRequest = read(peer);
            assertEquals(firstRequest.peerPacket.getSocketAddress(), secondRequest.peerPacket.getSocketAddress());
            assertNotEquals(firstRequest.header("Call-ID"), secondRequest.header("Call-ID"));
            challenge(peer, secondRequest, "second-nonce");
            challenge(peer, firstRequest, "first-nonce");
            var secondAuth = read(peer);
            var firstAuth = read(peer);
            confirmDigest(secondAuth, second, "second-secret", "second-nonce");
            confirmDigest(firstAuth, ID, "first-secret", "first-nonce");
            firstAuth.answer(peer, "200 OK", true);
            secondAuth.answer(peer, "403 Forbidden", true);
            assertTrue(first.get(4, TimeUnit.SECONDS));
            assertFalse(last.get(4, TimeUnit.SECONDS));

            var remove = engine.stop(ID);
            challenge(peer, read(peer), "remove-nonce");
            var unregister = read(peer);
            assertEquals("0", unregister.header("Expires"));
            confirmDigest(unregister, ID, "first-secret", "remove-nonce");
            unregister.answer(peer, "200 OK", true);
            assertTrue(remove.get(4, TimeUnit.SECONDS));
        }
    }

    @Test void routesCatalogToTheRequestedIdentityOnTheSharedPort() throws Exception {
        String second = "34020000001320000002";
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort())) {
            peer.setSoTimeout(4000);
            var first = engine.start(ID);
            read(peer).answer(peer, "200 OK", true);
            assertTrue(first.get(4, TimeUnit.SECONDS));
            var last = engine.start(second);
            var lastRegister = read(peer);
            lastRegister.answer(peer, "200 OK", true);
            assertTrue(last.get(4, TimeUnit.SECONDS));

            String local = "127.0.0.1:" + peer.getLocalPort();
            var destination = "sip:" + second + "@127.0.0.1:" + lastRegister.peerPacket.getPort();
            String xml = "<Query><CmdType>Catalog</CmdType><SN>4321</SN><DeviceID>" + second + "</DeviceID></Query>";
            byte[] catalog = ("MESSAGE " + destination + " SIP/2.0\r\nVia: SIP/2.0/UDP " + local
                    + ";branch=z9hG4bK-query\r\nFrom: <sip:34020000002000000001@" + local + ">;tag=lab"
                    + "\r\nTo: <" + destination + ">\r\nCall-ID: catalog-test@localhost\r\nCSeq: 1 MESSAGE"
                    + "\r\nMax-Forwards: 70\r\nContent-Type: Application/MANSCDP+xml\r\nContent-Length: "
                    + xml.length() + "\r\n\r\n" + xml).getBytes(StandardCharsets.UTF_8);
            peer.send(new DatagramPacket(catalog, catalog.length, lastRegister.peerPacket.getSocketAddress()));
            assertTrue(read(peer).wire.startsWith("SIP/2.0 200 "));
            var answer = read(peer);
            assertTrue(answer.wire.startsWith("MESSAGE "));
            assertTrue(answer.wire.contains("<SN>4321</SN><DeviceID>" + second + "</DeviceID>"));
            assertTrue(answer.wire.contains("<DeviceID>34020000001310000002</DeviceID>"));
            assertFalse(answer.wire.contains(ID));
            answer.answer(peer, "200 OK", true);
        }
    }

    @Test void expiredLeaseCannotReportOnlineOrSkipARealRegistration() throws Exception {
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort())) {
            peer.setSoTimeout(3000);
            var first = engine.start(ID);
            var registration = read(peer);
            registration.answer(peer, "200 OK", true, "Expires: 1\r\n");
            assertTrue(first.get(3, TimeUnit.SECONDS));
            Thread.sleep(1100);
            assertFalse(engine.registered(ID));
            for (String command : java.util.List.of("DeviceStatus", "Catalog")) {
                var message = io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory.createMessageRequest(
                        io.github.lunasaw.sip.common.entity.FromDevice.getInstance("34020000002000000001", "127.0.0.1", peer.getLocalPort()),
                        io.github.lunasaw.sip.common.entity.ToDevice.getInstance(ID, "127.0.0.1", registration.peerPacket.getPort()),
                        "<Query><CmdType>"+command+"</CmdType><SN>4</SN><DeviceID>"+ID+"</DeviceID></Query>",
                        command+"@localhost");
                var bytes = message.toString().getBytes(StandardCharsets.UTF_8);
                peer.send(new DatagramPacket(bytes, bytes.length, registration.peerPacket.getSocketAddress()));
                assertTrue(read(peer).wire.startsWith("SIP/2.0 404 "), command);
            }
            var retry = engine.start(ID);
            var fresh = read(peer);
            assertTrue(fresh.wire.startsWith("REGISTER "));
            fresh.answer(peer, "200 OK", true);
            assertTrue(retry.get(3, TimeUnit.SECONDS));
        }
    }

    @Test void spreadsSequentialDeviceRenewalsAcrossTheWholeSafeLeaseWindow() {
        var buckets = new java.util.TreeSet<Long>();
        for (int i = 1; i <= 20000; i++) {
            String id = String.format(java.util.Locale.ROOT, "3402000000132%07d", i);
            long delay = GbEngine.renewalDelayMillis(id, 240);
            assertEquals(delay, GbEngine.renewalDelayMillis(id, 240));
            assertTrue(delay >= 108000 && delay < 187200);
            buckets.add(delay / 1000);
        }
        assertTrue(buckets.size() >= 78, "sequential IDs must not bunch into one renewal phase");
    }

    @Test void heartbeatAndRegistrationRenewalAreSeparateTransactions() throws Exception {
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort())) {
            peer.setSoTimeout(4000);
            var registration = engine.start(ID);
            var registerPacket = read(peer);
            registerPacket.answer(peer, "200 OK", true, "Expires: 2\r\n");
            assertTrue(registration.get(4, TimeUnit.SECONDS));
            Thread.sleep(1620);
            var heartbeat = engine.tick(ID);
            var ping = read(peer);
            assertTrue(ping.wire.startsWith("MESSAGE "));
            ping.answer(peer, "200 OK", true);
            var renewal = read(peer);
            assertTrue(renewal.wire.startsWith("REGISTER "));
            assertEquals(registerPacket.header("Call-ID"), renewal.header("Call-ID"));
            assertNotEquals(ping.header("Call-ID"), renewal.header("Call-ID"));
            assertEquals(0, engine.renewalsConfirmed());
            assertTrue(heartbeat.get(4, TimeUnit.SECONDS), "renewal must not delay heartbeat acknowledgment");
            var unregister = engine.stop(ID);
            peer.setSoTimeout(100);
            assertThrows(java.net.SocketTimeoutException.class, () -> read(peer),
                    "unregister cannot race ahead of in-flight renewal");
            peer.setSoTimeout(4000);
            renewal.answer(peer, "200 OK", true);
            var deregister = read(peer);
            assertEquals("0", deregister.header("Expires"));
            deregister.answer(peer, "200 OK", true);
            assertTrue(unregister.get(4, TimeUnit.SECONDS));
            assertEquals(1, engine.renewalsConfirmed());
        }
    }

    private static void challenge(DatagramSocket peer, Packet request, String nonce) throws Exception {
        request.answer(peer, "401 Unauthorized", true, "WWW-Authenticate: Digest realm=\"lab\", nonce=\""
                + nonce + "\", algorithm=MD5\r\n");
    }

    private static void confirmDigest(Packet packet, String device, String password, String nonce) throws Exception {
        String auth = packet.header("Authorization");
        String uri = packet.wire.split(" ", 3)[1];
        String expected = md5(md5(device + ":lab:" + password) + ":" + nonce + ":" + md5("REGISTER:" + uri));
        assertTrue(auth.contains("username=\"" + device + "\""));
        assertTrue(auth.contains("nonce=\"" + nonce + "\""));
        assertTrue(auth.contains("response=\"" + expected + "\""));
    }

    private static String md5(String input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private static Packet read(DatagramSocket peer) throws Exception {
        var data = new DatagramPacket(new byte[8192], 8192);
        peer.receive(data);
        return new Packet(data, new String(data.getData(), 0, data.getLength(), StandardCharsets.UTF_8));
    }

    private record Packet(DatagramPacket peerPacket, String wire) {
        String header(String name) {
            for (var line : wire.split("\r?\n")) {
                var colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).equalsIgnoreCase(name)) {
                    return line.substring(colon + 1).trim();
                }
            }
            throw new AssertionError("Missing header " + name);
        }

        void answer(DatagramSocket socket, String status, boolean correctSequence) throws Exception {
            answer(socket, status, correctSequence, "");
        }

        void answer(DatagramSocket socket, String status, boolean correctSequence, String extra) throws Exception {
            var cseq = header("CSeq");
            if (!correctSequence) cseq = "9999" + cseq;
            byte[] reply = ("SIP/2.0 " + status + "\r\nVia: " + header("Via") + "\r\nFrom: "
                    + header("From") + "\r\nTo: " + header("To") + ";tag=lab\r\nCall-ID: "
                    + header("Call-ID") + "\r\nCSeq: " + cseq + "\r\n" + extra + "Content-Length: 0\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(reply, reply.length, peerPacket.getSocketAddress()));
        }
    }
}
