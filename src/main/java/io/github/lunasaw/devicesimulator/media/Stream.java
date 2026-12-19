package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static io.github.lunasaw.devicesimulator.media.Video.*;

/** Independent media clock. No FFmpeg work or blocking transport writes under the owner monitor. */
final class Stream {
    final String id=UUID.randomUUID().toString(),channel,role,kind;
    final Transport transport;
    final long ssrc;
    final List<Archive.Entry> range;
    private final DeviceMedia owner;
    private final Source source;
    private final boolean elementary,psAudio;
    final int pt;
    private final int port,fps;
    final long from,to;
    private record Window(long start,long end,boolean unpaced,int cseq,int step) {}
    private volatile Window window;
    final String direction;
    private final Runnable onEOF;
    private final Thread worker;
    private final AtomicBoolean done=new AtomicBoolean();
    private volatile long reserved;
    private final long liveOrigin=System.currentTimeMillis()/2000*2000;
    volatile ScheduledFuture<?> watch;
    volatile boolean closed,retired;
    private volatile long started,writeStart,first,last,packets,bytes,contentMs,octets,progress;
    private volatile long received,audioBytes,decodedSamples,audioLost,audioLate,reports,firstReceived;
    private volatile int peak,jitter,lost;
    private volatile String reason;
    private volatile double speed=1;
    private volatile boolean paused;
    private volatile long revision,pausedAt;
    private long nextFrame;
    private final AtomicBoolean requestIdr=new AtomicBoolean();
    private final Rtcp.Reception reception=new Rtcp.Reception();
    private int sequence=ThreadLocalRandom.current().nextInt(65536);
    private final int timestamp=ThreadLocalRandom.current().nextInt();
    private long lastReport;
    private final ArrayDeque<Sample> rate=new ArrayDeque<>();
    private record Sample(long ns,int length) {}
    private int recent;

    Stream(DeviceMedia owner,String channel,String role,String kind,Source source,long from,long to,
           long ssrc,int pt,String direction,Runnable onEOF,Transport transport,boolean elementary,boolean sound) {
        this.owner=owner;this.channel=channel;this.role=role;this.kind=kind;this.source=source;
        this.from=from;this.to=to;this.ssrc=ssrc;this.pt=pt;this.direction=direction;this.onEOF=onEOF;
        window=new Window(from,to,false,0,1);
        this.transport=transport;this.elementary=elementary;this.psAudio=sound;
        reserved=owner.io.now();
        port=transport.port();
        fps=elementary && !history() && role.equals("main")?15:FPS;
        worker=daemon("media-"+kind,this::run);
        range=history()?owner.archive.retain(channel,from,to):List.of();
    }

    boolean gbLive() { return !elementary && kind.equals("live") && started!=0 && !closed; }
    boolean history() { return kind.equals("playback") || kind.equals("download"); }

    synchronized void peer(int port) {
        if(closed || started!=0) throw new IllegalStateException("not reserving");
        transport.peer(port);
    }

    synchronized int rtcp(int remotePort) {
        if(closed || started!=0) throw new IllegalStateException("RTCP requires a reservation");
        return transport.rtcp(remotePort,this);
    }

    /** Validate the selected source before the SIP/RTSP success response. No data is sent here. */
    void prepare() {
        if(kind.equals("talk")) return;
        if(!history() && source.remote()!=null) {
            LiveInput opened=owner.io.live(source,fps);
            synchronized(this) {
                if(closed) { opened.close(); throw new IllegalStateException("session closed"); }
                input=opened;
            }
        }
        Frame first=frame(0);
        if(first==null) throw new IllegalArgumentException("no presentable recording frames");
        if(!history()) liveBlock=first.block;
        try {
            read(first.block,null).get(3500);
            reserved=owner.io.now();
        } catch(InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("media preparation cancelled");
        } catch(ExecutionException | TimeoutException failed) {
            throw new IllegalStateException("media preparation failed");
        }
    }

