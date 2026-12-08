package io.github.lunasaw.devicesimulator.gb.media;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in, single-lease synthetic H.264/MPEG-2 PS sender for the local playback lab.
 * The codec receives one hardcoded lavfi input; no URL, media path or network
 * destination can be supplied by SIP. The sender binds and connects a fixed IPv4
 * loopback port pair before issuing the lease. Nothing is transmitted until ACK.
 */
public final class LocalPsFixtureProvider implements LabPlaybackDispatcher.MediaLeaseProvider,AutoCloseable {
    public static final long FIXTURE_START=1_760_000_000L;
    public static final int FIXTURE_SECONDS=4;
    static final int SCALE_FIXTURE_SECONDS=320;
    private static final int MAX_FIXTURE_BYTES=512*1024;
    private static final int SCALE_MAX_FIXTURE_BYTES=92*1024*1024;
    private static final int VOB_PACK_BYTES=2048;
    private static final int RTP_PAYLOAD_BYTES=1200, RTP_HEADER_BYTES=12;
    private static final int PS_PAYLOAD_TYPE=96;
    private final InetSocketAddress source,destination;
    private final Profile fixture;
    static final class Profile {
        private final List<Pack> packs;
        private final int seconds;
        private Profile(List<Pack> packs,int seconds) { this.packs=packs; this.seconds=seconds; }
    }
    private final ScheduledThreadPoolExecutor sender;
    private final AtomicReference<Lease> current=new AtomicReference<>();
    private final AtomicBoolean closed=new AtomicBoolean();

    public static LocalPsFixtureProvider prepare(int receiverPort,int sourcePort) throws IOException,InterruptedException {
        validatePorts(receiverPort,sourcePort);
        return preparePorts(receiverPort,sourcePort,new Profile(parsePacks(encodeFixture(false),FIXTURE_SECONDS),FIXTURE_SECONDS));
    }

    static Profile prepareScaleFixture() throws IOException,InterruptedException {
        return new Profile(parsePacks(encodeFixture(true),SCALE_FIXTURE_SECONDS),SCALE_FIXTURE_SECONDS);
    }

    static LocalPsFixtureProvider prepareScalePorts(int receiverPort,int sourcePort,Profile fixture) throws IOException {
        if(fixture==null || fixture.seconds!=SCALE_FIXTURE_SECONDS) throw new IllegalArgumentException("Need fixed scale fixture");
        return preparePorts(receiverPort,sourcePort,fixture);
    }

    private static void validatePorts(int receiverPort,int sourcePort) {
        if(receiverPort<1024 || receiverPort>65535 || sourcePort<1024 || sourcePort>65535 || sourcePort==receiverPort)
            throw new IllegalArgumentException("Invalid fixed loopback RTP port pair");
    }

    private static LocalPsFixtureProvider preparePorts(int receiverPort,int sourcePort,Profile fixture) throws IOException {
        validatePorts(receiverPort,sourcePort);
        var loopback=InetAddress.getByAddress(new byte[]{127,0,0,1});
        return new LocalPsFixtureProvider(new InetSocketAddress(loopback,sourcePort),
                new InetSocketAddress(loopback,receiverPort),fixture);
    }

    private LocalPsFixtureProvider(InetSocketAddress source,InetSocketAddress destination,Profile fixture) {
        this.source=source; this.destination=destination; this.fixture=fixture;
        sender=new ScheduledThreadPoolExecutor(1,task->{
            var thread=new Thread(task,"gb-local-ps-fixture");
            thread.setDaemon(true); return thread;
        });
        sender.setRemoveOnCancelPolicy(true);
    }

