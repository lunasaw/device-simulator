package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

/** One decoder per pinned camera and codec. No reader can block the capture thread. */
final class LiveInput implements AutoCloseable {
    private record Key(URI address,boolean hevc) {}
    private static final Map<Key,Feed> feeds=new HashMap<>();
    private static final byte[] END=new byte[0];
    private final ArrayBlockingQueue<byte[]> queue=new ArrayBlockingQueue<>(8);
    private final Feed feed;
    private final int stride;
    private volatile boolean closed;

    static LiveInput open(Video.Source source,int fps) {
        return source.remote()==null?null:new LiveInput(new Key(source.remote(),source.hevc()),fps);
    }

    private LiveInput(Key key,int fps) {
        stride=30/fps;
        synchronized(feeds) {
            Feed current=feeds.get(key);
            if(current==null) {
                if(feeds.size()>=2) throw new IllegalStateException("external input limit");
                current=new Feed(key);
                feeds.put(key,current);
            }
            feed=current;
            feed.readers.add(this);
            if(feed.readers.size()==1) feed.worker.start();
        }
    }

    private void offer(byte[] frame) {
        if(!queue.offer(frame)) {
            queue.poll();
            queue.offer(frame);
        }
    }

    void write(OutputStream out,int frames) throws IOException {
        for(int i=0;i<frames;i++) {
            if(closed) throw new EOFException("closed source");
            byte[] bytes;
            try { bytes=queue.poll(4,TimeUnit.SECONDS); }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("source cancelled");
            }
            if(bytes==null || bytes==END) throw new EOFException("lost video source");
            out.write(bytes);
        }
    }

    @Override public void close() {
        boolean last;
        synchronized(feeds) {
            if(closed) return;
            closed=true;
            queue.clear();
            offer(END);
            feed.readers.remove(this);
            last=feed.readers.isEmpty();
            if(last) feeds.remove(feed.key,feed);
        }
        if(last) feed.stop();
    }

    private static final class Feed implements Runnable {
        final Key key;
        final Set<LiveInput> readers=new HashSet<>();
        final Thread worker=Video.daemon("rtsp-decode",this);
        final Process decoder;
        final Thread pull;
        Feed(Key key) {
            this.key=key;
            if(!Video.PROCESSES.tryAcquire()) throw new IllegalStateException("media process limit");
            try {
                decoder=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-threads","1","-filter_threads","1",
                        "-protocol_whitelist","pipe","-analyzeduration","250000","-probesize","65536",
                        "-f",key.hevc?"hevc":"h264","-i","pipe:0","-an","-vf","scale=640:360,fps=30",
                        "-pix_fmt","yuv420p","-f","rawvideo","pipe:1")
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            } catch(IOException | RuntimeException e) {
                Video.PROCESSES.release();
                throw new IllegalStateException("decoder unavailable");
            }
            pull=Video.daemon("rtsp-input",()->{
                try(var out=new BufferedOutputStream(decoder.getOutputStream())) {
                    RtspPull.read(key.address,key.hevc,out,true);
                } catch(IOException | RuntimeException e) { decoder.destroyForcibly(); }
            });
        }

        @Override public void run() {
            long number=0;
            try(var in=decoder.getInputStream()) {
                pull.start();
                while(!Thread.currentThread().isInterrupted()) {
                    byte[] frame=in.readNBytes(640*360*3/2);
                    if(frame.length!=640*360*3/2) break;
                    synchronized(feeds) {
                        if(readers.isEmpty()) break;
                        for(var reader:readers) if(number%reader.stride==0) reader.offer(frame);
                    }
                    number++;
                }
            } catch(IOException ignored) {
                // All readers below observe the same terminal condition.
            } finally {
                pull.interrupt();
                decoder.destroyForcibly();
                synchronized(feeds) {
                    feeds.remove(key,this);
                    for(var reader:readers) { reader.queue.clear(); reader.offer(END); }
                }
                Video.PROCESSES.release();
            }
        }
        void stop() {
            pull.interrupt();
            decoder.destroyForcibly();
            boolean interrupted=Thread.interrupted();
            try {
                worker.join(1500);
                pull.join(1500);
                decoder.waitFor(1,TimeUnit.SECONDS);
            } catch(InterruptedException e) { interrupted=true; }
            finally { if(interrupted) Thread.currentThread().interrupt(); }
        }
    }
}
