package io.github.lunasaw.devicesimulator.media;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static io.github.lunasaw.devicesimulator.media.MediaContracts.*;
import static io.github.lunasaw.devicesimulator.media.MediaFixture.*;

final class MediaArchiveContracts {
    static void query() {
        try(var m=device()) {
            var all=m.query("C1",ZERO-1,ZERO+5000);
            check(all.stream().map(DeviceMedia.Clip::id).toList().equals(List.of("A","B","C")),"cross-day index");
            var parts=new ArrayList<DeviceMedia.Clip>();
            for(int i=0;i<4;i++) parts.addAll(m.query("C1",ZERO+i*1000L,ZERO+i*1000L+1000));
            check(parts.equals(all) && m.query("C1",ZERO+2000,ZERO+3000).isEmpty(),"half-open pagination");
            check(m.query("C1",ZERO+1999,ZERO+3001).equals(all.subList(1,3)) && m.continuous("C1").size()==2,
                    "gap or clipping");
            check(m.query("C2",ZERO,ZERO+4000).size()==1,"another channel");
            reject(IllegalArgumentException.class,()->m.query("C1",ZERO,ZERO));
            var bad=new Properties();
            bad.setProperty("archive.C1.one",ZERO+",red,200,time");
            bad.setProperty("archive.C1.two",(ZERO+199)+",blue,200,time");
            reject(IllegalArgumentException.class,()->DeviceMedia.validateArchive(bad,Set.of("C1")));
        }
    }

    private static void capture(DeviceMedia media) {
        var io=io(media);
        io.time+=2_000_000_000L;
        long at=io.time;
        io.onWait=()->{
            if(io.time-at>=200_000_000L) media.record("C2",false);
        };
        media.record("C2",true);
        reject(IllegalStateException.class,()->media.record("C2",true));
        io.runNext();
        check(!media.recording("C2"),"still recording after stop");
    }

    private static List<DeviceMedia.Clip> owned(DeviceMedia media) {
        return media.query("C2",0,Long.MAX_VALUE).stream().filter(c->c.type().equals("manual")).toList();
    }

    static void record() {
        try(var media=device()) {
            var disk=io(media).disk;
            String target=media.manualJob("C2").target();
            disk.staged=()->check(owned(media).isEmpty() && media.manualJob("C2").sealing()
                    && media.snapshot().path("recordingTasks").get(0).path("writtenFrames").asInt()==2,
                    "staging visible before commit");
            capture(media);
            var rows=owned(media);
            check(rows.size()==1 && rows.get(0).id().equals(target)
                    && rows.get(0).endMillis()-rows.get(0).startMillis()==200,"final duration or identity");
            var data=disk.files.get(target);
            check(data!=null && data[2649]==0 && data[data.length-1]==1 && media.storage().path("usedBytes").asLong()==data.length,
                    "sealed packet range");
            disk.staged=()->check(owned(media).equals(rows),"uncommitted item visible");
            disk.fail=true;capture(media);
            check(media.manualJob("C2").failed() && disk.files.size()==1 && owned(media).equals(rows),"partial file exposed");
        }
    }

    static void overwrite() {
        var config=new Properties();
        config.setProperty("media.quotaBytes","6000");
        config.setProperty("media.overwrite","true");
        try(var m=device(config)) {
            capture(m);
            var old=owned(m).get(0);
            var reader=m.archive.retain("C2",old.startMillis(),old.endMillis());
            try {
                capture(m);
                check(m.storage().path("fault").asBoolean() && owned(m).equals(List.of(old))
                        && io(m).disk.files.containsKey(old.id()),"reader lost pinned recording");
            } finally { m.archive.release(reader); }
            capture(m);
            var latest=owned(m);
            check(!m.storage().path("fault").asBoolean() && latest.size()==1 && !latest.get(0).equals(old)
                    && !io(m).disk.files.containsKey(old.id()) && m.storage().path("usedBytes").asLong()<=6000,"rotation did not recover");
            check(m.query("C2",ZERO,ZERO+1000).get(0).id().equals("A"),"preconfigured source removed");
        }
        config.setProperty("media.overwrite","false");
        try(var m=device(config)) {
            capture(m);var first=owned(m);
            capture(m);
            check(owned(m).equals(first) && m.storage().path("fault").asBoolean(),"write without explicit overwrite");
        }
    }

