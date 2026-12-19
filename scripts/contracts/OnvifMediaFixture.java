package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.onvif.SharedRecordings;
import io.github.lunasaw.onvif.server.RecordingProvider.Recording;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** Native cursor and metadata only. Never call Stream.start, DeviceMedia.rtsp or a codec. */
public final class OnvifMediaFixture implements DevicePort, AutoCloseable {
    public static final long BASE=Instant.parse("2026-12-01T00:00:00Z").toEpochMilli();
    private final DeviceMedia media;
    public final SharedRecordings archive;
    private long ssrc=1000;

    public OnvifMediaFixture() {
        var cfg=new Properties();
        cfg.setProperty("archive.C1.A",BASE+",red,120000,time");
        cfg.setProperty("archive.C1.B",(BASE+120000)+",blue,120000,time");
        cfg.setProperty("archive.C1.C",(BASE+255000)+",green,45000,time");
        cfg.setProperty("archive.C2.D",(BASE+320000)+",blue,10000,time");
        media=new DeviceMedia(Path.of("target","unused-"+UUID.randomUUID()),cfg);
        media.source("C1","main","red");
        media.source("C1","sub","green");
        media.source("C2","main","hevc");
        media.source("C2","sub","blue");
        archive=new SharedRecordings(this);
    }

    public ObjectNode snapshot() {
        var state=obj().put("deviceId","D7");
        var channels=state.putArray("channels");
        for (String id:List.of("C1","C2")) channels.addObject().put("channelId",id);
        return state;
    }
    public DeviceMedia media() { return media; }
    public void reboot() { throw new AssertionError("unexpected reboot"); }
    public void change(String id,String op,ObjectNode args) { throw new AssertionError("unexpected write"); }
    public void close() { media.close(); }

    private static final class Output extends Transport {
        boolean released;
        Output() { super("mock"); }
        int port() { return 0; }
        void send(byte[] bytes) { throw new AssertionError("packet emitted"); }
        public void close() { released=true; }
    }

    private static void check(boolean ok,String reason) { if(!ok) throw new AssertionError(reason); }

    private Stream live(URI uri,Output out) {
        String token=uri.getPath().substring(1);
        check(Set.of("main","sub","C2_main","C2_sub").contains(token),"no live route");
        String id=token.startsWith("C2_")?"C2":"C1";
        String role=token.substring(token.lastIndexOf('_')+1);
        return new Stream(media,id,role,"live",media.source(id,role),0,0,++ssrc,96,"sendonly",null,out,true,false);
    }

    public record Shape(int width,int height,int fps,String encoding,String source) {}
    public Shape shape(URI uri) {
        var stream=live(uri,new Output());
        try {
            var block=stream.frame(0).block();
            check(stream.frame(block.fps()).contentMs()==1000,"frame cadence");
            return new Shape(block.width(),block.height(),block.fps(),block.source().hevc()?"H265":"H264",block.source().ref());
        } finally { stream.finish("mock"); }
    }

    public void readers(URI uri) {
        Output a=new Output(), b=new Output();
        var one=live(uri,a);
        var two=live(uri,b);
        try {
            check(one.frame(5).index()==5 && two.frame(0).index()==0,"per-reader index");
            check(one.finish("teardown") && !one.finish("teardown") && a.released && !b.released && !two.closed,
                "teardown isolation");
            check(two.frame(6).index()==6 && two.frame(6).block().source().ref().equals("red"),"peer frame");
        } finally { one.finish("cleanup");two.finish("cleanup"); }
        check(b.released && two.retired && one.retired,"terminal release");
    }

    private Stream history(Recording row,boolean onvif,Runnable callback) {
        return new Stream(media,row.name(),"main","playback",media.source(row.name(),"main"),
            row.start().toEpochMilli(),row.end().toEpochMilli(),++ssrc,96,"sendonly",callback,new Output(),onvif,false);
    }

    public void eof(URI uri,Recording row) {
        check(uri.getPath().equals("/archive/"+row.trackToken()),"wrong archive track");
        AtomicInteger calls=new AtomicInteger();
        var reader=history(row,true,calls::incrementAndGet);
        try {
            for(int index=0;index<2400;index++) {
                var frame=reader.frame(index);
                check(frame!=null && frame.contentMs()==BASE+100L*index &&
                    frame.block().source().ref().equals(index<1200?"red":"blue"),"UTC/frame handoff "+index);
            }
            check(reader.frame(2400)==null && reader.finish("eof") && !reader.finish("eof"),"exclusive EOF");
            check(calls.get()==1 && reader.range.stream().allMatch(e->e.readers==0),"release after EOF");
        } finally { reader.finish("cleanup"); }
    }

    public void seek(Recording row) {
        var clips=media.query("C1",BASE,BASE+300000);
        String first="clock=20261201T000100Z-20261201T000300Z";
        String next="clock=20261201T000200Z-20261201T000220Z";
        var range=ReplayRequest.parse(clips,Map.of("range",first,"scale","2"),true,true);
        var reader=history(row,true,null);
        try {
            reader.replayWindow(range,1);
            check(range.reply(true).startsWith("Range: "+first+"\r\nScale: 2.0") &&
                reader.frame(0).contentMs()==BASE+60000 && reader.frame(1200)==null,"clock range");
            var seek=ReplayRequest.parse(clips,Map.of("range",next,"immediate","yes"),false,true);
            reader.replayWindow(seek,2);
            check(seek.seek() && reader.frame(0).contentMs()==BASE+120000 && reader.frame(200)==null &&
                reader.frame(0).block().source().ref().equals("blue"),"immediate seek");
            try {
                ReplayRequest.parse(clips,Map.of("range","clock=20261201T000400Z-20261201T000415Z"),true,true);
                throw new AssertionError("gap accepted");
            } catch (IllegalArgumentException expected) {
                check(reader.frame(0).contentMs()==BASE+120000,"gap reset cursor");
            }
        } finally { reader.finish("cleanup"); }
    }

    public void crossProtocol(Recording row) {
        check(media.query("C1",BASE+240000,BASE+255000).isEmpty(),"domain gap");
        check(archive.recordings().stream().noneMatch(r->r.name().equals("C1") &&
            r.start().toEpochMilli()<BASE+255000 && r.end().toEpochMilli()>BASE+240000),"ONVIF gap");
        var a=history(row,true,null);
        var gb=history(row,false,null);
        try {
            for(int frame:new int[]{0,1199,1200,2399}) check(a.frame(frame).equals(gb.frame(frame)),"different UTC marker");
            check(a.finish("mock") && gb.range.stream().allMatch(e->e.readers==1) &&
                gb.frame(1200).block().source().ref().equals("blue"),"peer lease");
        } finally { a.finish("cleanup");gb.finish("cleanup"); }
        check(gb.range.stream().allMatch(e->e.readers==0),"shared lease leak");
    }
}
