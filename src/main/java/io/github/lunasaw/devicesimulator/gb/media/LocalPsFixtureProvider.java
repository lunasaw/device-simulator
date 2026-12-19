package io.github.lunasaw.devicesimulator.gb.media;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opt-in, single-lease synthetic H.264/MPEG-2 PS sender for the local live lab.
 * The codec receives one hardcoded lavfi input; no URL, media path or network
 * destination can be supplied by SIP. The sender binds within the designated IPv4
 * loopback port pair before issuing the lease. Nothing is transmitted until ACK.
 */
public final class LocalPsFixtureProvider implements LabLiveDispatcher.MediaLeaseProvider,AutoCloseable {
    /** Duration of one loop of the cached source. Playback lasts until the dialog ends. */
    public static final int FIXTURE_SECONDS=20;
    private static final int MAX_FIXTURE_BYTES=3*1024*1024;
    private static final int VOB_PACK_BYTES=2048;
    private static final int RTP_PAYLOAD_BYTES=1200, RTP_HEADER_BYTES=12;
    private static final int PS_PAYLOAD_TYPE=96;
    private final InetSocketAddress source;
    private final RtpReceiverPolicy receiver;
    private final Profile fixture;
    static final class Profile {
        private final List<Pack> packs;
        private final int seconds;
        private Profile(List<Pack> packs,int seconds) { this.packs=packs; this.seconds=seconds; }
    }
    private final ScheduledThreadPoolExecutor sender;
    private final AtomicReference<Lease> current=new AtomicReference<>();
    private final AtomicBoolean closed=new AtomicBoolean();

    public static LocalPsFixtureProvider prepare(RtpReceiverPolicy receiver,int sourcePort) throws IOException,InterruptedException {
        if(sourcePort<1024 || sourcePort>65535) throw new IllegalArgumentException("Invalid local RTP port");
        receiver.excluding(sourcePort);
        var loopback=InetAddress.getByAddress(new byte[]{127,0,0,1});
        return new LocalPsFixtureProvider(new InetSocketAddress(loopback,sourcePort),receiver,
                new Profile(parsePacks(encodeFixture(),FIXTURE_SECONDS),FIXTURE_SECONDS));
    }

    private LocalPsFixtureProvider(InetSocketAddress source,RtpReceiverPolicy receiver,Profile fixture) {
        this.source=source; this.receiver=receiver; this.fixture=fixture;
        sender=new ScheduledThreadPoolExecutor(1,task->{
            var thread=new Thread(task,"gb-local-ps-fixture");
            thread.setDaemon(true); return thread;
        });
        sender.setRemoveOnCancelPolicy(true);
    }

