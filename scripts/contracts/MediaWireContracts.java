package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.lunasaw.devicesimulator.media.MediaContracts.*;
import static io.github.lunasaw.devicesimulator.media.MediaFixture.*;

final class MediaWireContracts {
    static byte[] ps(byte[] access,boolean hevc,long clock,boolean audio,int index) throws IOException {
        var result=new ByteArrayOutputStream();
        Packets.ps(access,hevc,clock,audio,index,(payload,end)->result.write(payload));
        return result.toByteArray();
    }
    static int find(byte[] bytes,int type) {
        for(int i=3;i<bytes.length;i++)
            if(bytes[i-3]==0 && bytes[i-2]==0 && bytes[i-1]==1 && (bytes[i]&255)==type) return i-3;
        throw new AssertionError("start code absent "+type);
    }
    private static int u(byte[] a,int i) { return a[i]&255; }
    private static long scr(byte[] a) {
        check(find(a,0xba)==0 && (u(a,4)&0xc4)==0x44 && (a[6]&4)==4 && (a[8]&4)==4,"SCR markers");
        return ((long)(a[4]&56)<<27) | ((long)(a[4]&3)<<28) | (u(a,5)<<20)
                | ((a[6]&248)<<12) | ((a[6]&3)<<13) | (u(a,7)<<5) | (u(a,8)>>>3);
    }
    private static long pts(byte[] a,int track) {
        int p=find(a,track)+9;
        check((a[p]&0xf1)==0x21 && (a[p+2]&1)==1 && (a[p+4]&1)==1,"PTS markers");
        return ((long)(a[p]&14)<<29) | (u(a,p+1)<<22) | ((a[p+2]&254)<<14)
                | (u(a,p+3)<<7) | (u(a,p+4)>>>1);
    }

    static void timestamps() throws Exception {
        long wrap=1L<<33;
        for(long edge:List.of(20L*90000,wrap)) {
            long last=-1;
            for(int i=-3;i<=3;i++) {
                long ticks=edge+i*9000;
                byte[] data=ps(access(false,Math.floorMod(i,200)),false,ticks,false,0);
                long clock=scr(data);
                check(clock==ticks%wrap && (pts(data,0xe0)-clock+wrap)%wrap==9000,"PS presentation lead");
                if(last>=0) check((clock-last+wrap)%wrap==9000,"clock discontinuity");
                last=clock;
            }
        }
        try(var m=device();var lease=live(m,"C1","main",9)) {
            var output=io(m).output(lease.id());
            output.sent=o->{ if(o.packets.size()==202*3) lease.close(); };
            lease.start();io(m).runNext();
            check(output.packets.size()==202*3,"virtual loop did not reach the requested boundary");
            int previous=0;
            for(int n=199;n<=201;n++) {
                var data=new ByteArrayOutputStream();
                for(int i=n*3;i<n*3+3;i++) {
                    var packet=output.packets.get(i);
                    data.write(packet,12,packet.length-12);
                }
                var bytes=data.toByteArray();
                int stamp=ByteBuffer.wrap(output.packets.get(n*3)).getInt(4);
                check(scr(bytes)==n*9000L && pts(bytes,0xe0)==(n+1)*9000L,"live clock reset across boundary");
                if(n>199) check(stamp-previous==9000,"RTP clock reset across boundary");
                previous=stamp;
            }
        }
    }

    static byte[] reconstruct(List<byte[]> packets,long ssrc) throws IOException {
        var payload=new ByteArrayOutputStream();
        int next=-1,stamp=0;
        for(var packet:packets) {
            var b=ByteBuffer.wrap(packet);
            int seq=Short.toUnsignedInt(b.getShort(2));
            if(packet.length>1212 || packet.length<=12 || (packet[1]&127)!=96 || b.getInt(8)!=(int)ssrc
                    || next!=-1 && (stamp!=b.getInt(4) || seq!=next)) throw new IOException("RTP continuity");
            next=(seq+1)&65535;
            stamp=b.getInt(4);
            payload.write(packet,12,packet.length-12);
        }
        var ps=payload.toByteArray();
        int at=find(ps,0xe0);
        int end=at+6+Short.toUnsignedInt(ByteBuffer.wrap(ps).getShort(at+4));
        if(end!=ps.length) throw new IOException("PES length");
        return Arrays.copyOfRange(ps,at+9+u(ps,at+8),end);
    }

