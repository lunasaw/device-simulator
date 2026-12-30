package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.v2.Ipv4Literal;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages an optional embedded ZLMediaKit {@code MediaServer} process extracted from classpath
 * {@code media/<os>-<arch>/MediaServer} and {@code media/config.ini}.
 *
 * <p>Enabled by default in {@link Mode#AUTO}: when a matching OS/arch binary is bundled, it extracts the
 * binary, renders an ephemeral {@code 0600} {@code config.ini} with a per-run random secret and available
 * loopback ports, verifies {@code /index/api/getServerConfig} readiness, and injects {@code v2.media.engine=zlm}
 * plus {@code v2.zlm.*} properties. On platforms without a bundled binary yet, {@link Mode#AUTO} falls back
 * cleanly to {@code builtin}, while {@link Mode#REQUIRED} fails fast with an actionable error.
 */
public final class EmbeddedZlmServer implements AutoCloseable {
    public static final String RESOURCE_ROOT = "media";
    public static final String DEFAULT_MEDIA_IP = "127.0.0.1";
    public static final String DEFAULT_RTP_PORT_RANGE = "30000-35000";
    public static final String DEFAULT_MEDIA_SERVER_ID = "ds-zlm";
    public static final int DEFAULT_THREADS = 4;
    public static final int DEFAULT_LOG_LEVEL = 2;
    public static final Duration DEFAULT_STARTUP_TIMEOUT = Duration.ofSeconds(10);

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final HttpClient PROBE_CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofMillis(500))
            .build();

    public enum Mode {
        /** Start embedded ZLM when a matching binary exists for this OS/arch; otherwise stay on builtin. */
        AUTO,
        /** Require embedded ZLM to start; fail fast if no binary exists for this OS/arch or startup fails. */
        REQUIRED,
        /** Never start embedded ZLM. */
        DISABLED
    }

    /** Normalized OS/architecture target mapped to {@code media/<os>-<arch>/MediaServer[.exe]}. */
    public record Platform(String os, String arch, String binaryName, List<String> resourceCandidates,
                           List<String> configCandidates) {
        public String id() {
            return os + "-" + arch;
        }

        public boolean isWindows() {
            return "windows".equals(os);
        }

        public static Platform detect() {
            return detect(System.getProperty("os.name", ""), System.getProperty("os.arch", ""));
        }

        public static Platform detect(String rawOsName, String rawOsArch) {
            String osLower = rawOsName == null ? "" : rawOsName.toLowerCase(Locale.ROOT);
            String os;
            if (osLower.contains("mac") || osLower.contains("darwin")) {
                os = "darwin";
            } else if (osLower.contains("linux")) {
                os = "linux";
            } else if (osLower.contains("win")) {
                os = "windows";
            } else {
                os = sanitizeToken(osLower, "unknown");
            }

            String archLower = rawOsArch == null ? "" : rawOsArch.toLowerCase(Locale.ROOT).trim();
            String arch;
            List<String> archAliases = new ArrayList<>();
            if ("aarch64".equals(archLower) || "arm64".equals(archLower)) {
                arch = "aarch64";
                archAliases.add("aarch64");
                archAliases.add("arm64");
            } else if ("x86_64".equals(archLower) || "amd64".equals(archLower) || "x64".equals(archLower)) {
                arch = "amd64";
                archAliases.add("amd64");
                archAliases.add("x86_64");
            } else {
                arch = sanitizeToken(archLower, "unknown");
                archAliases.add(arch);
            }

            String binary = "windows".equals(os) ? "MediaServer.exe" : "MediaServer";
            List<String> binCandidates = new ArrayList<>();
            List<String> cfgCandidates = new ArrayList<>();
            for (String alias : archAliases) {
                binCandidates.add(RESOURCE_ROOT + "/" + os + "-" + alias + "/" + binary);
                cfgCandidates.add(RESOURCE_ROOT + "/" + os + "-" + alias + "/config.ini");
            }
            cfgCandidates.add(RESOURCE_ROOT + "/config.ini");
            return new Platform(os, arch, binary, List.copyOf(binCandidates), List.copyOf(cfgCandidates));
        }

        private static String sanitizeToken(String value, String fallback) {
            String cleaned = value == null ? "" : value.replaceAll("[^a-z0-9_]+", "-").replaceAll("^-+|-+$", "");
            return cleaned.isEmpty() ? fallback : cleaned;
        }
    }

    public record Options(
            Mode mode,
            int httpPort,
            int rtpPort,
            String rtpPortRange,
            String mediaIp,
            String mediaServerId,
            int threads,
            int logLevel,
            Path binaryOverride,
            Path configOverride,
            Duration startupTimeout
    ) {
        public Options {
            Objects.requireNonNull(mode, "mode");
            validatePortOrAuto(httpPort, "zlm httpPort");
            validatePortOrAuto(rtpPort, "zlm rtpPort");
            rtpPortRange = (rtpPortRange == null || rtpPortRange.isBlank()) ? DEFAULT_RTP_PORT_RANGE : rtpPortRange.strip();
            validatePortRange(rtpPortRange);
            mediaIp = (mediaIp == null || mediaIp.isBlank()) ? DEFAULT_MEDIA_IP : mediaIp.strip();
            if (!Ipv4Literal.matches(mediaIp) || "0.0.0.0".equals(mediaIp)) {
                throw new IllegalArgumentException("Invalid zlm mediaIp: " + mediaIp);
            }
            mediaServerId = (mediaServerId == null || mediaServerId.isBlank()) ? DEFAULT_MEDIA_SERVER_ID : mediaServerId.strip();
            if (!mediaServerId.matches("[A-Za-z0-9._-]{1,64}")) {
                throw new IllegalArgumentException("Invalid zlm mediaServerId: " + mediaServerId);
            }
            if (threads < 1 || threads > 64) {
                throw new IllegalArgumentException("zlm threads must be in 1..64");
            }
            if (logLevel < 0 || logLevel > 4) {
                throw new IllegalArgumentException("zlm logLevel must be in 0..4");
            }
            startupTimeout = startupTimeout == null ? DEFAULT_STARTUP_TIMEOUT : startupTimeout;
            if (startupTimeout.isZero() || startupTimeout.isNegative()) {
                throw new IllegalArgumentException("zlm startupTimeout must be positive");
            }
        }

        public static Options defaults(Mode mode) {
            return new Options(mode, 0, 0, DEFAULT_RTP_PORT_RANGE, DEFAULT_MEDIA_IP, DEFAULT_MEDIA_SERVER_ID,
                    DEFAULT_THREADS, DEFAULT_LOG_LEVEL, null, null, DEFAULT_STARTUP_TIMEOUT);
        }

        public static Options fromProperties(Properties props, Mode defaultMode) {
            Properties safe = props == null ? new Properties() : props;
            Mode mode = resolveMode(
                    safe.getProperty("v2.zlm.embedded"),
                    safe.getProperty("v2.media.engine"),
                    safe.getProperty("v2.zlm.apiUrl"),
                    defaultMode);
            return new Options(
                    mode,
                    parsePort(safe.getProperty("v2.zlm.httpPort"), 0, "v2.zlm.httpPort"),
                    parsePort(safe.getProperty("v2.zlm.rtpPort"), 0, "v2.zlm.rtpPort"),
                    safe.getProperty("v2.zlm.rtpPortRange", DEFAULT_RTP_PORT_RANGE),
                    safe.getProperty("v2.zlm.mediaIp", DEFAULT_MEDIA_IP),
                    safe.getProperty("v2.zlm.mediaServerId", DEFAULT_MEDIA_SERVER_ID),
                    parseInt(safe.getProperty("v2.zlm.threads"), DEFAULT_THREADS, "v2.zlm.threads"),
                    parseInt(safe.getProperty("v2.zlm.logLevel"), DEFAULT_LOG_LEVEL, "v2.zlm.logLevel"),
                    parsePath(safe.getProperty("v2.zlm.binary")),
                    parsePath(safe.getProperty("v2.zlm.configFile")),
                    DEFAULT_STARTUP_TIMEOUT
            );
        }

        public static Options fromEnvironment(Map<String, String> env, Mode defaultMode) {
            Map<String, String> safe = env == null ? Map.of() : env;
            Mode mode = resolveMode(
                    safe.get("DS_ZLM_EMBEDDED"),
                    safe.get("DS_MEDIA_ENGINE"),
                    safe.get("DS_ZLM_API_URL"),
                    defaultMode);
            return new Options(
                    mode,
                    parsePort(safe.get("DS_ZLM_HTTP_PORT"), 0, "DS_ZLM_HTTP_PORT"),
                    parsePort(safe.get("DS_ZLM_RTP_PORT"), 0, "DS_ZLM_RTP_PORT"),
                    safe.getOrDefault("DS_ZLM_RTP_PORT_RANGE", DEFAULT_RTP_PORT_RANGE),
                    safe.getOrDefault("DS_ZLM_MEDIA_IP", DEFAULT_MEDIA_IP),
                    safe.getOrDefault("DS_ZLM_MEDIA_SERVER_ID", DEFAULT_MEDIA_SERVER_ID),
                    parseInt(safe.get("DS_ZLM_THREADS"), DEFAULT_THREADS, "DS_ZLM_THREADS"),
                    parseInt(safe.get("DS_ZLM_LOG_LEVEL"), DEFAULT_LOG_LEVEL, "DS_ZLM_LOG_LEVEL"),
                    parsePath(safe.get("DS_ZLM_BINARY")),
                    parsePath(safe.get("DS_ZLM_CONFIG_FILE")),
                    DEFAULT_STARTUP_TIMEOUT
            );
        }

        public Options withMode(Mode nextMode) {
            return new Options(nextMode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withHttpPort(int nextPort) {
            return new Options(mode, nextPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withRtpPort(int nextPort) {
            return new Options(mode, httpPort, nextPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withRtpPortRange(String nextRange) {
            return new Options(mode, httpPort, rtpPort, nextRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withMediaIp(String nextIp) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, nextIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withMediaServerId(String nextId) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, nextId,
                    threads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withThreads(int nextThreads) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    nextThreads, logLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withLogLevel(int nextLogLevel) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, nextLogLevel, binaryOverride, configOverride, startupTimeout);
        }

        public Options withBinaryOverride(Path nextBinary) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, nextBinary, configOverride, startupTimeout);
        }

        public Options withConfigOverride(Path nextConfig) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, nextConfig, startupTimeout);
        }

        public Options withStartupTimeout(Duration nextTimeout) {
            return new Options(mode, httpPort, rtpPort, rtpPortRange, mediaIp, mediaServerId,
                    threads, logLevel, binaryOverride, configOverride, nextTimeout);
        }

        private static Mode resolveMode(String embeddedFlag, String mediaEngine, String externalApiUrl, Mode defaultMode) {
            if (embeddedFlag != null && !embeddedFlag.isBlank()) {
                String v = embeddedFlag.strip().toLowerCase(Locale.ROOT);
                return switch (v) {
                    case "1", "true", "yes", "on", "required" -> Mode.REQUIRED;
                    case "0", "false", "no", "off", "disabled" -> Mode.DISABLED;
                    case "auto" -> Mode.AUTO;
                    default -> throw new IllegalArgumentException("Invalid embedded ZLM flag: " + embeddedFlag);
                };
            }
            if (externalApiUrl != null && !externalApiUrl.isBlank()) {
                return Mode.DISABLED;
            }
            if (mediaEngine != null && !mediaEngine.isBlank()) {
                String engine = mediaEngine.strip().toLowerCase(Locale.ROOT);
                if ("builtin".equals(engine)) return Mode.DISABLED;
                if ("zlm".equals(engine)) return Mode.REQUIRED;
                throw new IllegalArgumentException("Unsupported media engine: " + mediaEngine);
            }
            return defaultMode == null ? Mode.AUTO : defaultMode;
        }
    }

    @FunctionalInterface
    interface ResourceOpener {
        InputStream open(String resourcePath);
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(List<String> command, Path workingDir, Path consoleLog) throws IOException;
    }

    @FunctionalInterface
    interface ReadinessProbe {
        boolean isReady(URI apiBaseUri, String secret);
    }

    private final boolean running;
    private final Platform platform;
    private final String resourcePath;
    private final int httpPort;
    private final int rtpPort;
    private final String mediaIp;
    private final String mediaServerId;
    private final String secret;
    private final Path runtimeDir;
    private final Path configPath;
    private final Path consoleLogPath;
    private final Process process;
    private final String inactiveReason;
    private final AtomicBoolean closed = new AtomicBoolean();

    private EmbeddedZlmServer(boolean running, Platform platform, String resourcePath, int httpPort, int rtpPort,
                              String mediaIp, String mediaServerId, String secret, Path runtimeDir, Path configPath,
                              Path consoleLogPath, Process process, String inactiveReason) {
        this.running = running;
        this.platform = platform;
        this.resourcePath = resourcePath;
        this.httpPort = httpPort;
        this.rtpPort = rtpPort;
        this.mediaIp = mediaIp;
        this.mediaServerId = mediaServerId;
        this.secret = secret;
        this.runtimeDir = runtimeDir;
        this.configPath = configPath;
        this.consoleLogPath = consoleLogPath;
        this.process = process;
        this.inactiveReason = inactiveReason;
    }

    /** Start embedded ZLM using the current OS/arch and classpath {@code media/} resources. */
    public static EmbeddedZlmServer start(Path stateDir, Options options) throws IOException {
        return start(stateDir, options, Platform.detect(),
                path -> EmbeddedZlmServer.class.getClassLoader().getResourceAsStream(path),
                EmbeddedZlmServer::launchProcess,
                EmbeddedZlmServer::probeHttpReady);
    }

    /** Opt-in only. The standard embedded server keeps RTSP publishing disabled. */
    public record LoopbackPublish(int rtspPort, Path ffmpeg) {
        public LoopbackPublish {
            validatePortOrAuto(rtspPort, "rtspPort");
            if (rtspPort == 0 || !ffmpeg.toString().matches("/[a-zA-Z0-9_./+-]+")) {
                throw new IllegalArgumentException("Expected an explicit RTSP port and absolute FFmpeg path");
            }
        }

        // The desktop demo reserves the platform listeners, both media pools and SIP through 46063.
        private static final int LAST_RESERVED = 46063;

        public static LoopbackPublish allocate(Path ffmpeg) throws IOException {
            return new LoopbackPublish(demoPort(-1, -1), ffmpeg);
        }

        Options options() throws IOException {
            int http = demoPort(rtspPort, -1);
            return Options.defaults(Mode.REQUIRED).withRtpPortRange("33000-33063")
                    .withHttpPort(http).withRtpPort(demoPort(rtspPort, http));
        }

        private static int demoPort(int first, int second) throws IOException {
            for (int attempt = 0; attempt < 8; attempt++) {
                int port = allocateFreeUdpAndTcpPort(1, LAST_RESERVED, first);
                if (port > LAST_RESERVED && port != second) return port;
            }
            throw new IOException("No free loopback media port above " + LAST_RESERVED);
        }
    }

    public static EmbeddedZlmServer startLoopbackPublish(Path stateDir, LoopbackPublish publish) throws IOException {
        Objects.requireNonNull(publish);
        if (!Files.isExecutable(publish.ffmpeg())) throw new IOException("FFmpeg is not executable");
        return start(stateDir, publish.options(), Platform.detect(),
                path -> EmbeddedZlmServer.class.getClassLoader().getResourceAsStream(path),
                EmbeddedZlmServer::launchProcess, EmbeddedZlmServer::probeHttpReady, publish);
    }

    /** Validate configuration and binary availability without launching MediaServer (for {@code check}). */
    public static void validateForCheck(Options options) {
        validateForCheck(options, Platform.detect(),
                path -> EmbeddedZlmServer.class.getClassLoader().getResourceAsStream(path));
    }

    static void validateForCheck(Options options, Platform platform, ResourceOpener opener) {
        Objects.requireNonNull(options, "options");
        if (options.mode() == Mode.DISABLED) return;
        if (options.configOverride() != null && !Files.isRegularFile(options.configOverride())) {
            throw new IllegalArgumentException("ZLM config file not found: " + options.configOverride());
        }
        if (options.binaryOverride() != null) {
            if (!Files.isRegularFile(options.binaryOverride())) {
                throw new IllegalArgumentException("ZLM binary not found: " + options.binaryOverride());
            }
            return;
        }
        Optional<String> matched = findResource(platform.resourceCandidates(), opener);
        if (matched.isEmpty() && options.mode() == Mode.REQUIRED) {
            throw new IllegalArgumentException("No bundled ZLM MediaServer binary for platform " + platform.id()
                    + " (checked classpath: " + String.join(", ", platform.resourceCandidates())
                    + "). Provide --zlm-binary or add the platform binary under src/main/resources/media/.");
        }
        if (options.configOverride() == null && findResource(platform.configCandidates(), opener).isEmpty()
                && options.mode() == Mode.REQUIRED) {
            throw new IllegalArgumentException("Missing bundled ZLM config.ini template (checked: "
                    + String.join(", ", platform.configCandidates()) + ")");
        }
    }

    static EmbeddedZlmServer start(Path stateDir, Options options, Platform platform,
                                   ResourceOpener opener, ProcessStarter starter, ReadinessProbe probe) throws IOException {
        return start(stateDir, options, platform, opener, starter, probe, null);
    }

    private static EmbeddedZlmServer start(Path stateDir, Options options, Platform platform,
                                            ResourceOpener opener, ProcessStarter starter, ReadinessProbe probe,
                                            LoopbackPublish publish) throws IOException {
        Objects.requireNonNull(stateDir, "stateDir");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(opener, "opener");
        Objects.requireNonNull(starter, "starter");
        Objects.requireNonNull(probe, "probe");

        if (options.mode() == Mode.DISABLED) {
            return inactive(platform, "disabled");
        }

        Path binaryPath;
        String resolvedResource;
        Path zlmRoot = stateDir.toAbsolutePath().normalize().resolve("zlm-runtime");

        if (options.binaryOverride() != null) {
            Path override = options.binaryOverride().toAbsolutePath().normalize();
            if (!Files.isRegularFile(override)) {
                throw new IOException("Specified ZLM binary does not exist: " + override);
            }
            binaryPath = override;
            resolvedResource = override.toString();
        } else {
            Optional<String> found = findResource(platform.resourceCandidates(), opener);
            if (found.isEmpty()) {
                String msg = "No bundled ZLM MediaServer binary for platform " + platform.id()
                        + " (checked classpath: " + String.join(", ", platform.resourceCandidates()) + ")";
                if (options.mode() == Mode.REQUIRED) {
                    throw new IOException(msg + ". Provide --zlm-binary or bundle the platform binary under resources/media/.");
                }
                return inactive(platform, msg + "; falling back to builtin media engine");
            }
            resolvedResource = found.get();
            binaryPath = extractBinary(zlmRoot.resolve("bin").resolve(platform.id()).resolve(platform.binaryName()),
                    resolvedResource, opener, platform.isWindows());
        }

        String configTemplate = loadConfigTemplate(options.configOverride(), platform, opener);
        int[] range = parsePortRange(options.rtpPortRange());
        int httpPort = options.httpPort() > 0 ? options.httpPort() : allocateFreeTcpPort(range[0], range[1], -1);
        int rtpPort = options.rtpPort() > 0 ? options.rtpPort() : allocateFreeUdpAndTcpPort(range[0], range[1], httpPort);
        String secret = generateSecret();

        Path runDir = Files.createTempDirectory(Files.createDirectories(zlmRoot.resolve("runs")), "zlm-");
        setOwnerOnlyDir(runDir, platform.isWindows());
        Path logDir = Files.createDirectories(runDir.resolve("logs"));
        Files.createDirectories(runDir.resolve("www").resolve("snap"));
        Path configFile = runDir.resolve("config.ini");
        String rendered = renderConfig(configTemplate, httpPort, rtpPort, options.rtpPortRange(), secret, options.mediaServerId(), publish);
        writePrivateFile(configFile, rendered, platform.isWindows());

        Path consoleLog = logDir.resolve("mediaserver.console.log");
        List<String> command = buildCommand(binaryPath, configFile, logDir, options.threads(), options.logLevel());

        Process proc;
        try {
            proc = starter.start(command, runDir, consoleLog);
        } catch (IOException ex) {
            deleteQuietly(configFile);
            throw new IOException("Failed to start embedded ZLM MediaServer (" + platform.id() + "): " + ex.getMessage(), ex);
        }

        URI apiUri = URI.create("http://127.0.0.1:" + httpPort);
        long deadline = System.nanoTime() + options.startupTimeout().toNanos();
        boolean ready = false;
        while (System.nanoTime() < deadline) {
            if (!proc.isAlive()) {
                int exit = proc.exitValue();
                String tail = readLogTail(consoleLog, 12);
                deleteQuietly(configFile);
                throw new IOException("Embedded ZLM MediaServer exited early with code " + exit
                        + (tail.isBlank() ? "" : " | log: " + tail));
            }
            if (probe.isReady(apiUri, secret)) {
                ready = true;
                break;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                stopProcess(proc);
                deleteQuietly(configFile);
                throw new IOException("Interrupted while waiting for embedded ZLM MediaServer startup", interrupted);
            }
        }
        if (!ready) {
            String tail = readLogTail(consoleLog, 12);
            stopProcess(proc);
            deleteQuietly(configFile);
            throw new IOException("Embedded ZLM MediaServer did not become ready on " + apiUri
                    + " within " + options.startupTimeout().toMillis() + "ms"
                    + (tail.isBlank() ? "" : " | log: " + tail));
        }

        return new EmbeddedZlmServer(true, platform, resolvedResource, httpPort, rtpPort,
                options.mediaIp(), options.mediaServerId(), secret, runDir, configFile, consoleLog, proc, null);
    }

    private static EmbeddedZlmServer inactive(Platform platform, String reason) {
        return new EmbeddedZlmServer(false, platform, null, 0, 0, null, null, null, null, null, null, null, reason);
    }

    public boolean isRunning() {
        return running && !closed.get() && (process == null || process.isAlive());
    }

    public Platform platform() { return platform; }
    public String resourcePath() { return resourcePath; }
    public int httpPort() { return httpPort; }
    public int rtpPort() { return rtpPort; }
    public String apiUrl() { return running ? "http://127.0.0.1:" + httpPort : null; }
    public String mediaIp() { return mediaIp; }
    public String mediaServerId() { return mediaServerId; }
    public Path runtimeDir() { return runtimeDir; }
    public Path consoleLogPath() { return consoleLogPath; }
    public String inactiveReason() { return inactiveReason; }
    public long pid() { return process == null ? -1L : process.pid(); }

    /** Injects embedded ZLM settings into {@code target} when active. No-op when inactive. */
    public void applyTo(Properties target) {
        if (!running || target == null) return;
        target.setProperty("v2.media.engine", "zlm");
        target.setProperty("v2.zlm.apiUrl", apiUrl());
        target.setProperty("v2.zlm.secret", secret);
        target.setProperty("v2.zlm.mediaIp", mediaIp);
        target.setProperty("v2.zlm.mediaServerId", mediaServerId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            stopProcess(process);
        } finally {
            deleteQuietly(configPath);
        }
    }

    @Override
    public String toString() {
        if (!running) {
            return "EmbeddedZlmServer[running=false, platform=" + platform.id() + ", reason=" + inactiveReason + "]";
        }
        return "EmbeddedZlmServer[running=true, platform=" + platform.id() + ", apiUrl=" + apiUrl()
                + ", rtpPort=" + rtpPort + ", mediaIp=" + mediaIp + ", pid=" + pid() + ", secret=REDACTED]";
    }

    /**
     * Renders a sanitized runtime {@code config.ini} by updating section-scoped keys while keeping comments intact.
     */
    public static String renderConfig(String template, int httpPort, int rtpPort, String rtpPortRange,
                                      String secret, String mediaServerId) {
        return renderConfig(template, httpPort, rtpPort, rtpPortRange, secret, mediaServerId, null);
    }

    static String renderConfig(String template, int httpPort, int rtpPort, String rtpPortRange,
                               String secret, String mediaServerId, LoopbackPublish publish) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(secret, "secret");
        Map<String, Map<String, String>> desired = new LinkedHashMap<>();
        desired.put("api", mapOf("apiDebug", "0", "secret", secret));
        desired.put("general", mapOf("mediaServerId", mediaServerId));
        desired.put("hook", mapOf("enable", "0"));
        desired.put("http", mapOf("port", Integer.toString(httpPort), "sslport", "0"));
        desired.put("rtmp", mapOf("port", "0", "sslport", "0"));
        desired.put("rtp_proxy", mapOf("port", Integer.toString(rtpPort), "port_range", rtpPortRange));
        desired.put("rtc", mapOf("port", "0", "tcpPort", "0"));
        desired.put("srt", mapOf("port", "0"));
        desired.put("rtsp", mapOf("port", "0", "sslport", "0"));
        desired.put("shell", mapOf("port", "0"));
        if (publish != null) {
            desired.get("general").put("listen_ip", DEFAULT_MEDIA_IP);
            desired.get("rtsp").put("port", Integer.toString(publish.rtspPort()));
            desired.put("protocol", mapOf("enable_hls", "0", "enable_hls_fmp4", "0",
                    "enable_audio", "0", "add_mute_audio", "0"));
            // On a mid-GOP join, never encode a concealed H.264 frame into a valid-looking JPEG.
            desired.put("ffmpeg", mapOf("bin", publish.ffmpeg().toString(),
                    "snap", "%s -xerror -rtsp_transport tcp -err_detect explode -skip_frame nokey -threads:v 1 "
                            + "-analyzeduration 100000 -probesize 524288 -i %s -y -f mjpeg -frames:v 1 -an %s"));
        }

        Map<String, Map<String, String>> remaining = new LinkedHashMap<>();
        for (var e : desired.entrySet()) {
            remaining.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }

        List<String> lines = template.replace("\r\n", "\n").replace("\r", "\n").lines().toList();
        StringBuilder out = new StringBuilder(template.length() + 256);
        String currentSection = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
                flushSection(out, currentSection, remaining);
                currentSection = trimmed.substring(1, trimmed.length() - 1).trim();
                out.append(line).append('\n');
                continue;
            }
            if (currentSection != null && !trimmed.startsWith("#") && !trimmed.startsWith(";")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String key = line.substring(0, eq).trim();
                    if ("hook".equals(currentSection) && key.startsWith("on_")) {
                        out.append(key).append("=\n");
                        continue;
                    }
                    Map<String, String> sectionOverrides = remaining.get(currentSection);
                    if (sectionOverrides != null && sectionOverrides.containsKey(key)) {
                        String val = sectionOverrides.remove(key);
                        out.append(key).append('=').append(val).append('\n');
                        continue;
                    }
                }
            }
            out.append(line).append('\n');
        }
        flushSection(out, currentSection, remaining);

        for (var entry : remaining.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                out.append('\n').append('[').append(entry.getKey()).append("]\n");
                for (var kv : entry.getValue().entrySet()) {
                    out.append(kv.getKey()).append('=').append(kv.getValue()).append('\n');
                }
            }
        }
        return out.toString();
    }

    private static void flushSection(StringBuilder out, String section, Map<String, Map<String, String>> remaining) {
        if (section == null) return;
        Map<String, String> missing = remaining.get(section);
        if (missing == null || missing.isEmpty()) return;
        for (var kv : missing.entrySet()) {
            out.append(kv.getKey()).append('=').append(kv.getValue()).append('\n');
        }
        missing.clear();
    }

    private static Map<String, String> mapOf(String... kvs) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kvs.length; i += 2) {
            m.put(kvs[i], kvs[i + 1]);
        }
        return m;
    }

    static List<String> buildCommand(Path binaryPath, Path configFile, Path logDir, int threads, int logLevel) {
        return List.of(
                binaryPath.toAbsolutePath().toString(),
                "-c", configFile.toAbsolutePath().toString(),
                "--log-dir", logDir.toAbsolutePath().toString(),
                "-l", Integer.toString(logLevel),
                "-t", Integer.toString(threads),
                "--affinity", "0"
        );
    }

    private static Process launchProcess(List<String> command, Path workingDir, Path consoleLog) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDir.toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(consoleLog.toFile());
        return pb.start();
    }

    static boolean probeHttpReady(URI apiBaseUri, String secret) {
        try {
            String form = "secret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder(apiBaseUri.resolve("/index/api/getServerConfig"))
                    .timeout(Duration.ofSeconds(1))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) return false;
            JsonNode root = StrictJson.MAPPER.readTree(response.body());
            return root != null && root.isObject() && root.path("code").isIntegralNumber() && root.path("code").asInt(-1) == 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Optional<String> findResource(List<String> candidates, ResourceOpener opener) {
        for (String candidate : candidates) {
            try (InputStream in = opener.open(candidate)) {
                if (in != null) return Optional.of(candidate);
            } catch (IOException ignored) {
                // continue
            }
        }
        return Optional.empty();
    }

    private static String loadConfigTemplate(Path configOverride, Platform platform, ResourceOpener opener) throws IOException {
        if (configOverride != null) {
            return Files.readString(configOverride, StandardCharsets.UTF_8);
        }
        for (String candidate : platform.configCandidates()) {
            try (InputStream in = opener.open(candidate)) {
                if (in != null) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new IOException("Missing bundled ZLM config.ini template (checked: "
                + String.join(", ", platform.configCandidates()) + ")");
    }

    private static Path extractBinary(Path target, String resourcePath, ResourceOpener opener, boolean windows) throws IOException {
        Files.createDirectories(target.getParent());
        byte[] bytes;
        try (InputStream in = opener.open(resourcePath)) {
            if (in == null) throw new IOException("Bundled ZLM binary disappeared: " + resourcePath);
            bytes = in.readAllBytes();
        }
        String digest = sha256(bytes);
        Path hashFile = target.resolveSibling(target.getFileName() + ".sha256");
        if (Files.isRegularFile(target) && Files.isRegularFile(hashFile)) {
            String existingHash = Files.readString(hashFile, StandardCharsets.UTF_8).trim();
            if (digest.equals(existingHash) && Files.size(target) == bytes.length) {
                ensureExecutable(target, windows);
                return target;
            }
        }
        Path tmp = Files.createTempFile(target.getParent(), ".mediaserver-", ".tmp");
        try {
            Files.write(tmp, bytes);
            ensureExecutable(tmp, windows);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(hashFile, digest + "\n", StandardCharsets.UTF_8);
        } finally {
            deleteQuietly(tmp);
        }
        ensureExecutable(target, windows);
        return target;
    }

    private static void ensureExecutable(Path file, boolean windows) throws IOException {
        if (windows) {
            file.toFile().setExecutable(true, true);
            return;
        }
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ex) {
            file.toFile().setExecutable(true, true);
        }
    }

    private static void setOwnerOnlyDir(Path dir, boolean windows) {
        if (windows) return;
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    private static void writePrivateFile(Path file, String content, boolean windows) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (windows) {
            Files.write(file, bytes);
            return;
        }
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(file, bytes);
        } catch (UnsupportedOperationException ex) {
            Files.write(file, bytes);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String generateSecret() {
        byte[] buf = new byte[24];
        RANDOM.nextBytes(buf);
        return HEX.formatHex(buf);
    }

    private static int allocateFreeTcpPort(int avoidMin, int avoidMax, int avoidPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int fallback = -1;
        for (int attempt = 0; attempt < 24; attempt++) {
            try (ServerSocket socket = new ServerSocket(0, 1, loopback)) {
                int port = socket.getLocalPort();
                if (port == avoidPort) continue;
                fallback = port;
                if (port < avoidMin || port > avoidMax) return port;
            }
        }
        if (fallback > 0) return fallback;
        throw new IOException("Unable to allocate free loopback TCP port for embedded ZLM");
    }

    private static int allocateFreeUdpAndTcpPort(int avoidMin, int avoidMax, int avoidPort) throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int fallback = -1;
        for (int attempt = 0; attempt < 24; attempt++) {
            try (ServerSocket tcp = new ServerSocket(0, 1, loopback)) {
                int port = tcp.getLocalPort();
                if (port == avoidPort) continue;
                try (DatagramSocket udp = new DatagramSocket(port, loopback)) {
                    fallback = port;
                    if (port < avoidMin || port > avoidMax) return port;
                } catch (IOException busy) {
                    // try next port
                }
            }
        }
        if (fallback > 0) return fallback;
        throw new IOException("Unable to allocate free loopback RTP port for embedded ZLM");
    }

    private static void stopProcess(Process proc) {
        if (proc == null) return;
        try {
            if (proc.isAlive()) {
                proc.destroy();
                if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    proc.waitFor(2, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private static String readLogTail(Path logFile, int maxLines) {
        if (logFile == null || !Files.isRegularFile(logFile)) return "";
        try {
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - maxLines);
            String joined = String.join(" / ", lines.subList(from, lines.size()));
            return joined.replaceAll("(?i)(secret=)[^&\\s\"']+", "$1REDACTED");
        } catch (IOException ignored) {
            return "";
        }
    }

    private static void validatePortOrAuto(int port, String name) {
        if (port != 0 && (port < 1024 || port > 65535)) {
            throw new IllegalArgumentException(name + " must be 0 (auto) or in 1024..65535");
        }
    }

    private static int[] parsePortRange(String range) {
        if (range == null || !range.matches("[0-9]{4,5}-[0-9]{4,5}")) {
            throw new IllegalArgumentException("Invalid zlm rtpPortRange (expected min-max, e.g. 30000-35000): " + range);
        }
        String[] parts = range.split("-", 2);
        int min = Integer.parseInt(parts[0]);
        int max = Integer.parseInt(parts[1]);
        if (min < 1024 || max > 65535 || min > max) {
            throw new IllegalArgumentException("Invalid zlm rtpPortRange bounds: " + range);
        }
        return new int[]{min, max};
    }

    private static void validatePortRange(String range) {
        parsePortRange(range);
    }

    private static int parsePort(String raw, int fallback, String name) {
        if (raw == null || raw.isBlank()) return fallback;
        int val = parseInt(raw, fallback, name);
        validatePortOrAuto(val, name);
        return val;
    }

    private static int parseInt(String raw, int fallback, String name) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + name + ": " + raw);
        }
    }

    private static Path parsePath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Path.of(raw.strip());
    }
}