    synchronized void start() {
        if(closed) throw new IllegalStateException("session closed");
        if(started!=0) return;
        progress=started=owner.io.now();
        owner.io.start(worker);
    }

    /** Called under the RTSP output lock, so no earlier access unit can follow the PLAY reply. */
    synchronized void replayWindow(ReplayRequest request,int cseq) {
        long start=request.start(),end=request.end();
        boolean seek=request.seek(),unpaced=request.unpaced();
        double scale=request.speed();
        int interval=request.interval();
        if(closed || !history() || !elementary) throw new IllegalStateException("no replay lease");
        if(!seek) { start=window.start; end=window.end; }
        if(start<from || end>to || start>=end || !(scale>=0.25 && scale<=8) || unpaced && scale!=1)
            throw new IllegalArgumentException("unsupported replay window");
        Window selected=new Window(start,end,unpaced,cseq,Math.max(1,(interval+FRAME_MS-1)/FRAME_MS));
        if(seek && frame(0,selected)==null) throw new IllegalArgumentException("no frames in range");
        window=selected;
        if(seek) nextFrame=0;
        paused=false;
        progress=owner.io.now();
        speed=scale;
        revision++;
        LockSupport.unpark(worker);
    }

    synchronized void control(String action,double value) {
        if(closed) throw new IllegalStateException("session closed");
        if(action.equals("keyframe") && gbLive()) {
            requestIdr.set(true);
            LockSupport.unpark(worker);
            return;
        }
        if(!history()) throw new IllegalStateException("playback control unsupported");
        switch(action) {
            case "pause" -> { paused=true; pausedAt=owner.io.now(); }
            case "resume" -> paused=false;
            case "speed" -> {
                if(value<0.25 || value>8 || !Double.isFinite(value) ||
                        psAudio && !kind.equals("download") && value!=1)
                    throw new IllegalArgumentException("invalid speed");
                speed=value;
                paused=false;
            }
            case "seek" -> {
                if(!Double.isFinite(value) || value<0 || value*1000>=to-from)
                    throw new IllegalArgumentException("seek outside recording");
                long frame=(long)Math.ceil(value*FPS);
                if(frame*FRAME_MS>=to-from) throw new IllegalArgumentException("seek past last frame");
                nextFrame=frame;
                paused=false;
            }
            default -> throw new IllegalArgumentException("unknown playback control");
        }
        revision++;
        LockSupport.unpark(worker);
    }

    void watch() {
        if(closed) return;
        long now=owner.io.now();
        long writing=writeStart;
        if(started==0 && now-reserved>5_000_000_000L) finish("ack-timeout");
        else if(writing!=0 && now-writing>2_000_000_000L) finish("slow-reader");
        else if(started!=0 && !paused && now-progress>20_000_000_000L) finish("source-timeout");
        else if(paused && now-pausedAt>120_000_000_000L) finish("pause-timeout");
    }

    private void run() {
        try {
            transport.start();
            if (kind.equals("talk")) audio();
            else video();
        } catch(Exception failure) { finish("source-or-transport-failure"); }
    }

    record Frame(Block block,int index,long contentMs) {}
    private Block liveBlock;
    private LiveInput input;
    private Read currentRead,prefetch;

