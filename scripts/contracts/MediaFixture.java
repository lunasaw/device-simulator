package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;

/** In-memory adapters. The device under test owns all lease and recording state. */
public final class MediaFixture {
    private MediaFixture() {}

    public static DeviceMedia create(Properties config) {
        return new DeviceMedia(Path.of("target","unused-"+UUID.randomUUID()),config,null,new Runtime());
    }

    public record Reservation(String channel,String role,String purpose,String host,int port,String transport,
                              long ssrc,int pt,long from,long to,String direction,String sessionId,int localPort,
                              ObjectNode snapshot) {}

    static Runtime io(DeviceMedia media) { return (Runtime)media.io; }
    static Stream stream(DeviceMedia media,String id) {
        var result=io(media).sessions.get(id);
        if(result==null) throw new IllegalArgumentException("unknown reservation");
        return result;
    }

    public static Reservation last(DeviceMedia media) {
        Stream s=io(media).last;
        if(s==null) throw new IllegalStateException("no reservation");
        var out=(Output)s.transport;
        return new Reservation(s.channel,s.role,s.kind,out.host,out.port,out.kind,s.ssrc,s.pt,s.from,s.to,s.direction,
                s.id,out.local,s.snapshot());
    }

    public static void eof(DeviceMedia media,String sessionId) { stream(media,sessionId).finish("eof"); }

    static final class Runtime extends MediaIO {
        final ArrayDeque<Thread> tasks=new ArrayDeque<>();
        final Map<String,Stream> sessions=new LinkedHashMap<>();
        final List<Output> outputs=new ArrayList<>();
        final Disk disk=new Disk();
        int nextPort=20000,encodes;
        long time=10_000_000_000L;
        int budget=20000;
        Runnable onWait=()->{};
        Stream last;
        boolean failEncode;
        byte[] preview;
        @Override long now() { return time; }
        @Override void waitNanos(long delay) {
            if(--budget<0) throw new AssertionError("unbounded waiting");
            time+=Math.max(1,delay);
            onWait.run();
        }
        @Override void start(Thread worker) { tasks.add(worker); }
        void runNext() { tasks.remove().run(); }
        @Override ScheduledFuture<?> watch(ScheduledThreadPoolExecutor ignored,Stream stream) {
            sessions.put(stream.id,stream);
            last=stream;
            return null;
        }
        @Override Transport gb(String host,int port,String kind) {
            if(!Set.of("udp","active","passive").contains(kind) || port!=0 && (port<1024 || port>65535))
                throw new IllegalArgumentException("invalid endpoint");
            Output out=new Output(this,host,port,kind,nextPort);
            nextPort+=2;
            outputs.add(out);
            return out;
        }
        Output output(String sessionId) { return (Output)sessions.get(sessionId).transport; }
        @Override LiveInput live(Video.Source source,int fps) {
            if(source.remote()!=null) throw new IllegalStateException("input unavailable");
            return null;
        }
        @Override Video.Read read(Video.Block block) {
            return new Video.Read(block,Runnable::run,b->{
                encodes++;
                if(failEncode) throw new IllegalStateException("codec unavailable");
                List<byte[]> result=new ArrayList<>();
                for(int i=0;i<b.window();i++) result.add(access(b.source().hevc(),(int)b.frame()+i));
                return List.copyOf(result);
            },false);
        }
        @Override byte[] jpeg(byte[] frame,boolean hevc) {
            preview=frame.clone();
            return new byte[]{(byte)255,(byte)216,frame[frame.length-1],(byte)255,(byte)217};
        }
        @Override Archive.Storage storage(Path ignored) { return disk; }
    }

    /** Opaque mock access units with recognizable framing, IRAP type and per-frame marker. */
    static byte[] access(boolean hevc,int marker) {
        byte[] frames=new byte[2650];
        Arrays.fill(frames,(byte)0x33);
        byte[] headers=hevc ? new byte[]{0,0,1,70,1,9,0,0,1,66,1,9,0,0,1,68,1,9,0,0,1,38,1} :
                new byte[]{0,0,1,9,16,0,0,1,103,7,0,0,1,104,8,0,0,1,101};
        System.arraycopy(headers,0,frames,0,headers.length);
        frames[frames.length-1]=(byte)marker;
        return frames;
    }

    static final class Output extends Transport {
        final Runtime runtime;
        final String host;
        final int local;
        int port,rtcp;
        boolean started,closed;
        final List<byte[]> packets=new ArrayList<>(),reports=new ArrayList<>();
        final List<Long> times=new ArrayList<>();
        final ArrayDeque<byte[]> incoming=new ArrayDeque<>();
        Consumer<Output> sent=x->{};
        Runnable read=()->{};
        Output(Runtime runtime,String host,int port,String kind,int local) {
            super(kind);
            this.runtime=runtime;this.host=host;this.local=local;this.port=port;
        }
        @Override int port() { return local; }
        @Override void peer(int value) {
            if(port!=0 || value<1024 || value>65535) throw new IllegalArgumentException("peer");
            port=value;
        }
        @Override int rtcp(int value,Stream stream) {
            if(value==port || value<1024 || value>65535 || rtcp!=0) throw new IllegalArgumentException("rtcp");
            rtcp=value;
            return local+1;
        }
        @Override void start() throws IOException {
            if(port==0 || closed) throw new IOException("closed transport");
            started=true;
        }
        @Override void send(byte[] data) throws IOException {
            if(!started || closed) throw new IOException("inactive sender");
            if(packets.size()>=4096) throw new AssertionError("unbounded output");
            packets.add(data.clone());
            times.add(runtime.now());
            sent.accept(this);
        }
        @Override void report(byte[] data) { if(!closed) reports.add(data.clone()); }
        @Override int receive(byte[] buffer) {
            runtime.waitNanos(20_000_000L);
            read.run();
            if(incoming.isEmpty()) return 0;
            byte[] next=incoming.remove();
            System.arraycopy(next,0,buffer,0,next.length);
            return next.length;
        }
        @Override public void close() { closed=true; }
    }

    static final class Disk implements Archive.Storage {
        final Map<String,byte[]> files=new LinkedHashMap<>();
        boolean fail;
        Runnable staged=()->{};
        @Override public void prepare() {}
        @Override public void remove(Video.Source source) throws IOException {
            if(files.remove(source.ref())==null) throw new IOException("unknown owner");
        }
        @Override public void stage(String id,String channel,String type,boolean hevc,long from,
                                     byte[] data,Archive.Commit commit) throws IOException {
            staged.run();
            long duration=data.length/access(hevc,0).length*Video.FRAME_MS;
            commit.accept(new Video.Source(id,null,data.length,from,duration,null,hevc),()->{
                if(fail) throw new IOException("publish failed");
                if(files.putIfAbsent(id,data.clone())!=null) throw new AssertionError("duplicate commit");
            });
        }
    }
}
