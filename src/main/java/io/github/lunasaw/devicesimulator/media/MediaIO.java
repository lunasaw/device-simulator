package io.github.lunasaw.devicesimulator.media;

import java.nio.file.Path;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Device-local process, scheduler and transport boundaries. No runtime configuration can replace them. */
class MediaIO {
    long now() { return System.nanoTime(); }
    void waitNanos(long delay) { LockSupport.parkNanos(delay); }
    void start(Thread worker) { worker.start(); }
    ScheduledFuture<?> watch(ScheduledThreadPoolExecutor clock,Stream stream) {
        return clock.scheduleWithFixedDelay(stream::watch,250,250,TimeUnit.MILLISECONDS);
    }
    Transport gb(String host,int port,String kind) { return Transport.gb(host,port,kind); }
    LiveInput live(Video.Source source,int fps) { return LiveInput.open(source,fps); }
    Video.Read read(Video.Block block) { return new Video.Read(block); }
    byte[] jpeg(byte[] frame,boolean hevc) { return Video.jpeg(frame,hevc); }
    Archive.Storage storage(Path root) { return new Archive.LocalStorage(root); }
}