    private synchronized Read read(Block block,Block next) {
        if(closed) throw new IllegalStateException("reader released");
        if(currentRead==null || !currentRead.block.equals(block)) {
            if(currentRead!=null) currentRead.close();
            if(prefetch!=null && prefetch.block.equals(block)) currentRead=prefetch;
            else {
                if(prefetch!=null) prefetch.close();
                currentRead=owner.io.read(block);
            }
            prefetch=null;
        }
        if(next!=null && prefetch==null) {
            try { prefetch=owner.io.read(next); }
            catch(RejectedExecutionException full) { /* bounded read on demand */ }
        }
        return currentRead;
    }
    Frame frame(long n) { return frame(n,window); }
    private Frame frame(long n,Window selectedWindow) {
        long at=n*1000/fps;
        long start=liveOrigin;
        Source selected=source;
        Pose pose=owner.pose(channel);
        long offset=n;
        if(history()) {
            long from=selectedWindow.start, to=selectedWindow.end;
            if(at>=to-from) return null;
            long utc=from+at;
            var entry=range.stream().filter(e->utc>=e.clip.startMillis() && utc<e.clip.endMillis())
                    .findFirst().orElseThrow();
            selected=entry.source;
            start=entry.clip.startMillis();
            pose=Pose.HOME;
            offset=(utc-start+FRAME_MS-1)/FRAME_MS;
            at=start+offset*FRAME_MS;
            if(at>=entry.clip.endMillis() && entry.clip.endMillis()<to) {
                long boundary=entry.clip.endMillis();
                var next=range.stream().filter(e->e.clip.startMillis()==boundary).findFirst().orElseThrow();
                selected=next.source;
                at=start=boundary;
                offset=0;
            }
            if(at>=to) return null;
        } else if(source.file()!=null) {
            offset=n%Math.max(1,source.duration()*fps/1000);
            start=0;
        }
        int index=(int)(offset%(fps*2));
        var block=new Block(selected,channel,role,pose,start,offset-index,elementary && !history(),input);
        if(!history() && liveBlock!=null && liveBlock.frame()==block.frame()) block=liveBlock;
        return new Frame(block,index,at);
    }

    private void video() throws Exception {
        long activeRevision=-1,anchor=0,base=0,clock=0;
        while(!closed) {
            long number,rev;
            synchronized(this) { number=nextFrame;rev=revision; }
            if(paused) {
                progress=owner.io.now();
                owner.io.waitNanos(100_000_000L);
                continue;
            }
            Frame current=frame(number);
            if(current==null) {
                synchronized(transport) {
                    if(revision!=rev) continue;
                    finish("eof");
                }
                return;
            }
            current.block.source().verify();
            if(!history()) liveBlock=current.block;
            Frame next=current.index==0 || number==0 ? frame(number+current.block.window()-current.index) : null;
            var list=read(current.block,next==null ? null : next.block).get();
            if(rev!=revision) continue;
            if(activeRevision!=rev) {
                activeRevision=rev;
                anchor=owner.io.now();
                // A synthetic video flash is at frame zero of every second.
                // In PS the presentation time is 100 ms ahead of the RTP timestamp.
                if(!history() && source.file()==null && source.remote()==null)
                    anchor=owner.firstVideoSlot(anchor,elementary?0:100_000_000L);
                base=number;
            }
            long due=window.unpaced?owner.io.now():anchor+(long)((number-base)*1_000_000_000.0/(speed*fps));
            long now=owner.io.now();
            if(now-due>1_000_000_000L) {
                if(history()) throw new IOException("playback lag");
                anchor=now;base=number;due=now;
            }
            while(!closed && revision==rev && !requestIdr.get() && (now=owner.io.now())<due) {
                progress=now;
                owner.io.waitNanos(Math.min(due-now,1_000_000_000L));
            }
            if(closed || revision!=rev) continue;
            int stamp=timestamp+(int)clock;
            Packets.Sink sink=(payload,marker)->{
                if(!closed && rev==revision) send(payload,stamp,marker);
            };
            byte[] bytes=list.get(current.index);
            boolean hevc=current.block.source().hevc();
            if(requestIdr.getAndSet(false)) {
                // GB access units are all intra. Advance the next self-contained picture
                // without interrupting the preceding packet train or moving its RTP clock.
                boolean idr=false, sps=false, pps=false;
                for(byte[] unit:Video.units(bytes)) {
                    int type=hevc ? (unit[0]>>1)&63 : unit[0]&31;
                    idr |= hevc ? type==19 || type==20 : type==5;
                    sps |= type==(hevc?33:7);
                    pps |= type==(hevc?34:8);
                }
                if(!idr || !sps || !pps) throw new IOException("missing random access point");
            }
            if(elementary && history()) {
                synchronized(transport) {
                    if(closed || revision!=rev) continue;
                    // Recording blocks are encoded all-intra. ONVIF Streaming section 6.3
                    // associates original UTC and the initiating PLAY with each access unit.
                    int firstSequence=sequence;
                    boolean terminal=frame(number+window.step)==null;
                    int flags=0x80 | (current.contentMs+FRAME_MS>=to ? 0x40:0)
                            | (number==0 ? 0x20:0) | (terminal ? 0x10:0);
                    Packets.video(bytes,hevc,(payload,marker)->{
                        if(firstSequence==sequence) send(payload,stamp,marker,current.contentMs,flags);
                        else send(payload,stamp,marker);
                    });
                    contentMs=current.contentMs;
                    nextFrame+=window.step;
                    clock+=Math.round(90000.0*window.step/(fps*speed));
                }
                continue;
            } else if(elementary) Packets.video(bytes,hevc,sink);
            else Packets.ps(bytes,hevc,clock,psAudio,current.index,sink);
            synchronized(this) {
                if(revision==rev) {
                    contentMs=current.contentMs;
                    nextFrame++;
                }
            }
            clock+=90000/fps;
        }
    }