    static void fragments() throws Exception {
        try(var m=device();var lease=history(m,"playback",0xfffffff1L,0,100,null)) {
            var out=io(m).output(lease.id());
            lease.start();io(m).runNext();
            check(out.packets.size()>1 && Arrays.equals(reconstruct(out.packets,0xfffffff1L),access(false,0)),
                    "UDP PS reassembly");
            reject(IOException.class,()->reconstruct(out.packets,1234));
            var missing=new ArrayList<>(out.packets);
            missing.remove(1);
            reject(IOException.class,()->reconstruct(missing,0xfffffff1L));
            check(!lease.active() && out.closed,"EOF did not release sender");
        }
    }

    static void hevc() throws Exception {
        try(var m=device()) {
            m.source("C1","main","hevc");
            var c=new Codec();
            var frame=block(m,"C1","main",0).encode(c).get(0);
            check(c.option("-c:v").equals("libx265") && m.hevc("C1","main"),"HEVC selection");
            var ps=ps(frame,true,0,false,0);
            check(u(ps,find(ps,0xbc)+12)==0x24,"HEVC elementary stream type");
            List<byte[]> parts=new ArrayList<>();
            List<Boolean> markers=new ArrayList<>();
            Packets.video(frame,true,(payload,marker)->{ parts.add(payload); markers.add(marker); });
            var fu=parts.stream().filter(p->((p[0]>>1)&63)==49).toList();
            check(fu.size()>1 && (fu.get(0)[2]&128)!=0 && (fu.get(fu.size()-1)[2]&64)!=0
                    && Collections.frequency(markers,true)==1 && markers.get(markers.size()-1),"HEVC boundary flags");
            ByteArrayOutputStream unit=new ByteArrayOutputStream();
            unit.write((fu.get(0)[0]&0x81)|((fu.get(0)[2]&63)<<1));unit.write(fu.get(0)[1]);
            for(byte[] part:fu) unit.write(part,3,part.length-3);
            var original=Video.units(frame);
            check(Arrays.equals(unit.toByteArray(),original.get(original.size()-1)),"HEVC reconstructed IRAP");
            io(m).failEncode=true;
            reject(IllegalStateException.class,()->live(m,"C1","main",7));
            check(m.snapshot().path("activeSessions").asInt()==0 && io(m).outputs.get(0).closed,"failed codec lease");
        }
    }

    static void tcp(String kind) throws Exception {
        var local=InetAddress.getByAddress(new byte[]{127,0,0,1});
        var mismatch=InetAddress.getByAddress(new byte[]{127,0,0,2});
        AtomicInteger calls=new AtomicInteger();
        Transport.Dial admit=timeout->{ check(timeout>0 && timeout<=3000,"unbounded connection");calls.incrementAndGet();return local; };
        Transport.Dial wrong=timeout->{ throw new AssertionError("wrong TCP role"); };
        boolean active=kind.equals("active");
        Transport.establish(kind,local,active?admit:wrong,active?wrong:admit);
        check(calls.get()==1,"TCP dial count");
        reject(IOException.class,()->Transport.establish(kind,local,t->mismatch,t->mismatch));
        try(var m=device();var lease=m.reserve("C1","main","playback","127.0.0.1",24000,kind,8,96,
                ZERO,ZERO+100,"sendonly",null)) {
            var out=io(m).output(lease.id());
            var bytes=new ByteArrayOutputStream();
            var writer=new DataOutputStream(bytes);
            out.sent=x->{
                try { Transport.framed(writer,x.packets.get(x.packets.size()-1)); }
                catch(IOException e) { throw new AssertionError(e); }
            };
            check(!out.started && bytes.size()==0,"TCP before activation");
            lease.start();io(m).runNext();
            var input=new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
            check(out.packets.size()>1 && out.closed && kind.equals(out.kind),"TCP lifecycle");
            for(var original:out.packets) check(Arrays.equals(original,input.readNBytes(input.readUnsignedShort())),"length prefix");
            check(input.read()==-1,"trailing TCP bytes");
            reject(IOException.class,()->Transport.framed(writer,new byte[65536]));
        }
    }

