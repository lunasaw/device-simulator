package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerRecoveryTest extends PeerConfigFixture {
    private static ObjectNode external() {
        return upper().put("source", "EXTERNAL").put("targetRef", "permitted");
    }

    @Test
    void importAcceptsOnlyPortableAliasRecordsAndNoCredentialMutations() {
        properties.setProperty("gb.permitted.host", "127.0.0.1");
        open();
        var entries = StrictJson.arr();
        ObjectNode item = entries.addObject().put("peerId", "old1");
        ObjectNode cfg = external();
        item.set("config", cfg);
        assertThatCode(() -> service.validateImport(entries)).doesNotThrowAnyException();
        assertThatCode(() -> service.validateImport(StrictJson.arr().add(cfg))).doesNotThrowAnyException();
        cfg.put("password", SECRET);
        assertThatThrownBy(() -> service.validateImport(entries)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("INVALID_INPUT");
        cfg.remove("password");
        cfg.put("credentialRef", "missing");
        assertThatThrownBy(() -> service.validateImport(entries)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        cfg.remove("credentialRef");
        cfg.put("targetRef", "missing");
        assertThatThrownBy(() -> service.validateImport(entries)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("TARGET_DENIED");
        cfg.remove("targetRef");
        cfg.put("role", "ONVIF_DEVICE");
        cfg.remove("gbId");
        cfg.putObject("address").put("ip", "127.0.0.1").put("port", 8080).put("scheme", "HTTP");
        assertThatThrownBy(() -> service.validateImport(entries)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("INVALID_INPUT");
        assertThat(service.countPeers(SCENE)).isZero();
        assertThat(gateway.launches).isEmpty();
    }

    @Test
    void externalAliasResolutionPrefersLocalValueAndDoesNotRequireAService() throws Exception {
        properties.setProperty("gb.permitted.host", "127.0.0.1");
        properties.setProperty("gb.permitted.passwordFile", Files.writeString(dir.resolve("password"), "alias-value").toString());
        open();
        String id = create(external());
        assertThat(service.resolveExternalGbSecret(id)).isEqualTo("alias-value");
        success(change(id, edit(external().put("password", SECRET), "NOW")));
        assertThat(service.resolveExternalGbSecret(id)).isEqualTo(SECRET);
        assertThat(service.peerActiveConfigById(id).toString()).doesNotContain(SECRET, "alias-value");
        assertThat(peer(id).toString()).doesNotContain(SECRET, "alias-value");
        assertThat(gateway.launches).isEmpty();
        success(change(id, edit(external().put("clearPassword", true), "NOW")));
        assertThat(service.resolveExternalGbSecret(id)).isEqualTo("alias-value");
        Files.delete(dir.resolve("password"));
        assertThatThrownBy(() -> service.resolveExternalGbSecret(id)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
    }

    @Test
    void aliasNeverWidensNetworkPermission() {
        properties.setProperty("gb.permitted.host", "192.0.2.31");
        open();
        assertThatThrownBy(() -> create(external())).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("TARGET_DENIED");
        assertThat(service.countPeers(SCENE)).isZero();
    }

    @Test
    void onlyExplicitLocalAutoStartIsAppliedOnRestartAndRestoreDoesNotReviveAnOldGeneration() throws Exception {
        open();
        String id = create(upper().put("password", SECRET).put("autoStart", true));
        String other = create(upper().put("gbId", "31011500002000000044"));
        open();
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("READY");
        assertThat(peer(other).at("/status/state").asText()).isEqualTo("STOPPED");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        long previous = service.generation(SCENE, id);
        service.stopScenePeers(SCENE);
        service.reloadFromDisk();
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("STOPPED");
        power(id, "START");
        assertThat(service.generation(SCENE, id)).isGreaterThan(previous);
    }

    @Test
    void sceneStartConflictUndoesOnlyThisAttempt() throws Exception {
        open();
        String existing = create(upper().put("gbId", "31011500002000000043"));
        power(existing, "START");
        String first = create(upper().set("network", network("127.0.0.1", 16107)));
        create(upper().put("gbId", "31011500002000000042").set("network", network("127.0.0.1", 16107)));
        assertThatThrownBy(() -> service.startScenePeers(SCENE)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(peer(first).at("/status/state").asText()).isEqualTo("STOPPED");
        assertThat(peer(existing).at("/status/state").asText()).isEqualTo("READY");
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
    }

    @Test
    void upperDefaultsAreReadableAndPolicyChangesRestartOnlyTheSelectedRuntime() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        ObjectNode view = peer(id);
        for (String side : new String[]{"active", "saved"}) {
            assertThat(view.path(side).path("authMode").asText()).isEqualTo("DIGEST");
            assertThat(view.path(side).path("registrationPolicy").asText()).isEqualTo("OPEN");
            assertThat(view.path(side).path("realm").asText()).isEqualTo("3101150000");
        }
        power(id, "START");
        success(change(id, edit(upper().put("responsePolicy", "REJECT_AUTH"), "NOW")));
        assertThat(gateway.effective.path("responsePolicy").asText()).isEqualTo("REJECT_AUTH");
        assertThat(service.generation(SCENE, id)).isEqualTo(2);
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
    }

    @Test
    void staleDeploymentAliasBlocksActivationButCanBeDiscarded() throws Exception {
        var file = Files.writeString(dir.resolve("alias"), "alternative");
        properties.setProperty("v2.credential.owner.scope", "LOCAL");
        properties.setProperty("v2.credential.owner.passwordFile", file.toString());
        open();
        String id = create(upper().put("password", SECRET));
        power(id, "START");
        success(change(id, edit(upper().put("clearPassword", true).put("credentialRef", "owner"), "LATER")));
        ObjectNode apply = obj().put("action", "APPLY").put("revision", 2);
        String plan = request("applyPeer", id, apply, 2L, null, false).required("planId").asText();
        Files.delete(file);
        assertThatThrownBy(() -> request("applyPeer", id, apply, 2L, plan, false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThat(gateway.stops).isEmpty();
        assertThat(peer(id).at("/saved/credentialReady").asBoolean(true)).isFalse();
        assertThat(peer(id).at("/status/credentialReady").asBoolean()).isTrue();
        success(change(id, obj().put("action", "DISCARD").put("revision", 2)));
        assertThat(peer(id).at("/saved/passwordConfigured").asBoolean()).isTrue();
    }

}