    static void fixture() {
        String[] args={"unused","cameraA","clip1","red",Long.toString(ZERO),"3"};
        var plan=ArchiveFixture.plan(args);
        var a=plan.block(0);
        var b=plan.block(29);
        check(a.channel().equals("cameraA") && a.source().ref().equals("red") && a.start()==ZERO
                && b.start()+b.frame()*1000/b.fps()==ZERO+2900 && plan.target().getFileName().toString().equals("clip1.mkv"),
                "fixture origin or frame range");
        reject(IllegalArgumentException.class,()->plan.block(30));
        args[1]="cameraB";args[3]="blue";
        var peer=ArchiveFixture.plan(args).block(0);
        check(!peer.source().equals(a.source()) && !peer.channel().equals(a.channel()),"camera fixture collision");
        args[2]="../escape";
        reject(IllegalArgumentException.class,()->ArchiveFixture.plan(args));
    }

    static void controls() {
        try(var media=device();var session=history(media,"playback",8,0,1400,null)) {
            var rt=io(media);
            var output=rt.output(session.id());
            session.start();
            session.control("pause",0);
            var pauses=new AtomicInteger();
            rt.onWait=()->{
                if(pauses.get()>=2) return;
                check(output.packets.isEmpty() && last(media).snapshot().path("status").asText().equals("paused"),
                        "paused cursor advanced");
                if(pauses.incrementAndGet()==2) {
                    session.control("seek",1);
                    session.control("speed",2);
                    reject(IllegalArgumentException.class,()->session.control("seek",1.4));
                    reject(IllegalArgumentException.class,()->session.control("speed",9));
                    check(last(media).snapshot().path("speed").asDouble()==2,"bad speed committed");
                }
            };
            rt.runNext();
            var state=last(media).snapshot();
            check(pauses.get()==2 && output.packets.size()==12 && state.path("contentMs").asLong()==ZERO+1300,
                    "seek target or stop time");
            check(stream(media,session.id()).frame(10).block().source().ref().equals("blue"),"wrong fragment after seek");
            check(output.times.get(9)-output.times.get(0)==150_000_000L,"2x playback cadence");
            reject(IllegalStateException.class,()->session.control("resume",0));
        }
    }

    static void download() throws Exception {
        try(var m=device()) {
            var completions=new AtomicInteger();
            var done=history(m,"download",21,700,1100,completions::incrementAndGet);
            var output=io(m).output(done.id());
            done.start();io(m).runNext();done.close();
            check(completions.get()==1 && output.packets.size()==12 && output.times.get(9)-output.times.get(0)==300_000_000L,
                    "delivery count, cadence or completion");
            for(int i=0;i<4;i++) {
                var packets=output.packets.subList(i*3,i*3+3);
                var bytes=MediaWireContracts.reconstruct(packets,21);
                check(Arrays.equals(bytes,access(false,(7+i)%10)),"download crossed unexpected frame");
            }
            var stopped=history(m,"download",22,0,1000,completions::incrementAndGet);
            var early=io(m).output(stopped.id());
            early.sent=x->{ if(x.packets.size()==3) stopped.close(); };
            stopped.start();io(m).runNext();
            check(completions.get()==1 && early.packets.size()==3 && !stopped.active(),"manual close reported EOF");
            reject(IllegalArgumentException.class,()->history(m,"download",23,1900,3100,completions::incrementAndGet));
            check(completions.get()==1 && m.snapshot().path("activeSessions").asInt()==0,"rejected gap leaked");
        }
    }
}
