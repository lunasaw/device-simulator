package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** One owner per device boot. No runtime request can create a new source reference. */
public final class DeviceMedia implements AutoCloseable {
    public record Clip(String id,long startMillis,long endMillis,String type) {}
    private record Input(String channel,String role) {}
    private final Map<Input,Video.Source> sources=new ConcurrentHashMap<>();
    private final Map<String,Video.Pose> poses=new ConcurrentHashMap<>();
    private final Set<String> down=ConcurrentHashMap.newKeySet();
    private final Map<String,Stream> readers=new LinkedHashMap<>();
    private final ArrayDeque<ObjectNode> history=new ArrayDeque<>();
    private final Properties config;
    private final int max;
    final Archive archive;
    final MediaIO io;
    private RtspServer rtsp;
    private volatile boolean closed;
    private long released;
    // One monotonic-to-UTC mapping and RTCP CNAME per physical boot.
    private final long epoch,utc=System.currentTimeMillis();
    final long cname=UUID.randomUUID().getMostSignificantBits();
    long wallMillis(long now) { return utc+TimeUnit.NANOSECONDS.toMillis(now-epoch); }
    long audioPhase(long now) { return Math.floorMod(now-epoch,1_000_000_000L)/125000; }
    long firstVideoSlot(long now,long ptsOffset) {
        long phase=Math.floorMod(now+ptsOffset-epoch,1_000_000_000L);
        return now+(1_000_000_000L-phase)%1_000_000_000L;
    }
    final AtomicLong bytes=new AtomicLong(), packets=new AtomicLong();
    private final ScheduledThreadPoolExecutor clock=new ScheduledThreadPoolExecutor(1,r->Video.daemon("media-clock",r));

    public DeviceMedia(Path deviceDir,Properties config) { this(deviceDir,config,null); }
    public DeviceMedia(Path deviceDir, Properties config,Set<String> channels) {
        this(deviceDir,config,channels,new MediaIO());
    }
    DeviceMedia(Path deviceDir,Properties config,Set<String> channels,MediaIO io) {
        this.io=io;
        epoch=io.now();
        this.config=selectMedia(config,channels);
        max=limits(config);
        archive=new Archive(this,deviceDir.toAbsolutePath(),this.config);
        clock.setRemoveOnCancelPolicy(true);
    }

