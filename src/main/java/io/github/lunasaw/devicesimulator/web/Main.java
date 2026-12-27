package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.core.ProtocolEngine;
import io.github.lunasaw.devicesimulator.gb.GbEngine;
import io.github.lunasaw.devicesimulator.onvif.OnvifEngine;
import io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer;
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
             ProtocolEngine onvif = media == null || sub == null ? null : onvifFactory.create(URI.create(media), URI.create(sub));
             var c = new Coordinator(Integer.parseInt(env.getOrDefault("DS_DEVICE_CAP", "50000")), gb, onvif, state.resolve("active-run.fence"));
             var n = new NativeRuns(state, state.resolve("active-run.fence"), NativeRuns.Config.fromEnvironment(env));
             var zlm = EmbeddedZlmServer.start(state, opts.zlmOptions());
             var v2 = opts.v2Enabled() ? openV2(state.resolve("v2"), zlm, opts) : null;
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
        return openV2(dir, null, null);
    }

    static V2Mount openV2(Path dir, EmbeddedZlmServer zlm, LaunchOptions opts) throws IOException {
        Files.createDirectories(dir);
        var config = new Properties();
        config.setProperty("v2.adapters", "loopback");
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
        return new V2Mount(app, pageToken);
    }
}