    private void audio() throws IOException {
        boolean receiving=!direction.equals("sendonly"), sending=!direction.equals("recvonly");
        byte[] packet=new byte[2048];
        long base=owner.io.now(),count=0,lastReceived=base,remote=-1;
        long phase=owner.audioPhase(base);
        int expected=-1;
        long playout=Long.MAX_VALUE;
        var jitterBuffer=new HashMap<Integer,byte[]>();
        while(!closed) {
            long now=owner.io.now();
            if(receiving && now-lastReceived>10_000_000_000L) throw new IOException("audio timeout");
            if(now>=base+count*20_000_000) {
                if(sending) send(Packets.tone(phase+count*160,160),timestamp+(int)(count*160),count==0);
                if(expected>=0 && count>=playout) {
                    byte[] samples=jitterBuffer.remove(expected);
                    if(samples==null) audioLost++;
                    else {
                        for(byte sample:samples) peak=Math.max(peak,Math.abs(Packets.decode(sample)));
                        decodedSamples+=samples.length;
                    }
                    expected=(expected+1)&65535;
                }
                count++;
            }
            if(!receiving) { owner.io.waitNanos(Math.max(0,base+count*20_000_000-owner.io.now())); continue; }
            int n=transport.receive(packet);
            int pos=Packets.payloadOffset(packet,n);
            if(pos<0 || (packet[1]&127)!=pt || n-pos!=160) continue;
            var buf=ByteBuffer.wrap(packet);
            long sender=Integer.toUnsignedLong(buf.getInt(8));
            if(remote==-1) remote=sender;
            if(sender!=remote) continue;
            int seq=Short.toUnsignedInt(buf.getShort(2));
            reception.observe(seq,buf.getInt(4),sender,owner.io.now());
            if(!sending && now-lastReport>=1_000_000_000L) {
                transport.report(reception.report(ssrc,null,owner.cname));
                lastReport=now;
            }
            if(expected<0) {
                expected=seq;
                firstReceived=owner.io.now();
                playout=count+3;
            }
            int diff=(seq-expected)&65535;
            if(diff>32767) { audioLate++;continue; }
            if(diff>=10) { audioLost+=diff;expected=seq;jitterBuffer.clear(); }
            jitterBuffer.putIfAbsent(seq,Arrays.copyOfRange(packet,pos,n));
            received++;
            audioBytes+=n-pos;
            progress=lastReceived=owner.io.now();
        }
    }

    private void send(byte[] payload,int stamp,boolean marker) throws IOException {
        send(payload,stamp,marker,0,0);
    }

