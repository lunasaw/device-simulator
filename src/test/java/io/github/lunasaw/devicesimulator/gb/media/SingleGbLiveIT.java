package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;

import javax.sip.SipFactory;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in integration test; only synthetic video and IPv4 loopback sockets. */
final class SingleGbLiveIT {
    private static final String DEVICE="34020000001320000001";
    private static final String CHANNEL="34020000001310000001";
    private static final String LOOPBACK="127.0.0.1";
    private static final long SSRC=10_000_001L;

    @Test void liveCliRegistersDecodesAndCleansUpOnByeAndSignal(@org.junit.jupiter.api.io.TempDir Path scratch) throws Exception {
        verifyLive(scratch,false);
    }

    @Test void voglanderOfferDecodesAndReleasesRtp(@org.junit.jupiter.api.io.TempDir Path scratch) throws Exception {
        verifyLive(scratch,true);
    }

    private static final long COMPAT_SSRC=123_456_789L;

    @Test void streamProfileIsInertInCompatibilityMode() throws Exception {
        var negotiator=new LabLiveNegotiation("34020000002000000001",15060,15061,
                new RtpReceiverPolicy(31000,31063,true),16000);
        var platform="34020000002000000001";
        var raw=compatSdp(platform,31040);
        var with=negotiator.negotiate(createInvite(platform,15060,15061,raw),DEVICE,"fixedTag01");
        var without=negotiator.negotiate(createInvite(platform,15060,15061,
                raw.replace("a=streamprofile:0\r\n","")),DEVICE,"fixedTag01");
        assertEquals(with.destination(),without.destination());
        assertEquals(with.payloadType(),without.payloadType());
        assertEquals(with.ssrc(),without.ssrc());
        assertEquals(with.leaseSeconds(),without.leaseSeconds());
        assertArrayEquals(with.answer().getRawContent(),without.answer().getRawContent());
    }

