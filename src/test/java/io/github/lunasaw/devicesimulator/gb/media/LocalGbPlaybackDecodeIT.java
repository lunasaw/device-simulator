package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.devicesimulator.gb.GbEngine;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import org.junit.jupiter.api.Test;

import javax.sip.SipFactory;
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
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in integration test; only synthetic video and IPv4 loopback sockets. */
final class LocalGbPlaybackDecodeIT {
    private static final String DEVICE="34020000001320000001";
    private static final String CHANNEL="34020000001310000001";
    private static final String LOOPBACK="127.0.0.1";
    private static final long SSRC=1_010_000_001L;

    @Test void fixedPlaybackIsSilentUntilAckThenDecodesAndStopsOnBye() throws Exception {
        assertFalse(System.getenv().containsKey("DEVICE_SIMULATOR_SIP_PASSWORD_FILE"),"Run in an isolated fixture environment");
        assertFalse(System.getenv().containsKey("DEVICE_SIMULATOR_SIP_DEVICE_PASSWORDS_FILE"),"Run in an isolated fixture environment");
        var loopback=InetAddress.getByName(LOOPBACK);
        var parser=SipFactory.getInstance().createMessageFactory();
        try(var peer=new DatagramSocket(0,loopback);var rtp=new DatagramSocket(0,loopback)) {
            int senderPort;
            try(var spare=new DatagramSocket(0,loopback)) { senderPort=spare.getLocalPort(); }
            peer.setSoTimeout(3500);
            rtp.setReceiveBufferSize(512*1024);
            try(var provider=LocalPsFixtureProvider.prepare(rtp.getLocalPort(),senderPort);
                var engine=new GbEngine(LOOPBACK,peer.getLocalPort(),
                        new LabPlaybackDispatcher.Configuration(rtp.getLocalPort(),senderPort,provider))) {
                var unauthorized=new LabPlaybackDispatcher.FixtureSpec("ignored",CHANNEL,
                        new java.net.InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,2}),rtp.getLocalPort()),
                        senderPort,96,SSRC,LocalPsFixtureProvider.FIXTURE_START,
                        LocalPsFixtureProvider.FIXTURE_START+LocalPsFixtureProvider.FIXTURE_SECONDS);
                assertTrue(provider.reserve(unauthorized).isCompletedExceptionally());
                var registered=engine.start(DEVICE);
                var registration=receive(peer,16384);
                var reg=parser.createRequest(wire(registration));
                assertEquals(Request.REGISTER,reg.getMethod());
                var platform=((javax.sip.address.SipURI)reg.getRequestURI()).getUser();
                var deviceSocket=registration.getSocketAddress();
                int devicePort=registration.getPort();
                send(peer,deviceSocket,SipRequestUtils.createResponse(200,reg).toString());
                assertTrue(registered.get(3,TimeUnit.SECONDS));

                var invite=invite(platform,peer.getLocalPort(),devicePort,rtp.getLocalPort());
                send(peer,deviceSocket,invite.toString());
                var trying=parser.createResponse(wire(receive(peer,16384)));
                var answer=parser.createResponse(wire(receive(peer,16384)));
                assertEquals(100,trying.getStatusCode());
                assertEquals(200,answer.getStatusCode());
                assertTrue(new String(answer.getRawContent(),StandardCharsets.US_ASCII).contains("PS/90000"));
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
                    assertEquals(SSRC,Integer.toUnsignedLong(data.getInt()));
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
                String probe=tool(ps,"/usr/bin/ffprobe","-v","error","-f","mpeg","-show_entries",
                        "stream=codec_name,width,height","-of","csv=p=0","pipe:0");
                assertTrue(probe.contains("h264,160,90"),probe);
                String frameMd5=tool(ps,"/usr/bin/ffmpeg","-v","error","-f","mpeg","-i","pipe:0",
                        "-map","0:v:0","-threads","1","-f","framemd5","pipe:1");
                var frames=frameMd5.lines().filter(line->!line.startsWith("#")&&!line.isBlank()).toList();
                assertTrue(frames.size()>=8,frameMd5);
                assertTrue(frames.stream().map(x->x.substring(x.lastIndexOf(',')+1).trim()).distinct().count()>3);
                System.out.printf("GB playback localhost: RTP=%d PS=%d decoded=%d H.264 160x90; BYE released socket%n",
                        packets,ps.length,frames.size());

                var unregistered=engine.stop(DEVICE);
                var packet=receive(peer,16384);
                var dereg=parser.createRequest(wire(packet));
                assertEquals(0,dereg.getExpires().getExpires());
                send(peer,deviceSocket,SipRequestUtils.createResponse(200,dereg).toString());
                assertTrue(unregistered.get(3,TimeUnit.SECONDS));
            }
        }
    }

    private static Request invite(String platform,int peer,int local,int media) throws Exception {
        long start=LocalPsFixtureProvider.FIXTURE_START;
        String sdp="v=0\r\no="+platform+" 0 0 IN IP4 "+LOOPBACK+"\r\ns=Playback\r\nu="+CHANNEL
                +":0\r\nc=IN IP4 "+LOOPBACK+"\r\nt="+start+" "+(start+LocalPsFixtureProvider.FIXTURE_SECONDS)
                +"\r\nm=video "+media+" RTP/AVP 96\r\na=recvonly\r\na=rtpmap:96 PS/90000\r\ny="+SSRC+"\r\n";
        var req=SipRequestBuilderFactory.createPlaybackInviteRequest(FromDevice.getInstance(platform,LOOPBACK,peer),
                ToDevice.getInstance(CHANNEL,LOOPBACK,local),sdp,CHANNEL+":"+SSRC+","+platform+":0",
                "real-local-gb-media@localhost");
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
