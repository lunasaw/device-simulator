package io.github.lunasaw.devicesimulator.gb;

import javax.sip.SipFactory;
import javax.sip.message.Request;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class SingleGbWebIT {
    @Test void webEmitsOnlyExplicitActionsAndReportsFinalSipOutcome() throws Exception {
        var loop = InetAddress.getByName("127.0.0.1");
        try (var peer = new DatagramSocket(0, loop); var receiver = new DatagramSocket(0, loop)) {
            int webPort, sourcePort;
            try (var spareWeb = new ServerSocket(0, 1, loop); var spareRtp = new DatagramSocket(0, loop)) {
                webPort = spareWeb.getLocalPort(); sourcePort = spareRtp.getLocalPort();
            }
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-jar",System.getProperty("simulator.jar"),"--web",Integer.toString(webPort),
                    "34020000001320000001",Integer.toString(peer.getLocalPort()),
                    Integer.toString(receiver.getLocalPort()),Integer.toString(sourcePort)).inheritIO();
            builder.environment().keySet().removeIf(k -> k.startsWith("DEVICE_SIMULATOR_"));
            builder.environment().put("DEVICE_SIMULATOR_POSITION_ZONE", "Asia/Shanghai");
            var process = builder.start();
            try {
                var client = HttpClient.newHttpClient();
                String origin = "http://127.0.0.1:" + webPort;
                awaitPage(client, origin, process);
                peer.setSoTimeout(300);
                assertThrows(SocketTimeoutException.class, () -> receive(peer));
                assertTrue(get(client,origin+"/api/status").body().contains("unregistered"));
                assertEquals(403,client.send(action(origin,"register","https://untrusted.example"),HttpResponse.BodyHandlers.ofString()).statusCode());
                assertThrows(SocketTimeoutException.class, () -> receive(peer));
                assertEquals(409,client.send(action(origin,"position",origin),HttpResponse.BodyHandlers.ofString()).statusCode());
                assertThrows(SocketTimeoutException.class, () -> receive(peer));

                var parser = SipFactory.getInstance().createMessageFactory();
                peer.setSoTimeout(3500);
                for (int attempt=0;attempt<2;attempt++) {
                    var result = client.sendAsync(action(origin,"register",origin),HttpResponse.BodyHandlers.ofString());
                    var input = receive(peer);
                    var reg=parser.createRequest(wire(input));
                    assertEquals(Request.REGISTER,reg.getMethod());
                    assertTrue(reg.getExpires().getExpires()>0);
                    reply(peer,input,reg,200);
                    assertAck(result.get(4,TimeUnit.SECONDS));
                }
                var report=client.sendAsync(action(origin,"position",origin),HttpResponse.BodyHandlers.ofString());
                var event=receive(peer);
                var msg=parser.createRequest(wire(event));
                assertEquals(Request.MESSAGE,msg.getMethod());
                String xml = new String(msg.getRawContent(),StandardCharsets.UTF_8);
                assertTrue(xml.contains("<Notify>") && xml.contains("<CmdType>MobilePosition</CmdType>")
                        && xml.contains("<DeviceID>34020000001320000001</DeviceID>")
                        && xml.contains("<Longitude>-140.0</Longitude>") && xml.contains("<Latitude>0.0</Latitude>"),xml);
                var time = java.util.regex.Pattern.compile("<Time>([^<]+)</Time>").matcher(xml);
                assertTrue(time.find(), "MobilePosition is missing Time");
                var reported = java.time.LocalDateTime.parse(time.group(1));
                var siteNow = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
                assertTrue(java.time.Duration.between(reported, siteNow).abs().getSeconds() < 8,
                        () -> "MobilePosition time is not local to the configured station: " + reported);
                reply(peer,event,msg,200);
                assertAck(report.get(4,TimeUnit.SECONDS));

                var rejected=client.sendAsync(action(origin,"position",origin),HttpResponse.BodyHandlers.ofString());
                var rejectedPacket=receive(peer);
                reply(peer,rejectedPacket,parser.createRequest(wire(rejectedPacket)),403);
                assertTrue(rejected.get(4,TimeUnit.SECONDS).body().contains("\"sipStatus\":403"));

                var timedOut=client.sendAsync(action(origin,"position",origin),HttpResponse.BodyHandlers.ofString());
                var timeoutPacket=receive(peer);
                String timeoutCall=parser.createRequest(wire(timeoutPacket)).getHeader("Call-ID").toString();
                assertTrue(timedOut.get(5,TimeUnit.SECONDS).body().contains("no_final_response"));
                peer.setSoTimeout(60);
                try { while (true) assertTrue(wire(receive(peer)).contains(timeoutCall.strip())); }
                catch (SocketTimeoutException expected) { /* Bounded SIP retries already finished. */ }

                peer.setSoTimeout(3500);
                var removed=client.sendAsync(action(origin,"unregister",origin),HttpResponse.BodyHandlers.ofString());
                var last=receive(peer);
                var dereg=parser.createRequest(wire(last));
                assertEquals(Request.REGISTER,dereg.getMethod());
                assertEquals(0,dereg.getExpires().getExpires());
                reply(peer,last,dereg,200);
                assertAck(removed.get(4,TimeUnit.SECONDS));
                assertTrue(get(client,origin+"/api/status").body().contains("unregistered"));
            } finally {
                process.destroy();
                if (!process.waitFor(8,TimeUnit.SECONDS)) process.destroyForcibly();
            }
        }
    }
    static HttpResponse<String> get(HttpClient client,String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4)).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void awaitPage(HttpClient client,String origin,Process p) throws Exception {
        for (int i=0;i<50 && p.isAlive();i++) {
            try { if (get(client,origin+"/").statusCode()==200) return; }
            catch (java.io.IOException expected) {}
            Thread.sleep(100);
        }
        fail("Standalone web page did not open");
    }
    private static HttpRequest action(String origin,String op,String claim) {
        return HttpRequest.newBuilder(URI.create(origin+"/api/"+op)).timeout(Duration.ofSeconds(8))
                .header("Origin",claim).header("X-Simulator-Action","1").POST(HttpRequest.BodyPublishers.noBody()).build();
    }
    private static void assertAck(HttpResponse<String> r) {
        assertEquals(200,r.statusCode(),r.body());
        assertTrue(r.body().contains("\"result\":\"ack\"") && r.body().contains("\"sipStatus\":200"),r.body());
    }
    private static DatagramPacket receive(DatagramSocket socket) throws Exception {
        var p=new DatagramPacket(new byte[16384],16384); socket.receive(p); return p;
    }
    private static String wire(DatagramPacket p) { return new String(p.getData(),0,p.getLength(),StandardCharsets.UTF_8); }
    private static void reply(DatagramSocket socket,DatagramPacket p,Request request,int code) throws Exception {
        byte[] data=SipRequestUtils.createResponse(code,request).toString().getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(data,data.length,p.getSocketAddress()));
    }
}
