package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerActivationRegressionTest extends PeerConfigFixture {
    @ParameterizedTest
    @CsvSource({"GB_UPPER,true", "GB_LOWER,true", "GB_UPPER,false", "GB_LOWER,false"})
    void keepingProjectedLegacyDigestOnRenameSurvivesRestart(String role, boolean fixed) throws Exception {
        open();
        var cfg = upper().put("role", role);
        cfg.remove("gbId");
        if (fixed) cfg.set("network", network("127.0.0.1", 15100));
        String id = create(cfg);
        power(id, "START");
        ObjectNode read = (ObjectNode) peer(id).path("saved").deepCopy();
        read.remove(List.of("passwordConfigured", "credentialReady"));
        read.put("name", "改名").put("autoStart", false);
        if (!fixed) read.putObject("network").put("mode", "SHARED_IP");
        if ("GB_LOWER".equals(role)) {
            read.putArray("uppers");
            read.putArray("sharedSources");
        }
        assertThatCode(() -> success(change(id, edit(read, "NOW")))).doesNotThrowAnyException();
        assertThat(peer(id).at("/active/name").asText()).isEqualTo("改名");
        assertThat(service.generation(SCENE, id)).isOne();
        assertThat(peer(id).at("/saved/credentialReady").asBoolean()).isTrue();
        assertThat(peer(id).at("/saved/passwordConfigured").asBoolean(true)).isFalse();
        open();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
        assertThatThrownBy(() -> change(id, edit(read.deepCopy().put("realm", "different.example"), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThatThrownBy(() -> change(id, edit(read.deepCopy().put("clearPassword", true), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
    }

    private Path openWithAlias() throws Exception {
        Path file = Files.writeString(dir.resolve("owner"), SECRET);
        properties.setProperty("v2.credential.owner.scope", "LOCAL");
        properties.setProperty("v2.credential.owner.passwordFile", file.toString());
        open();
        return file;
    }

    @Test
    void replacingAnUnavailableAliasWithAnExplicitPasswordCanRestart() throws Exception {
        Path alias = openWithAlias();
        String id = create(upper().put("credentialRef", "owner"));
        power(id, "START");
        Files.delete(alias);
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> change(id, edit(upper().put("credentialRef", "owner").put("password", ROTATED), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        success(change(id, edit(upper().put("password", ROTATED), "NOW")));
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
        assertThat(gateway.generations).containsExactly(1L, 2L);
        assertThat(peer(id).at("/status/credentialReady").asBoolean()).isTrue();
        assertThat(peer(id).path("active").has("credentialRef")).isFalse();
        assertThat(peer(id).toString()).doesNotContain(SECRET, ROTATED);
        open();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
    }

    @Test
    void failedApplyRestoresTheSecretFromLaunchEvenAfterAliasRotation() throws Exception {
        Path alias = openWithAlias();
        String id = create(upper().put("credentialRef", "owner"));
        power(id, "START");
        success(change(id, edit(upper().put("password", ROTATED), "LATER")));
        Files.writeString(alias, "changed-file");
        gateway.failNext = true;
        var result = change(id, obj().put("action", "APPLY").put("revision", 2));
        assertThat(result.path("effect").asText()).isEqualTo("ROLLED_BACK");
        assertThat(gateway.generations).containsExactly(1L, 2L, 3L);
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("READY");
        assertThat(result.toString() + peer(id)).doesNotContain(SECRET, ROTATED, "changed-file");
        power(id, "RESTART");
        assertThat(gateway.last().secret()).isEqualTo("changed-file");
    }

    @Test
    void settingsRollbackRestoresEarlierPeersFromTheirLaunchesAndExactPorts() throws Exception {
        Path alias = openWithAlias();
        String first = create(upper().put("credentialRef", "owner"));
        String second = create(upper().put("gbId", "31011500002000000042").put("password", ROTATED));
        power(first, "START");
        power(second, "START");
        var original = app.ports().listPorts(null, null, null);
        Files.writeString(alias, "changed-file");
        gateway.whileStarting = () -> {
            if (gateway.effective.at("/network/sipPort").asInt() >= 21200
                    && !"31011500002000000041".equals(gateway.effective.path("gbId").asText())) {
                throw new IllegalStateException("second listener unavailable");
            }
        };
        var settings = SettingsService.defaultSettings().put("portFirst", 21200).put("portLast", 21205);
        assertThatThrownBy(() -> service.rebindInheritingPeers(settings)).isInstanceOf(V2Exception.class);
        assertThat(peer(first).at("/status/state").asText()).isEqualTo("READY");
        assertThat(peer(second).at("/status/state").asText()).isEqualTo("READY");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(original);
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOW", "APPLY", "RESTART"})
    void failedActivationAndFailedRecoveryExposeTheUnrestoredListenerAndAllowRetry(String action) throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        power(id, "START");
        gateway.whileStarting = () -> { throw new IllegalStateException(ROTATED); };
        var result = switch (action) {
            case "APPLY" -> {
                success(change(id, edit(upper().put("password", ROTATED), "LATER")));
                yield change(id, obj().put("action", "APPLY").put("revision", 2));
            }
            case "RESTART" -> request("peerPower", id, obj().put("action", "RESTART"));
            default -> change(id, edit(upper().put("password", ROTATED), "NOW"));
        };
        assertThat(result.path("state").asText()).isEqualTo("FAILED");
        assertThat(result.path("effect").asText()).isIn("PARTIAL", "UNKNOWN");
        assertThat(result.at("/results/0/effect")).isEqualTo(result.path("effect"));
        assertThat(result.at("/issue/code").asText()).isEqualTo("RESTORE_FAILED");
        assertThat(result.at("/cleanup/restored").asText()).isEqualTo("FAILED");
        assertThat(result.at("/cleanup/remaining/0/target/id").asText()).isEqualTo(id);
        assertThat(result.at("/cleanup/remaining/0/after").asText()).isEqualTo("FAILED");
        var current = peer(id);
        assertThat(current.path("applyState").asText()).isNotEqualTo("ROLLED_BACK");
        assertThat(current.at("/status/issue/code").asText()).isEqualTo("RESTORE_FAILED");
        assertThat(current.at("/status/state").asText()).isEqualTo("FAILED");
        assertThat(current.at("/status/listenAddress").isMissingNode()).isTrue();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        assertThat(result.toString() + current).doesNotContain(SECRET, ROTATED);
        gateway.whileStarting = null;
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(gateway.generations).containsExactly(1L, 2L, 3L, 4L);
        assertThat(peer(id).at("/status/issue").isMissingNode()).isTrue();
        if ("APPLY".equals(action)) {
            success(change(id, obj().put("action", "APPLY").put("revision", 2)));
            assertThat(gateway.last().secret()).isEqualTo(ROTATED);
        }
    }
}
