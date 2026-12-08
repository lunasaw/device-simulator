package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.SipFactory;
import javax.sip.header.CSeqHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import javax.sip.header.AuthorizationHeader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Standalone verifier launched against the actual Main entrypoint; no JUnit or external services required. */
public final class GbPlaybackMainSmoke {
    private static final String DEVICE="34020000001320000001", CHANNEL="34020000001310000001";
    private static final String PLATFORM="34020000002000000001", LOOPBACK="127.0.0.1";
    private static final long SSRC=1_010_000_001L;
    private static final ObjectMapper JSON=new ObjectMapper();

    public static void main(String[] arguments) throws Exception {
        if(arguments.length>1 || (arguments.length==1 && !arguments[0].equals("--paired-main")))
            throw new IllegalArgumentException("Only the fixed loopback smoke and its paired entrypoint are supported");
        String entrypoint=arguments.length==0 ? "io.github.lunasaw.devicesimulator.web.Main"
                : "io.github.lunasaw.devicesimulator.web.PairedMain";
        System.out.println("GB_PLAYBACK_APP_ENTRYPOINT=" + entrypoint);
        var loopback=InetAddress.getByName(LOOPBACK);
        var parser=SipFactory.getInstance().createMessageFactory();
        var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var sandbox=Files.createTempDirectory("gb-playback-smoke-");
        Process child=null;
        try(var peer=new DatagramSocket(0,loopback);var rtp=new DatagramSocket(0,loopback)) {
            int senderPort, httpPort;
            try(var spare=new DatagramSocket(0,loopback)) { senderPort=spare.getLocalPort(); }
            try(var spare=new ServerSocket(0,16,loopback)) { httpPort=spare.getLocalPort(); }
            peer.setSoTimeout(4500);
            rtp.setReceiveBufferSize(512*1024);
            var secret=sandbox.resolve("lab-key");
            String password=UUID.randomUUID().toString();
            Files.writeString(secret,password);
            child=launch(entrypoint,peer.getLocalPort(),rtp.getLocalPort(),senderPort,httpPort,sandbox,secret);
            String base="http://127.0.0.1:"+httpPort;
            await(client,base,child,"IDLE");
            operator(client,base,"/api/init?gb=1&onvif=0&rate=10&steady=30",202);
            await(client,base,child,"READY");
            operator(client,base,"/api/start",202);
            var registration=receive(peer,16384);
            register(peer,registration,password,240);
            var heartbeat=receive(peer,16384);
            var notify=parser.createRequest(wire(heartbeat));
            check(Request.MESSAGE.equals(notify.getMethod()),"expected real device heartbeat");
            check(new String(notify.getRawContent(),StandardCharsets.US_ASCII).contains("<CmdType>Keepalive</CmdType>"),
                    "expected actual GB Keepalive");
            send(peer,heartbeat.getSocketAddress(),SipRequestUtils.createResponse(200,notify).toString());
            var steady=await(client,base,child,"STEADY");
            check(steady.path("registered").asInt()==1 && steady.path("observed").asInt()==1,
                    "operator must see one real heartbeat-observed device");
            var deviceSocket=registration.getSocketAddress();
            int devicePort=registration.getPort();
            var invite=invite(PLATFORM,peer.getLocalPort(),devicePort,rtp.getLocalPort());
            send(peer,deviceSocket,invite.toString());
            var trying=parser.createResponse(wire(receive(peer,16384)));
            var answer=parser.createResponse(wire(receive(peer,16384)));
            assertEquals(100,trying.getStatusCode());
            assertEquals(200,answer.getStatusCode());
            assertTrue(new String(answer.getRawContent(),StandardCharsets.US_ASCII).contains("PS/90000"));
            String tag=((ToHeader)answer.getHeader(ToHeader.NAME)).getTag();
            long seq=((CSeqHeader)invite.getHeader(CSeqHeader.NAME)).getSeqNumber();
            rtp.setSoTimeout(160);
            expectSilence(rtp,"RTP must wait for ACK");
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
            expectSilence(rtp,"RTP must stay quiet after BYE");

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

            operator(client,base,"/api/stop",202);
            for(int i=0;i<4;i++) {
                var next=receive(peer,16384);
                var request=parser.createRequest(wire(next));
                if(Request.MESSAGE.equals(request.getMethod())) {
                    send(peer,next.getSocketAddress(),SipRequestUtils.createResponse(200,request).toString());
                    continue;
                }
                register(peer,next,password,0);
                break;
            }
            var complete=await(client,base,child,"DESTROYED");
            check(complete.path("released").asInt()==1 && complete.path("remoteUnconfirmed").asInt()==0
                    && complete.path("observed").asInt()==0 && complete.path("allocated").asInt()==0,
                    "operator must see one device released with unregistration confirmed");
            System.out.println("PASS: Main HTTP INIT/START/STOP and Digest registration/unregistration, one decoded GB device");
        } finally {
            if(child!=null) {
                child.destroy();
                if(!child.waitFor(5,TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                    child.waitFor(2,TimeUnit.SECONDS);
                }
            }
            try(var files=Files.walk(sandbox)) {
                for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static Process launch(String entrypoint,int sip,int receiver,int source,int http,Path state,Path secret) throws Exception {
        var java=Path.of(System.getProperty("java.home"),"bin","java");
        var builder=new ProcessBuilder(java.toString(),"-cp",System.getProperty("java.class.path"),
                entrypoint).inheritIO();
        var env=builder.environment();
        env.keySet().removeIf(k->k.startsWith("DS_") || k.startsWith("DEVICE_SIMULATOR_SIP_"));
        env.put("DS_STATE_DIR",state.toString());
        env.put("DS_HTTP_PORT",Integer.toString(http));
        env.put("DS_GB_LAB_PORT",Integer.toString(sip));
        env.put("DS_GB_PLAYBACK_ENABLED","true");
        env.put("DS_GB_PLAYBACK_RTP_RECEIVER_PORT",Integer.toString(receiver));
        env.put("DS_GB_PLAYBACK_RTP_SOURCE_PORT",Integer.toString(source));
        env.put("DEVICE_SIMULATOR_SIP_SERVER_ID",PLATFORM);
        env.put("DEVICE_SIMULATOR_SIP_PASSWORD_FILE",secret.toString());
        return builder.start();
    }

    private static void register(DatagramSocket peer,DatagramPacket initial,String password,int expires) throws Exception {
        var parser=SipFactory.getInstance().createMessageFactory();
        var request=parser.createRequest(wire(initial));
        check(Request.REGISTER.equals(request.getMethod()) && request.getExpires().getExpires()==expires,
                "expected actual REGISTER with required Expires");
        var challenge=SipRequestUtils.createResponse(401,request);
        String nonce=UUID.randomUUID().toString();
        challenge.addHeader(SipRequestUtils.createWWWAuthenticateHeader("Digest","isolated-fixture",nonce,"MD5"));
        send(peer,initial.getSocketAddress(),challenge.toString());
        var authenticated=receive(peer,16384);
        assertEquals(initial.getSocketAddress(),authenticated.getSocketAddress());
        var retry=parser.createRequest(wire(authenticated));
        check(Request.REGISTER.equals(retry.getMethod()) && retry.getExpires().getExpires()==expires,
                "authenticated REGISTER changed expiry");
        var header=(AuthorizationHeader)retry.getHeader(AuthorizationHeader.NAME);
        check(header!=null && DEVICE.equals(header.getUsername()) && nonce.equals(header.getNonce())
                && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(retry,password),
                "Digest challenge response did not authenticate");
        send(peer,authenticated.getSocketAddress(),SipRequestUtils.createResponse(200,retry).toString());
    }

    private static void operator(HttpClient client,String base,String path,int expected) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(3))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(expected,client.send(request,HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    private static JsonNode await(HttpClient client,String base,Process child,String state) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(base+"/api/status")).timeout(Duration.ofSeconds(2)).build();
        long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        JsonNode last=null;
        while(System.nanoTime()<deadline && child.isAlive()) {
            try {
                var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()==200) {
                    last=JSON.readTree(response.body());
                    if(state.equals(last.path("state").asText())) return last;
                }
            } catch(java.io.IOException ignored) { /* Startup uses an isolated local fixture initialization. */ }
            Thread.sleep(30);
        }
        throw new AssertionError("Main did not reach required state "+state+" (last="+last+")");
    }

    private static void expectSilence(DatagramSocket rtp,String message) throws Exception {
        try { receive(rtp,1500); }
        catch(SocketTimeoutException expected) { return; }
        throw new AssertionError(message);
    }

    private static void check(boolean condition,String message) { if(!condition) throw new AssertionError(message); }
    private static void assertTrue(boolean condition) { check(condition,"expected true"); }
    private static void assertTrue(boolean condition,String message) { check(condition,message); }
    private static void assertEquals(long expected,long actual) { check(expected==actual,"expected "+expected+" got "+actual); }
    private static void assertEquals(long expected,long actual,String message) { check(expected==actual,message); }
    private static void assertEquals(Object expected,Object actual) { check(expected.equals(actual),"expected "+expected+" got "+actual); }
    private static void assertArrayEquals(byte[] expected,byte[] actual) { check(java.util.Arrays.equals(expected,actual),"byte prefix mismatch"); }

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
