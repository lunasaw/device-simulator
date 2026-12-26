package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.devicesimulator.gb.GbEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class Main {
    public static void main(String[] args) throws Exception {
        launch();
    }

    static void launch() throws Exception {
        Path state=Path.of(env("DS_STATE_DIR","state"));
        Files.createDirectories(state);
        var gbPort=System.getenv("DS_GB_LAB_PORT");
        var gbPorts=System.getenv("DS_GB_LAB_PORTS");
        if (gbPort!=null && gbPort.isBlank()) gbPort=null;
        if (gbPort!=null && gbPorts!=null) throw new IllegalArgumentException("Specify one SIP port setting");
        try (ProtocolEngine gb=gbPorts!=null?new io.github.lunasaw.devicesimulator.gb.ShardedGbEngine(java.util.Arrays.stream(gbPorts.split(",",-1))
                .map(String::trim).map(Integer::valueOf).toList()):gbPort==null?null:new GbEngine("127.0.0.1",Integer.parseInt(gbPort));
             var c=new Coordinator(Integer.parseInt(env("DS_DEVICE_CAP","50000")),gb,null,state.resolve("active-run.fence"));
             var n=new NativeRuns(state,state.resolve("active-run.fence"),NativeRuns.Config.fromEnvironmentAllowingDeferredToken(System.getenv()));
             var v2="1".equals(System.getenv("DS_V2_ENABLED"))?openV2(state.resolve("v2")):null;
             var http=new ConsoleServer(Integer.parseInt(env("DS_HTTP_PORT","18090")),c,n,
                     v2==null?null:v2.app().httpHandler(),v2==null?null:v2.pageToken())) {
            if (v2!=null) {
                v2.app().setNativeFixturePasswordFileListener(n::updateFixturePasswordFile);
            }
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
                try { http.close(); n.close(); c.close(); } finally { stopped.countDown(); }
            }
        }
    }
    /** DS2 control plane hosted by the unified console (opt-in via DS_V2_ENABLED=1), loopback adapters only. */
    record V2Mount(io.github.lunasaw.devicesimulator.v2.V2Application app, String pageToken) implements AutoCloseable {
        @Override public void close() { app.close(); }
    }

    static V2Mount openV2(Path dir) throws java.io.IOException {
        Files.createDirectories(dir);
        var config=new java.util.Properties();
        config.setProperty("v2.adapters","loopback");
        var allowPrivate=System.getenv("DS_V2_ALLOW_PRIVATE");
        if (allowPrivate!=null && !allowPrivate.isBlank()) {
            config.setProperty("v2.allowPrivate",allowPrivate.strip());
        }
        var defaultScenesDir=System.getenv("DS_SCENES_DIR");
        if (defaultScenesDir==null || defaultScenesDir.isBlank()) {
            defaultScenesDir=Path.of(System.getProperty("user.home"),"tmp","device-simulator","scenes").toString();
        }
        config.setProperty("v2.defaultScenesDir",defaultScenesDir.strip());
        var fixturePwd=System.getenv("DS_NATIVE_FIXTURE_PASSWORD_FILE");
        if (fixturePwd!=null && !fixturePwd.isBlank()) {
            config.setProperty("v2.defaultNativeFixturePasswordFile",fixturePwd.strip());
        }
        String pageToken=java.util.UUID.randomUUID().toString();
        var app=io.github.lunasaw.devicesimulator.v2.V2Application.withLoopbackAdapters(dir,
                java.util.UUID.randomUUID().toString(),java.util.UUID.randomUUID().toString(),pageToken,true,config);
        return new V2Mount(app,pageToken);
    }

    private static String env(String key,String fallback) {
        var value=System.getenv(key);
        return value==null?fallback:value;
    }
}