    private void send(byte[] payload,int stamp,boolean marker,long utc,int flags) throws IOException {
        var buffer=ByteBuffer.allocate((flags==0?12:28)+payload.length)
                .put((byte)(flags==0?0x80:0x90)).put((byte)(pt|(marker?128:0)))
                .putShort((short)sequence++).putInt(stamp).putInt((int)ssrc);
        if(flags!=0) Packets.replayExtension(buffer,utc,flags,window.cseq);
        byte[] packet=buffer.put(payload).array();
        writeStart=owner.io.now();
        try {
            transport.send(packet);
            long now=owner.io.now();
            if(first==0) first=now;
            progress=last=now;
            packets++;
            bytes+=packet.length;
            octets+=payload.length;
            owner.bytes.addAndGet(packet.length);
            owner.packets.incrementAndGet();
            synchronized(rate) {
                expire(now);rate.addLast(new Sample(now,packet.length));recent+=packet.length;
            }
            if(now-lastReport>=1_000_000_000L) {
                byte[] sr=Packets.senderReport(ssrc,stamp,packets,octets,owner.wallMillis(now),owner.cname);
                transport.report(kind.equals("talk") ? reception.report(ssrc,sr,owner.cname) : sr);
                lastReport=now;
            }
        } finally { writeStart=0; }
    }

    void feedback(byte[] rtcp) {
        if(closed || started==0) return;
        Rtcp.Feedback match=Rtcp.parse(rtcp,ssrc,reception);
        if(match!=null) {
            lost=match.lost();
            jitter=match.jitter();
            reports+=match.count();
        }
    }

    private void expire(long now) {
        while(!rate.isEmpty() && now-rate.getFirst().ns>=1_000_000_000L) recent-=rate.removeFirst().length;
    }

    ObjectNode snapshot() {
        long now=owner.io.now();
        var row=JsonNodeFactory.instance.objectNode()
                .put("sessionId",id).put("channelId",channel).put("role",role).put("kind",kind)
                .put("transport",transport.kind).put("ssrc",ssrc).put("port",port).put("direction",direction)
                .put("active",!closed).put("status",closed?"released":started==0?"reserved":paused?"paused":
                        first!=0?"sending":received>0?"receiving":"starting")
                .put("reason",reason).put("bytesSent",bytes).put("packets",packets).put("contentMs",contentMs)
                .put("speed",speed).put("receivedPackets",received).put("audioBytesReceived",audioBytes)
                .put("decodedSamples",decodedSamples).put("audioPeak",peak).put("lostAudioPackets",audioLost)
                .put("lateAudioPackets",audioLate).put("receiverReports",reports);
        synchronized(rate) { expire(now);row.put("kbps",closed?0:recent*8L/1000); }
        if(first==0 || kind.equals("talk")) row.putNull("contentMs");
        if(firstReceived!=0) row.put("firstReceiveMs",(firstReceived-started)/1_000_000);
        else row.putNull("firstReceiveMs");
        if(first!=0) row.put("firstPacketMs",(first-started)/1_000_000).put("lastPacketAgeMs",(now-last)/1_000_000);
        else row.putNull("firstPacketMs").putNull("lastPacketAgeMs");
        if(reports!=0) row.put("reportedLoss",lost).put("reportedJitter",Integer.toUnsignedLong(jitter));
        else row.putNull("reportedLoss").putNull("reportedJitter");
        return row;
    }

    void awaitRelease(long deadline) {
        if(worker==Thread.currentThread()) return;
        try { worker.join(Math.max(1,(deadline-System.nanoTime())/1_000_000)); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        if(worker.isAlive()) throw new IllegalStateException("media worker still active");
    }

    boolean finish(String why) {
        if(!done.compareAndSet(false,true)) return false;
        reason=why;
        closed=true;
        if(watch!=null) watch.cancel(false);
        transport.close();
        if(Thread.currentThread()!=worker) worker.interrupt();
        synchronized(this) {
            if(currentRead!=null) currentRead.close();
            if(prefetch!=null) prefetch.close();
            currentRead=prefetch=null;
        }
        if(input!=null) input.close();
        owner.archive.release(range);
        owner.released(this);
        try {
            if(why.equals("eof") && onEOF!=null) onEOF.run();
        } finally { retired=true; }
        return true;
    }
}
