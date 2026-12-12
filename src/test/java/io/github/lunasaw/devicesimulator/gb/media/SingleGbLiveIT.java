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
import java.net.SocketTimeoutException;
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

                rtp.setSoTimeout(800);
                var capture=new ByteArrayOutputStream();
                var pending=new ByteArrayOutputStream();
                long firstTime=-1,lastTime=-1;
                int packets=0,previous=-1;
                long timeLimit=System.nanoTime()+Duration.ofSeconds(3).toNanos();
                while(System.nanoTime()<timeLimit) {
                    var datagram=receive(rtp,1500);
                    assertEquals(loopback,datagram.getAddress());
                    assertEquals(senderPort,datagram.getPort());
                    var data=ByteBuffer.wrap(datagram.getData(),0,datagram.getLength());
                    assertEquals(0x80,data.get()&0xff);
                    assertEquals(96,data.get()&0x7f);
                    int current=Short.toUnsignedInt(data.getShort());
                    if(previous>=0) assertEquals((previous+1)&0xffff,current);
                    previous=current;
                    long timestamp=Integer.toUnsignedLong(data.getInt());
                    assertEquals(compat?COMPAT_SSRC:SSRC,Integer.toUnsignedLong(data.getInt()));
                    if(firstTime<0) firstTime=timestamp;
                    if(lastTime>=0 && timestamp!=lastTime) {
                        pending.writeTo(capture); pending.reset();
                        if(((timestamp-firstTime)&0xffff_ffffL)>=135_000) break;
                    }
                    lastTime=timestamp;
                    pending.write(datagram.getData(),12,datagram.getLength()-12);
                    packets++;
                }
                assertTrue(packets>15);
                send(peer,deviceSocket,control(invite,"BYE",seq+1,tag).toString());
                var bye=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(200,bye.getStatusCode());
                assertEquals("BYE",((CSeqHeader)bye.getHeader(CSeqHeader.NAME)).getMethod());
                try(var released=new DatagramSocket(senderPort,loopback)) {
                    assertEquals(senderPort,released.getLocalPort(),"BYE must release the actual UDP sender socket");
                }
                rtp.setSoTimeout(30);
                try { for(int i=0;i<64;i++) receive(rtp,1500); }
                catch(SocketTimeoutException expected) { /* Drain datagrams already queued before BYE. */ }
                // A delayed duplicate of the already completed dialog cannot restart media.
                send(peer,deviceSocket,control(invite,"ACK",seq,tag).toString());
                rtp.setSoTimeout(550);
                assertThrows(SocketTimeoutException.class,()->receive(rtp,1500),"RTP must stay quiet after BYE");

                byte[] ps=capture.toByteArray();
                assertArrayEquals(new byte[]{0,0,1,(byte)0xba},java.util.Arrays.copyOf(ps,4));
                int psm=-1;
                for(int i=0;i+20<=Math.min(ps.length,2048);i++) {
                    if(ps[i]==0 && ps[i+1]==0 && ps[i+2]==1 && ps[i+3]==(byte)0xbc) { psm=i; break; }
                }
                assertTrue(psm>=0,"initial PS pack must carry its program stream map");
                assertEquals(0x1b,ps[psm+12]&0xff,"PS map must identify AVC, not MPEG-TS");
                String probe=tool(ps,"ffprobe","-v","error","-f","mpeg","-show_entries",
                        "stream=codec_name,width,height","-of","csv=p=0","pipe:0");
                assertTrue(probe.contains("h264,160,90"),probe);
                String frameMd5=tool(ps,"ffmpeg","-v","error","-f","mpeg","-i","pipe:0",
                        "-map","0:v:0","-threads","1","-f","framemd5","pipe:1");
                var frames=frameMd5.lines().filter(line->!line.startsWith("#")&&!line.isBlank()).toList();
                assertTrue(frames.size()>=8,frameMd5);
                assertTrue(frames.stream().map(x->x.substring(x.lastIndexOf(',')+1).trim()).distinct().count()>3);
                System.out.printf("GB live localhost: RTP=%d PS=%d decoded=%d H.264 160x90; BYE released socket%n",
                        packets,ps.length,frames.size());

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