    static void feedback() {
        try(var m=device();var lease=live(m,"C1","main",7)) {
            var out=io(m).output(lease.id());
            var stream=stream(m,lease.id());
            check(lease.rtcp(24001)==lease.localPort()+1,"independent RTCP endpoint");
            lease.start();
            var rx=new Rtcp.Reception();
            rx.observe(65535,0,7,0);
            rx.observe(1,320,7,40_000_000L);
            var rr=rx.report(87,null,0x1234);
            stream.feedback(rr);
            var state=stream.snapshot();
            check(state.path("receiverReports").asInt()==1 && state.path("reportedLoss").asInt()==1
                    && ByteBuffer.wrap(rr).getInt(16)==65537,"extended sequence loss");
            rx.observe(0,160,7,42_000_000L);
            rx.observe(0,160,7,44_000_000L);
            stream.feedback(rx.report(87,null,0x1234));
            check(stream.snapshot().path("reportedLoss").asInt()==0 && stream.snapshot().path("reportedJitter").asInt()>0,
                    "reordering and duplicates");
            rr[11]=44;stream.feedback(rr);stream.feedback(Arrays.copyOf(rr,12));
            check(stream.snapshot().path("receiverReports").asInt()==2,"foreign or truncated RTCP accepted");
            out.sent=x->{ if(x.packets.size()==3) lease.close(); };
            io(m).runNext();
            var sr=ByteBuffer.wrap(out.reports.get(0));
            var first=out.packets.get(0);
            long millis=m.wallMillis(out.times.get(0));
            check(sr.getInt(4)==7 && sr.getInt(20)==1 && sr.getInt(24)==first.length-12
                    && sr.getInt(16)==ByteBuffer.wrap(first).getInt(4)
                    && sr.getInt(8)==(int)(millis/1000+2208988800L)
                    && sr.getInt(12)==(int)((millis%1000L)*(1L<<32)/1000L),"SR counters or NTP");
            stream.feedback(rx.report(87,null,0x1234));
            check(stream.snapshot().path("receiverReports").asInt()==2,"feedback after release");
        }
    }

    static void tone() {
        byte[] samples=Packets.tone(0,16000);
        int rises=0,peak=0,background=0,prev=0;
        for(int i=0;i<8000;i++) {
            int current=Packets.decode(samples[i]);
            if(prev<0 && current>=0) rises++;
            if(i<800) peak=Math.max(peak,Math.abs(current));
            else background=Math.max(background,Math.abs(current));
            check(samples[i]==samples[i+8000],"pulse drift");
            prev=current;
        }
        check(Math.abs(rises-880)<=1 && peak>3*background && background>4500,"PCMA tone or envelope");
        check(Packets.decode((byte)0xd5)==8 && Packets.decode((byte)0x55)==-8,"A-law zero codes");
    }

