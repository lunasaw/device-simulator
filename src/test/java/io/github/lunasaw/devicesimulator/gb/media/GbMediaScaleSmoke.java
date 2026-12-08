package io.github.lunasaw.devicesimulator.gb.media;

import io.github.lunasaw.devicesimulator.gb.GbEngine;
import io.github.lunasaw.devicesimulator.gb.ScaleEngineFixture;
import io.github.lunasaw.gbproxy.server.transmit.request.register.DigestServerAuthenticationHelper;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.sip.common.entity.ToDevice;
import io.github.lunasaw.sip.common.transmit.request.SipRequestBuilderFactory;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.SipFactory;
import javax.sip.address.SipURI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** GB half of the media reference gate; deliberately unreachable from public runtime configuration. */
public final class GbMediaScaleSmoke {
    private static final String LOOPBACK="127.0.0.1", PLATFORM="34020000002000000001";
    private static final int FORMAL_STREAMS=16, FORMAL_SECONDS=300, FPS=25;
    private static final long SECOND=TimeUnit.SECONDS.toNanos(1);

    public static void main(String[] args) throws Exception {
        check(args.length==1 || args.length==2,"Usage: GbMediaScaleSmoke --formal|--pilot [shared UTC epoch second]");
        boolean formal=args[0].equals("--formal");
        check(formal || args[0].equals("--pilot"),"Explicit isolated test mode required");
        int count=formal?FORMAL_STREAMS:2, seconds=formal?FORMAL_SECONDS:10;
        long coordinated=args.length==2?Math.multiplyExact(Long.parseLong(args[1]),1000):0;
        System.out.printf("GB prepare fixed synthetic 1920x1080/%dfps/2 Mbps, mode=%s streams=%d%n",FPS,args[0],count);
        var fixture=LocalPsFixtureProvider.prepareScaleFixture();
        var routes=new ArrayList<Route>();
        var pool=Executors.newFixedThreadPool(count);
        var heartbeats=Executors.newSingleThreadScheduledExecutor();
        var fault=new AtomicReference<Throwable>();
        try {
            for(int i=1;i<=count;i++) routes.add(new Route(i,fixture));
            join(routes.stream().map(route->route.engine.start(route.id)).toArray(CompletableFuture[]::new));
            heartbeats.scheduleAtFixedRate(()->{
                try { join(routes.stream().map(route->route.engine.tick(route.id)).toArray(CompletableFuture[]::new)); }
                catch(Throwable e) { fault.compareAndSet(null,e); }
            },0,5,TimeUnit.SECONDS);
            for(var route:routes) route.receiver.start();
            System.out.printf("GB READY routes=%d coordinatedEpochMs=%d%n",count,coordinated);
            if(coordinated!=0) {
                check(coordinated>=System.currentTimeMillis() && coordinated-System.currentTimeMillis()<=180_000,
                        "external start must be ready and within 3 minutes");
                while(System.currentTimeMillis()<coordinated && fault.get()==null) Thread.sleep(20);
            }
            var invitations=routes.stream().map(route->CompletableFuture.runAsync(()->{
                try { route.prepare(); } catch(Exception e) { throw new java.util.concurrent.CompletionException(e); }
            },pool)).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(invitations).get(10,TimeUnit.SECONDS);
            Thread.sleep(150);
            check(routes.stream().allMatch(r->r.receiver.packets==0),"RTP before ACK");
            long wallStart=System.currentTimeMillis(), monoStart=System.nanoTime();
            for(var route:routes) route.ack();
            System.out.printf("GB ACK issued, streams=%d, epochMs=%d%n",count,wallStart);
            long lastCheck=System.nanoTime(),deadline=System.nanoTime()+(seconds+15L)*SECOND;
            while(commonNs(routes)<seconds*SECOND && System.nanoTime()<deadline) {
                check(fault.get()==null,"heartbeat failed: "+fault.get());
                for(var route:routes) route.checkHealth();
                if(System.nanoTime()-lastCheck>=15*SECOND) {
                    System.out.printf("GB common continuous decode = %.2fs, min frames=%d%n",
                            commonNs(routes)/1e9,routes.stream().mapToInt(r->r.receiver.frames).min().orElse(0));
                    lastCheck=System.nanoTime();
                }
                Thread.sleep(100);
            }
            double common=commonNs(routes)/1e9;
            check(common>=seconds,"common decoded wall interval too short: "+common);
            long commonFrom=routes.stream().mapToLong(r->r.receiver.firstProgressNs).max().orElseThrow();
            long commonTo=routes.stream().mapToLong(r->r.receiver.lastProgressNs).min().orElseThrow();
            System.out.printf("GB common decoder window epochMs=%d..%d%n",
                    wallStart+(commonFrom-monoStart)/1_000_000,wallStart+(commonTo-monoStart)/1_000_000);
            heartbeats.shutdown();
            check(heartbeats.awaitTermination(8,TimeUnit.SECONDS),"heartbeat executor did not drain");
            var byes=routes.stream().map(route->CompletableFuture.runAsync(()->{
                try { route.bye(); } catch(Exception e) { throw new java.util.concurrent.CompletionException(e); }
            },pool)).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(byes).get(8,TimeUnit.SECONDS);
            Thread.sleep(650);
            long[] last=routes.stream().mapToLong(r->r.receiver.packets).toArray();
            Thread.sleep(600);
            for(int i=0;i<count;i++) {
                var route=routes.get(i);
                var r=route.receiver;
                check(r.packets==last[i],"RTP continued after BYE: "+route.id);
                check(r.frames>=seconds*FPS && r.hd25,"decoded media did not meet 1080p/25fps: "+route.id);
                double mbps=r.payloadBytes*8.0/Math.max(1,r.rtpElapsedTicks()/90000.0)/1_000_000;
                check(mbps>=1.65 && mbps<=2.6,"unexpected measured RTP/PS bitrate: "+mbps);
                check(r.maxProgressGapNs<=3*SECOND,"decoder progress stalled: "+route.id);
                check(r.sequenceErrors==0,"RTP sequencing error: "+route.id);
                try(var reclaim=new DatagramSocket(route.sourcePort,InetAddress.getByName(LOOPBACK))) {
                    check(reclaim.getLocalPort()==route.sourcePort,"sender port did not release");
                }
                r.closeAndRequireDecoderExit();
                System.out.printf(Locale.ROOT,
                        "GB device=%s decoded=%d packets=%d gaps=%d maxDecodeGapMs=%.0f bitrateMbps=%.3f teardown=PASS%n",
                        route.id,r.frames,r.packets,r.sequenceErrors,r.maxProgressGapNs/1e6,mbps);
            }
            join(routes.stream().map(route->route.engine.stop(route.id)).toArray(CompletableFuture[]::new));
            for(var route:routes) check(!route.peer.registered,"remote registration did not clear");
            System.out.printf(Locale.ROOT,"PASS GB %s half: streams=%d commonDecodeSeconds=%.3f 1080p25; released=%d%n",
                    formal?"FORMAL":"PILOT_ONLY",count,common,count);
        } finally {
            heartbeats.shutdownNow();
            pool.shutdownNow();
            for(var route:routes) route.close();
        }
    }

