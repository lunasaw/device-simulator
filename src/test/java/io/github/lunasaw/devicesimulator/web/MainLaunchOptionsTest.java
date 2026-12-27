package io.github.lunasaw.devicesimulator.web;

import io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MainLaunchOptionsTest {

    @Test
    void enablesEmbeddedZlmByDefaultWhenV2IsEnabled() {
        var opts = Main.LaunchOptions.parse(new String[0], Map.of("DS_V2_ENABLED", "1"));
        assertThat(opts.v2Enabled()).isTrue();
        assertThat(opts.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.AUTO);
        assertThat(opts.httpPort()).isEqualTo(18090);

        var cliV2 = Main.LaunchOptions.parse(new String[]{"--v2", "--port", "18095"}, Map.of());
        assertThat(cliV2.v2Enabled()).isTrue();
        assertThat(cliV2.httpPort()).isEqualTo(18095);
        assertThat(cliV2.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.AUTO);
    }

    @Test
    void keepsEmbeddedZlmDisabledForLegacyConsoleUnlessRequested() {
        var legacy = Main.LaunchOptions.parse(new String[0], Map.of("DS_SINGLE_DEMO", "1"));
        assertThat(legacy.v2Enabled()).isFalse();
        assertThat(legacy.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.DISABLED);

        var explicit = Main.LaunchOptions.parse(new String[]{"--zlm", "--zlm-port=18082", "--zlm-rtp-port", "19000"}, Map.of());
        assertThat(explicit.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.REQUIRED);
        assertThat(explicit.zlmOptions().httpPort()).isEqualTo(18082);
        assertThat(explicit.zlmOptions().rtpPort()).isEqualTo(19000);
    }

    @Test
    void supportsDisablingOrSwitchingToExternalZlm() {
        var disabledCli = Main.LaunchOptions.parse(new String[]{"--no-zlm"}, Map.of("DS_V2_ENABLED", "1"));
        assertThat(disabledCli.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.DISABLED);

        var disabledEnv = Main.LaunchOptions.parse(new String[]{"--v2"}, Map.of("DS_ZLM_EMBEDDED", "0"));
        assertThat(disabledEnv.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.DISABLED);

        var external = Main.LaunchOptions.parse(new String[0], Map.of(
                "DS_V2_ENABLED", "1",
                "DS_ZLM_API_URL", "http://127.0.0.1:8082",
                "DS_ZLM_SECRET", "ext-secret"
        ));
        assertThat(external.zlmOptions().mode()).isEqualTo(EmbeddedZlmServer.Mode.DISABLED);
        assertThat(external.externalZlmApiUrl()).isEqualTo("http://127.0.0.1:8082");

        assertThatThrownBy(() -> Main.LaunchOptions.parse(new String[]{"--unknown-flag"}, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void simulatorCliCheckValidatesZlmOptionsWithoutLaunching(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("local.properties");
        Files.writeString(cfg, """
                controlPort=0
                devices=D1
                device.D1.kind=IPC
                device.D1.name=TestCam
                device.D1.onvifTarget=local
                onvif.local.bind=127.0.0.1
                onvif.local.channel=C1
                """);

        int ok = SimulatorCli.execute(new String[]{"check", "--config", cfg.toString(), "--no-zlm", "--json"});
        assertThat(ok).isEqualTo(0);

        int okWithPort = SimulatorCli.execute(new String[]{"check", "--config", cfg.toString(), "--zlm-port", "18082", "--json"});
        assertThat(okWithPort).isEqualTo(0);

        int conflict = SimulatorCli.execute(new String[]{"check", "--config", cfg.toString(), "--zlm", "--no-zlm", "--json"});
        assertThat(conflict).isEqualTo(2);
    }
}
