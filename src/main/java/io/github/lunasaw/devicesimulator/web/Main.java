package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.devicesimulator.gb.GbEngine;
import io.github.lunasaw.devicesimulator.onvif.OnvifEngine;
import io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackRtspServer;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

public final class Main {
    private static final String USAGE = """
            Usage: java -cp ... io.github.lunasaw.devicesimulator.web.Main [options]
              --port <port>              HTTP console port (env: DS_HTTP_PORT, default: 18090)
              --state-dir <path>         State directory (env: DS_STATE_DIR, default: state)
              --v2 / --no-v2             Enable or disable DS2 v2 control plane (env: DS_V2_ENABLED=1)
              DS_V2_ALLOW_PRIVATE        Allow private protocol addresses and wildcard listeners (true|1)
              DS_V2_CONSOLE_IP          Also serve the V2 web console on this private IPv4 interface
              DS_V2_LISTEN_PORT_RANGE    Local device and peer listeners, inclusive min-max
              DS_V2_RTP_PORT_RANGE       Local GB28181 and RTSP RTP/UDP pairs, inclusive min-max
              DS_BASELINE_ONVIF_PORT     First of 16 loopback SOAP/discovery port pairs, with DS_BASELINE_RTSP_PORT
              DS_BASELINE_RTSP_PORT      Use a local synthetic RTSP source for the simulator baseline
              DS_V2_VOGLANDER_ONVIF_CLIENT  Expose the local Voglander ONVIF observer profile (1)
              DS_V2_START_SCENES         Start listed scenes on launch, e.g. S2,S4 (default: none)
              --zlm / --no-zlm           Require or disable embedded ZLMediaKit MediaServer
                                         (enabled by default in AUTO mode when DS2 v2 is enabled;
                                         env: DS_ZLM_EMBEDDED=auto|1|0, DS_MEDIA_ENGINE=zlm|builtin)
              --zlm-port <port>          Embedded ZLM HTTP API port (0=auto, env: DS_ZLM_HTTP_PORT)
              --zlm-rtp-port <port>      Embedded ZLM RTP proxy port (0=auto, env: DS_ZLM_RTP_PORT)
              --zlm-rtp-range <min-max>  Embedded ZLM RTP port range (env: DS_ZLM_RTP_PORT_RANGE)
              --zlm-media-ip <ip>        ZLM media advertised IPv4 (env: DS_ZLM_MEDIA_IP, default: 127.0.0.1)
              --zlm-config <path>        Custom ZLM config.ini template (env: DS_ZLM_CONFIG_FILE)
              --zlm-binary <path>        Custom ZLM MediaServer binary (env: DS_ZLM_BINARY)
              --zlm-threads <n>          Embedded ZLM event threads 1..64 (env: DS_ZLM_THREADS)
              --zlm-log-level <0-4>      Embedded ZLM log level 0..4 (env: DS_ZLM_LOG_LEVEL)
              --decoder <mode>           Receiver decode observer: auto|ffmpeg|none (env: DS_MEDIA_DECODER, default: auto)
              --no-decoder               Disable host ffmpeg receiver decode observer
              --help                     Show this help message""";