    private static double commonNs(ArrayList<Route> routes) {
        long from=Long.MIN_VALUE,to=Long.MAX_VALUE;
        for(var route:routes) {
            var r=route.receiver;
            if(r.firstProgressNs==0) return 0;
            from=Math.max(from,r.firstProgressNs);
            to=Math.min(to,r.lastProgressNs);
        }
        return Math.max(0,to-from);
    }

    private static void join(CompletableFuture<?>... futures) throws Exception {
        CompletableFuture.allOf(futures).get(8,TimeUnit.SECONDS);
        for(var future:futures) check(Boolean.TRUE.equals(future.join()),"protocol receipt missing or unsuccessful");
    }

    private static final class Route implements AutoCloseable {
        final String id,channel;
        final long ssrc;
        final Registrar peer;
        final Decoder receiver;
        final int sourcePort;
        final LocalPsFixtureProvider provider;
        final GbEngine engine;
        Request invite;
        String tag;
        long sequence;

        Route(int index,LocalPsFixtureProvider.Profile fixture) throws Exception {
            id=String.format(Locale.ROOT,"3402000000132%07d",index);
            channel=String.format(Locale.ROOT,"3402000000131%07d",index);
            ssrc=1_010_001_000L+index;
            var local=InetAddress.getByName(LOOPBACK);
            try(var reserved=new DatagramSocket(0,local)) { sourcePort=reserved.getLocalPort(); }
            receiver=new Decoder(local,sourcePort,ssrc);
            peer=new Registrar(local,id);
            provider=LocalPsFixtureProvider.prepareScalePorts(receiver.socket.getLocalPort(),sourcePort,fixture);
            engine=ScaleEngineFixture.create(peer.socket.getLocalPort(),PLATFORM,peer.password,
                    LabPlaybackDispatcher.Configuration.forIsolatedScale(receiver.socket.getLocalPort(),sourcePort,provider));
        }
        void prepare() throws Exception {
            long start=LocalPsFixtureProvider.FIXTURE_START, end=start+LocalPsFixtureProvider.SCALE_FIXTURE_SECONDS;
            int sip=peer.socket.getLocalPort(),device=peer.devicePort,rtp=receiver.socket.getLocalPort();
            String sdp="v=0\r\no="+PLATFORM+" 0 0 IN IP4 "+LOOPBACK+"\r\ns=Playback\r\nu="+channel
                    +":0\r\nc=IN IP4 "+LOOPBACK+"\r\nt="+start+" "+end+"\r\nm=video "+rtp+" RTP/AVP 96\r\n"
                    +"a=recvonly\r\na=rtpmap:96 PS/90000\r\ny="+ssrc+"\r\n";
            invite=SipRequestBuilderFactory.createPlaybackInviteRequest(FromDevice.getInstance(PLATFORM,LOOPBACK,sip),
                    ToDevice.getInstance(channel,LOOPBACK,device),sdp,channel+":"+ssrc+","+PLATFORM+":0","scale-"+id+"@localhost");
            ((ViaHeader)invite.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-scale-"+id);
            sequence=((CSeqHeader)invite.getHeader(CSeqHeader.NAME)).getSeqNumber();
            peer.send(invite.toString());
            var answer=peer.response(Request.INVITE,sequence);
            check(answer.getStatusCode()==200,"Playback INVITE failed: "+answer.getStatusCode());
            check(new String(answer.getRawContent(),StandardCharsets.US_ASCII).contains("PS/90000"),"Not RTP/PS");
            tag=((ToHeader)answer.getHeader(ToHeader.NAME)).getTag();
        }
        void ack() throws Exception { peer.send(control(Request.ACK,sequence).toString()); }
        void bye() throws Exception {
            peer.send(control(Request.BYE,sequence+1).toString());
            check(peer.response(Request.BYE,sequence+1).getStatusCode()==200,"BYE failed");
        }
        private Request control(String method,long seq) throws Exception {
            var request=(Request)invite.clone();
            request.setMethod(method);
            var cseq=(CSeqHeader)request.getHeader(CSeqHeader.NAME);
            cseq.setMethod(method); cseq.setSeqNumber(seq);
            ((ToHeader)request.getHeader(ToHeader.NAME)).setTag(tag);
            ((ViaHeader)request.getHeader(ViaHeader.NAME)).setBranch("z9hG4bK-scale-"+method+"-"+id);
            request.removeContent();
            return request;
        }
        void checkHealth() {
            check(peer.failure.get()==null,"independent SIP peer failed: "+peer.failure.get());
            check(receiver.failure.get()==null,"independent RTP receiver failed: "+receiver.failure.get());
        }
        @Override public void close() { engine.close(); provider.close(); receiver.close(); peer.close(); }
    }

