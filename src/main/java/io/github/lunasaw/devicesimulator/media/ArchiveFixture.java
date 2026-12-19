package io.github.lunasaw.devicesimulator.media;

import java.nio.file.*;
import java.util.*;

/** Offline fixture preparation. Takes no platform address or instance credentials. */
public final class ArchiveFixture {
    private ArchiveFixture() {}

    record Plan(Path target,String channel,String clip,Video.Source source,long start,int seconds) {
        Video.Block block(int frame) {
            if(frame<0 || frame>=seconds*Video.FPS) throw new IllegalArgumentException("frame outside fixture");
            return new Video.Block(source,channel,"main",Video.Pose.HOME,start,frame);
        }
    }

    static Plan plan(String[] args) {
        if(args.length!=6) throw new IllegalArgumentException(
                "output-directory channel clip red|green|blue start-utc-ms seconds");
        Path dir=Path.of(args[0]).toAbsolutePath();
        String channel=args[1], clip=args[2], colour=args[3];
        long start=Long.parseLong(args[4]);
        int seconds=Integer.parseInt(args[5]);
        if(!channel.matches("[a-zA-Z0-9_-]{1,48}") || !clip.matches("[a-zA-Z0-9_-]{1,36}") ||
                !Set.of("red","green","blue").contains(colour) || start<0 || start>253402128000000L ||
                seconds<1 || seconds>600) throw new IllegalArgumentException("invalid fixture parameters");
        return new Plan(dir.resolve(clip+".mkv"),channel,clip,Video.Source.resolve(new Properties(),colour),start,seconds);
    }

    public static void main(String[] args) throws Exception {
        var plan=plan(args);
        Path target=plan.target(), dir=target.getParent();
        String channel=plan.channel(),clip=plan.clip();
        long start=plan.start();
        int seconds=plan.seconds();
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(clip);
        String ref="fixture_"+clip;
        int frames=seconds*Video.FPS;
        Path tmp=Files.createTempFile(dir,".fixture-",".part");
        try {
            var checked=Archive.mux(tmp,ref,false,out->{
                for(int n=0;n<frames;) {
                    var block=plan.block(n);
                    for(var frame:block.encode()) {
                        out.write(frame);
                        if(++n==frames) break;
                    }
                }
            },Math.max(30,seconds*3));
            if(checked.duration()!=seconds*1000L) throw new IllegalStateException("fixture duration mismatch");
            var properties=new Properties();
            properties.setProperty("source."+ref,target.toString());
            properties.setProperty("source."+ref+".sha256",Video.digest(tmp));
            properties.setProperty("archive."+channel+"."+clip,start+","+ref+","+(seconds*1000L)+",time");
            Files.createLink(target,tmp);
            properties.store(System.out,"Device Simulator archive");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