    static boolean flag(Properties config,String key) {
        return switch(config.getProperty(key,"false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("invalid "+key);
        };
    }
    private static int limits(Properties config) {
        int max=Integer.parseInt(config.getProperty("media.maxSessions","16"));
        if(max<1 || max>64) throw new IllegalArgumentException("media session limit out of range");
        flag(config,"media.psAudio");
        RtspServer.validate(config);
        return max;
    }
    public static void validateArchive(Properties config,Set<String> channels) {
        limits(config);
        Archive.configured(selectMedia(config,channels));
    }
    private static Properties selectMedia(Properties config,Set<String> channels) {
        var selected=new Properties();
        for(String key:config.stringPropertyNames()) {
            if(!key.startsWith("media.") && !key.startsWith("archive.") && !key.startsWith("source.")) continue;
            if(channels!=null && key.startsWith("archive.") && key.lastIndexOf('.')>8 &&
                    !channels.contains(key.substring(8,key.lastIndexOf('.')))) continue;
            selected.setProperty(key,config.getProperty(key));
        }
        return selected;
    }
    boolean hasChannel(String channel) { return sources.containsKey(new Input(channel,"main")); }
    public static void validate(Properties config,String ref) { Video.Source.resolve(config,ref); }

    public void source(String channel,String role,String ref) {
        requireChannel(channel);
        if(!Set.of("main","sub").contains(role)) throw new IllegalArgumentException("invalid media role");
        var source=Video.Source.resolve(config,ref);
        synchronized (this) {
            check();
            sources.put(new Input(channel,role),source);
        }
    }

    private static void requireChannel(String channel) {
        if(channel==null || !channel.matches("[A-Za-z0-9_.-]{1,80}") ||
                channel.equals(".") || channel.equals("..")) throw new IllegalArgumentException("invalid channel");
    }

    private void check() { if(closed) throw new IllegalStateException("device stopped"); }

    Video.Source source(String channel,String role) {
        check();
        Video.Source source=sources.get(new Input(channel,role));
        if(source==null) throw new IllegalArgumentException("unknown channel or role");
        return source;
    }

    Video.Pose pose(String channel) { return poses.getOrDefault(channel,Video.Pose.HOME); }
    public void pose(String channel,double pan,double tilt,double zoom) {
        source(channel,"main");
        poses.compute(channel,(id,old)->new Video.Pose(pan,tilt,zoom,old==null?Video.Picture.DEFAULT:old.picture()));
    }

    public boolean hevc(String channel,String role) { return source(channel,role).hevc(); }

    /** Serialize encoder changes with new readers. Live readers may update imaging per frame block. */
    public synchronized void settings(String channel,com.fasterxml.jackson.databind.JsonNode v,boolean encoder,Runnable commit) {
        source(channel,"main");
        var next=new Video.Picture(v.path("main").asInt(768),v.path("sub").asInt(768),
            v.path("brightness").asInt(50),v.path("contrast").asInt(50),v.path("saturation").asInt(50));
        if(encoder && (readers.values().stream().anyMatch(s->s.channel.equals(channel)) || recording(channel)))
            throw new IllegalStateException("encoder in use");
        commit.run();
        poses.compute(channel,(id,old)->{
            var pose=old==null?Video.Pose.HOME:old;
            return new Video.Pose(pose.pan(),pose.tilt(),pose.zoom(),next);
        });
    }

    public void online(String channel) { source(channel,"main"); down.remove(channel); }
    boolean available(String channel) { return !closed && !down.contains(channel); }

    public void offline(String channel) {
        source(channel,"main");
        List<Stream> stop;
        synchronized(this) {
            down.add(channel);
            stop=readers.values().stream().filter(s->s.channel.equals(channel) && !s.history()).toList();
        }
        stop.forEach(s->s.finish("channel-offline"));
        archive.cancel(channel);
    }

    /** Fence new reservations, then drain this channel's live and historical readers. */
    public void retire(String channel) {
        List<Stream> draining;
        synchronized(this) {
            down.add(channel);
            sources.keySet().removeIf(k->k.channel.equals(channel));
            poses.remove(channel);
            draining=readers.values().stream().filter(s->s.channel.equals(channel)).toList();
        }
        draining.forEach(s->s.finish("channel-removed"));
        archive.cancel(channel);
    }

    public void interrupt(String sessionId) {
        Stream stream;
        synchronized(this) { stream=readers.get(sessionId); }
        if (stream==null) throw new IllegalArgumentException("unknown active session");
        stream.finish("stream-loss");
    }

    public synchronized void keyframe(String channel) {
        source(channel,"main");
        boolean queued=false;
        for(var stream:readers.values()) {
            if(stream.channel.equals(channel) && stream.gbLive()) {
                stream.control("keyframe",0);
                queued=true;
            }
        }
        if(!queued) throw new IllegalStateException("no active video");
    }

    public byte[] jpeg(String channel,String role) {
        var source=source(channel,role);
        if(!available(channel)) throw new IllegalStateException("channel offline");
        long now=System.currentTimeMillis()/2000*2000;
        var block=new Video.Block(source,channel,role,pose(channel),now,0);
        byte[] frame;
        try(var input=io.read(block)) { frame=input.get().get(0); }
        catch(InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("snapshot cancelled");
        } catch(ExecutionException | TimeoutException unavailable) {
            throw new IllegalStateException("snapshot unavailable");
        }
        if(!available(channel)) throw new IllegalStateException("channel offline");
        return io.jpeg(frame,source.hevc());
    }

    public List<Clip> query(String channel,long from,long to) {
        source(channel,"main");
        return archive.query(channel,from,to);
    }
    public void record(String channel,boolean enable) {
        var src=source(channel,"main");
        if(enable) archive.start(channel,src,"manual");
        else archive.cancel(channel);
    }
    public boolean recording(String channel) { source(channel,"main"); return archive.recording(channel); }
    public void schedule(String channel,long start,long end) {
        source(channel,"main");
        archive.schedule(channel,start,end,clock);
    }
    public ObjectNode storage() { return archive.storage(); }

    public record ManualJob(String target,boolean enabled,boolean writing,boolean sealing,boolean failed) {}
    public ManualJob manualJob(String channel) {
        source(channel,"main");
        return archive.manual(channel);
    }

    public void manualMode(String channel,String expectedTarget,boolean enable) {
        archive.mode(channel,source(channel,"main"),expectedTarget,enable);
    }

    public record Coverage(String key,List<Clip> clips) {
        public Coverage { clips=List.copyOf(clips); }
    }

    public List<Coverage> continuous(String channel) {
        source(channel,"main");
        return archive.continuous(channel);
    }

    public synchronized String rtspRecording(String channel,Coverage snapshot,String trackToken) {
        if(!continuous(channel).contains(snapshot))
            throw new IllegalArgumentException("archive changed after search");
        if(trackToken==null || !trackToken.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new IllegalArgumentException("invalid replay track");
        return publisher().publish(channel,"replay",snapshot.clips(),trackToken);
    }

    public synchronized String rtspClip(String channel,String clipId) {
        var clip=query(channel,0,Long.MAX_VALUE).stream().filter(c->c.id.equals(clipId)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("unknown clip"));
        return publisher().publish(channel,"replay",List.of(clip));
    }

    public synchronized String rtsp(String channel,String role) {
        if ("replay".equals(role)) {
            var clips=query(channel,0,Long.MAX_VALUE);
            if(clips.isEmpty()) throw new IllegalArgumentException("no recording");
            return publisher().publish(channel,role,clips);
        }
        source(channel,role);
        return publisher().publish(channel,role,List.of());
    }

    private RtspServer publisher() {
        check();
        if(rtsp==null) rtsp=new RtspServer(this,config);
        return rtsp;
    }

    public static final class Session implements AutoCloseable {
        private final Stream stream;
        private Session(Stream stream) { this.stream=stream; }
        public String id() { return stream.id; }
        public int localPort() { return stream.transport.port(); }
        public boolean active() { return !stream.retired; }
        public void peer(int port) { stream.peer(port); }
        public int rtcp(int remotePort) { return stream.rtcp(remotePort); }
        public void start() { stream.start(); }
        public void control(String action,double value) { stream.control(action,value); }
        @Override public void close() { stream.finish("stopped"); }
    }

    /** GB calls this after validating SDP against its deployment target and port policy. */
    public Session reserve(String channel,String role,String purpose,String host,int port,String transport,
                           long ssrc,int pt,long from,long to,String direction,Runnable onEOF) {
        if (!Set.of("live","playback","download","talk").contains(purpose) ||
                !Set.of("sendonly","recvonly","sendrecv").contains(direction) ||
                ssrc<1 || ssrc>0xffffffffL || pt<0 || pt>127 ||
                (purpose.equals("talk") ? !transport.equals("udp") || pt!=8 :
                        !direction.equals("sendonly") || pt<96) ||
                (port==0 && !(purpose.equals("talk") && direction.equals("recvonly"))))
            throw new IllegalArgumentException("unsupported media offer");
        var output=io.gb(host,port,transport);
        var reader=open(channel,role,purpose,ssrc,pt,from,to,direction,onEOF,output,false);
        try {
            reader.prepare();
            return new Session(reader);
        } catch(RuntimeException failure) {
            reader.finish("prepare-failed");
            throw failure;
        }
    }

    synchronized Stream open(String channel,String role,String kind,long ssrc,int pt,long from,long to,
                             String direction,Runnable onEOF,Transport transport,boolean elementary) {
        Stream stream=null;
        try {
            check();
            if (readers.size()>=max || readers.values().stream().anyMatch(s->s.ssrc==ssrc))
                throw new IllegalStateException("media limit or SSRC conflict");
            if (!available(channel) && !Set.of("playback","download").contains(kind))
                throw new IllegalStateException("channel offline");
            Video.Source src=source(channel,role);
            boolean sound=!elementary && Boolean.parseBoolean(config.getProperty("media.psAudio","false"));
            stream=new Stream(this,channel,role,kind,src,from,to,ssrc,pt,direction,onEOF,transport,elementary,sound);
            readers.put(stream.id,stream);
            stream.watch=io.watch(clock,stream);
            return stream;
        } catch(RuntimeException failure) {
            if(stream!=null) stream.finish("reservation failed");
            else if(!elementary) transport.close(); // RTSP client owns SETUP until it has sent an error response.
            throw failure;
        }
    }

    synchronized void released(Stream stream) {
        if(readers.remove(stream.id,stream)) {
            if (history.size()==32) history.removeFirst();
            history.addLast(stream.snapshot());
            released++;
        }
    }

    public synchronized ObjectNode snapshot() {
        var result=JsonNodeFactory.instance.objectNode();
        var sessions=result.putArray("sessions");
        readers.values().forEach(s->sessions.add(s.snapshot()));
        history.forEach(row->sessions.add(row.deepCopy()));
        result.put("activeSessions",readers.size()).put("released",released)
                .put("bytesSent",bytes.get()).put("packets",packets.get());
        result.put("rtspClients",rtsp==null?0:rtsp.count());
        result.putNull("receiverPackets").putNull("decodedFrames").putNull("platformDisplayed");
        archive.describe(result);
        return result;
    }

    @Override public void close() {
        List<Stream> stop;
        synchronized(this) {
            if(closed) return;
            closed=true;
            stop=List.copyOf(readers.values());
        }
        clock.shutdownNow();
        stop.forEach(s->s.finish("device-stopped"));
        if(rtsp!=null) rtsp.close();
        archive.close();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        for(var stream:stop) stream.awaitRelease(deadline);
        synchronized(this) {
            if(!readers.isEmpty() || rtsp!=null && rtsp.count()>0)
                throw new IllegalStateException("media cleanup pending");
        }
    }
}
