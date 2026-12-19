package io.github.lunasaw.devicesimulator.media;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Immutable source references and bounded, shared, independently decodable access units. */
final class Video {
    static final int FPS = 10, FRAME_MS = 1000 / FPS;
    private static final int MAX_OUTPUT = 8 << 20;
    static final Semaphore PROCESSES = new Semaphore(4);
    private static final String FORMATS = "mov,mp4,m4a,3gp,3g2,mj2,matroska,avi,mpeg,mpegts,webm";
    private static final Set<String> SYNTH = Set.of("synthetic", "red", "green", "blue", "hevc");
    private static final ObjectMapper JSON = new ObjectMapper();

    record Picture(int main, int sub, int brightness, int contrast, int saturation) {
        Picture {
            if (main<64 || main>2048 || sub<64 || sub>2048 || brightness<0 || brightness>100 ||
                    contrast<0 || contrast>100 || saturation<0 || saturation>100) throw new IllegalArgumentException();
        }
        static final Picture DEFAULT = new Picture(768,768,50,50,50);
    }

    record Pose(double pan, double tilt, double zoom, Picture picture) {
        Pose(double pan, double tilt, double zoom) { this(pan,tilt,zoom,Picture.DEFAULT); }
        static final Pose HOME = new Pose(0,0,0);
        Pose {
            if (!(Math.abs(pan)<=1 && Math.abs(tilt)<=1 && zoom>=0 && zoom<=1))
                throw new IllegalArgumentException("invalid PTZ coordinates");
        }
    }

