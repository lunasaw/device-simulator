package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

import static io.github.lunasaw.devicesimulator.media.DeviceMedia.Clip;
import static io.github.lunasaw.devicesimulator.media.Video.*;

/** Sealed segments only. A reader retains the exact immutable entries it queried. */
final class Archive implements AutoCloseable {
    static final class Entry {
        final String channel;
        final Clip clip;
        final Source source;
        final boolean owned;
        int readers;
        Entry(String channel,Clip clip,Source source,boolean owned) {
            this.channel=channel;this.clip=clip;this.source=source;this.owned=owned;
        }
    }

    private final DeviceMedia owner;
    private final Storage storage;
    private final boolean overwrite;
    private final long quota;
    private long used,unverified;
    private final List<Entry> index=new ArrayList<>();
    private final Map<String,Recorder> writers=new HashMap<>();
    private final Map<String,String> manualTargets=new HashMap<>();
    private final Map<String,Plan> plans=new HashMap<>();
    private final Map<String,String> errors=new HashMap<>();
    private boolean closed;
    private static final int SEGMENT_FRAMES=100;

    private static long quota(Properties config) {
        long bytes=Long.parseLong(config.getProperty("media.quotaBytes","268435456"));
        if(bytes<0) throw new IllegalArgumentException("invalid recording quota");
        return bytes;
    }

    static List<Entry> configured(Properties config) {
        var result=new ArrayList<Entry>();
        quota(config);
        DeviceMedia.flag(config,"media.overwrite");
        for(String key:config.stringPropertyNames()) {
            if(!key.startsWith("archive.")) continue;
            int split=key.lastIndexOf('.');
            if(split<9 || split==key.length()-1) throw new IllegalArgumentException("invalid clip key");
            String channel=key.substring(8,split), id=key.substring(split+1);
            String[] data=config.getProperty(key).split(",",-1);
            if(data.length!=4 || !id.matches("[a-zA-Z0-9_-]{1,64}") ||
                    !Set.of("manual","time","alarm").contains(data[3]))
                throw new IllegalArgumentException("invalid recording definition");
            long from=Long.parseLong(data[0]), duration=Long.parseLong(data[2]);
            Source source=Source.resolve(config,data[1]);
            if(from<0 || duration<FRAME_MS || duration>86400000 || from>253402128000000L ||
                    source.remote()!=null || source.file()!=null && source.duration()<duration)
                throw new IllegalArgumentException("invalid archive source or duration");
            var entry=new Entry(channel,new Clip(id,from,from+duration,data[3]),source,false);
            validate(result,entry);
            result.add(entry);
        }
        result.sort(Comparator.comparingLong(e->e.clip.startMillis()));
        return result;
    }