    public static void main(String[] args) throws Exception {
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println(USAGE);
                return;
            }
        }
        launch(args, System.getenv(), OnvifEngine::new);
    }

    @FunctionalInterface
    interface OnvifFactory {
        ProtocolEngine create(URI main, URI sub) throws Exception;
    }

    record LaunchOptions(
            int httpPort,
            Path stateDir,
            boolean v2Enabled,
            EmbeddedZlmServer.Options zlmOptions,
            String mediaDecoder,
            String externalZlmApiUrl,
            String externalZlmSecret,
            Path externalZlmSecretFile
    ) {
        static LaunchOptions parse(String[] args, Map<String, String> env) {
            Map<String, String> safeEnv = env == null ? Map.of() : env;
            int httpPort = Integer.parseInt(safeEnv.getOrDefault("DS_HTTP_PORT", "18090"));
            Path stateDir = Path.of(safeEnv.getOrDefault("DS_STATE_DIR", "state"));
            boolean v2Enabled = "1".equals(safeEnv.get("DS_V2_ENABLED"))
                    || "true".equalsIgnoreCase(safeEnv.get("DS_V2_ENABLED"));
            String mediaDecoder = safeEnv.getOrDefault("DS_MEDIA_DECODER", "auto");

            // Default embedded ZLM to AUTO (enabled by default) when DS2 v2 is enabled,
            // and keep it disabled for legacy console-only runs unless explicitly requested.
            boolean explicitZlmEnv = hasText(safeEnv.get("DS_ZLM_EMBEDDED")) || hasText(safeEnv.get("DS_MEDIA_ENGINE"));
            EmbeddedZlmServer.Mode defaultMode = v2Enabled ? EmbeddedZlmServer.Mode.AUTO : EmbeddedZlmServer.Mode.DISABLED;
            EmbeddedZlmServer.Options zlm = EmbeddedZlmServer.Options.fromEnvironment(safeEnv, defaultMode);
            boolean explicitZlmCli = false;

            if (args != null) {
                for (int i = 0; i < args.length; i++) {
                    String raw = args[i];
                    String flag = raw;
                    String inlineVal = null;
                    int eq = raw.indexOf('=');
                    if (eq > 0 && raw.startsWith("--")) {
                        flag = raw.substring(0, eq);
                        inlineVal = raw.substring(eq + 1);
                    }
                    switch (flag) {
                        case "--v2" -> {
                            v2Enabled = inlineVal == null || Boolean.parseBoolean(inlineVal);
                            if (v2Enabled && !explicitZlmCli && !explicitZlmEnv
                                    && !hasText(safeEnv.get("DS_ZLM_API_URL"))) {
                                zlm = zlm.withMode(EmbeddedZlmServer.Mode.AUTO);
                            }
                        }
                        case "--no-v2" -> {
                            v2Enabled = false;
                            if (!explicitZlmCli && !explicitZlmEnv) {
                                zlm = zlm.withMode(EmbeddedZlmServer.Mode.DISABLED);
                            }
                        }
                        case "--port" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            httpPort = Integer.parseInt(v);
                        }
                        case "--state-dir" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            stateDir = Path.of(v);
                        }
                        case "--zlm", "--embedded-zlm" -> {
                            explicitZlmCli = true;
                            if (inlineVal == null || "true".equalsIgnoreCase(inlineVal) || "1".equals(inlineVal)) {
                                zlm = zlm.withMode(EmbeddedZlmServer.Mode.REQUIRED);
                            } else if ("false".equalsIgnoreCase(inlineVal) || "0".equals(inlineVal)) {
                                zlm = zlm.withMode(EmbeddedZlmServer.Mode.DISABLED);
                            } else if ("auto".equalsIgnoreCase(inlineVal)) {
                                zlm = zlm.withMode(EmbeddedZlmServer.Mode.AUTO);
                            } else {
                                throw new IllegalArgumentException("Invalid value for " + flag + ": " + inlineVal);
                            }
                        }
                        case "--no-zlm" -> {
                            explicitZlmCli = true;
                            zlm = zlm.withMode(EmbeddedZlmServer.Mode.DISABLED);
                        }
                        case "--zlm-port" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withHttpPort(Integer.parseInt(v));
                        }
                        case "--zlm-rtp-port" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withRtpPort(Integer.parseInt(v));
                        }
                        case "--zlm-rtp-range" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withRtpPortRange(v);
                        }
                        case "--zlm-media-ip" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withMediaIp(v);
                        }
                        case "--zlm-media-server-id" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withMediaServerId(v);
                        }
                        case "--zlm-config" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withConfigOverride(Path.of(v));
                        }
                        case "--zlm-binary" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withBinaryOverride(Path.of(v));
                        }
                        case "--zlm-threads" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withThreads(Integer.parseInt(v));
                        }
                        case "--zlm-log-level" -> {
                            String v = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                            zlm = zlm.withLogLevel(Integer.parseInt(v));
                        }
                        case "--decoder" -> {
                            mediaDecoder = inlineVal != null ? inlineVal : nextArg(args, ++i, flag);
                        }
                        case "--no-decoder" -> mediaDecoder = "none";
                        default -> throw new IllegalArgumentException("Unknown option: " + raw);
                    }
                }
            }
            return new LaunchOptions(
                    httpPort,
                    stateDir,
                    v2Enabled,
                    zlm,
                    mediaDecoder,
                    safeEnv.get("DS_ZLM_API_URL"),
                    safeEnv.get("DS_ZLM_SECRET"),
                    hasText(safeEnv.get("DS_ZLM_SECRET_FILE")) ? Path.of(safeEnv.get("DS_ZLM_SECRET_FILE").strip()) : null
            );
        }

        private static String nextArg(String[] args, int index, String flag) {
            if (index >= args.length) throw new IllegalArgumentException("Missing value for " + flag);
            return args[index];
        }

        private static boolean hasText(String s) {
            return s != null && !s.isBlank();
        }
    }

    static void launch(OnvifFactory onvifFactory) throws Exception {
        launch(new String[0], System.getenv(), onvifFactory);
    }

    static void launch(String[] args, Map<String, String> env, OnvifFactory onvifFactory) throws Exception {
        LaunchOptions opts = LaunchOptions.parse(args, env);
        Path state = opts.stateDir();
        Files.createDirectories(state);
        var gbPort = env.get("DS_GB_LAB_PORT");
        var gbPorts = env.get("DS_GB_LAB_PORTS");
        if (gbPort != null && gbPort.isBlank()) gbPort = null;
        if (gbPort != null && gbPorts != null) throw new IllegalArgumentException("Specify one SIP port setting");
        var media = env.get("DS_ONVIF_RTSP_MAIN");
        var sub = env.get("DS_ONVIF_RTSP_SUB");
        try (ProtocolEngine gb = gbPorts != null ? new io.github.lunasaw.devicesimulator.gb.ShardedGbEngine(java.util.Arrays.stream(gbPorts.split(",", -1))
                .map(String::trim).map(Integer::valueOf).toList()) : gbPort == null ? null : new GbEngine("127.0.0.1", Integer.parseInt(gbPort));
             var n = new NativeRuns(state, state.resolve("active-run.fence"), NativeRuns.Config.fromEnvironment(env));
             var zlm = EmbeddedZlmServer.start(state, opts.zlmOptions());
             var v2 = opts.v2Enabled() ? openV2(state.resolve("v2"), zlm, opts, env) : null;
             var source = v2 != null && env.containsKey("DS_BASELINE_RTSP_PORT")
                     ? new LoopbackRtspServer(v2.app().adapterBundle().registry(), Integer.parseInt(env.get("DS_BASELINE_RTSP_PORT"))) : null;
             ProtocolEngine onvif = source != null
                     ? new OnvifEngine(source.publish("baseline", "C1", "main"), source.publish("baseline", "C1", "sub"),
                             16, Integer.parseInt(env.get("DS_BASELINE_ONVIF_PORT")))
                     : media == null || sub == null ? null : onvifFactory.create(URI.create(media), URI.create(sub));
             var c = new Coordinator(Integer.parseInt(env.getOrDefault("DS_DEVICE_CAP", "50000")), gb, onvif, state.resolve("active-run.fence"));
             var http = new ConsoleServer(opts.httpPort(), c, n,
                     v2 == null ? null : v2.app().httpHandler(), v2 == null ? null : v2.pageToken())) {
            var end = new CountDownLatch(1);
            var stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                end.countDown();
                try { stopped.await(130, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }));
            try {
                http.start();
                http.startLanConsole(env.get("DS_V2_CONSOLE_IP"), source != null);
                if (zlm.isRunning()) {
                    System.out.println("Embedded ZLM URL: " + zlm.apiUrl() + " (platform=" + zlm.platform().id()
                            + ", rtpPort=" + zlm.rtpPort() + ", pid=" + zlm.pid() + ")");
                } else if (opts.v2Enabled() && opts.zlmOptions().mode() == EmbeddedZlmServer.Mode.AUTO
                        && zlm.inactiveReason() != null) {
                    System.err.println("Embedded ZLM inactive: " + zlm.inactiveReason());
                }
                System.out.println("Device Simulator URL: http://127.0.0.1:" + http.port());
                end.await();
            } finally {
                try {
                    http.close();
                    if (v2 != null) v2.close();
                    zlm.close();
                    n.close();
                    c.close();
                } finally {
                    stopped.countDown();
                }
            }
        }
    }

    /** DS2 control plane hosted by the unified console (opt-in via DS_V2_ENABLED=1), loopback adapters only. */
    record V2Mount(io.github.lunasaw.devicesimulator.v2.V2Application app, String pageToken) implements AutoCloseable {
        @Override public void close() { app.close(); }
    }

    static V2Mount openV2(Path dir) throws IOException {
        return openV2(dir, null, null, Map.of());
    }

    static V2Mount openV2(Path dir, EmbeddedZlmServer zlm, LaunchOptions opts, Map<String, String> env) throws IOException {
        Files.createDirectories(dir);
        var config = new Properties();
        config.setProperty("v2.adapters", "loopback");
        String allowPrivate = env.get("DS_V2_ALLOW_PRIVATE");
        config.setProperty("v2.allowPrivate", Boolean.toString("1".equals(allowPrivate) || Boolean.parseBoolean(allowPrivate)));
        if ("1".equals(env.get("DS_V2_VOGLANDER_ONVIF_CLIENT"))) {
            // Profile only. Passive observations are scoped to our device generation, never guessed from a host IP.
            String prefix = "v2.endpoint.voglander-onvif.";
            config.setProperty(prefix + "role", "ONVIF_CLIENT");
            config.setProperty(prefix + "alias", "Voglander 本地 ONVIF 客户端");
            config.setProperty(prefix + "address", "http://127.0.0.1:19818");
        }
        String range = env.get("DS_V2_LISTEN_PORT_RANGE");
        if (range != null) config.setProperty("v2.listenPortRange", range);
        String mediaRange = env.get("DS_V2_RTP_PORT_RANGE");
        if (mediaRange != null) config.setProperty("v2.rtpPortRange", mediaRange);
        config.setProperty(io.github.lunasaw.devicesimulator.v2.adapter.FfmpegDecoderObserver.PROP_MEDIA_DECODER,
                opts == null || opts.mediaDecoder() == null || opts.mediaDecoder().isBlank() ? "auto" : opts.mediaDecoder().strip());
        if (zlm != null && zlm.isRunning()) {
            zlm.applyTo(config);
        } else if (opts != null && opts.externalZlmApiUrl() != null && !opts.externalZlmApiUrl().isBlank()) {
            config.setProperty("v2.media.engine", "zlm");
            config.setProperty("v2.zlm.apiUrl", opts.externalZlmApiUrl().strip());
            String secret = opts.externalZlmSecret();
            if ((secret == null || secret.isBlank()) && opts.externalZlmSecretFile() != null) {
                secret = Files.readString(opts.externalZlmSecretFile(), StandardCharsets.UTF_8).strip();
            }
            if (secret != null && !secret.isBlank()) {
                config.setProperty("v2.zlm.secret", secret);
            }
            config.setProperty("v2.zlm.mediaIp", opts.zlmOptions().mediaIp());
            config.setProperty("v2.zlm.mediaServerId", opts.zlmOptions().mediaServerId());
        }
        String pageToken = java.util.UUID.randomUUID().toString();
        var app = io.github.lunasaw.devicesimulator.v2.V2Application.withLoopbackAdapters(dir,
                java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString(), pageToken, true, config);
        var mount = new V2Mount(app, pageToken);
        try {
            for (String scene : env.getOrDefault("DS_V2_START_SCENES", "").split(",")) {
                if (!scene.isBlank()) startScene(mount, scene.strip());
            }
            return mount;
        } catch (RuntimeException | IOException error) {
            mount.close();
            throw error;
        }
    }

    /** Use the same identity, resource and revision checks as a manual scene start. */
    private static void startScene(V2Mount mount, String sceneId) throws IOException {
        var scenes = mount.app().scenes();
        var ops = mount.app().operations();
        if (!sceneId.matches("S[0-9]+")) throw new IOException("Invalid DS_V2_START_SCENES entry");
        try {
            var scene = scenes.getScene(sceneId);
            if ("RUNNING".equals(scene.path("state").asText())) return;
            long revision = scene.path("revision").asLong();
            var body = io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj().put("action", "START");
            String request = java.util.UUID.randomUUID().toString();
            String fingerprint = "start:" + sceneId + ":" + revision;
            var plan = scenes.previewRunScene(sceneId, revision, body, fingerprint);
            if (plan.path("executable").asBoolean()) {
                var operation = scenes.executeRunScene(ops, request, fingerprint, sceneId, revision, plan.path("planId").asText(), body);
                var result = ops.awaitTerminal(operation.path("operationId").asText(), 15000);
                if ("SUCCEEDED".equals(result.path("state").asText())) return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Scene startup interrupted", e);
        } catch (io.github.lunasaw.devicesimulator.v2.http.V2Exception unavailable) {
            // Keep the console available so conflicts or a deleted scene can be corrected.
        }
        System.err.println("Scene " + sceneId + " could not start. Check scene and resource status.");
    }
}