    private record Stamp(Path file,long size,long modified) {}
    private static final Map<Stamp,Long> DURATIONS=Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Stamp,Long> entry) { return size()>128; }
    });

    record Source(String ref, Path file, long bytes, long modified, long duration, URI remote, boolean hevc) {
        static Source resolve(Properties config, String ref) {
            if (ref == null || !ref.matches("[a-zA-Z0-9_-]{1,64}"))
                throw new IllegalArgumentException("invalid media reference");
            String codec = config.getProperty("source."+ref+".codec", ref.equals("hevc") ? "h265" : "h264");
            if (!Set.of("h264","h265").contains(codec)) throw new IllegalArgumentException("unsupported codec");
            boolean hevc = codec.equals("h265");
            if (SYNTH.contains(ref)) return new Source(ref,null,0,0,0,null,hevc);
            String path = config.getProperty("source."+ref);
            if (path == null) throw new IllegalArgumentException("unknown media reference");
            if (path.startsWith("rtsp://")) {
                URI uri;
                try { uri = URI.create(path); }
                catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("invalid RTSP source"); }
                boolean allowPrivate=DeviceMedia.flag(config,"source."+ref+".allowPrivate");
                String host=uri.getHost();
                if (host==null || !host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") ||
                        uri.getPort()<1024 || uri.getPort()>65535 || uri.getUserInfo()!=null ||
                        uri.getQuery()!=null || uri.getFragment()!=null || !uri.equals(uri.normalize()) ||
                        !uri.getRawPath().matches("/[a-zA-Z0-9._/-]{1,256}"))
                    throw new IllegalArgumentException("invalid RTSP source");
                try {
                    var ip=java.net.InetAddress.getByName(host);
                    if (!ip.getHostAddress().equals(host) || !("127.0.0.1".equals(host) ||
                            allowPrivate && ip.isSiteLocalAddress()))
                        throw new IllegalArgumentException("unapproved RTSP network");
                } catch (IOException error) { throw new IllegalArgumentException("invalid RTSP address"); }
                return new Source(ref,null,0,0,0,uri,hevc);
            }
            var file=local(ref,Path.of(path),hevc);
            String digest=config.getProperty("source."+ref+".sha256");
            if(digest!=null && !digest.equals(digest(file.file())))
                throw new IllegalArgumentException("media digest mismatch");
            return file;
        }

        static Source local(String ref, Path path, boolean hevc) {
            try {
                if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalArgumentException("media must be an absolute regular file");
                Path file = path.toRealPath();
                var stamp=new Stamp(file,Files.size(file),Files.getLastModifiedTime(file).toMillis());
                Long cached=DURATIONS.get(stamp);
                if(cached!=null) return new Source(ref,file,stamp.size,stamp.modified,cached,null,hevc);
                byte[] probe = run(List.of("ffprobe","-v","error","-protocol_whitelist","file",
                        "-format_whitelist",FORMATS,"-select_streams","v:0",
                        "-show_entries","stream=width,height,codec_name,duration:format=duration",
                        "-of","json",file.toString()),null,8);
                var metadata = JSON.readTree(probe);
                var stream = metadata.path("streams").path(0);
                int width = stream.path("width").asInt(), height = stream.path("height").asInt();
                long duration = Math.round(1000 * stream.path("duration")
                        .asDouble(metadata.path("format").path("duration").asDouble()));
                if (width<=0 || height<=0 || width>4096 || height>4096 || duration<FRAME_MS ||
                        duration>86_400_000 || stream.path("codec_name").asText().isBlank())
                    throw new IllegalArgumentException("missing or invalid video track");
                var source=new Source(ref,file,stamp.size,stamp.modified,duration,null,hevc);
                source.verify();
                DURATIONS.put(stamp,duration);
                return source;
            } catch (IOException e) {
                throw new IllegalArgumentException("media file unavailable");
            }
        }

        void verify() {
            if (file==null) return;
            try {
                if (Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) && file.equals(file.toRealPath()) &&
                        bytes==Files.size(file) && modified==Files.getLastModifiedTime(file).toMillis()) return;
            } catch (IOException ignored) { }
            throw new IllegalStateException("media changed or lost");
        }
    }

    interface Runner { byte[] run(List<String> args,Pipe input,int timeout); }

    /** Start is UTC for synthetic archive overlays. Local files seek relative to the clip. */
    record Block(Source source, String channel, String role, Pose pose, long start, long frame, boolean preview, LiveInput live) {
        Block(Source source,String channel,String role,Pose pose,long start,long frame) {
            this(source,channel,role,pose,start,frame,false,null);
        }
        int fps() { return preview && role.equals("main") ? 15 : FPS; }
        int window() { return 2*fps(); }
        int width() { return role.equals("main") ? 640 : 320; }
        int height() { return role.equals("main") ? 360 : 180; }
        String codec() { return source.hevc?"hevc":"h264"; }
        List<byte[]> encode() {
            source.verify();
            return encode(Video::run);
        }
        List<byte[]> encode(Runner runner) {
            var args = new ArrayList<>(List.of("ffmpeg","-hide_banner","-nostdin","-v","error",
                    "-filter_threads","1","-threads","1"));
            Pipe input;
            if (source.file!=null) {
                long offset = (frame*1000/fps()) % source.duration;
                args.addAll(List.of("-protocol_whitelist","file","-format_whitelist",FORMATS,
                        "-stream_loop","-1","-ss",Double.toString(offset/1000.0),"-i",source.file.toString()));
                input = null;
            } else if (live!=null) {
                args.addAll(List.of("-f","rawvideo","-pix_fmt","yuv420p","-s","640x360",
                        "-r",Integer.toString(fps()),"-i","pipe:0"));
                input = out -> live.write(out,window());
            } else if (source.remote!=null) {
                args.addAll(List.of("-protocol_whitelist","pipe","-analyzeduration","250000",
                        "-probesize","65536","-f",codec(),"-i","pipe:0"));
                input = out -> RtspPull.read(source.remote,source.hevc,out,false);
            } else {
                args.addAll(List.of("-f","rawvideo","-pix_fmt","bgr24","-s",width()+"x"+height(),
                        "-r",Integer.toString(fps()),"-i","pipe:0"));
                input = this::paint;
            }
            // Zoom 0 retains a small overscan margin for pan/tilt.
            double fraction = 0.9 - pose.zoom*0.6;
            String crop = "crop=iw*"+fraction+":ih*"+fraction+":(iw-ow)*"+((pose.pan+1)/2)+
                    ":(ih-oh)*"+((1-pose.tilt)/2);
            String filter = crop+",scale="+width()+":"+height()+",setsar=1,fps="+fps();
            Picture pic=pose.picture();
            if (pic.brightness()!=50 || pic.contrast()!=50 || pic.saturation()!=50)
                filter+=",eq=brightness="+((pic.brightness()-50)/100.0)+":contrast="+(pic.contrast()/50.0)
                    +":saturation="+(pic.saturation()/50.0);
            String rate=(role.equals("main")?pic.main():pic.sub())+"k";
            args.addAll(List.of("-map","0:v:0","-an","-vf",filter,
                    "-frames:v",Integer.toString(window()),"-pix_fmt","yuv420p","-threads","1",
                    "-c:v",source.hevc ? "libx265":"libx264","-preset",preview?"veryfast":"ultrafast","-tune","zerolatency",
                    "-maxrate",rate,"-bufsize",rate,
                    "-bf","0","-g",preview?Integer.toString(fps()):"1",source.hevc ? "-x265-params" : "-x264-params",
                    "aud=1:repeat-headers=1:scenecut=0"+(source.hevc?":pools=none:frame-threads=1:log-level=error":"")));
            if(preview && !source.hevc) args.addAll(List.of("-profile:v","main"));
            args.addAll(List.of("-f",codec(),"pipe:1"));
            return split(runner.run(args,input,12),source.hevc,window());
        }

        private void paint(OutputStream out) throws IOException {
            int w=width(), h=height();
            var pixels=new BufferedImage(w,h,BufferedImage.TYPE_3BYTE_BGR);
            var g=pixels.createGraphics();
            try {
                g.setFont(new Font(Font.MONOSPACED,Font.BOLD,w/31));
                for (int i=0;i<window();i++) {
                    long number=frame+i;
                    Color background=switch (source.ref) {
                        case "red" -> Color.RED;
                        case "blue" -> Color.BLUE;
                        case "green" -> Color.GREEN;
                        default -> Color.getHSBColor((channel.hashCode()&255)/256f,.7f,.58f);
                    };
                    g.setColor(background);
                    g.fillRect(0,0,w,h);
                    for(int j=0;j<8;j++){
                        g.setColor(Color.getHSBColor(j/8f,.78f,.85f));
                        g.fillRect(j*w/8,h/8,w/8,h/6);
                    }
                    g.setColor(Color.BLACK);
                    g.fillRect(w/10,h/3,4*w/5,h/3);
                    g.setColor(Color.WHITE);
                    g.drawString(channel.substring(0,Math.min(10,channel.length()))+" "+role+" #"+number,w/8,h*9/20);
                    g.drawString(Instant.ofEpochMilli(start+number*1000/fps()).toString(),w/8,h*3/5);
                    g.fillOval((int)(number*7%(w-30)),h*7/10,w/14,w/14);
                    if (number%fps()==0) g.fillRect(w/2,3*h/4,w/10,h/10);
                    out.write(((DataBufferByte)pixels.getRaster().getDataBuffer()).getData());
                }
            } finally { g.dispose(); }
        }
    }

    private static final Map<Block,Job> CACHE =
            new LinkedHashMap<>(32,.75f,true);
    private static final int MAX_BLOCKS = 64;
    private static final long MAX_BYTES = 48L << 20;
    private static long retainedBytes;
    private static final ThreadPoolExecutor ENCODERS = new ThreadPoolExecutor(3,3,10,
            TimeUnit.SECONDS,new ArrayBlockingQueue<>(24), task -> daemon("media-encoder",task));
    static { ENCODERS.allowCoreThreadTimeOut(true); }

    static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task,name);
        thread.setDaemon(true);
        return thread;
    }

    /** Map ownership and subscriber counts change together. A late encoder may only complete its own job. */
    private static final class Job {
        final CompletableFuture<List<byte[]>> frames=new CompletableFuture<>();
        final FutureTask<Void> task;
        int subscribers;
        long bytes;
        Job(Block block,Function<Block,List<byte[]>> encode) {
            task=new FutureTask<>(()->{
                try {
                    var encoded=encode.apply(block);
                    synchronized(CACHE) {
                        if(CACHE.get(block)!=this) return null;
                        bytes=size(encoded);
                        retainedBytes+=bytes;
                        frames.complete(encoded);
                        trim();
                    }
                } catch(Throwable error) {
                    synchronized(CACHE) {
                        CACHE.remove(block,this);
                        frames.completeExceptionally(error);
                    }
                    if(error instanceof Error fatal) throw fatal;
                }
                return null;
            });
        }
    }

    static final class Read implements AutoCloseable {
        final Block block;
        final Job job;
        boolean closed;
        private final boolean retain;
        Read(Block block) { this(block,ENCODERS,Block::encode,block.live()==null); }
        Read(Block block,Executor executor,Function<Block,List<byte[]>> encode,boolean retain) {
            this.block=block;
            this.retain=retain;
            synchronized(CACHE) {
                Job existing=CACHE.get(block);
                job=existing!=null?existing:new Job(block,encode);
                job.subscribers++;
                if(existing==null) {
                    CACHE.put(block,job);
                    try { executor.execute(job.task); }
                    catch(RuntimeException rejected) {
                        CACHE.remove(block,job);
                        job.task.cancel(false);
                        throw rejected;
                    }
                }
            }
        }
        List<byte[]> get() throws InterruptedException, ExecutionException, TimeoutException {
            return get(15000);
        }
        List<byte[]> get(int timeoutMs) throws InterruptedException, ExecutionException, TimeoutException {
            return job.frames.get(timeoutMs,TimeUnit.MILLISECONDS);
        }
        @Override public void close() {
            synchronized(CACHE) {
                if(closed) return;
                closed=true;
                if(--job.subscribers==0 && !retain && job.frames.isDone()) {
                    if(CACHE.remove(block,job)) retainedBytes-=job.bytes;
                } else if(job.subscribers==0 && !job.frames.isDone()) {
                    CACHE.remove(block,job);
                    ENCODERS.remove(job.task);
                    job.task.cancel(true);
                    job.frames.cancel(false);
                }
            }
        }
    }

    private static void trim() {
        var it=CACHE.entrySet().iterator();
        while ((CACHE.size()>MAX_BLOCKS || retainedBytes>MAX_BYTES) && it.hasNext()) {
            var job=it.next().getValue();
            if (!job.frames.isDone()) continue;
            retainedBytes-=job.bytes;
            it.remove();
        }
    }
    private static long size(List<byte[]> frames) { return frames.stream().mapToLong(a -> a.length).sum(); }

    /** Annex B units, including a possible three-byte start code. */
    static List<byte[]> units(byte[] bytes) {
        var units=new ArrayList<byte[]>();
        int first=-1;
        for (int i=2;i<bytes.length;i++) {
            if(bytes[i]!=1 || bytes[i-1]!=0 || bytes[i-2]!=0) continue;
            int end=i>=3 && bytes[i-3]==0 ? i-3 : i-2;
            if(first>=0 && end>first) units.add(Arrays.copyOfRange(bytes,first,end));
            first=i+1;
        }
        if (first>=0 && first<bytes.length) units.add(Arrays.copyOfRange(bytes,first,bytes.length));
        return units;
    }

    private static List<byte[]> split(byte[] bytes, boolean hevc,int expected) {
        var frames=new ArrayList<byte[]>();
        var frame=new ByteArrayOutputStream();
        boolean picture=false;
        for(var unit:units(bytes)) {
            int kind=hevc ? (unit[0]>>1)&63 : unit[0]&31;
            boolean delimiter=hevc ? kind==35 : kind==9;
            if(delimiter && picture) {
                frames.add(frame.toByteArray());
                frame.reset();
                picture=false;
            }
            if (hevc ? kind<=31 : kind==5 || kind==1) picture=true;
            frame.writeBytes(new byte[]{0,0,0,1});
            frame.writeBytes(unit);
        }
        if(picture) frames.add(frame.toByteArray());
        if(frames.size()!=expected) throw new IllegalStateException("incomplete video block");
        return List.copyOf(frames);
    }

    static byte[] jpeg(byte[] frame, boolean hevc) {
        return run(List.of("ffmpeg","-hide_banner","-nostdin","-v","error","-threads","1",
                "-f",hevc?"hevc":"h264","-i","pipe:0","-frames:v","1","-f","image2pipe",
                "-vcodec","mjpeg","pipe:1"),out->out.write(frame),6);
    }

    static String digest(Path path) {
        try(var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            var sha=java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];
            for(int n;(n=in.read(buffer))!=-1;) sha.update(buffer,0,n);
            return HexFormat.of().formatHex(sha.digest());
        } catch(IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("cannot verify media digest");
        }
    }

    interface Pipe { void write(OutputStream out) throws IOException; }

    static byte[] run(List<String> command, Pipe pipe, int seconds) {
        if (!PROCESSES.tryAcquire()) throw new IllegalStateException("media process limit");
        Process process=null;
        var workers=Executors.newFixedThreadPool(2,r->daemon("media-pipe",r));
        try {
            Process child=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process=child;
            var input=workers.submit(()->{
                try(var out=child.getOutputStream()) { if (pipe!=null) pipe.write(out); }
                return null;
            });
            var output=workers.submit(()->{
                try(var in=child.getInputStream()) { return in.readNBytes(MAX_OUTPUT+1); }
            });
            if(!child.waitFor(seconds,TimeUnit.SECONDS) || child.exitValue()!=0)
                throw new IllegalStateException("media process failed or timed out");
            input.get(2,TimeUnit.SECONDS);
            byte[] bytes=output.get(2,TimeUnit.SECONDS);
            if (bytes.length>MAX_OUTPUT) throw new IllegalStateException("media output limit");
            return bytes;
        } catch (IOException | ExecutionException | TimeoutException error) {
            throw new IllegalStateException("media unavailable");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("media cancelled");
        } finally {
            boolean interrupted=Thread.interrupted();
            workers.shutdownNow();
            if(process!=null && process.isAlive()) {
                process.destroyForcibly();
                try { process.waitFor(2,TimeUnit.SECONDS); }
                catch(InterruptedException stop) { interrupted=true; }
            }
            PROCESSES.release();
            if(interrupted) Thread.currentThread().interrupt();
        }
    }
}