    Archive(DeviceMedia owner, Path dir,Properties config) {
        this.owner=owner;
        Path root=dir.resolve("recordings");
        storage=owner.io.storage(root);
        quota=quota(config);
        overwrite=DeviceMedia.flag(config,"media.overwrite");
        index.addAll(configured(config));
        if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS)) return;
        if(Files.isSymbolicLink(dir) || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("bad recording directory");
        try(var paths=Files.list(root)) {
            for(Path path:paths.toList()) {
                var name=path.getFileName().toString();
                if(!name.matches("ds~[A-Za-z0-9_.-]+~[0-9]+~[a-f0-9-]{36}~(manual|time)~(264|265)\\.mkv"))
                    continue;
                if(!claimed(path)) { unverified++; continue; }
                String[] fields=name.split("~");
                Source src=Source.local(fields[3],path,fields[5].startsWith("265"));
                long from=Long.parseLong(fields[2]);
                insert(new Entry(fields[1],new Clip(fields[3],from,from+src.duration(),fields[4]),src,true));
            }
        } catch(IOException failure) { throw new IllegalStateException("recording scan failed"); }
    }

    private static Path receipt(Path file) { return file.resolveSibling(file.getFileName()+".owner"); }

    private static String signature(Path file,Path content) throws IOException {
        return file.getFileName()+" "+Files.size(content)+" "+Files.getLastModifiedTime(content).toMillis();
    }

    // Unrecognized files never participate in rotation, even with a matching filename.
    private static boolean claimed(Path file) throws IOException {
        var marker=receipt(file);
        return Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) &&
                Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS) && Files.size(marker)<512 &&
                Files.readString(marker).equals(signature(file,file));
    }

    private void insert(Entry entry) {
        validate(index,entry);
        index.add(entry);
        index.sort(Comparator.comparingLong(e->e.clip.startMillis()));
        if(entry.owned) used+=entry.source.bytes();
    }
    private static void validate(List<Entry> index,Entry entry) {
        for(Entry item:index) {
            if(entry.channel.equals(item.channel) && (entry.clip.id().equals(item.clip.id()) ||
                    item.clip.startMillis()<entry.clip.endMillis() && item.clip.endMillis()>entry.clip.startMillis()))
                throw new IllegalArgumentException("overlapping or duplicate recording");
        }
    }

    private List<Entry> select(String channel,long from,long to) {
        if(from<0 || to<=from) throw new IllegalArgumentException("invalid recording window");
        return index.stream().filter(e->e.channel.equals(channel) && e.clip.startMillis()<to &&
                e.clip.endMillis()>from).toList();
    }

    synchronized List<Clip> query(String channel,long from,long to) {
        var matches=select(channel,from,to);
        matches.forEach(e->e.source.verify());
        return matches.stream().map(e->e.clip).toList();
    }

    /** ONVIF coverage must not bridge gaps or claim one encoding for two different codecs. */
    synchronized List<DeviceMedia.Coverage> continuous(String channel) {
        var result=new ArrayList<List<Entry>>();
        Entry previous=null;
        for (var row:index) {
            if(!channel.equals(row.channel)) continue;
            row.source.verify();
            if(previous==null || previous.clip.endMillis()!=row.clip.startMillis()
                    || previous.source.hevc()!=row.source.hevc() || previous.owned!=row.owned
                    || !previous.clip.type().equals(row.clip.type())) result.add(new ArrayList<>());
            result.get(result.size()-1).add(row);
            previous=row;
        }
        return result.stream().map(group->{
            var first=group.get(0);
            String key=first.clip.id();
            if(!first.owned) {
                // A configured name may be reused on restart. Bind it to the actual sources
                // and boundaries. A writer already owns a unique reserved recording ID.
                var versions=new StringBuilder();
                group.forEach(row->versions.append(row.clip).append(row.source).append('\n'));
                key=UUID.nameUUIDFromBytes(versions.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            }
            return new DeviceMedia.Coverage(key,group.stream().map(e->e.clip).toList());
        }).toList();
    }

    synchronized DeviceMedia.ManualJob manual(String channel) {
        String id=manualTargets.computeIfAbsent(channel,key->UUID.randomUUID().toString());
        Recorder writer=writers.get(channel);
        boolean running=writer!=null && "manual".equals(writer.type);
        return new DeviceMedia.ManualJob(id,running && !writer.stop,running && writer.frames>0,
                running && writer.stop,errors.containsKey(channel));
    }

    /** A SOAP caller may only operate the current manual task, never a scheduled writer.
     * Wait for real encoded frames on start, and for atomic publication on stop. */
    synchronized void mode(String channel,Source source,String expected,boolean enable) {
        if(closed || !manual(channel).target().equals(expected)) throw new IllegalArgumentException("stale job");
        Recorder writer=writers.get(channel);
        if(writer!=null && !"manual".equals(writer.type)) throw new IllegalArgumentException("scheduled recording");
        if(enable && writer==null) {
            start(channel,source,"manual");
            writer=writers.get(channel);
        } else if(!enable && writer==null) return;
        else if(!enable) cancel(channel);
        long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(7);
        while(writers.get(channel)==writer && (!enable || writer.frames==0) && !closed) {
            long left=limit-System.nanoTime();
            if(left<=0) {
                if(enable) cancel(channel);
                throw new IllegalStateException("recording transition timeout");
            }
            try { TimeUnit.NANOSECONDS.timedWait(this,left); }
            catch(InterruptedException interrupted) {
                if(enable && writers.get(channel)==writer) cancel(channel);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("recording transition interrupted");
            }
        }
        if(closed || errors.containsKey(channel) || (enable ? writers.get(channel)!=writer || writer.stop
                : writers.containsKey(channel) || writer.frames==0))
            throw new IllegalStateException("recording transition failed");
    }

    synchronized List<Entry> retain(String channel,long from,long to) {
        var rows=select(channel,from,to);
        long at=from;
        for (var entry:rows) {
            if(entry.clip.startMillis()>at || rows.get(0).source.hevc()!=entry.source.hevc())
                throw new IllegalArgumentException("recording gap or format change");
            entry.source.verify();
            at=entry.clip.endMillis();
        }
        if(at<to) throw new IllegalArgumentException("recording window unavailable");
        rows.forEach(e->e.readers++);
        return rows;
    }

    synchronized void release(List<Entry> entries) { entries.forEach(e->e.readers--); }

    synchronized ObjectNode storage() {
        return JsonNodeFactory.instance.objectNode().put("capacityBytes",quota)
                .put("usedBytes",used).put("fault",!errors.isEmpty()).put("overwrite",overwrite)
                .put("unverifiedFiles",unverified);
    }
    synchronized void describe(ObjectNode node) {
        var clips=node.putArray("recordings");
        for(var e:index) if(owner.hasChannel(e.channel)) clips.addObject().put("channelId",e.channel).put("id",e.clip.id())
                .put("startMillis",e.clip.startMillis()).put("endMillis",e.clip.endMillis())
                .put("type",e.clip.type()).put("readers",e.readers).put("owned",e.owned);
        var tasks=node.putArray("recordingTasks");
        writers.forEach((channel,writer)->tasks.addObject().put("channelId",channel)
                .put("type",writer.type).put("status",writer.stop?"sealing":"recording")
                .put("writtenFrames",writer.frames));
        plans.forEach((channel,plan)->tasks.addObject().put("channelId",channel).put("status","scheduled")
                .put("startMillis",plan.from).put("endMillis",plan.to));
        errors.forEach((channel,reason)->tasks.addObject().put("channelId",channel)
                .put("status","error").put("reason",reason));
        node.set("storage",storage());
    }

    private static final class Plan {
        long from,to;
        ScheduledFuture<?> launch,stop;
        void cancel() {
            if(launch!=null) launch.cancel(false);
            if(stop!=null) stop.cancel(false);
        }
    }

    synchronized void schedule(String channel,long from,long to,ScheduledThreadPoolExecutor clock) {
        boolean cancel=from==0 && to==0;
        if(!cancel && (from<0 || from>=to || to<=System.currentTimeMillis() || closed || quota==0))
            throw new IllegalArgumentException("invalid recording schedule");
        if(!cancel && writers.containsKey(channel)) throw new IllegalStateException("recording in progress");
        var prior=plans.remove(channel);
        if(prior!=null) prior.cancel();
        if(cancel) {
            if(writers.containsKey(channel) && writers.get(channel).type.equals("time")) cancel(channel);
            return;
        }
        Plan plan=new Plan();
        plan.from=from;plan.to=to;
        plans.put(channel,plan);
        plan.launch=clock.schedule(()->{
            synchronized(Archive.this) {
                if(closed || plans.get(channel)!=plan) return;
                try {
                    start(channel,owner.source(channel,"main"),"time");
                    var current=writers.get(channel);
                    plan.stop=clock.schedule(()->{
                        synchronized(Archive.this) {
                            if(plans.remove(channel,plan) && writers.get(channel)==current) cancel(channel);
                        }
                    },to-System.currentTimeMillis(),TimeUnit.MILLISECONDS);
                } catch (RuntimeException unavailable) {
                    errors.put(channel,"schedule rejected");
                    plans.remove(channel,plan);
                }
            }
        },from-System.currentTimeMillis(),TimeUnit.MILLISECONDS);
    }

    synchronized boolean recording(String channel) {
        Recorder writer=writers.get(channel);
        return writer!=null && !writer.stop;
    }
    synchronized void start(String channel,Source source,String type) {
        if(closed || quota==0 || !owner.available(channel) || writers.size()>=4 || writers.containsKey(channel))
            throw new IllegalStateException("recording unavailable");
        if(!select(channel,System.currentTimeMillis(),System.currentTimeMillis()+1000).isEmpty())
            throw new IllegalStateException("recording overlaps archive");
        storage.prepare();
        errors.remove(channel);
        if("manual".equals(type)) {
            String id=manual(channel).target();
            if(index.stream().anyMatch(row->row.channel.equals(channel) && row.clip.id().equals(id)))
                manualTargets.put(channel,UUID.randomUUID().toString());
        }
        Recorder writer=new Recorder(channel,type,source);
        writers.put(channel,writer);
        owner.io.start(writer.thread);
    }

    synchronized void cancel(String channel) {
        var writer=writers.get(channel);
        if(writer!=null) {
            writer.stop=true;
            LockSupport.unpark(writer.thread);
        }
    }

    private final class Recorder implements Runnable {
        final String channel,type;
        final Source source;
        final Thread thread=Video.daemon("media-record",this);
        volatile boolean stop;
        volatile long frames;
        Recorder(String channel,String type,Source source) {
            this.channel=channel;this.type=type;this.source=source;
        }

        @Override public void run() {
            long utc=owner.wallMillis(owner.io.now());
            long anchor=owner.io.now();
            try(var live=owner.io.live(source,FPS)) {
                while(!stop) {
                    long start=utc+frames*FRAME_MS;
                    var buffer=new ByteArrayOutputStream();
                    for(int count=0;count<SEGMENT_FRAMES && !stop;) {
                        Block block=new Block(source,channel,"main",owner.pose(channel),utc,frames,false,live);
                        List<byte[]> frameset;
                        try(var input=owner.io.read(block)) { frameset=input.get(); }
                        for(byte[] access:frameset) {
                            long wait=anchor+frames*FRAME_MS*1_000_000-owner.io.now();
                            if(wait>0) owner.io.waitNanos(wait);
                            if(stop) break;
                            buffer.writeBytes(access);
                            if(buffer.size()>Math.min(quota,32L<<20)) throw new IOException("recording cap");
                            count++;
                            frames++;
                            if(frames==1) synchronized(Archive.this) { Archive.this.notifyAll(); }
                        }
                    }
                    if(buffer.size()>0) {
                        String id="manual".equals(type) && start==utc ? manual(channel).target() : UUID.randomUUID().toString();
                        seal(id,channel,type,source.hevc(),start,buffer.toByteArray());
                    }
                }
            } catch(Exception e) {
                synchronized(Archive.this) { errors.put(channel,"recording or seal failed"); }
            } finally {
                synchronized(Archive.this) { writers.remove(channel,this); Archive.this.notifyAll(); }
            }
        }
    }

    static Source mux(Path tmp,String id,boolean hevc,Pipe input,int timeout) {
        // setts evaluates timestamps in packet time-base units, which need not be milliseconds.
        String frame="1/("+FPS+"*TB)";
        Video.run(List.of("ffmpeg","-hide_banner","-nostdin","-v","error","-y","-r",Integer.toString(FPS),
                "-f",hevc?"hevc":"h264","-i","pipe:0","-map","0:v:0","-c:v","copy",
                "-bsf:v","setts=ts=N*"+frame+":duration="+frame,"-f","matroska",tmp.toString()),input,timeout);
        Source check=Source.local(id,tmp,hevc);
        Video.run(List.of("ffmpeg","-nostdin","-v","error","-xerror","-threads","1",
                "-i",tmp.toString(),"-map","0:v:0","-f","null","-"),null,timeout);
        return check;
    }

    interface Storage {
        void prepare();
        void stage(String id,String channel,String type,boolean hevc,long from,byte[] data,Commit commit) throws IOException;
        void remove(Source source) throws IOException;
    }
    interface Commit { void accept(Source source,Publish publish) throws IOException; }
    interface Publish { void run() throws IOException; }

    /** The index is committed only after the staging backend has published a complete segment. */
    record LocalStorage(Path root) implements Storage {
        public void prepare() {
            try {
                if(Files.isSymbolicLink(root.getParent())) throw new IOException();
                Files.createDirectories(root);
                if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(root))
                    throw new IOException();
            } catch(IOException e) { throw new IllegalStateException("recording directory not writable"); }
        }
        public void remove(Source source) throws IOException {
            if(!claimed(source.file())) throw new IOException("unverified recording");
            Files.delete(source.file());
            Files.deleteIfExists(receipt(source.file()));
        }
        public void stage(String id,String channel,String type,boolean hevc,long from,byte[] data,Commit commit) throws IOException {
            var tmp=Files.createTempFile(root,".writing-",".part");
            try {
                Source check=mux(tmp,id,hevc,out->out.write(data),8);
                var dest=check.file().resolveSibling("ds~"+channel+"~"+from+"~"+id+"~"+type+"~"+(hevc?265:264)+".mkv");
                var src=new Source(id,dest,check.bytes(),check.modified(),check.duration(),null,hevc);
                commit.accept(src,()->{
                    Files.writeString(receipt(dest),signature(dest,tmp),StandardOpenOption.CREATE_NEW);
                    try {
                        Files.move(tmp,dest,StandardCopyOption.ATOMIC_MOVE);
                    } catch(IOException failure) {
                        Files.deleteIfExists(receipt(dest));
                        throw failure;
                    }
                });
            } finally { Files.deleteIfExists(tmp); }
        }
    }

    private void seal(String id,String channel,String type,boolean hevc,long from,byte[] data) throws IOException {
        storage.stage(id,channel,type,hevc,from,data,(src,publish)->{
            var entry=new Entry(channel,new Clip(id,from,from+src.duration(),type),src,true);
            synchronized(this) {
                if(closed) throw new IOException("archive closed");
                validate(index,entry);
                if(used+src.bytes()>quota) {
                    var free=index.stream().filter(e->e.owned && e.readers==0).toList();
                    if(!overwrite || used+src.bytes()-free.stream().mapToLong(e->e.source.bytes()).sum()>quota)
                        throw new IOException("quota");
                    for(var old:free) {
                        if(used+src.bytes()<=quota) break;
                        old.source.verify();
                        storage.remove(old.source);
                        index.remove(old);
                        used-=old.source.bytes();
                    }
                }
                publish.run();
                insert(entry);
            }
        });
    }

    @Override public void close() {
        List<Recorder> pending;
        synchronized(this) {
            plans.values().forEach(Plan::cancel);
            plans.clear();
            pending=List.copyOf(writers.values());
            writers.keySet().forEach(this::cancel);
        }
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        for(var writer:pending) {
            try { writer.thread.join(Math.max(1,(deadline-System.nanoTime())/1_000_000)); }
            catch(InterruptedException stop) { Thread.currentThread().interrupt(); }
            if(writer.thread.isAlive()) writer.thread.interrupt();
        }
        synchronized(this) { closed=true; }
        for(var writer:pending) {
            if(!writer.thread.isAlive()) continue;
            try { writer.thread.join(1000); }
            catch(InterruptedException stop) { Thread.currentThread().interrupt(); }
            if(writer.thread.isAlive()) throw new IllegalStateException("recorder still stopping");
        }
    }
}
