package io.github.lunasaw.devicesimulator.onvif;

import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** An opt-in 30-second health-poll smoke, not a high-capacity or media benchmark. */
public final class OnvifScaleCheck {
    public static void main(String[] args) throws Exception {
        var rtsp = URI.create("rtsp://127.0.0.1:8554/lab");
        var ids = IntStream.range(0, 32).mapToObj(n -> "camera-" + n).toList();
        long started = System.nanoTime();
        try (var engine = new OnvifEngine(rtsp, rtsp, ids.size())) {
            for (var probe : ids.stream().map(engine::start).toList()) {
                if (!probe.get(15, TimeUnit.SECONDS)) throw new AssertionError("Start failed");
            }
            long prepared = System.nanoTime();
            long slowestSweep = 0;
            for (int round = 0; round < 30; round++) {
                long began = System.nanoTime();
                for (var poll : ids.stream().map(engine::tick).toList()) {
                    if (!poll.get(5, TimeUnit.SECONDS)) throw new AssertionError("Health poll failed");
                }
                long elapsed = System.nanoTime() - began;
                slowestSweep = Math.max(slowestSweep, elapsed);
                TimeUnit.NANOSECONDS.sleep(Math.max(0, TimeUnit.SECONDS.toNanos(1) - elapsed));
            }
            System.out.printf("ONVIF 32 cameras, 960 successful polls; started in %.2fs, max sweep %.2fms, "
                    + "live Java threads %d; elapsed %.2fs%n",
                (prepared - started) / 1e9, slowestSweep / 1e6, Thread.getAllStackTraces().size(),
                (System.nanoTime() - started) / 1e9);
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (engineThreads() != 0 && System.nanoTime() < deadline) Thread.sleep(25);
        if (engineThreads() != 0) throw new AssertionError("ONVIF listener/worker threads remained");
        System.out.println("No ONVIF or HTTP listener/worker threads remained");
    }

    private static long engineThreads() {
        return Thread.getAllStackTraces().keySet().stream()
            .map(Thread::getName)
            .filter(name -> name.startsWith("onvif-lab-") || name.startsWith("device-simulator-onvif-")
                || name.equals("HTTP-Dispatcher"))
            .count();
    }
}