    private static void verifyLive(Path scratch, boolean compat) throws Exception {
        var loopback=InetAddress.getByName(LOOPBACK);
        var parser=SipFactory.getInstance().createMessageFactory();
        try(var peer=new DatagramSocket(0,loopback);var rtp=new DatagramSocket(0,loopback)) {
            int senderPort;
            try(var spare=new DatagramSocket(0,loopback)) { senderPort=spare.getLocalPort(); }
            int lower=rtp.getLocalPort()-1;
            if(lower==peer.getLocalPort() || lower==senderPort) lower=rtp.getLocalPort();
            peer.setSoTimeout(3500);
            rtp.setReceiveBufferSize(512*1024);
            String password=UUID.randomUUID().toString();
            Path secret=scratch.resolve("lab-secret");
            Files.writeString(secret,password);
            var command=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-jar",System.getProperty("simulator.jar"),DEVICE,
                    Integer.toString(peer.getLocalPort()),Integer.toString(compat?lower:rtp.getLocalPort()),Integer.toString(senderPort));
            command.environment().remove("DEVICE_SIMULATOR_VOGLANDER_COMPAT");
            command.environment().remove("DEVICE_SIMULATOR_RTP_RECEIVER_MAX");
            if (compat) {
                command.environment().put("DEVICE_SIMULATOR_VOGLANDER_COMPAT","true");
                command.environment().put("DEVICE_SIMULATOR_RTP_RECEIVER_MAX",Integer.toString(rtp.getLocalPort()));
            }
            command.environment().remove("DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE");
            command.environment().put("DEVICE_SIMULATOR_SIP_PASSWORD_FILE",secret.toString());
            command.environment().put("DEVICE_SIMULATOR_SIP_SERVER_ID","34020000002000000001");
            Path runtimeLog=scratch.resolve("runtime.log");
            var simulator=command.redirectErrorStream(true).redirectOutput(runtimeLog.toFile()).start();
            try {
                var registration=receive(peer,16384);
                var reg=register(peer,registration,password,240);
                var platform=((javax.sip.address.SipURI)reg.getRequestURI()).getUser();
                var deviceSocket=registration.getSocketAddress();
                int devicePort=registration.getPort();
                var catalog=SipRequestBuilderFactory.createMessageRequest(
                        FromDevice.getInstance(platform,LOOPBACK,peer.getLocalPort()),
                        ToDevice.getInstance(DEVICE,LOOPBACK,devicePort),
                        "<Query><CmdType>Catalog</CmdType><SN>7</SN><DeviceID>"+DEVICE+"</DeviceID></Query>",
                        "single-catalog@localhost");
                send(peer,deviceSocket,catalog.toString());
                assertEquals(200,parser.createResponse(wire(receive(peer,16384))).getStatusCode());
                var catalogReply=parser.createRequest(wire(receive(peer,16384)));
                assertEquals(Request.MESSAGE,catalogReply.getMethod());
                String catalogXml=new String(catalogReply.getRawContent(),StandardCharsets.UTF_8);
                assertTrue(catalogXml.contains("<SN>7</SN>") && catalogXml.contains("<SumNum>1</SumNum>")
                        && catalogXml.contains("<Item><DeviceID>"+CHANNEL+"</DeviceID>"),catalogXml);
                send(peer,deviceSocket,SipRequestUtils.createResponse(200,catalogReply).toString());


                var compatOffer=compatSdp(platform,rtp.getLocalPort());
                var rejectedOffers=new java.util.ArrayList<String>();
                if(!compat) rejectedOffers.add(compatOffer);
                else {
                    rejectedOffers.add(compatSdp(platform,rtp.getLocalPort()+1));
                    rejectedOffers.add(compatOffer.replace("96 PS/90000","96 H265/90000"));
                    rejectedOffers.add(compatOffer.replace("97 H264/90000","97 PS/90000"));
                    rejectedOffers.add(compatOffer.replace("m=video "+rtp.getLocalPort()+" RTP/AVP 96 97",
                            "m=video "+rtp.getLocalPort()+" RTP/AVP 97"));
                    for(String wrong: java.util.List.of("34020000001310000002:0","34020000001310099999:0",
                            "http://127.0.0.1/","",CHANNEL+":1",CHANNEL+":0\r\nu="+CHANNEL+":0"))
                        rejectedOffers.add(compatOffer.replace("u="+CHANNEL+":0","u="+wrong));
                    for(String wrong: java.util.List.of("streamprofile","streamprofile:1","streamprofile:0\r\na=streamprofile:0"))
                        rejectedOffers.add(compatOffer.replace("streamprofile:0",wrong));
                    rejectedOffers.add(compatOffer.replace("a=streamprofile:0\r\n","")
                            .replace("t=0 0\r\n","t=0 0\r\na=streamprofile:0\r\n"));
                    for(String wrong: java.util.List.of("0000000000","4294967296","12345678","12345678901","12345678x",
                            COMPAT_SSRC+"\r\ny="+COMPAT_SSRC))
                        rejectedOffers.add(compatOffer.replace("y="+COMPAT_SSRC,"y="+wrong));
                }
                for(String rejected:rejectedOffers)
                    assertRejected(peer,deviceSocket,createInvite(platform,peer.getLocalPort(),devicePort,rejected),parser);
                var invite=compat?createInvite(platform,peer.getLocalPort(),devicePort,compatOffer)
                        :invite(platform,peer.getLocalPort(),devicePort,rtp.getLocalPort());
                send(peer,deviceSocket,invite.toString());
                var trying=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(100,trying.getStatusCode());
                var answer=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(200,answer.getStatusCode());
                var answerSdp=new String(answer.getRawContent(),StandardCharsets.US_ASCII);
                assertTrue(answerSdp.contains("s=Play\r\n") && answerSdp.contains("t=0 0\r\n") && answerSdp.contains("PS/90000"),answerSdp);
                if(compat) {
                    assertTrue(answerSdp.contains("y="+COMPAT_SSRC+"\r\n"),answerSdp);
                    assertFalse(answerSdp.contains("streamprofile"));
                    assertFalse(answerSdp.contains("97 H264"));
                }
                String tag=((ToHeader)answer.getHeader(ToHeader.NAME)).getTag();
                long seq=((CSeqHeader)invite.getHeader(CSeqHeader.NAME)).getSeqNumber();
                rtp.setSoTimeout(160);
                assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP must wait for ACK");
                send(peer,deviceSocket,control(invite,"ACK",seq,tag).toString());

                var capture=captureRtp(rtp,senderPort,compat?COMPAT_SSRC:SSRC,1500);
                send(peer,deviceSocket,control(invite,"BYE",seq+1,tag).toString());
                var bye=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(200,bye.getStatusCode());
                assertEquals("BYE",((CSeqHeader)bye.getHeader(CSeqHeader.NAME)).getMethod());
                try(var released=new DatagramSocket(senderPort,loopback)) {
                    assertEquals(senderPort,released.getLocalPort(),"BYE must release the actual UDP sender socket");
                }
                drain(rtp);
                // A delayed duplicate of the already completed dialog cannot restart media.
                send(peer,deviceSocket,control(invite,"ACK",seq,tag).toString());
                rtp.setSoTimeout(550);
                assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP must stay quiet after BYE");

                verifyDecoded(capture,8);

                var second=compat?createInvite(platform,peer.getLocalPort(),devicePort,
                        compatOffer.replace("a=streamprofile:0\r\n","").replace("m=video "+rtp.getLocalPort()+" RTP/AVP 96 97",
                        "m=video "+rtp.getLocalPort()+" RTP/AVP 97 98").replace("96 PS/90000","98 PS/90000"))
                        :invite(platform,peer.getLocalPort(),devicePort,rtp.getLocalPort());
                send(peer,deviceSocket,second.toString());
                assertEquals(100,parser.createResponse(wire(receive(peer,16384))).getStatusCode());
                var secondAnswer=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(200,secondAnswer.getStatusCode());
                send(peer,deviceSocket,control(second,"ACK",((CSeqHeader)second.getHeader(CSeqHeader.NAME)).getSeqNumber(),((ToHeader)secondAnswer.getHeader(ToHeader.NAME)).getTag()).toString());
                rtp.setSoTimeout(1400);
                var secondPacket=receive(rtp,1500);
                assertEquals(senderPort,secondPacket.getPort());
                if(compat) {
                    String secondSdp=new String(secondAnswer.getRawContent(),StandardCharsets.US_ASCII);
                    assertTrue(secondSdp.contains("98 PS/90000") && !secondSdp.contains("97 H264"));
                    var header=ByteBuffer.wrap(secondPacket.getData(),0,secondPacket.getLength());
                    assertEquals(98,header.get(1)&0x7f);
                    assertEquals(COMPAT_SSRC,Integer.toUnsignedLong(header.getInt(8)));
                }
                simulator.destroy();
                register(peer,receive(peer,16384),password,0);
                assertTrue(simulator.waitFor(8,TimeUnit.SECONDS));
                assertTrue(Files.readString(runtimeLog).contains("Unregistered "+DEVICE),Files.readString(runtimeLog));
                try(var released=new DatagramSocket(senderPort,loopback);var sipReleased=new DatagramSocket(devicePort,loopback)) {
                    assertEquals(senderPort,released.getLocalPort(),"Shutdown must reclaim an active RTP sender");
                    assertEquals(devicePort,sipReleased.getLocalPort(),"Shutdown must reclaim the actual SIP socket");
                }
            } finally {
                if(simulator.isAlive()) { simulator.destroyForcibly(); simulator.waitFor(5,TimeUnit.SECONDS); }
            }
        }
    }

    @Test void demoConsoleWaitsForOperatorAndReplaysOnRegistration(@org.junit.jupiter.api.io.TempDir Path scratch)
            throws Exception {
        int port;
        try(var web=new ServerSocket(0,1,InetAddress.getByName(LOOPBACK))) { port=web.getLocalPort(); }
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("simulator.jar"),"io.github.lunasaw.devicesimulator.web.Main");
        var env=builder.environment();
        env.keySet().removeIf(k->k.startsWith("DS_") || k.startsWith("DEVICE_SIMULATOR_"));
        env.put("DS_STATE_DIR",scratch.toString());
        env.put("DS_HTTP_PORT",Integer.toString(port));
        env.put("DS_SINGLE_DEMO","1");
        var log=scratch.resolve("demo.log");
        var console=builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        var client=HttpClient.newHttpClient();
        var origin="http://127.0.0.1:"+port;
        var get=HttpRequest.newBuilder(URI.create(origin+"/manual/api/status")).timeout(Duration.ofSeconds(3)).build();
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        try {
            awaitManualPage(client,origin,console,log);
            assertStatus(client,origin,"unregistered","offline");
            for(int attempt=0;attempt<2;attempt++) {
                assertAcknowledged(manualAction(client,origin,"register"));
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                var status=mapper.readTree(client.send(get,HttpResponse.BodyHandlers.ofString()).body());
                while(System.nanoTime()<end && status.path("demoPackets").asLong()<5) {
                    Thread.sleep(50);
                    status=mapper.readTree(client.send(get,HttpResponse.BodyHandlers.ofString()).body());
                }
                assertTrue(status.path("demo").asBoolean());
                assertFalse(status.path("upstream").path("authConfigured").asBoolean());
                assertTrue(status.path("demoPackets").asLong()>=5,status.toString());
                assertStatus(client,origin,"registered","playing");
                assertAcknowledged(manualAction(client,origin,"position"));
                if(attempt==0) {
                    assertAcknowledged(manualAction(client,origin,"register"));
                    long heartbeatDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(14);
                    while(System.nanoTime()<heartbeatDeadline && status.path("heartbeats").isEmpty()) {
                        Thread.sleep(150);
                        status=mapper.readTree(client.send(get,HttpResponse.BodyHandlers.ofString()).body());
                    }
                    assertTrue(status.path("heartbeats").path(0).path("ok").asBoolean(),status.toString());
                    assertTrue(status.path("stream").path("elapsedMs").asLong()>8500);
                    assertAcknowledged(manualAction(client,origin,"unregister"));
                    assertStatus(client,origin,"unregistered","offline");
                    assertEquals(0,mapper.readTree(client.send(get,HttpResponse.BodyHandlers.ofString()).body())
                            .path("demoPackets").asLong(-1));
                }
            }
        } finally {
            console.destroy();
            if(!console.waitFor(8,TimeUnit.SECONDS)) console.destroyForcibly().waitFor(5,TimeUnit.SECONDS);
        }
        assertTrue(Files.readString(log).contains("Unregistered "+DEVICE),Files.readString(log));
    }

    @Test void mountedConsoleSustainsLiveAndReplaysUntilUnregistered(@org.junit.jupiter.api.io.TempDir Path scratch) throws Exception {
        var loopback=InetAddress.getByName(LOOPBACK);
        try (var registrar=new DatagramSocket(0,loopback); var command=new DatagramSocket(0,loopback);
             var rtp=new DatagramSocket(0,loopback)) {
            int webPort,senderPort;
            try (var web=new ServerSocket(0,1,loopback); var spare=new DatagramSocket(0,loopback)) {
                webPort=web.getLocalPort();
                senderPort=spare.getLocalPort();
            }
            var password=UUID.randomUUID().toString();
            var bundle=Files.writeString(scratch.resolve("device.properties"),"""
                    host=127.0.0.1
                    port=%d
                    commandPort=%d
                    serverId=34020000002000000001
                    deviceId=%s
                    password=%s
                    revision=1
                    """.formatted(registrar.getLocalPort(),command.getLocalPort(),DEVICE,password));
            var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "-cp",System.getProperty("simulator.jar"),"io.github.lunasaw.devicesimulator.web.Main");
            var env=builder.environment();
            env.keySet().removeIf(k->k.startsWith("DS_") || k.startsWith("DEVICE_SIMULATOR_"));
            env.put("DS_STATE_DIR",scratch.toString());
            env.put("DS_HTTP_PORT",Integer.toString(webPort));
            env.put("DS_SINGLE_DEMO","1"); // The explicit managed peer must win over the bundled demo.
            env.put("DEVICE_SIMULATOR_SIP_CONFIG_FILE",bundle.toString());
            env.put("DEVICE_SIMULATOR_RTP_RECEIVER_MIN",Integer.toString(rtp.getLocalPort()));
            env.put("DEVICE_SIMULATOR_RTP_SOURCE_PORT",Integer.toString(senderPort));
            var log=scratch.resolve("console.log");
            var console=builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                var client=HttpClient.newHttpClient();
                var origin="http://127.0.0.1:"+webPort;
                awaitManualPage(client,origin,console,log);
                registrar.setSoTimeout(300);
                assertThrows(SocketTimeoutException.class,()->receive(registrar,16384),"Opening the page must not register");
                registrar.setSoTimeout(3500);
                var pending=manualAction(client,origin,"register");
                var registration=receive(registrar,16384);
                var reg=register(registrar,registration,password,240);
                assertAcknowledged(pending);
                var platform=((javax.sip.address.SipURI)reg.getRequestURI()).getUser();
                var target=registration.getSocketAddress();
                var parser=SipFactory.getInstance().createMessageFactory();
                command.setSoTimeout(3500);
                rtp.setReceiveBufferSize(512*1024);
                var stopFirst=play(command,registration,rtp,platform);

                // Exercise both the old 20 s fixture end and the old 22 s dialog timer.
                long start=System.nanoTime();
                var heartbeats=confirmTwoHeartbeats(registrar);
                var capture=captureRtp(rtp,senderPort,SSRC,23_000);
                assertTrue(System.nanoTime()-start>Duration.ofSeconds(22).toNanos());
                heartbeats.get(3,TimeUnit.SECONDS);
                assertStatus(client,origin,"registered","playing");
                var snapshot = new com.fasterxml.jackson.databind.ObjectMapper().readTree(client.send(
                        HttpRequest.newBuilder(URI.create(origin+"/manual/api/status")).build(),
                        HttpResponse.BodyHandlers.ofString()).body());
                assertTrue(snapshot.path("onlineMs").asLong()>=22000);
                assertTrue(snapshot.path("stream").path("elapsedMs").asLong()>=22000);
                assertTrue(snapshot.path("stream").path("bytesSent").asLong()>0);
                assertEquals(2,snapshot.path("heartbeats").size());
                for(String method : new String[]{"REGISTER","INVITE","ACK","Keepalive"})
                    assertTrue(snapshot.path("events").toString().contains(method), method);
                var preview = HttpRequest.newBuilder(URI.create(origin+"/manual/api/preview.mp4")).build();
                var movie = client.send(preview,HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200,movie.statusCode());
                assertEquals("video/mp4",movie.headers().firstValue("Content-Type").orElseThrow());
                assertEquals("ftyp",new String(movie.body(),4,4,StandardCharsets.US_ASCII));
                send(command,target,stopFirst.toString());
                var bye=parser.createResponse(wire(receive(command,16384)));
                assertEquals(200,bye.getStatusCode());
                assertEquals("BYE",((CSeqHeader)bye.getHeader(CSeqHeader.NAME)).getMethod());
                try (var released=new DatagramSocket(senderPort,loopback)) {
                    assertEquals(senderPort,released.getLocalPort());
                }
                assertStatus(client,origin,"registered","ready");
                drain(rtp);

                assertEquals(404,client.send(preview,HttpResponse.BodyHandlers.discarding()).statusCode());
                // Immediately reuse the same ports with a new Call-ID.
                var stopSecond=play(command,registration,rtp,platform);
                rtp.setSoTimeout(1500);
                assertEquals(senderPort,receive(rtp,1500).getPort());
                assertStatus(client,origin,"registered","playing");
                // A registrar outage must free this stream, then accept a fresh dialog after reconnect.
                registrar.setSoTimeout(3500);
                var renewal=manualAction(client,origin,"register");
                var renewalRequest=parser.createRequest(wire(receive(registrar,16384)));
                assertEquals(Request.REGISTER,renewalRequest.getMethod());
                send(registrar,target,SipRequestUtils.createResponse(503,renewalRequest).toString());
                assertTrue(renewal.get(4,TimeUnit.SECONDS).body().contains("\"sipStatus\":503"));
                assertStatus(client,origin,"reconnecting","offline");
                drain(rtp);
                rtp.setSoTimeout(350);
                assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP while reconnecting");
                var retry=receive(registrar,16384);
                assertEquals(target,retry.getSocketAddress());
                register(registrar,retry,password,240);
                // Confirm that the device has processed the successful REGISTER before the next INVITE.
                var status=URI.create(origin+"/manual/api/status");
                for(int i=0;i<50;i++) {
                    var value=client.send(HttpRequest.newBuilder(status).GET().build(),HttpResponse.BodyHandlers.ofString());
                    if(value.body().contains("\"media\":\"ready\"")) break;
                    Thread.sleep(20);
                }
                assertStatus(client,origin,"registered","ready");
                play(command,registration,rtp,platform);
                send(command,target,stopSecond.toString());
                assertEquals(200,parser.createResponse(wire(receive(command,16384))).getStatusCode());
                rtp.setSoTimeout(1500);
                assertEquals(senderPort,receive(rtp,1500).getPort());
                assertStatus(client,origin,"registered","playing");
                var unregister=manualAction(client,origin,"unregister");
                register(registrar,receive(registrar,16384),password,0);
                assertAcknowledged(unregister);
                assertStatus(client,origin,"unregistered","offline");
                try (var released=new DatagramSocket(senderPort,loopback)) {
                    assertEquals(senderPort,released.getLocalPort());
                }
                drain(rtp);
                rtp.setSoTimeout(550);
                assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP after unregister");
                verifyDecoded(capture,220);
                verifyPresentationTimes(capture.ps());
                registrar.setSoTimeout(1500);
                assertThrows(SocketTimeoutException.class,()->receive(registrar,16384),"Reconnected after explicit unregister");
            } finally {
                console.destroy();
                if(!console.waitFor(8,TimeUnit.SECONDS)) console.destroyForcibly().waitFor(5,TimeUnit.SECONDS);
            }
        }
    }

    private static Request play(DatagramSocket command,DatagramPacket registration,DatagramSocket rtp,String platform)
            throws Exception {
        var parser=SipFactory.getInstance().createMessageFactory();
        var request=invite(platform,command.getLocalPort(),registration.getPort(),rtp.getLocalPort());
        send(command,registration.getSocketAddress(),request.toString());
        assertEquals(100,parser.createResponse(wire(receive(command,16384))).getStatusCode());
        var answer=parser.createResponse(wire(receive(command,16384)));
        assertEquals(200,answer.getStatusCode());
        String tag=((ToHeader)answer.getHeader(ToHeader.NAME)).getTag();
        long seq=((CSeqHeader)request.getHeader(CSeqHeader.NAME)).getSeqNumber();
        rtp.setSoTimeout(120);
        assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP before ACK");
        send(command,registration.getSocketAddress(),control(request,"ACK",seq,tag).toString());
        return control(request,"BYE",seq+1,tag);
    }

    private static void awaitManualPage(HttpClient client,String origin,Process console,Path log) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(origin+"/manual/")).timeout(Duration.ofSeconds(4)).build();
        for(int i=0;i<80 && console.isAlive();i++) {
            try {
                var page=client.send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(200,page.statusCode());
                assertTrue(page.body().contains("data-action=\"register\""));
                return;
            } catch(java.net.ConnectException starting) { Thread.sleep(100); }
        }
        fail("Unified console failed to start: "+Files.readString(log));
    }

    private static CompletableFuture<HttpResponse<String>> manualAction(HttpClient client,String origin,String operation) {
        var request=HttpRequest.newBuilder(URI.create(origin+"/manual/api/"+operation)).timeout(Duration.ofSeconds(8))
                .header("Origin",origin).header("X-Simulator-Action","1").POST(HttpRequest.BodyPublishers.noBody()).build();
        return client.sendAsync(request,HttpResponse.BodyHandlers.ofString());
    }

    private static void assertAcknowledged(CompletableFuture<HttpResponse<String>> pending) throws Exception {
        var reply=pending.get(5,TimeUnit.SECONDS);
        assertEquals(200,reply.statusCode(),reply.body());
        assertTrue(reply.body().contains("\"result\":\"ack\"") && reply.body().contains("\"sipStatus\":200"),reply.body());
    }

    private static void assertStatus(HttpClient client,String origin,String registration,String media) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(origin+"/manual/api/status")).timeout(Duration.ofSeconds(4)).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());
        var status=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        assertEquals(registration,status.path("registration").asText(),response.body());
        assertEquals(media,status.path("media").asText(),response.body());
    }

    private static CompletableFuture<Void> confirmTwoHeartbeats(DatagramSocket registrar) {
        return CompletableFuture.runAsync(()->{
            try {
                var parser=SipFactory.getInstance().createMessageFactory();
                registrar.setSoTimeout(14000);
                for(int i=0;i<2;i++) {
                    var input=receive(registrar,16384);
                    var request=parser.createRequest(wire(input));
                    assertEquals(Request.MESSAGE,request.getMethod());
                    assertTrue(wire(input).contains("<CmdType>Keepalive</CmdType>"));
                    send(registrar,input.getSocketAddress(),SipRequestUtils.createResponse(200,request).toString());
                }
            } catch(Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
        });
    }

    private static void drain(DatagramSocket rtp) throws Exception {
        rtp.setSoTimeout(30);
        try { for(int i=0;i<64;i++) receive(rtp,1500); }
        catch(SocketTimeoutException expected) { /* Drain datagrams queued before stopping. */ }
    }

    private static void verifyPresentationTimes(byte[] ps) throws Exception {
        String pts=tool(ps,"ffprobe","-v","error","-f","mpeg","-select_streams","v:0",
                "-show_entries","frame=pts","-of","csv=p=0","pipe:0");
        // Some frames lack an explicit PES timestamp. Compare all available 90 kHz samples across the loop.
        var times=pts.lines().map(line->line.split(",",2)[0]).filter(v->v.matches("[0-9]+"))
                .mapToLong(Long::parseLong).toArray();
        assertTrue(times.length>1,"No H.264 timestamps");
        for(int i=1;i<times.length;i++) assertTrue(times[i]>times[i-1],"PS presentation clock jumped backwards");
        assertTrue(times[times.length-1]-times[0]>22L*90_000,"PS presentation clock stopped at the loop");
    }

    private record Capture(byte[] ps,int packets) {}

    private static Capture captureRtp(DatagramSocket rtp,int senderPort,long ssrc,int durationMillis) throws Exception {
        rtp.setSoTimeout(1500);
        var capture=new ByteArrayOutputStream();
        var pending=new ByteArrayOutputStream();
        long firstTime=-1,lastTime=-1;
        int packets=0,previous=-1;
        long timeLimit=System.nanoTime()+Duration.ofMillis(durationMillis+3000).toNanos();
        while(System.nanoTime()<timeLimit) {
            var datagram=receive(rtp,1500);
            assertEquals(rtp.getLocalAddress(),datagram.getAddress());
            assertEquals(senderPort,datagram.getPort());
            var data=ByteBuffer.wrap(datagram.getData(),0,datagram.getLength());
            assertEquals(0x80,data.get()&0xff);
            assertEquals(96,data.get()&0x7f);
            int current=Short.toUnsignedInt(data.getShort());
            if(previous>=0) assertEquals((previous+1)&0xffff,current);
            previous=current;
            long timestamp=Integer.toUnsignedLong(data.getInt());
            assertEquals(ssrc,Integer.toUnsignedLong(data.getInt()));
            if(firstTime<0) firstTime=timestamp;
            if(lastTime>=0 && timestamp!=lastTime) {
                assertTrue(((timestamp-lastTime)&0xffff_ffffL)<=90_000, "RTP clock jumped");
                pending.writeTo(capture); pending.reset();
                if(((timestamp-firstTime)&0xffff_ffffL)>=durationMillis*90L) return new Capture(capture.toByteArray(),packets);
            }
            lastTime=timestamp;
            pending.write(datagram.getData(),12,datagram.getLength()-12);
            packets++;
        }
        return fail("RTP did not span "+durationMillis+" ms");
    }

    private static void verifyDecoded(Capture capture,int minimumFrames) throws Exception {
        assertTrue(capture.packets()>15);
        byte[] ps=capture.ps();
        assertArrayEquals(new byte[]{0,0,1,(byte)0xba},java.util.Arrays.copyOf(ps,4));
        int psm=-1;
        for(int i=0;i+20<=Math.min(ps.length,2048);i++) {
            if(ps[i]==0 && ps[i+1]==0 && ps[i+2]==1 && ps[i+3]==(byte)0xbc) { psm=i; break; }
        }
        assertTrue(psm>=0,"initial PS pack must carry its program stream map");
        assertEquals(0x1b,ps[psm+12]&0xff,"PS map must identify AVC, not MPEG-TS");
        String probe=tool(ps,"ffprobe","-v","error","-f","mpeg","-count_frames","-show_entries",
                "stream=codec_name,width,height,nb_read_frames","-of","csv=p=0","pipe:0");
        assertTrue(probe.contains("h264,160,90"),probe);
        String frameMd5=tool(ps,"ffmpeg","-v","error","-f","mpeg","-i","pipe:0",
                "-map","0:v:0","-threads","1","-f","framemd5","pipe:1");
        var frames=frameMd5.lines().filter(line->!line.startsWith("#")&&!line.isBlank()).toList();
        assertTrue(frames.size()>=minimumFrames,frameMd5);
        assertTrue(frames.stream().map(x->x.substring(x.lastIndexOf(',')+1).trim()).distinct().count()>3);
        System.out.printf("GB live localhost: RTP=%d PS=%d decoded=%d H.264 160x90; BYE released socket%n",
                capture.packets(),ps.length,frames.size());
    }

    private static Request register(DatagramSocket peer,DatagramPacket packet,String password,int expires) throws Exception {
        var parser=SipFactory.getInstance().createMessageFactory();
        var request=parser.createRequest(wire(packet));
        assertEquals(Request.REGISTER,request.getMethod());
        assertEquals(expires,request.getExpires().getExpires());
        String nonce=UUID.randomUUID().toString(),realm="isolated-fixture";
        var challenge=SipRequestUtils.createResponse(401,request);
        challenge.addHeader(SipRequestUtils.createWWWAuthenticateHeader("Digest",realm,nonce,"MD5"));
        send(peer,packet.getSocketAddress(),challenge.toString());
        var authentication=receive(peer,16384);
        assertEquals(packet.getSocketAddress(),authentication.getSocketAddress());
        var retry=parser.createRequest(wire(authentication));
        var header=(AuthorizationHeader)retry.getHeader(AuthorizationHeader.NAME);
        assertEquals(Request.REGISTER,retry.getMethod());
        assertEquals(expires,retry.getExpires().getExpires());
        assertNotNull(header);
        assertEquals(DEVICE,header.getUsername());
        assertEquals(nonce,header.getNonce());
        assertEquals(realm,header.getRealm());
        assertEquals(retry.getRequestURI().toString(),header.getURI().toString());
        String a2="REGISTER:"+header.getURI();
        String qop=header.getQop();
        if ("auth-int".equals(qop)) a2+=":"+md5("");
        String digestFields=md5(DEVICE+":"+realm+":"+password)+":"+nonce+":";
        if(qop!=null) digestFields+=String.format(java.util.Locale.ROOT,"%08x",header.getNonceCount())
                +":"+header.getCNonce()+":"+qop+":";
        assertEquals(md5(digestFields+md5(a2)),header.getResponse());
        send(peer,authentication.getSocketAddress(),SipRequestUtils.createResponse(200,retry).toString());
        return retry;
    }

    private static String md5(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.US_ASCII)));
    }

    private static String compatSdp(String platform,int media) {
        return "v=0\r\no="+platform+" 0 0 IN IP4 "+LOOPBACK+"\r\ns=Play\r\nu="+CHANNEL+":0\r\nc=IN IP4 "+LOOPBACK
                +"\r\nt=0 0\r\nm=video "+media+" RTP/AVP 96 97\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\na=rtpmap:97 H264/90000\r\ny="
                +COMPAT_SSRC+"\r\na=streamprofile:0\r\n";
    }

    private static void assertRejected(DatagramSocket peer, java.net.SocketAddress target, Request req,
                                       javax.sip.message.MessageFactory parser) throws Exception {
        send(peer,target,req.toString());
        assertEquals(488,parser.createResponse(wire(receive(peer,16384))).getStatusCode());
    }

    private static Request invite(String platform,int peer,int local,int media) throws Exception {
        String sdp="v=0\r\no="+platform+" 0 0 IN IP4 "+LOOPBACK+"\r\ns=Play\r\nc=IN IP4 "+LOOPBACK+"\r\nt=0 0\r\nm=video "+media+" RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny="+String.format(java.util.Locale.ROOT,"%010d",SSRC)+"\r\n";
        return createInvite(platform,peer,local,sdp);
    }

    private static Request createInvite(String platform,int peer,int local,String sdp) throws Exception {
        var req=SipRequestBuilderFactory.createInviteRequest(FromDevice.getInstance(platform,LOOPBACK,peer),
                ToDevice.getInstance(CHANNEL,LOOPBACK,local),sdp,CHANNEL+":"+SSRC+","+platform+":0",
                UUID.randomUUID()+"@localhost");
        ((CSeqHeader)req.getHeader(CSeqHeader.NAME)).setSeqNumber(1);
        ((ViaHeader)req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-fixed-media-invite");
        return req;
    }

    private static Request control(Request invite,String method,long seq,String tag) throws Exception {
        var req=(Request)invite.clone();
        req.setMethod(method);
        var cseq=(CSeqHeader)req.getHeader(CSeqHeader.NAME);
        cseq.setMethod(method); cseq.setSeqNumber(seq);
        ((ToHeader)req.getHeader(ToHeader.NAME)).setTag(tag);
        ((ViaHeader)req.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-fixed-media-"+method);
        req.removeContent();
        return req;
    }

    private static void send(DatagramSocket socket,java.net.SocketAddress address,String value) throws Exception {
        byte[] bytes=value.getBytes(StandardCharsets.US_ASCII);
        socket.send(new DatagramPacket(bytes,bytes.length,address));
    }

    private static DatagramPacket receive(DatagramSocket socket,int capacity) throws Exception {
        var packet=new DatagramPacket(new byte[capacity],capacity); socket.receive(packet); return packet;
    }

    private static String wire(DatagramPacket packet) {
        return new String(packet.getData(),0,packet.getLength(),StandardCharsets.US_ASCII);
    }

    private static String tool(byte[] bytes,String... command) throws Exception {
        var process=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var output=CompletableFuture.supplyAsync(()->{
                try(var stream=process.getInputStream()) {
                    return new String(stream.readNBytes(64*1024),StandardCharsets.UTF_8);
                } catch(java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            });
            try(var input=process.getOutputStream()) { input.write(bytes); }
            assertTrue(process.waitFor(15,TimeUnit.SECONDS));
            assertEquals(0,process.exitValue());
            return output.get(1,TimeUnit.SECONDS);
        } finally { process.destroyForcibly(); }
    }
}
