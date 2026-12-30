package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmbeddedZlmServerTest {

    @Test
    void detectsPlatformAcrossOperatingSystemsAndArchitectures() {
        var macArm = EmbeddedZlmServer.Platform.detect("Mac OS X", "aarch64");
        assertThat(macArm.id()).isEqualTo("darwin-aarch64");
        assertThat(macArm.binaryName()).isEqualTo("MediaServer");
        assertThat(macArm.resourceCandidates()).containsExactly(
                "media/darwin-aarch64/MediaServer",
                "media/darwin-arm64/MediaServer"
        );
        assertThat(macArm.configCandidates()).containsExactly(
                "media/darwin-aarch64/config.ini",
                "media/darwin-arm64/config.ini",
                "media/config.ini"
        );

        var linuxX64 = EmbeddedZlmServer.Platform.detect("Linux", "amd64");
        assertThat(linuxX64.id()).isEqualTo("linux-amd64");
        assertThat(linuxX64.resourceCandidates()).containsExactly(
                "media/linux-amd64/MediaServer",
                "media/linux-x86_64/MediaServer"
        );

        var linuxArm = EmbeddedZlmServer.Platform.detect("Linux", "arm64");
        assertThat(linuxArm.id()).isEqualTo("linux-aarch64");
        assertThat(linuxArm.resourceCandidates()).contains("media/linux-aarch64/MediaServer");

        var winX64 = EmbeddedZlmServer.Platform.detect("Windows 11", "x86_64");
        assertThat(winX64.id()).isEqualTo("windows-amd64");
        assertThat(winX64.binaryName()).isEqualTo("MediaServer.exe");
        assertThat(winX64.isWindows()).isTrue();
        assertThat(winX64.resourceCandidates()).contains("media/windows-amd64/MediaServer.exe");
    }

    @Test
    void bundledConfigTemplateIsSanitized() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("media/config.ini")) {
            assertThat(in).as("src/main/resources/media/config.ini").isNotNull();
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(content).contains("secret=\n");
            assertThat(content).doesNotContain("127.0.0.1:8081");
            assertThat(content).contains("[hook]\n");
            assertThat(content).contains("enable=0");
            assertThat(content).doesNotContain("port=443");
            assertThat(content).doesNotContain("sslport=443");
            assertThat(content).doesNotContain("port=554");
        }
    }

    @Test
    void renderConfigUpdatesSectionScopedKeysAndClearsHooks() {
        String template = """
                [api]
                apiDebug=1
                secret=old-secret
                [general]
                mediaServerId=old
                [hook]
                enable=1
                on_http_access=http://127.0.0.1:8081/hook
                [http]
                port=8082
                sslport=443
                [rtp_proxy]
                port=10000
                port_range=30000-35000
                [rtsp]
                port=554
                sslport=0
                """;
        String rendered = EmbeddedZlmServer.renderConfig(template, 18082, 20001, "31000-32000", "ephemeral-secret", "ds-test");
        assertThat(rendered).contains("apiDebug=0\n");
        assertThat(rendered).contains("secret=ephemeral-secret\n");
        assertThat(rendered).doesNotContain("old-secret");
        assertThat(rendered).contains("mediaServerId=ds-test\n");
        assertThat(rendered).contains("enable=0\n");
        assertThat(rendered).contains("on_http_access=\n");
        assertThat(rendered).doesNotContain("127.0.0.1:8081");
        assertThat(rendered).contains("[http]\nport=18082\nsslport=0\n");
        assertThat(rendered).contains("[rtp_proxy]\nport=20001\nport_range=31000-32000\n");
        assertThat(rendered).contains("[rtsp]\nport=0\nsslport=0\n");
        assertThat(rendered).contains("[shell]\nport=0\n");
    }

    @Test
    void isolatesDemoPortsFromThePlatformAndSipPool() throws IOException {
        var publish = EmbeddedZlmServer.LoopbackPublish.allocate(Path.of("/opt/homebrew/bin/ffmpeg"));
        var options = publish.options();
        assertThat(options.rtpPortRange()).isEqualTo("33000-33063");
        assertThat(List.of(publish.rtspPort(), options.httpPort(), options.rtpPort()))
                .doesNotHaveDuplicates().allMatch(port -> port > 46063);
        assertThat(EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.REQUIRED).rtpPortRange())
                .isEqualTo("30000-35000");
    }

    @Test
    void localPublishIsOptInAndConfinedToLoopback() {
        String template = "[general]\nlisten_ip=::\n[rtsp]\nport=554\n[ffmpeg]\nbin=/usr/bin/ffmpeg\n";
        var publish = new EmbeddedZlmServer.LoopbackPublish(18282, Path.of("/opt/homebrew/bin/ffmpeg"));
        String rendered = EmbeddedZlmServer.renderConfig(template, 18082, 20001,
                "31000-32000", "ephemeral-secret", "ds-test", publish);
        assertThat(rendered).contains("listen_ip=127.0.0.1\n", "[rtsp]\nport=18282\n",
                "bin=/opt/homebrew/bin/ffmpeg\n", "enable_hls=0\n", "enable_hls_fmp4=0\n");
        assertThat(rendered).contains("snap=%s -xerror -rtsp_transport tcp -err_detect explode",
                "-skip_frame nokey", "-frames:v 1");
        assertThatThrownBy(() -> new EmbeddedZlmServer.LoopbackPublish(554, publish.ffmpeg()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void optionResolutionRespectsDefaultsOverridesAndExternalZlm() {
        var defaultAuto = EmbeddedZlmServer.Options.fromProperties(new Properties(), EmbeddedZlmServer.Mode.AUTO);
        assertThat(defaultAuto.mode()).isEqualTo(EmbeddedZlmServer.Mode.AUTO);

        var externalProps = new Properties();
        externalProps.setProperty("v2.zlm.apiUrl", "http://127.0.0.1:8082");
        assertThat(EmbeddedZlmServer.Options.fromProperties(externalProps, EmbeddedZlmServer.Mode.AUTO).mode())
                .isEqualTo(EmbeddedZlmServer.Mode.DISABLED);

        var builtinProps = new Properties();
        builtinProps.setProperty("v2.media.engine", "builtin");
        assertThat(EmbeddedZlmServer.Options.fromProperties(builtinProps, EmbeddedZlmServer.Mode.AUTO).mode())
                .isEqualTo(EmbeddedZlmServer.Mode.DISABLED);

        var envRequired = EmbeddedZlmServer.Options.fromEnvironment(
                Map.of("DS_ZLM_EMBEDDED", "1", "DS_ZLM_HTTP_PORT", "18082", "DS_ZLM_RTP_PORT", "19000"),
                EmbeddedZlmServer.Mode.DISABLED);
        assertThat(envRequired.mode()).isEqualTo(EmbeddedZlmServer.Mode.REQUIRED);
        assertThat(envRequired.httpPort()).isEqualTo(18082);
        assertThat(envRequired.rtpPort()).isEqualTo(19000);

        assertThatThrownBy(() -> EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.AUTO).withMediaIp("0.0.0.0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.AUTO).withHttpPort(80))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void autoFallsBackCleanlyWhenPlatformBinaryIsAbsentWhileRequiredFailsFast(@TempDir Path dir) throws Exception {
        var linuxPlatform = EmbeddedZlmServer.Platform.detect("Linux", "amd64");
        EmbeddedZlmServer.ResourceOpener missingBinary = path ->
                "media/config.ini".equals(path)
                        ? new ByteArrayInputStream("[http]\nport=0\n".getBytes(StandardCharsets.UTF_8))
                        : null;

        try (var zlm = EmbeddedZlmServer.start(dir, EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.AUTO),
                linuxPlatform, missingBinary, (cmd, cwd, log) -> { throw new AssertionError("must not start"); },
                (uri, secret) -> true)) {
            assertThat(zlm.isRunning()).isFalse();
            assertThat(zlm.inactiveReason()).contains("linux-amd64");
            Properties target = new Properties();
            zlm.applyTo(target);
            assertThat(target).isEmpty();
        }

        assertThatThrownBy(() -> EmbeddedZlmServer.start(dir,
                EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.REQUIRED),
                linuxPlatform, missingBinary, (cmd, cwd, log) -> mock(Process.class), (uri, secret) -> true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("media/linux-amd64/MediaServer");
    }

    @Test
    void startExtractsBinaryInjectsPropertiesRedactsSecretAndCleansUpOnClose(@TempDir Path dir) throws Exception {
        var platform = EmbeddedZlmServer.Platform.detect("Linux", "amd64");
        byte[] fakeBinary = "fake-mediaserver-binary-bytes".getBytes(StandardCharsets.UTF_8);
        String fakeConfig = "[api]\nsecret=\n[http]\nport=0\n[rtp_proxy]\nport=0\n";
        EmbeddedZlmServer.ResourceOpener opener = path -> switch (path) {
            case "media/linux-amd64/MediaServer" -> new ByteArrayInputStream(fakeBinary);
            case "media/config.ini" -> new ByteArrayInputStream(fakeConfig.getBytes(StandardCharsets.UTF_8));
            default -> null;
        };

        AtomicBoolean alive = new AtomicBoolean(true);
        Process mockProc = mock(Process.class);
        when(mockProc.isAlive()).thenAnswer(inv -> alive.get());
        when(mockProc.pid()).thenReturn(42424L);
        when(mockProc.waitFor(5, TimeUnit.SECONDS)).thenAnswer(inv -> {
            alive.set(false);
            return true;
        });

        List<String> capturedCmd = new ArrayList<>();
        Path[] capturedConfig = new Path[1];
        String[] probedSecret = new String[1];

        try (var zlm = EmbeddedZlmServer.start(
                dir,
                EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.REQUIRED).withStartupTimeout(Duration.ofSeconds(2)),
                platform,
                opener,
                (cmd, cwd, log) -> {
                    capturedCmd.addAll(cmd);
                    capturedConfig[0] = Path.of(cmd.get(cmd.indexOf("-c") + 1));
                    return mockProc;
                },
                (uri, secret) -> {
                    probedSecret[0] = secret;
                    return uri.toString().startsWith("http://127.0.0.1:") && secret.length() == 48;
                })) {
            assertThat(zlm.isRunning()).isTrue();
            assertThat(zlm.pid()).isEqualTo(42424L);
            assertThat(zlm.toString()).doesNotContain(probedSecret[0]).contains("secret=REDACTED");
            assertThat(capturedCmd).contains("-c", "--log-dir", "--affinity", "0");
            assertThat(Files.isRegularFile(capturedConfig[0])).isTrue();
            assertThat(Files.readString(capturedConfig[0])).contains("secret=" + probedSecret[0]);
            assertThat(Files.getPosixFilePermissions(capturedConfig[0]))
                    .isEqualTo(PosixFilePermissions.fromString("rw-------"));

            Properties props = new Properties();
            zlm.applyTo(props);
            assertThat(props.getProperty("v2.media.engine")).isEqualTo("zlm");
            assertThat(props.getProperty("v2.zlm.apiUrl")).isEqualTo(zlm.apiUrl());
            assertThat(props.getProperty("v2.zlm.secret")).isEqualTo(probedSecret[0]);
            assertThat(props.getProperty("v2.zlm.mediaIp")).isEqualTo("127.0.0.1");

            // Must satisfy DeploymentPolicy validation cleanly
            var resolved = ZlmMediaBridge.resolveConfig(new DeploymentPolicy(props), props);
            assertThat(resolved.apiBaseUri().toString()).isEqualTo(zlm.apiUrl());
        }

        verify(mockProc).destroy();
        assertThat(Files.exists(capturedConfig[0])).isFalse();
    }

    @Test
    void bundledMediaServerStartsRespondsToZlmBridgeAndStopsCleanly(@TempDir Path dir) throws Exception {
        var current = EmbeddedZlmServer.Platform.detect();
        boolean hasBundledBinary = current.resourceCandidates().stream()
                .anyMatch(p -> getClass().getClassLoader().getResource(p) != null);
        Assumptions.assumeTrue(hasBundledBinary, "No bundled MediaServer binary for " + current.id());

        long spawnedPid;
        Path runtimeConfig;
        try (var zlm = EmbeddedZlmServer.start(dir, EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.REQUIRED))) {
            assertThat(zlm.isRunning()).isTrue();
            spawnedPid = zlm.pid();
            runtimeConfig = zlm.runtimeDir().resolve("config.ini");
            assertThat(Files.isRegularFile(runtimeConfig)).isTrue();
            assertThat(spawnedPid).isGreaterThan(0);

            Properties props = new Properties();
            zlm.applyTo(props);
            DeploymentPolicy policy = new DeploymentPolicy(props);
            ZlmMediaBridge bridge = new ZlmMediaBridge(policy);
            ZlmMediaBridge.ZlmConfig cfg = ZlmMediaBridge.resolveConfig(policy, props);

            String streamId = ZlmMediaBridge.buildStreamId("inst-test", "run-test", "S1", "M1", 1L);
            var open = bridge.openRtpServer(cfg, "inst-test", "run-test", "S1", "M1", 1L,
                    streamId, ZlmMediaBridge.TCP_MODE_UDP, "127.0.0.1", 123456789L);
            assertThat(open.ok()).as("openRtpServer: %s", open.safeMessage()).isTrue();
            assertThat(open.ownedStream().allocatedPort()).isBetween(1024, 65535);

            var rtpInfo = bridge.getRtpInfo(cfg, streamId);
            assertThat(rtpInfo.ok()).isTrue();

            var closed = bridge.closeRtpServer(cfg, open.ownedStream());
            assertThat(closed.released()).isTrue();
        }

        // Verify the MediaServer child process exited cleanly and secret config was removed
        assertThat(Files.exists(runtimeConfig)).isFalse();
        assertThat(ProcessHandle.of(spawnedPid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }
}
