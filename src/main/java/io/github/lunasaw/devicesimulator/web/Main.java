package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.devicesimulator.gb.GbEngine;
import io.github.lunasaw.devicesimulator.gb.ShardedGbEngine;
import io.github.lunasaw.devicesimulator.gb.media.GbPlaybackRuntime;
import io.github.lunasaw.devicesimulator.onvif.OnvifEngine;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class Main {
    public static void main(String[] args) throws Exception {
        launch(OnvifEngine::new);
    }

    @FunctionalInterface
    interface OnvifFactory {
        ProtocolEngine create(URI main, URI sub) throws Exception;
    }

    static void launch(OnvifFactory onvifFactory) throws Exception {
        io.github.lunasaw.devicesimulator.core.LabMemoryTelemetry.install("sim");
        Path state=Path.of(env("DS_STATE_DIR","state"));
        Files.createDirectories(state);
        var gbPort=System.getenv("DS_GB_LAB_PORT");
        var gbPorts=System.getenv("DS_GB_LAB_PORTS");
        if (gbPort!=null && gbPort.isBlank()) gbPort=null;
        if (gbPort!=null && gbPorts!=null) throw new IllegalArgumentException("Specify one SIP port setting");
        var media=System.getenv("DS_ONVIF_RTSP_MAIN");
        var sub=System.getenv("DS_ONVIF_RTSP_SUB");
        try (var playback=GbPlaybackRuntime.prepare(System::getenv,gbPort,gbPorts);
             ProtocolEngine gb=playback!=null?playback.openEngine():gbPorts!=null?new ShardedGbEngine(java.util.Arrays.stream(gbPorts.split(",",-1))
                .map(String::trim).map(Integer::valueOf).toList()):gbPort==null?null:new GbEngine("127.0.0.1",Integer.parseInt(gbPort));
             ProtocolEngine onvif=media==null||sub==null?null:onvifFactory.create(URI.create(media), URI.create(sub));
             var c=new Coordinator(Integer.parseInt(env("DS_DEVICE_CAP","50000")),gb,onvif,state.resolve("active-run.fence"));
             var http=new ConsoleServer(Integer.parseInt(env("DS_HTTP_PORT","18090")),c)) {
            var end=new CountDownLatch(1);
            var stopped=new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                end.countDown();
                try { stopped.await(130, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }));
            try {
                http.start();
                System.out.println("Device Simulator URL: http://127.0.0.1:"+http.port());
                end.await();
            } finally {
                try { c.close(); } finally { stopped.countDown(); }
            }
        }
    }
    private static String env(String key,String fallback) {
        var value=System.getenv(key);
        return value==null?fallback:value;
    }
}