    @Override public CompletableFuture<LabLiveDispatcher.MediaLease> reserve(LabLiveDispatcher.FixtureSpec spec) {
        if(closed.get() || spec==null || spec.destination()==null
                || !source.getAddress().equals(spec.destination().getAddress()) || !receiver.allows(spec.destination().getPort())
                || source.getPort()!=spec.localRtpPort() || spec.payloadType()<96 || spec.payloadType()>127
                || (!receiver.compatible() && spec.payloadType()!=PS_PAYLOAD_TYPE) || spec.leaseSeconds()!=fixture.seconds
                || spec.channelId()==null || !spec.channelId().matches("[0-9]{10}131[0-9]{7}")
                || spec.ssrc()<1L || spec.ssrc()>0xffff_ffffL || current.get()!=null)
            return CompletableFuture.failedFuture(new IllegalArgumentException("Not the designated local synthetic PS fixture"));
        DatagramSocket socket=null;
        try {
            socket=new DatagramSocket(source);
            socket.connect(spec.destination());
            var lease=new Lease(socket,(int)spec.ssrc(),spec.payloadType());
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

    public record StreamStats(long elapsedMs,long bytesSent,int kbps) {}
    private static final StreamStats IDLE=new StreamStats(0,0,0);

    public StreamStats stats() {
        var lease=current.get();
        return lease==null ? IDLE : lease.stats();
    }

    // Accessed under the lease lock. Measure the trailing second of successful
    // sends, including RTP headers, independent of polling and the PS loop clock.
    static final class StreamMeter {
        private record Sample(long time,int bytes) {}
        private final ArrayDeque<Sample> recent=new ArrayDeque<>();
        private final long startedNs;
        private long totalBytes;
        private int recentBytes;

        StreamMeter(long startedNs) { this.startedNs=startedNs; }

        void sent(long now,int bytes) {
            expire(now);
            totalBytes+=bytes;
            recentBytes+=bytes;
            recent.addLast(new Sample(now,bytes));
        }

        private void expire(long now) {
            while(!recent.isEmpty() && now-recent.getFirst().time()>1_000_000_000L)
                recentBytes-=recent.removeFirst().bytes();
        }

        StreamStats snapshot(long now) {
            expire(now);
            return new StreamStats(TimeUnit.NANOSECONDS.toMillis(now-startedNs),totalBytes,recentBytes*8/1000);
        }
    }

    private final Preview preview=new Preview();

    /** Remux once and publish a defensive copy only to the still-active lease. */
    public static final class Preview {
        private byte[] bytes;

        public synchronized byte[] read(java.util.function.BooleanSupplier active,
                                        java.util.function.Function<List<String>,byte[]> remux) {
            if(!active.getAsBoolean()) return new byte[0];
            if(bytes==null) {
                // Some PS packets omit timestamps. Each 10 fps frame lasts 9000 ticks at 90 kHz.
                var command=List.of("ffmpeg","-nostdin","-hide_banner","-loglevel","error",
                        "-f","mpeg","-i","pipe:0","-an","-c:v","copy",
                        "-bsf:v","setts=pts=N*9000:dts=N*9000",
                        "-movflags","+frag_keyframe+empty_moov+default_base_moof","-f","mp4","pipe:1");
                bytes=remux.apply(command);
            }
            return bytes!=null && active.getAsBoolean() ? bytes.clone() : new byte[0];
        }
    }

    public byte[] previewMp4() {
        var lease=current.get();
        return preview.read(()->lease!=null && current.get()==lease && lease.streaming(),command->{
            try {
                return runFfmpeg(command,fixture.packs);
            } catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch(IOException e) {
                return new byte[0];
            }
        });
    }

    private static byte[] encodeFixture() throws IOException,InterruptedException {
        var command=List.of("ffmpeg","-nostdin","-hide_banner","-loglevel","error",
                "-filter_threads","1","-f","lavfi","-i","testsrc2=size=160x90:rate=10:duration="+FIXTURE_SECONDS,
                "-an","-threads","1","-c:v","libx264","-preset","ultrafast","-tune","zerolatency",
                "-pix_fmt","yuv420p","-g","10","-bf","0","-f","vob","pipe:1");
        byte[] bytes=runFfmpeg(command,List.of());
        if(bytes.length<2*VOB_PACK_BYTES || bytes.length%VOB_PACK_BYTES!=0)
            throw new IOException("Unexpected fixed FFmpeg PS pack size");
        return bytes;
    }

    private static byte[] runFfmpeg(List<String> command,List<Pack> input) throws IOException,InterruptedException {
        var process=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        // Drain both pipes concurrently so the process timeout also bounds blocked I/O.
        var pipes=Executors.newFixedThreadPool(2);
        try {
            var writer=pipes.submit(()->{
                try(var stream=process.getOutputStream()) {
                    for(var pack:input) stream.write(pack.bytes());
                }
                return null;
            });
            var reader=pipes.submit(()->{
                try(var stream=process.getInputStream()) { return stream.readNBytes(MAX_FIXTURE_BYTES+1); }
            });
            if(!process.waitFor(15,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IOException("Fixed FFmpeg fixture generation failed");
            writer.get(2,TimeUnit.SECONDS);
            byte[] bytes=reader.get(2,TimeUnit.SECONDS);
            if(bytes.length==0 || bytes.length>MAX_FIXTURE_BYTES)
                throw new IOException("Unexpected FFmpeg output size");
            return bytes;
        } catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException failure) {
            throw new IOException("Could not process FFmpeg fixture",failure);
        } finally {
            if(process.isAlive()) process.destroyForcibly();
            pipes.shutdownNow();
        }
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
            if(ticks<previous || ticks>=90_000L*seconds) throw new IOException("Fixed PS SCR is out of range");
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

    // Rebase the 33-bit MPEG clocks on every loop. Walk length-delimited packets so
    // payload bytes resembling a PES header are never altered. The cached source is immutable.
    static byte[] shiftedPack(byte[] original,long offset) {
        if(offset==0) return original;
        byte[] pack=original.clone();
        long scr=scrBase(pack,0)+offset;
        pack[4]=(byte)((pack[4]&0xc4)|((scr>>>27)&0x38)|((scr>>>28)&3));
        pack[5]=(byte)(scr>>>20);
        pack[6]=(byte)((pack[6]&4)|((scr>>>12)&0xf8)|((scr>>>13)&3));
        pack[7]=(byte)(scr>>>5);
        pack[8]=(byte)((pack[8]&7)|(scr<<3));
        for(int at=14+(pack[13]&7);at+6<=pack.length;) {
            int end=at+6+(u8(pack[at+4])<<8)+u8(pack[at+5]);
            if(end>pack.length || !prefix(pack,at,u8(pack[at+3])))
                throw new IllegalArgumentException("Invalid synthetic PS packet");
            if((pack[at+3]&0xf0)==0xe0) {
                int flags=pack[at+7]&0xc0;
                if((flags&0x80)!=0) shiftPesClock(pack,at+9,offset);
                if(flags==0xc0) shiftPesClock(pack,at+14,offset);
            }
            at=end;
        }
        return pack;
    }

    private static void shiftPesClock(byte[] p,int at,long offset) {
        long value=((long)(p[at]&14)<<29) | (u8(p[at+1])<<22) | ((p[at+2]&0xfe)<<14)
                | (u8(p[at+3])<<7) | (u8(p[at+4])>>>1);
        value+=offset;
        p[at]=(byte)((p[at]&0xf1)|((value>>>29)&14));
        p[at+1]=(byte)(value>>>22);
        p[at+2]=(byte)(((value>>>14)&0xfe)|1);
        p[at+3]=(byte)(value>>>7);
        p[at+4]=(byte)((value<<1)|1);
    }

    private record Pack(long clockTicks,byte[] bytes) { }

    private final class Lease implements LabLiveDispatcher.MediaLease {
        private final DatagramSocket socket;
        private final int ssrc,payloadType, initialTimestamp=ThreadLocalRandom.current().nextInt();
        private int sequence=ThreadLocalRandom.current().nextInt(65536);
        private boolean released;
        private final CompletableFuture<Void> ended=new CompletableFuture<>();
        private long startNs,loopOffset;
        private StreamMeter meter;
        private ScheduledFuture<?> task;

        Lease(DatagramSocket socket,int ssrc,int payloadType) { this.socket=socket; this.ssrc=ssrc; this.payloadType=payloadType; }

        @Override public synchronized CompletableFuture<Void> start() {
            if(released || closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Media lease is closed"));
            if(meter==null) {
                startNs=System.nanoTime();
                meter=new StreamMeter(startNs);
                schedule(0);
            }
            return ended;
        }

        private synchronized boolean streaming() {
            return meter!=null && !released;
        }

        private synchronized StreamStats stats() {
            return streaming() ? meter.snapshot(System.nanoTime()) : IDLE;
        }

        private void schedule(int index) {
            long due=startNs+fixture.packs.get(index).clockTicks()*1_000_000_000L/90_000L;
            task=sender.schedule(()->{
                try { emit(index); }
                catch(IOException | RuntimeException failure) { finish(failure); }
            },Math.max(0,due-System.nanoTime()),TimeUnit.NANOSECONDS);
        }

        private synchronized void emit(int index) throws IOException {
            if(released) return;
            var pack=fixture.packs.get(index);
            int timestamp=initialTimestamp+(int)(loopOffset+pack.clockTicks());
            byte[] bytes=shiftedPack(pack.bytes(),loopOffset);
            // RFC 2250 §2: MPEG-PS payload is a byte stream; marker is for discontinuity, not pack boundaries.
            for(int at=0;at<bytes.length;at+=RTP_PAYLOAD_BYTES) {
                int len=Math.min(RTP_PAYLOAD_BYTES,bytes.length-at);
                var packet=ByteBuffer.allocate(RTP_HEADER_BYTES+len);
                packet.put((byte)0x80).put((byte)payloadType).putShort((short)sequence++)
                        .putInt(timestamp).putInt(ssrc).put(bytes,at,len);
                socket.send(new DatagramPacket(packet.array(),packet.capacity()));
                meter.sent(System.nanoTime(),packet.capacity());
            }
            if(++index==fixture.packs.size()) {
                index=0;
                loopOffset+=90_000L*fixture.seconds;
                startNs+=TimeUnit.SECONDS.toNanos(fixture.seconds);
            }
            schedule(index);
        }

        @Override public void release() { finish(null); }

        private void finish(Throwable failure) {
            synchronized(this) {
                if(released) return;
                released=true;
                if(task!=null) task.cancel(false);
                socket.close();
                current.compareAndSet(this,null);
            }
            // A SIP BYE holds the dispatcher lock while releasing a lease. Never call
            // its completion handler while holding this lease's lock in the sender.
            if(failure==null) ended.complete(null);
            else ended.completeExceptionally(failure);
        }
    }
}
