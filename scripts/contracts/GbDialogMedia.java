package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.*;
import static io.github.lunasaw.devicesimulator.media.MediaFixture.*;

/** Look at actual PS/RTP bytes captured from a dialog's production Stream with a memory codec and clock. */
public final class GbDialogMedia {
    private static void check(boolean condition,String reason) { if (!condition) throw new AssertionError(reason); }
    public static void flush(DeviceMedia m) { io(m).runNext(); }
    public static void sample(DeviceMedia m,Runnable observation) {
        var rt=io(m);
        var out=rt.output(last(m).sessionId());
        boolean[] done={false};
        rt.onWait=()->{
            if(!out.packets.isEmpty()) {
                observation.run();
                done[0]=true;
                rt.last.finish("sampled");
            }
        };
        rt.runNext();
        rt.onWait=()->{};
        check(done[0],"no observation");
    }
    public static void whilePaused(DeviceMedia m,Runnable resume) {
        var rt=io(m);
        var out=rt.output(last(m).sessionId());
        int[] steps={0};
        rt.onWait=()->{
            check(out.packets.isEmpty() && rt.last.snapshot().path("contentMs").isNull(),"advanced during pause");
            if(++steps[0]==5) {
                rt.onWait=()->{};
                resume.run();
            }
        };
    }
    public static void reuse(DeviceMedia m,int port) { io(m).nextPort=port; }
    public static int waiting(DeviceMedia m) { return io(m).tasks.size(); }
    public static int readers(DeviceMedia m) { return m.snapshot().path("activeSessions").asInt(); }
    public static ObjectNode state(DeviceMedia m,String id) { return stream(m,id).snapshot(); }
    public static void retired(DeviceMedia m,String id) {
        check(io(m).output(id).closed && !state(m,id).path("active").asBoolean() && state(m,id).path("kbps").asInt()==0,"retired transport");
    }

    /** End the bounded Mock sink after n frames, or let archived video reach natural EOF when n is zero. */
    public static void frames(DeviceMedia m, Reservation r,int limit,int expected,boolean hevc,long durationMs) {
        var runtime=io(m);
        var output=runtime.output(r.sessionId());
        var s=stream(m,r.sessionId());
        check(!output.started && output.packets.isEmpty(),"queued sender emitted early");
        // Each mock video-only PS pack contains system header, PSM, one PES and a fixed-size access unit.
        int packSize=14+15+20+14+access(hevc,0).length;
        int[] complete={0},bytes={0};
        output.sent=o->{
            bytes[0]+=o.packets.get(o.packets.size()-1).length-12;
            if (bytes[0]==packSize) {
                bytes[0]=0;
                if (++complete[0]==limit) s.finish("mock-stop");
            }
            if(o.rtcp!=0 && o.packets.size()==2) {
                s.feedback(ByteBuffer.allocate(32).putInt(0x81c90007).putInt(91).putInt((int)r.ssrc())
                    .putInt(3).putInt(100).putInt(12).array());
            }
        };
        runtime.runNext();
        check(output.started && output.closed && complete[0]==expected,"frame count "+complete[0]+"/"+expected);
        int sequence=-1,frame=0,stamp=0;
        byte[] previous=null;
        var payload=new ByteArrayOutputStream();
        for(byte[] packet:output.packets) {
            var b=ByteBuffer.wrap(packet);
            int n=Short.toUnsignedInt(b.getShort(2));
            check((packet[1]&127)==r.pt() && Integer.toUnsignedLong(b.getInt(8))==r.ssrc(),"payload type and SSRC");
            check(sequence==-1 || ((sequence+1)&65535)==n,"sequence continuity");
            sequence=n;
            if (payload.size()==0) {
                int t=b.getInt(4);
                check(frame==0 || t-stamp==9000,"90 kHz clock");
                stamp=t;
            }
            check(stamp==b.getInt(4),"timestamp split");
            payload.write(packet,12,packet.length-12);
            if (payload.size()==packSize) {
                byte[] unit=payload.toByteArray();
                check(ByteBuffer.wrap(unit).getInt()==0x1ba,"PS pack");
                check(!Arrays.equals(unit,previous),"access units must advance");
                int marker=-1;
                for (int i=0;i<unit.length-5;i++) if(unit[i]==0 && unit[i+1]==0 && unit[i+2]==1
                        && unit[i+3]==(hevc?38:101)) { marker=i;break; }
                check(marker>=0,"codec keyframe");
                previous=unit;
                frame++;
                payload.reset();
            }
        }
        check(frame==expected && payload.size()==0 && !output.reports.isEmpty(),"whole pictures and sender report");
        if(output.rtcp!=0) {
            var sr=ByteBuffer.wrap(output.reports.get(0));
            check(output.rtcp==30001 && (sr.get(1)&255)==200 && sr.getInt(4)==(int)r.ssrc()
                    && sr.getInt(16)==ByteBuffer.wrap(output.packets.get(sr.getInt(20)-1)).getInt(4),"RTP clock in SR");
            check(s.snapshot().path("reportedLoss").asInt()==3 && s.snapshot().path("reportedJitter").asInt()==12,"receiver feedback");
        }
        if(durationMs>=0) check((output.times.get(output.times.size()-1)-output.times.get(0))/1_000_000==durationMs,
                "playout speed");
        if (limit==0) {
            check("eof".equals(s.snapshot().path("reason").asText()),"archive not complete");
            check(s.snapshot().path("contentMs").asLong()==r.to()-100,"last frame");
        }
    }

    public static void audio(DeviceMedia m, Reservation r,boolean send,boolean receive) {
        var rt=io(m);
        var out=rt.output(r.sessionId());
        var stream=stream(m,r.sessionId());
        int count=0;
        if(receive) {
            for(int i=0;i<24;i++) {
                if(i==8) continue;
                byte[] samples=Packets.tone(160L*i,160);
                if(i<3) Arrays.fill(samples,(byte)0xd5);
                out.incoming.add(ByteBuffer.allocate(172).put((byte)128).put((byte)8)
                    .putShort((short)i).putInt(160*i).putInt(42).put(samples).array());
                if(i==3) out.incoming.add(ByteBuffer.allocate(172).put((byte)128).put((byte)8)
                    .putShort((short)4).putInt(640).putInt(43).put(samples).array());
                count++;
            }
            int[] polls={0};
            out.read=()->{
                if (++polls[0]==6) check(stream.snapshot().path("audioPeak").asInt()<=8
                        && stream.snapshot().path("decodedSamples").asInt()>0,"silent prefix");
                if (polls[0]==29) stream.finish("mock-stop");
            };
        } else out.sent=o->{if(o.packets.size()==20) stream.finish("mock-stop");};
        rt.runNext();
        var snapshot=stream.snapshot();
        check(out.closed && out.started,"audio transport lifecycle");
        check(snapshot.path("receivedPackets").asInt()==count,"foreign SSRC or wrong receive count");
        if(receive) check(snapshot.path("decodedSamples").asLong()>=16*160 && snapshot.path("audioPeak").asInt()>1000
                && snapshot.path("lostAudioPackets").asInt()>0,"playout samples, tone and gap");
        check(send ? out.packets.size()>=20 : out.packets.isEmpty(),"unexpected audio direction");
        for (int i=0;i<out.packets.size();i++) {
            byte[] p=out.packets.get(i);
            check(p.length==172 && (p[1]&127)==8,"PCMA 160 samples");
            check(i==0 || ByteBuffer.wrap(p).getInt(4)-ByteBuffer.wrap(out.packets.get(i-1)).getInt(4)==160,"8 kHz clock");
        }
    }
}
