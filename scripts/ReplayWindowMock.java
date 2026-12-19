package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.onvif.SharedRecordings;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/** In-memory contract with a mocked boot and output. Never opens a socket, starts a stream or decodes media. */
public final class ReplayWindowMock {
    private static final long ZERO=Instant.parse("2026-12-01T00:00:00Z").toEpochMilli();
    private static final String A="clock=20261201T000100Z-20261201T000300Z";
    private static final String B="clock=20261201T000200Z-20261201T000220Z";
    private static int checks;

    private record Boot(String id,DeviceMedia media) implements DevicePort {
        @Override public ObjectNode snapshot() {
            var node=JsonNodeFactory.instance.objectNode().put("deviceId",id);
            var channels=node.putArray("channels");
            for(String channel:List.of("C1","C2")) channels.addObject().put("channelId",channel);
            return node;
        }
        @Override public void change(String c,String op,ObjectNode args) { throw new AssertionError("Mutation"); }
        @Override public void reboot() { throw new AssertionError("Unexpected reboot"); }
    }

    private static final class Output extends Transport {
        Output() { super("mock"); }
        @Override int port() { return 0; }
        @Override void send(byte[] bytes) { throw new AssertionError("Unexpected packet"); }
        @Override public void close() {}
    }

    private static void check(boolean expected,String message) {
        if(!expected) throw new AssertionError(message);
        checks++;
    }

    private static void invalid(Runnable command) {
        try { command.run(); }
        catch(IllegalArgumentException expected) { checks++;return; }
        throw new AssertionError("Invalid request accepted");
    }

    private static Stream reader(DeviceMedia media,long ssrc,boolean rtsp) {
        // Construct only the cursor. No SDP, worker, watchdog, FFmpeg or outbound traffic.
        return new Stream(media,"C1","main","playback",media.source("C1","main"),ZERO,ZERO+240000,
                ssrc,96,"sendonly",null,new Output(),rtsp,false);
    }

    private static void index(DeviceMedia media) {
        var archive=new SharedRecordings(new Boot("D7",media));
        var rows=archive.recordings();
        check(rows.size()==3,"Contiguous segments must merge, holes must split");
        var first=rows.get(0);
        check(first.start().toEpochMilli()==ZERO && first.end().toEpochMilli()==ZERO+240000,"Merged interval");
        check(rows.stream().map(r->r.token()).distinct().count()==3,"Recording isolation");
        check(rows.stream().map(r->r.trackToken()).distinct().count()==3,"Track isolation");
        check(!new SharedRecordings(new Boot("D8",media)).recordings().get(0).token().equals(first.token()),
                "Device isolation");
        check(archive.recordings().equals(rows),"Stable metadata");
        check(archive.jobs().size()==2 && archive.jobs().stream().noneMatch(j->j.enabled()),"Idle manual jobs");
        var clips=media.query("C1",ZERO+60000,ZERO+180000);
        check(clips.stream().map(DeviceMedia.Clip::id).toList().equals(List.of("A","B")),"Adjacent segments");
        check(media.query("C1",ZERO+120000,ZERO+120001).equals(List.of(clips.get(1))),"Half-open boundary");
        check(media.query("C1",ZERO+240000,ZERO+255000).isEmpty(),"Device archive gap");
        check(rows.stream().filter(row->row.name().equals("C1")).noneMatch(row->
                row.start().toEpochMilli()<ZERO+255000 && row.end().toEpochMilli()>ZERO+240000),"SOAP archive gap");
        check(media.continuous("C1").get(0).clips().equals(clips),"Complete route snapshot");
    }

