package io.github.lunasaw.devicesimulator.gb;

import javax.sip.SipFactory;
import javax.sip.message.Request;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class SingleGbWebIT {
    @TempDir Path scratch;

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
                    Integer.toString(receiver.getLocalPort()),Integer.toString(sourcePort))
                    .redirectErrorStream(true).redirectOutput(scratch.resolve("web.log").toFile());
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
    @Test void managedModeAcceptsCatalogOnlyFromItsConfiguredCommandEndpoint() throws Exception {
        var loop = InetAddress.getByName("127.0.0.1");
        try (var registrar = new DatagramSocket(0,loop); var command = new DatagramSocket(0,loop);
             var unlisted = new DatagramSocket(0,loop); var rtp = new DatagramSocket(0,loop)) {
            int webPort, sourcePort;
            try (var spareWeb=new ServerSocket(0,1,loop); var spareRtp=new DatagramSocket(0,loop)) {
                webPort=spareWeb.getLocalPort(); sourcePort=spareRtp.getLocalPort();
            }
            var bundle=java.nio.file.Files.createTempFile("gb-managed-test-", ".properties");
            var settings=new java.util.Properties();
            settings.setProperty("host","127.0.0.1");
            settings.setProperty("port",Integer.toString(registrar.getLocalPort()));
            settings.setProperty("commandPort",Integer.toString(command.getLocalPort()));
            settings.setProperty("serverId","34020000002000000001");
            settings.setProperty("deviceId","34020000001320000001");
            settings.setProperty("password","synthetic fixture");
            settings.setProperty("revision","1");
            try(var out=java.nio.file.Files.newOutputStream(bundle)){settings.store(out,null);}
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-jar",System.getProperty("simulator.jar"),"--web-config",Integer.toString(webPort))
                    .redirectErrorStream(true).redirectOutput(scratch.resolve("web.log").toFile());
            builder.environment().keySet().removeIf(k -> k.startsWith("DEVICE_SIMULATOR_"));
            builder.environment().put("DEVICE_SIMULATOR_SIP_CONFIG_FILE",bundle.toString());
            builder.environment().put("DEVICE_SIMULATOR_RTP_RECEIVER_MIN",Integer.toString(rtp.getLocalPort()));
            builder.environment().put("DEVICE_SIMULATOR_RTP_SOURCE_PORT",Integer.toString(sourcePort));
            var process=builder.start();
            try {
                var client=HttpClient.newHttpClient();
                var origin="http://127.0.0.1:"+webPort;
                awaitPage(client,origin,process);
                registrar.setSoTimeout(3500);
                var parser=SipFactory.getInstance().createMessageFactory();
                var pending=client.sendAsync(action(origin,"register",origin),HttpResponse.BodyHandlers.ofString());
                var reg=receive(registrar);
                var request=parser.createRequest(wire(reg));
                // A response from the configured command port is still not a registrar response.
                reply(command,reg,request,403);
                reply(registrar,reg,request,200);
                assertAck(pending.get(4,TimeUnit.SECONDS));
                sendCatalog(unlisted,reg.getSocketAddress(),reg.getPort(),"unlisted-1");
                unlisted.setSoTimeout(250);
                assertThrows(SocketTimeoutException.class,()->receive(unlisted));
                sendCatalog(command,reg.getSocketAddress(),reg.getPort(),"command-2");
                command.setSoTimeout(2500);
                assertEquals(200,parser.createResponse(wire(receive(command))).getStatusCode());
                var catalogue=receive(registrar);
                var result=parser.createRequest(wire(catalogue));
                var xml=new String(result.getRawContent(),StandardCharsets.UTF_8);
                assertTrue(xml.contains("<CmdType>Catalog</CmdType>") && xml.contains("34020000001310000001"));
                reply(registrar,catalogue,result,200);
                var terminal=client.sendAsync(action(origin,"unregister",origin),HttpResponse.BodyHandlers.ofString());
                var last=receive(registrar);
                reply(registrar,last,parser.createRequest(wire(last)),200);
                assertAck(terminal.get(4,TimeUnit.SECONDS));
            } finally {
                process.destroy();
                if(!process.waitFor(8,TimeUnit.SECONDS))process.destroyForcibly();
                java.nio.file.Files.deleteIfExists(bundle);
            }
        }
    }

    private static void sendCatalog(DatagramSocket peer,SocketAddress destination,int devicePort,String call) throws Exception {
        String id="34020000001320000001";
        String xml="<Query><CmdType>Catalog</CmdType><SN>1</SN><DeviceID>"+id+"</DeviceID></Query>";
        String w="MESSAGE sip:"+id+"@127.0.0.1:"+devicePort+" SIP/2.0\r\n"
            +"Via: SIP/2.0/UDP 127.0.0.1:"+peer.getLocalPort()+";branch=z9hG4bK"+call+";rport\r\n"
            +"From: <sip:34020000002000000001@127.0.0.1>;tag=fixture\r\n"
            +"To: <sip:"+id+"@127.0.0.1>\r\nCall-ID: "+call+"@local\r\nCSeq: 1 MESSAGE\r\n"
            +"Max-Forwards: 70\r\nContent-Type: Application/MANSCDP+xml\r\nContent-Length: "
            +xml.getBytes(StandardCharsets.UTF_8).length+"\r\n\r\n"+xml;
        byte[] bytes=w.getBytes(StandardCharsets.UTF_8);
        peer.send(new DatagramPacket(bytes,bytes.length,destination));
    }

    @Test void webRenewsAndRecoversOnlyUntilExplicitLogout() throws Exception {
        var loop = InetAddress.getByName("127.0.0.1");
        try (var peer = new DatagramSocket(0, loop)) {
            var bundle = scratch.resolve("sip.properties");
            java.nio.file.Files.writeString(bundle, """
                    host=127.0.0.1
                    port=%d
                    serverId=34020000002000000001
                    deviceId=34020000001320000001
                    password=fixture
                    revision=1
                    """.formatted(peer.getLocalPort()));
            var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(loop,0),8);
            try (var web = SingleGbWeb.mount(server,bundle.toString())) {
                server.start();
                var client = HttpClient.newHttpClient();
                var origin = "http://127.0.0.1:"+server.getAddress().getPort();
                var root = origin+"/manual";
                var parser = SipFactory.getInstance().createMessageFactory();
                peer.setSoTimeout(3500);
                var page = get(client,root+"/");
                assertTrue(page.body().contains("信令记录") && page.body().contains("直播预览"));
                assertEquals(200,get(client,root+"/console.css").statusCode());
                assertEquals(404,get(client,root+"/api/preview.mp4").statusCode());
                var json = new com.fasterxml.jackson.databind.ObjectMapper();
                var idle = get(client,root+"/api/status").body();
                assertFalse(idle.contains("fixture"));
                var config = json.readTree(idle).path("upstream");
                assertEquals(peer.getLocalPort(),config.path("port").asInt());
                assertTrue(config.path("authConfigured").asBoolean());
                var register = client.sendAsync(action(root,"register",origin),HttpResponse.BodyHandlers.ofString());
                var initial = receive(peer);
                var request = parser.createRequest(wire(initial));
                var ok = SipRequestUtils.createResponse(200,request);
                ok.setHeader(SipFactory.getInstance().createHeaderFactory().createExpiresHeader(3));
                var bytes = ok.toString().getBytes(StandardCharsets.UTF_8);
                peer.send(new DatagramPacket(bytes,bytes.length,initial.getSocketAddress()));
                assertAck(register.get(4,TimeUnit.SECONDS));

                var renew = receive(peer);
                var renewal = parser.createRequest(wire(renew));
                assertEquals(Request.REGISTER,renewal.getMethod());
                assertTrue(renewal.getExpires().getExpires()>0);
                reply(peer,renew,renewal,503);
                var retry = receive(peer);
                assertEquals(initial.getSocketAddress(),retry.getSocketAddress());
                assertTrue(get(client,root+"/api/status").body().contains("reconnecting"));
                var snapshot = json.readTree(get(client,root+"/api/status").body());
                assertEquals(1,snapshot.path("reconnects").asInt());
                assertEquals(0,snapshot.path("onlineMs").asLong(-1));
                assertTrue(snapshot.path("events").toString().contains("503"));
                var reconnect = parser.createRequest(wire(retry));
                assertEquals(Request.REGISTER,reconnect.getMethod());
                assertTrue(reconnect.getExpires().getExpires()>0);
                reply(peer,retry,reconnect,200);
                for(int i=0;i<40 && !get(client,root+"/api/status").body().contains("\"registration\":\"registered\"");i++)
                    Thread.sleep(25);
                assertTrue(get(client,root+"/api/status").body().contains("\"registration\":\"registered\""));

                // A final authentication rejection must not trigger a loop with obsolete credentials.
                var rejected = client.sendAsync(action(root,"register",origin),HttpResponse.BodyHandlers.ofString());
                var denied = receive(peer);
                reply(peer,denied,parser.createRequest(wire(denied)),403);
                assertTrue(rejected.get(4,TimeUnit.SECONDS).body().contains("\"sipStatus\":403"));
                assertTrue(get(client,root+"/api/status").body().contains("\"registration\":\"rejected\""));
                peer.setSoTimeout(1250);
                assertThrows(SocketTimeoutException.class,()->receive(peer));
                // Explicit logout during backoff cancels the pending registration attempt.
                var restart = client.sendAsync(action(root,"register",origin),HttpResponse.BodyHandlers.ofString());
                var again = receive(peer);
                reply(peer,again,parser.createRequest(wire(again)),200);
                assertAck(restart.get(4,TimeUnit.SECONDS));
                var unavailable = client.sendAsync(action(root,"register",origin),HttpResponse.BodyHandlers.ofString());
                var lost = receive(peer);
                reply(peer,lost,parser.createRequest(wire(lost)),503);
                assertTrue(unavailable.get(4,TimeUnit.SECONDS).body().contains("\"sipStatus\":503"));
                assertTrue(get(client,root+"/api/status").body().contains("reconnecting"));
                var logout = client.sendAsync(action(root,"unregister",origin),HttpResponse.BodyHandlers.ofString());
                var removal = receive(peer);
                var stop = parser.createRequest(wire(removal));
                assertEquals(0,stop.getExpires().getExpires());
                reply(peer,removal,stop,200);
                assertAck(logout.get(4,TimeUnit.SECONDS));
                peer.setSoTimeout(1250);
                assertThrows(SocketTimeoutException.class,()->receive(peer));
            } finally { server.stop(0); }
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
