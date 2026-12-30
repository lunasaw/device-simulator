package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.media.SourceCatalog;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Explicit, fresh loopback demo. Never called during normal console or scene startup. */
public final class VisionDemo {
    private VisionDemo() {}

    public static ConsoleServer console(V2Application app, Coordinator coordinator, String pageToken) throws IOException {
        if ("1".equals(System.getenv("DS_CONTAINER_HTTP")) || "1".equals(System.getenv("DS_SINGLE_DEMO"))
                || System.getenv("DEVICE_SIMULATOR_SIP_CONFIG_FILE") != null) {
            throw new IllegalStateException("演示只支持独立的本机回环控制台");
        }
        var server = new ConsoleServer(19090, coordinator, null, app.httpHandler(), pageToken);
        server.start();
        return server;
    }

    public static Map<String, String> seed(V2Application app) {
        var catalog = app.sourceCatalog();
        var cameras = new LinkedHashMap<String, String>();
        cameras.put("person", camera(app, "P0 · 人员检测"));
        for (var asset : catalog.list()) {
            String id = asset.id();
            boolean person = id.equals(SourceCatalog.PERSON_PRESENT) || id.equals(SourceCatalog.PERSON_ABSENT);
            boolean sub = id.equals(SourceCatalog.PERSON_ABSENT) || id.startsWith("route-navy-");
            String alias = person ? "person" : id.replaceFirst("^route-(amber|navy)-", "route-");
            String device = cameras.computeIfAbsent(alias, key -> camera(app,
                    key.startsWith("route-") ? "五机位 · " + asset.displayName().replaceFirst("^.* · ", "") : asset.displayName()));
            catalog.bind("S1", device, "C1", sub ? "sub" : "main", id);
            // Single-source cameras also have an explicit SUB selection.
            if (!person && !alias.startsWith("route-")) catalog.bind("S1", device, "C1", "sub", id);
        }
        return cameras;
    }

    private static String camera(V2Application app, String name) {
        var body = StrictJson.obj().put("templateId", "fixed").put("name", name).put("startNow", true);
        body.putObject("overrides").putArray("protocols").add("ONVIF");
        return app.devices().createDeviceDirectly("S1", body, null);
    }
}
