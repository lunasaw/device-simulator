package io.github.lunasaw.devicesimulator.v2.peer;

import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import org.junit.jupiter.api.Test;

import java.net.BindException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerListenerRecoveryTest extends PeerConfigFixture {
    @Test
    void busyAutomaticSocketIsReassignedOnceAndOnlyTheSuccessfulListenerIsPublished() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        var attempts = new ArrayList<Integer>();
        gateway.whileStarting = () -> {
            int port = gateway.effective.at("/network/sipPort").asInt();
            attempts.add(port);
            if (attempts.size() == 1) {
                throw new DeviceProtocolGateway.ListenerPortInUse("sipPort", port, new BindException("busy " + ROTATED));
            }
            gateway.actualPort = port;
        };
        power(id, "START");
        assertThat(attempts).hasSize(2).doesNotHaveDuplicates();
        assertThat(gateway.generations).containsExactly(1L, 2L);
        assertThat(peer(id).at("/status/generation").asLong()).isEqualTo(2L);
        assertThat(peer(id).at("/status/listenAddress/port").asInt()).isEqualTo(attempts.get(1));
        assertThat(app.ports().listPorts(null, attempts.get(0), null)).isEmpty();
        assertThat(app.ports().listPorts(null, null, null)).singleElement()
                .satisfies(port -> assertThat(port.path("state").asText()).isEqualTo("LISTENING"));
    }

    @Test
    void fixedSocketIsNeverSilentlyMovedAndAnUnrelatedBindFailureIsNotRetried() throws Exception {
        open();
        String id = create(upper().set("network", network("127.0.0.1", 16500)));
        gateway.whileStarting = () -> {
            throw new IllegalStateException("busy " + ROTATED, new BindException());
        };
        var response = request("peerPower", id, obj().put("action", "START"));
        assertThat(response.path("state").asText()).isEqualTo("FAILED");
        assertThat(response.toString()).doesNotContain(ROTATED);
        assertThat(gateway.generations).containsExactly(1L);
        assertThat(peer(id).at("/status/listenAddress").isMissingNode()).isTrue();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        String automatic = create(upper().put("gbId", "31011500002000000046"));
        gateway.whileStarting = () -> {
            throw new DeviceProtocolGateway.ListenerPortInUse("otherPort", 16500, new BindException());
        };
        assertThat(request("peerPower", automatic, obj().put("action", "START")).path("state").asText()).isEqualTo("FAILED");
        assertThat(gateway.generations).containsExactly(1L, 1L);
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @Test
    void missingSecretDuringAutoStartLeavesOtherPeersAndControlPlaneUsable() throws Exception {
        open();
        String first = create(upper().put("password", SECRET).put("autoStart", true));
        String other = create(upper().put("gbId", "31011500002000000047").put("autoStart", true));
        var key = dir.resolve("state/.ds2-peer-secrets/key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        open();
        var state = peer(first).path("status");
        assertThat(state.path("state").asText()).isEqualTo("FAILED");
        assertThat(state.at("/issue/code").asText()).isEqualTo("MISSING_REFERENCE");
        assertThat(state.path("credentialReady").asBoolean(true)).isFalse();
        assertThat(state.toString()).doesNotContain(SECRET, key.toString());
        assertThat(peer(other).at("/status/state").asText()).isEqualTo("READY");
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        power(first, "START");
        assertThat(peer(first).at("/status/issue").isMissingNode()).isTrue();
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
    }

    @Test
    void legacyAliasWorksOnlyForExistingLoopbackSemanticsAndNeverForNewPolicies() throws Exception {
        properties.setProperty("v2.allowOpenRegistration", "true");
        properties.setProperty("v2.allowPrivate", "true");
        open();
        var legacy = upper().put("credentialRef", "gb-local-default");
        String id = create(legacy);
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
        assertThatThrownBy(() -> create(legacy.deepCopy().put("authMode", "DIGEST"))).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        legacy.set("network", network("0.0.0.0", 16501).put("advertisedIp", "192.168.1.9"));
        assertThatThrownBy(() -> create(legacy)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
    }

    @Test
    void lowerCannotUseLegacyCredentialsAfterClearingOrCopyingAnExplicitPassword() throws Exception {
        open();
        var cfg = obj().put("source", "LOCAL").put("role", "GB_LOWER").put("name", "新下级");
        String id = create(cfg.deepCopy().put("password", SECRET));
        assertThatThrownBy(() -> change(id, edit(cfg.deepCopy().put("clearPassword", true), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        String scene = success(request("createScene", null, obj().put("name", "复制下级").put("template", "EMPTY")))
                .required("sceneId").asText();
        String cloned = service.copyScenePeers(SCENE, scene).get(id);
        assertThat(service.getPeer(scene, cloned).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> service.startScenePeers(scene)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
    }

    @Test
    void stoppedListenerPrefersItsLastPortAndSettingsRebindUsesTheNewRange() throws Exception {
        open();
        String id = create(upper());
        power(id, "START");
        int port = peer(id).at("/status/listenAddress/port").asInt();
        power(id, "STOP");
        power(id, "START");
        assertThat(peer(id).at("/status/listenAddress/port").asInt()).isEqualTo(port);
        var settings = SettingsService.defaultSettings().put("portFirst", 21201).put("portLast", 21205);
        service.rebindInheritingPeers(settings);
        assertThat(peer(id).at("/status/listenAddress/port").asInt()).isBetween(21201, 21205);
        assertThat(app.ports().listPorts(null, port, null)).isEmpty();
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
    }

    @Test
    void deploymentOverrideOfBuiltinCannotMasqueradeAsAnAvailableLegacyAlias() {
        properties.setProperty("v2.credential.gb-local-default.scope", "LOCAL");
        properties.setProperty("v2.credential.gb-local-default.passwordFile", dir.resolve("missing").toString());
        open();
        assertThatThrownBy(() -> create(upper().put("credentialRef", "gb-local-default")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        var credentials = new DeploymentPolicy(properties);
        assertThat(credentials.hasReadyCredential("gb-local-default")).isFalse();
    }
}
