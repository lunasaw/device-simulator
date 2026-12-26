package io.github.lunasaw.devicesimulator.v2.peer;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerPlanIntegrityTest extends PeerConfigFixture {
    @Test
    void applyingWhileStoppedStillInvalidatesConfigurationAndDeletionPlansAtTheSameSavedRevision() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        success(change(id, edit(upper().put("password", ROTATED), "LATER")));
        var edit = edit(upper().put("name", "此前预览"), "NOW");
        String plan = request("configurePeer", id, edit, 2L, null, false).required("planId").asText();
        var delete = obj().put("confirm", "DELETE");
        String deletePlan = request("deletePeer", id, delete, 2L, null, false).required("planId").asText();
        success(change(id, obj().put("action", "APPLY").put("revision", 2)));
        assertThat(peer(id).path("revision").asLong()).isEqualTo(2L);
        assertThat(peer(id).path("activeRevision").asLong()).isEqualTo(2L);
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("STOPPED");
        assertThatThrownBy(() -> request("configurePeer", id, edit, 2L, plan, false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("STALE_PLAN");
        assertThatThrownBy(() -> request("deletePeer", id, delete, 2L, deletePlan, true))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("STALE_PLAN");
        assertThat(gateway.launches).isEmpty();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
    }

    @Test
    void failedStartupIsVisibleAndRetryClearsOnlyTheFailedGeneration() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        gateway.failNext = true;
        var op = request("peerPower", id, obj().put("action", "START"));
        assertThat(op.path("state").asText()).isEqualTo("FAILED");
        var failed = peer(id).path("status");
        assertThat(failed.path("state").asText()).isEqualTo("FAILED");
        assertThat(failed.at("/issue/code").asText()).isEqualTo("APPLY_FAILED");
        assertThat(failed.path("generation").asLong()).isOne();
        assertThat(failed.toString()).doesNotContain(SECRET, ROTATED);
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        power(id, "START");
        var ready = peer(id).path("status");
        assertThat(ready.path("state").asText()).isEqualTo("READY");
        assertThat(ready.has("issue")).isFalse();
        assertThat(ready.path("generation").asLong()).isEqualTo(2L);
    }

    @Test
    void aSharedListenerCannotSilentlyBecomeAnUnsharedSocket() {
        open();
        var network = network("127.0.0.1", 16503).put("mode", "SHARED_LISTENER").put("listenerId", "shared");
        assertThatThrownBy(() -> create(upper().set("network", network)))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        assertThat(gateway.launches).isEmpty();
        assertThat(service.countPeers(SCENE)).isZero();
    }

    @Test
    void changingAnUnrelatedSettingDoesNotRebindOrReauthenticateAnExplicitListener() throws Exception {
        var alias = Files.writeString(dir.resolve("one"), SECRET);
        properties.setProperty("v2.credential.first.scope", "LOCAL");
        properties.setProperty("v2.credential.first.passwordFile", alias.toString());
        open();
        String id = create(upper().put("credentialRef", "first").put("version", "2016")
                .set("network", network("127.0.0.1", 16504)));
        power(id, "START");
        Files.delete(alias);
        var settings = SettingsService.defaultSettings().put("logLevel", "ERROR");
        assertThatCode(() -> service.rebindInheritingPeers(settings)).doesNotThrowAnyException();
        assertThat(gateway.generations).containsExactly(1L);
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> power(id, "RESTART")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThat(gateway.stops).isEmpty();
    }
}