    private static byte[] voice(int seq,int ssrc,int pt) {
        byte[] input=Packets.tone(seq*80L,80);
        var b=ByteBuffer.allocate(172).put((byte)128).put((byte)pt).putShort((short)seq).putInt(seq*160).putInt(ssrc);
        for(byte sample:input) b.put(sample).put(sample);
        return b.array();
    }
    private static int frequency(List<byte[]> packets) {
        int last=0,crossings=0,n=0;
        for(byte[] packet:packets) for(int i=12;i<packet.length;i++) {
            int sample=Packets.decode(packet[i]);
            if(last<0 && sample>=0) crossings++;
            last=sample;
            n++;
        }
        return crossings*8000/n;
    }
    static void duplex() {
        try(var m=device()) {
            var talk=m.reserve("C1","main","talk","127.0.0.1",24000,"udp",91,8,0,0,"sendrecv",null);
            var listen=m.reserve("C2","main","talk","127.0.0.1",0,"udp",93,8,0,0,"recvonly",null);
            listen.peer(25000);
            var out=io(m).output(talk.id());
            for(int s:new int[]{100,102,101,103,105,106,107,108,109,110,111,112}) out.incoming.add(voice(s,92,8));
            out.incoming.add(voice(99,92,8));
            out.incoming.add(voice(113,94,8));
            out.incoming.add(voice(113,92,0));
            out.read=()->{ if(out.incoming.isEmpty()) talk.close(); };
            var rx=io(m).output(listen.id());
            for(int i=0;i<10;i++) rx.incoming.add(voice(i,94,8));
            int remoteTone=frequency(List.copyOf(rx.incoming));
            rx.read=()->{ if(rx.incoming.isEmpty()) listen.close(); };
            talk.start();listen.start();io(m).runNext();
            check(!talk.active() && listen.active() && !rx.closed,"independent voice leases");
            var state=stream(m,talk.id()).snapshot();
            check(state.path("receivedPackets").asInt()==12 && state.path("decodedSamples").asInt()>=8*160
                    && state.path("audioPeak").asInt()>0 && state.path("lostAudioPackets").asInt()==1
                    && state.path("lateAudioPackets").asInt()==1,"voice jitter buffer "+state);
            check(out.packets.size()>=10 && !out.reports.isEmpty(),"missing voice uplink");
            check(Math.abs(frequency(out.packets)-880)<=5 && Math.abs(remoteTone-440)<=5,"voice directions mixed");
            int first=ByteBuffer.wrap(out.packets.get(0)).getInt(4);
            for(int i=0;i<out.packets.size();i++) {
                var b=ByteBuffer.wrap(out.packets.get(i));
                check(b.capacity()==172 && (b.get(1)&127)==8 && b.getInt(8)==91 && b.getInt(4)-first==i*160,
                        "PCMA cadence");
            }
            io(m).runNext();
            check(rx.closed && rx.packets.isEmpty() && stream(m,listen.id()).snapshot().path("decodedSamples").asInt()>0,
                    "receive-only produces outbound media");
            reject(IllegalArgumentException.class,()->m.reserve("C1","main","talk","127.0.0.1",24000,"udp",
                    94,0,0,0,"sendrecv",null));
        }
    }

    static void sync() throws Exception {
        try(var m=device()) {
            long t=io(m).now();
            long first=m.firstVideoSlot(t,100_000_000L);
            for(int second:new int[]{0,1,19,20,60,600,3600}) {
                long slot=m.firstVideoSlot(t+second*1_000_000_000L,100_000_000L);
                check(slot-first==second*1_000_000_000L && m.audioPhase(slot+100_000_000L)==0,
                        "A/V marker drift at second "+second);
                check(m.audioPhase(slot)==7200,"presentation lead");
            }
            var video=history(m,"playback",11,0,200,null);
            var sound=m.reserve("C1","main","talk","127.0.0.1",24002,"udp",12,8,0,0,"sendonly",null);
            var videoOut=io(m).output(video.id());
            var soundOut=io(m).output(sound.id());
            soundOut.sent=o->{ if(o.packets.size()==8) sound.close(); };
            video.start();sound.start();io(m).runNext();io(m).runNext();
            check(soundOut.packets.size()==8 && stream(m,sound.id()).snapshot().path("receivedPackets").asInt()==0,
                    "send-only direction");
            var vsr=videoOut.reports.get(0);var asr=soundOut.reports.get(0);
            check(Arrays.equals(Arrays.copyOfRange(vsr,38,54),Arrays.copyOfRange(asr,38,54)),"mismatched CNAME");
            check(ByteBuffer.wrap(vsr).getInt(4)!=ByteBuffer.wrap(asr).getInt(4),"shared SSRC");
            for(int n=0;n<20;n++) {
                byte[] data=ps(access(false,n),false,n*9000L,true,n);
                int audio=find(data,0xc0)+14;
                check(pts(data,0xe0)==pts(data,0xc0) && pts(data,0xe0)==n*9000L+9000,"PS audio skew");
                check(Arrays.equals(Arrays.copyOfRange(data,audio,data.length),Packets.tone(n*800L,800)),"pulse location");
            }
        }
    }
}