    private static void windows(DeviceMedia media) {
        var clips=media.query("C1",ZERO,ZERO+360000);
        var first=ReplayRequest.parse(clips,Map.of("range",A,"scale","2"),true,true);
        check(first.selected().equals(clips.subList(0,2)),"Lease may only cover the continuous section");
        check(first.start()==ZERO+60000 && first.end()==ZERO+180000 && first.seek(),"First PLAY");
        check(first.reply(true).equals("Range: "+A+"\r\nScale: 2.0\r\nRate-Control: yes\r\n"),"PLAY receipt");
        var second=ReplayRequest.parse(clips,Map.of("range",B,"scale","0.5"),true,true);
        var left=reader(media,1,true);
        var right=reader(media,2,true);
        var gb=reader(media,3,false);
        try {
            left.replayWindow(first,10);
            right.replayWindow(second,20);
            check(left.frame(0).contentMs()==ZERO+60000 && right.frame(0).contentMs()==ZERO+120000,
                    "Independent windows");
            check(left.frame(1199).contentMs()==ZERO+179900 && left.frame(1200)==null,"Left exclusive end");
            check(right.frame(199).contentMs()==ZERO+139900 && right.frame(200)==null,"Right exclusive end");
            check(left.frame(599).block().source().ref().equals("red")
                    && left.frame(600).block().source().ref().equals("blue"),"Source handoff");
            check(left.frame(600).equals(right.frame(0)) && gb.frame(1200).equals(right.frame(0)),
                    "Same GB and ONVIF UTC maps to same source and frame index");
            var seek=ReplayRequest.parse(clips,Map.of("range","clock=20261201T000030.000001Z-20261201T000040Z",
                    "immediate","yes","rate-control","no","frames","intra/4000"),false,true);
            left.replayWindow(seek,11);
            check(seek.unpaced() && seek.interval()==4000 && left.frame(0).contentMs()==ZERO+30100,
                    "Immediate reposition with a fractional boundary");
            check(right.frame(0).contentMs()==ZERO+120000,"Peer moved on seek");
            var resume=ReplayRequest.parse(clips,Map.of("scale","1"),false,true);
            left.replayWindow(resume,12);
            check(!resume.seek() && left.frame(0).contentMs()==ZERO+30100,"Resume preserved range");
            invalid(()->left.replayWindow(ReplayRequest.parse(clips,
                    Map.of("range","clock=20261201T000415Z-"),false,true),13));
            check(left.frame(0).contentMs()==ZERO+30100,"Invalid seek moved cursor");
            check(left.finish("mock-close") && right.range.get(0).readers==2,"Independent lease release");
            check(right.frame(0).equals(gb.frame(1200)),"Closing one reader changed a peer");
        } finally {
            left.finish("mock-close");
            right.finish("mock-close");
            gb.finish("mock-close");
        }
        check(right.range.stream().allMatch(e->e.readers==0),"Leaked references");
        invalid(()->ReplayRequest.parse(clips,Map.of("range","clock=20261201T000400Z-20261201T000415Z"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range","clock=20261201T000359Z-20261201T000416Z"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range","clock=20261201T000200Z-20261201T000200Z"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range",A,"scale","-1"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range",A,"scale","2","rate-control","no"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range",B,"frames","predicted/20"),true,true));
        invalid(()->ReplayRequest.parse(clips,Map.of("range",B,"immediate","no"),false,true));
        invalid(()->ReplayRequest.parse(List.of(),Map.of("range",A),true,true));
        var extension=ByteBuffer.allocate(16);
        Packets.replayExtension(extension,ZERO+500,0xa0,259);
        extension.flip();
        check(extension.getInt()==0xabac0003 && Integer.toUnsignedLong(extension.getInt())==ZERO/1000+2208988800L
                && extension.getInt()==0x80000000 && extension.getInt()==0xa0030000,"Replay timestamp and CSeq");
    }

    public static void main(String[] args) {
        var config=new Properties();
        config.setProperty("archive.C1.A",ZERO+",red,120000,time");
        config.setProperty("archive.C1.B",(ZERO+120000)+",blue,120000,time");
        config.setProperty("archive.C1.C",(ZERO+255000)+",green,45000,time");
        config.setProperty("archive.C2.A",ZERO+",red,120000,time");
        // The synthetic catalog does not create a directory or load external media.
        try(var media=new DeviceMedia(Path.of("target","unused-"+UUID.randomUUID()),config)) {
            for(String channel:List.of("C1","C2")) media.source(channel,"main","synthetic");
            index(media);
            windows(media);
        }
        System.out.println("Replay window Mock contracts passed="+checks+" skipped=0");
    }
}