    private static final class Registrar implements AutoCloseable {
        final DatagramSocket socket;
        final String id,password=UUID.randomUUID().toString();
        final AtomicReference<Throwable> failure=new AtomicReference<>();
        final ArrayBlockingQueue<Response> received=new ArrayBlockingQueue<>(32);
        volatile SocketAddress deviceAddress;
        volatile int devicePort;
        volatile boolean registered;
        private String challenge;

        Registrar(InetAddress bind,String id) throws Exception {
            this.id=id;
            socket=new DatagramSocket(0,bind);
            var thread=new Thread(this::serve,"gb-independent-registrar"); thread.setDaemon(true); thread.start();
        }
        private void serve() {
            try {
                var factory=SipFactory.getInstance().createMessageFactory();
                byte[] bytes=new byte[16384];
                while(!socket.isClosed()) {
                    var packet=new DatagramPacket(bytes,bytes.length);
                    socket.receive(packet);
                    var source=packet.getSocketAddress();
                    String message=new String(bytes,0,packet.getLength(),StandardCharsets.US_ASCII);
                    if(message.startsWith("SIP/2.0 ")) {
                        check(source.equals(deviceAddress),"wrong device SIP response source");
                        check(received.offer(factory.createResponse(message)),"independent SIP response overflow");
                        continue;
                    }
                    var request=factory.createRequest(message);
                    var from=(SipURI)((FromHeader)request.getHeader(FromHeader.NAME)).getAddress().getURI();
                    check(id.equals(from.getUser()) && packet.getAddress().isLoopbackAddress(),"unexpected SIP identity");
                    if(deviceAddress==null) { deviceAddress=source; devicePort=packet.getPort(); }
                    check(source.equals(deviceAddress),"device changed source");
                    if(Request.REGISTER.equals(request.getMethod())) {
                        var digest=(AuthorizationHeader)request.getHeader(AuthorizationHeader.NAME);
                        if(digest==null) {
                            challenge=UUID.randomUUID().toString();
                            var response=SipRequestUtils.createResponse(401,request);
                            response.addHeader(SipRequestUtils.createWWWAuthenticateHeader("Digest","gb-media-test",challenge,"MD5"));
                            send(response.toString());
                        } else {
                            check(id.equals(digest.getUsername()) && challenge!=null && challenge.equals(digest.getNonce())
                                    && DigestServerAuthenticationHelper.doAuthenticatePlainTextPassword(request,password),"Digest rejected");
                            challenge=null;
                            registered=request.getExpires().getExpires()>0;
                            send(SipRequestUtils.createResponse(200,request).toString());
                        }
                    } else {
                        check(Request.MESSAGE.equals(request.getMethod()) && registered && new String(request.getRawContent(),
                                StandardCharsets.US_ASCII).contains("<CmdType>Keepalive</CmdType>"),"invalid heartbeat");
                        send(SipRequestUtils.createResponse(200,request).toString());
                    }
                }
            } catch(Throwable e) { if(!socket.isClosed()) failure.compareAndSet(null,e); }
        }
        void send(String message) throws Exception {
            byte[] bytes=message.getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes,bytes.length,deviceAddress));
        }
        Response response(String method,long seq) throws InterruptedException {
            long until=System.nanoTime()+5*SECOND;
            while(System.nanoTime()<until) {
                var response=received.poll(250,TimeUnit.MILLISECONDS);
                if(response==null || response.getStatusCode()<200) continue;
                var cseq=(CSeqHeader)response.getHeader(CSeqHeader.NAME);
                if(cseq.getSeqNumber()==seq && method.equals(cseq.getMethod())) return response;
            }
            throw new AssertionError("Timed out waiting on "+method+" "+id);
        }
        @Override public void close() { socket.close(); }
    }

    private static final class Decoder implements AutoCloseable {
        final DatagramSocket socket;
        final int expectedPort;
        final long ssrc;
        final AtomicReference<Throwable> failure=new AtomicReference<>();
        volatile Process process;
        volatile long packets,payloadBytes,sequenceErrors,firstProgressNs,lastProgressNs,maxProgressGapNs;
        volatile long firstRtp=-1,lastRtp=-1;
        volatile int frames;
        volatile boolean hd25;
        volatile Thread pump,progressReader;

        Decoder(InetAddress bind,int expectedPort,long ssrc) throws Exception {
            this.expectedPort=expectedPort; this.ssrc=ssrc;
            socket=new DatagramSocket(0,bind);
            socket.setReceiveBufferSize(1024*1024);
        }
        void start() throws Exception {
            process=new ProcessBuilder("/usr/bin/ffmpeg","-nostdin","-hide_banner","-loglevel","info","-nostats",
                    "-stats_period","0.5","-progress","pipe:1","-threads","1","-f","mpeg","-i","pipe:0",
                    "-map","0:v:0","-an","-filter_threads","1","-threads","1","-f","null","-")
                    .redirectErrorStream(true).start();
            pump=new Thread(this::receive,"gb-independent-rtp"); pump.setDaemon(true); pump.start();
            progressReader=new Thread(this::progress,"gb-independent-decoder-progress"); progressReader.setDaemon(true); progressReader.start();
        }
        private void receive() {
            try(var stream=new BufferedOutputStream(process.getOutputStream(),128*1024)) {
                int previous=-1;
                byte[] bytes=new byte[1500];
                while(!socket.isClosed()) {
                    var packet=new DatagramPacket(bytes,bytes.length); socket.receive(packet);
                    check(packet.getAddress().isLoopbackAddress() && packet.getPort()==expectedPort,"RTP source mismatch");
                    check(packet.getLength()>12,"empty RTP");
                    var header=ByteBuffer.wrap(bytes,0,12);
                    check((header.get()&255)==0x80 && (header.get()&127)==96,"RTP type/header mismatch");
                    int sequence=Short.toUnsignedInt(header.getShort());
                    if(previous>=0 && sequence!=((previous+1)&65535)) sequenceErrors++;
                    previous=sequence;
                    long timestamp=Integer.toUnsignedLong(header.getInt());
                    check(Integer.toUnsignedLong(header.getInt())==ssrc,"RTP SSRC mismatch");
                    if(firstRtp<0) firstRtp=timestamp;
                    lastRtp=timestamp;
                    stream.write(bytes,12,packet.getLength()-12);
                    payloadBytes+=packet.getLength()-12;
                    packets++;
                    if((packets&7)==0) stream.flush();
                }
            } catch(Throwable e) { if(!socket.isClosed()) failure.compareAndSet(null,e); }
        }
        private void progress() {
            try(var output=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8))) {
                for(String line;(line=output.readLine())!=null;) {
                    if(line.contains("Video: h264") && line.contains("1920x1080") && line.contains("25 fps")) hd25=true;
                    if(!line.startsWith("frame=")) continue;
                    int frame=Integer.parseInt(line.substring(6).strip());
                    if(frame<=frames) continue;
                    long now=System.nanoTime(),last=lastProgressNs;
                    if(firstProgressNs==0) firstProgressNs=now;
                    if(last!=0) maxProgressGapNs=Math.max(maxProgressGapNs,now-last);
                    frames=frame; lastProgressNs=now;
                }
            } catch(Throwable e) { if(!socket.isClosed()) failure.compareAndSet(null,e); }
        }
        long rtpElapsedTicks() { return (lastRtp-firstRtp)&0xffff_ffffL; }
        void closeAndRequireDecoderExit() throws Exception {
            socket.close();
            pump.join(3000);
            check(process.waitFor(5,TimeUnit.SECONDS) && process.exitValue()==0,"independent decoder did not cleanly exit");
            progressReader.join(1000);
        }
        @Override public void close() {
            socket.close();
            if(process!=null && process.isAlive()) process.destroyForcibly();
        }
    }

    private static void check(boolean condition,String message) {
        if(!condition) throw new AssertionError(message);
    }
}