    @Override public CompletableFuture<LabPlaybackDispatcher.MediaLease> reserve(LabPlaybackDispatcher.FixtureSpec spec) {
        if(closed.get() || spec==null || !destination.equals(spec.destination()) || source.getPort()!=spec.localRtpPort()
                || spec.payloadType()!=PS_PAYLOAD_TYPE || spec.startSeconds()!=FIXTURE_START
                || spec.stopSeconds()!=FIXTURE_START+fixture.seconds
                || spec.channelId()==null || !spec.channelId().matches("[0-9]{10}131[0-9]{7}")
                || spec.ssrc()<1_000_000_000L || spec.ssrc()>1_999_999_999L || current.get()!=null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("Not the designated local synthetic PS fixture"));
        DatagramSocket socket=null;
        try {
            socket=new DatagramSocket(source);
            socket.connect(destination);
            var lease=new Lease(socket,(int)spec.ssrc());
            if(!current.compareAndSet(null,lease) || closed.get()) {
                lease.release();
                return CompletableFuture.failedFuture(new IllegalStateException("Local PS sender is unavailable"));
            }
            return CompletableFuture.completedFuture(lease);
        } catch(IOException failure) {
            if(socket!=null) socket.close();
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override public void close() {
        if(!closed.compareAndSet(false,true)) return;
        var lease=current.get();
        if(lease!=null) lease.release();
        sender.shutdownNow();
    }

    private static byte[] encodeFixture(boolean scale) throws IOException,InterruptedException {
        int seconds=scale?SCALE_FIXTURE_SECONDS:FIXTURE_SECONDS;
        int limit=scale?SCALE_MAX_FIXTURE_BYTES:MAX_FIXTURE_BYTES;
        var command=new ArrayList<>(List.of("/usr/bin/ffmpeg","-nostdin","-hide_banner","-loglevel","error",
                "-filter_threads",scale?"2":"1","-f","lavfi","-i","testsrc2=size="+
                (scale?"1920x1080:rate=25":"160x90:rate=10")+":duration="+seconds,
                "-an","-threads",scale?"4":"1","-c:v","libx264","-preset","ultrafast","-tune","zerolatency",
                "-pix_fmt","yuv420p","-g",scale?"25":"10","-bf","0"));
        if(scale) command.addAll(List.of("-b:v","2M","-minrate","2M","-maxrate","2M","-bufsize","2M",
                "-x264-params","nal-hrd=cbr"));
        command.addAll(List.of("-f","vob","pipe:1"));
        var process=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var reader=CompletableFuture.supplyAsync(()->{
                try(var stream=process.getInputStream()) { return stream.readNBytes(limit+1); }
                catch(IOException failure) { throw new UncheckedIOException(failure); }
            });
            if(!process.waitFor(scale?180:15,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IOException("Fixed FFmpeg H.264/PS fixture generation failed");
            byte[] bytes;
            try { bytes=reader.get(2,TimeUnit.SECONDS); }
            catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException failure) {
                throw new IOException("Could not read fixed PS fixture",failure);
            }
            if(bytes.length<2*VOB_PACK_BYTES || bytes.length>limit || bytes.length%VOB_PACK_BYTES!=0)
                throw new IOException("Unexpected fixed FFmpeg PS pack size");
            return bytes;
        } finally { if(process.isAlive()) process.destroyForcibly(); }
    }

    private static List<Pack> parsePacks(byte[] bytes,int seconds) throws IOException {
        var result=new ArrayList<Pack>();
        long origin=-1, previous=-1;
        for(int offset=0;offset<bytes.length;offset+=VOB_PACK_BYTES) {
            if(!prefix(bytes,offset,0xba) || (u8(bytes[offset+4])&0xc0)!=0x40)
                throw new IOException("Fixed fixture is not an MPEG-2 PS pack stream");
            long scr=scrBase(bytes,offset);
            if(origin<0) origin=scr;
            long ticks=scr-origin;
            if(ticks<previous || ticks>90_000L*(seconds+1)) throw new IOException("Fixed PS SCR is out of range");
            previous=ticks;
            byte[] pack=Arrays.copyOfRange(bytes,offset,offset+VOB_PACK_BYTES);
            if(offset==0) pack=withMap(pack);
            result.add(new Pack(ticks,pack));
        }
        return List.copyOf(result);
    }

    private static byte[] withMap(byte[] pack) throws IOException {
        int at=14+(pack[13]&7);
        if(prefix(pack,at,0xbb)) at+=6+(u8(pack[at+4])<<8)+u8(pack[at+5]);
        if(at+6>pack.length || (u8(pack[at+3])&0xf0)!=0xe0 || !prefix(pack,at,u8(pack[at+3])))
            throw new IOException("Fixed fixture missing initial H.264 PES stream");
        // FFmpeg's VOB muxer emits no PSM. Declare its first video PES as AVC (type 0x1b) for PS receivers.
        var map=ByteBuffer.allocate(20).putInt(0x000001bc).putShort((short)14)
                .put((byte)0xe0).put((byte)0xff).putShort((short)0).putShort((short)4)
                .put((byte)0x1b).put(pack[at+3]).putShort((short)0);
        map.putInt(crc32Mpeg2(map.array(),16));
        return ByteBuffer.allocate(pack.length+map.capacity()).put(pack,0,at).put(map.array())
                .put(pack,at,pack.length-at).array();
    }

    private static int crc32Mpeg2(byte[] bytes,int len) {
        int crc=0xffff_ffff;
        for(int i=0;i<len;i++) {
            crc ^= u8(bytes[i])<<24;
            for(int bit=0;bit<8;bit++) crc=(crc<<1)^((crc<0)?0x04c11db7:0);
        }
        return crc;
    }

    private static boolean prefix(byte[] bytes,int at,int stream) {
        return at>=0 && at+4<=bytes.length && bytes[at]==0 && bytes[at+1]==0 && bytes[at+2]==1
                && u8(bytes[at+3])==stream;
    }
    private static int u8(byte value) { return Byte.toUnsignedInt(value); }

    private static long scrBase(byte[] bytes,int start) {
        int a=u8(bytes[start+4]),b=u8(bytes[start+5]),c=u8(bytes[start+6]);
        int d=u8(bytes[start+7]),e=u8(bytes[start+8]);
        return (((long)(a&0x38)>>>3)<<30) | (long)(((a&3)<<13)|(b<<5)|(c>>>3))<<15
                | ((c&3)<<13)|(d<<5)|(e>>>3);
    }

    private record Pack(long clockTicks,byte[] bytes) { }

    private final class Lease implements LabPlaybackDispatcher.MediaLease {
        private final DatagramSocket socket;
        private final int ssrc, initialTimestamp=ThreadLocalRandom.current().nextInt();
        private int sequence=ThreadLocalRandom.current().nextInt(65536);
        private boolean started,released;
        private long startNs;
        private ScheduledFuture<?> task;

        Lease(DatagramSocket socket,int ssrc) { this.socket=socket; this.ssrc=ssrc; }

        @Override public synchronized CompletableFuture<Void> start() {
            if(released || closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Media lease is closed"));
            if(!started) {
                started=true;
                startNs=System.nanoTime();
                try { schedule(0); }
                catch(RuntimeException failure) { release(); return CompletableFuture.failedFuture(failure); }
            }
            return CompletableFuture.completedFuture(null);
        }

        private void schedule(int index) {
            long due=startNs+fixture.packs.get(index).clockTicks()*1_000_000_000L/90_000L;
            task=sender.schedule(()->emit(index),Math.max(0,due-System.nanoTime()),TimeUnit.NANOSECONDS);
        }

        private synchronized void emit(int index) {
            if(released) return;
            var pack=fixture.packs.get(index);
            int timestamp=initialTimestamp+(int)pack.clockTicks();
            try {
                // RFC 2250 §2: MPEG-PS payload is a byte stream; marker is for discontinuity, not pack boundaries.
                for(int at=0;at<pack.bytes().length;at+=RTP_PAYLOAD_BYTES) {
                    int len=Math.min(RTP_PAYLOAD_BYTES,pack.bytes().length-at);
                    var packet=ByteBuffer.allocate(RTP_HEADER_BYTES+len);
                    packet.put((byte)0x80).put((byte)PS_PAYLOAD_TYPE).putShort((short)sequence++)
                            .putInt(timestamp).putInt(ssrc).put(pack.bytes(),at,len);
                    socket.send(new DatagramPacket(packet.array(),packet.capacity()));
                }
                if(index+1<fixture.packs.size()) schedule(index+1); else release();
            } catch(IOException|RuntimeException failure) { release(); }
        }

        @Override public synchronized void release() {
            if(released) return;
            released=true;
            if(task!=null) task.cancel(false);
            socket.close();
            current.compareAndSet(this,null);
        }
    }
}
