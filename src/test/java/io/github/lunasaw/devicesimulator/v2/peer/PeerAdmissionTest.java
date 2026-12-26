package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerAdmissionTest extends PeerConfigFixture {
    private void denied(ObjectNode cfg, int http, String code) {
        int before = service.countPeers(SCENE);
        assertThatThrownBy(() -> service.createPeer(app.operations(), "denied-" + ++requests, "test", SCENE, cfg))
                .isInstanceOf(V2Exception.class).extracting("httpStatus", "code").containsExactly(http, code);
        assertThat(service.countPeers(SCENE)).isEqualTo(before);
        assertThat(gateway.launches).isEmpty();
    }

    @Test
    void legacyLoopbackUsesDigestAndOpenWithoutACallerSuppliedSecret() throws Exception {
        open();
        String id = create(upper());
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("STOPPED");
        power(id, "START");
        assertThat(gateway.last()).isNotNull();
        assertThat(gateway.last().secret()).isEqualTo(LoopbackProtocolRegistry.DEFAULT_LOCAL_GB_PASSWORD);
        assertThat(gateway.last().allowedGbIds()).isEmpty();
        assertThat(gateway.last().sceneId()).isEqualTo(SCENE);
        assertThat(gateway.last().runId()).isEqualTo("run-upper-1");
        assertThat(gateway.effective.path("realm").asText()).isEqualTo("3101150000");
        assertThat(gateway.effective.path("responsePolicy").asText()).isEqualTo("STANDARD");
        assertThat(gateway.effective.path("registrationPolicy").asText()).isEqualTo("OPEN");
        assertThat(gateway.effective.path("authMode").asText()).isEqualTo("DIGEST");
        assertThat(peer(id).at("/status/passwordConfigured").isBoolean()).isTrue();
        assertThat(peer(id).at("/status/passwordConfigured").asBoolean()).isFalse();
        assertThat(peer(id).at("/status/credentialReady").asBoolean()).isTrue();
    }

    @Test
    void newDigestRequiresASecretAndExplicitlyInvalidAliasNeverFallsBack() {
        open();
        denied(upper().put("authMode", "DIGEST"), 422, "MISSING_REFERENCE");
        denied(upper().put("registrationPolicy", "OPEN"), 422, "MISSING_REFERENCE");
        denied(upper().put("credentialRef", "gone"), 422, "MISSING_REFERENCE");
        denied(upper().put("credentialRef", "gone").put("password", SECRET), 422, "MISSING_REFERENCE");
        denied(upper().put("credentialRef", "onvif-local-default"), 422, "MISSING_REFERENCE");
    }

    @Test
    void noneIsADistinctDeploymentPermission() {
        open();
        denied(upper().put("authMode", "NONE"), 403, "TARGET_DENIED");
    }

    @Test
    void explicitlyAuthorizedNoneForbidsAPasswordAndAnAlias() throws Exception {
        properties.setProperty("v2.allowNoAuth", "true");
        open();
        denied(upper().put("authMode", "NONE").put("password", SECRET), 400, "INVALID_INPUT");
        denied(upper().put("authMode", "NONE").put("credentialRef", "gb-local-default"), 400, "INVALID_INPUT");
        String id = create(upper().put("authMode", "NONE"));
        power(id, "START");
        assertThat(gateway.last()).isNotNull();
        assertThat(gateway.last().secret()).isNull();
        assertThat(gateway.effective.path("registrationPolicy").asText()).isEqualTo("OPEN");
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
    }

    @Test
    void nonLoopbackNeedsSeparateOpenPermissionEvenWithPrivateNetworkAccess() throws Exception {
        properties.setProperty("v2.allowPrivate", "true");
        open();
        ObjectNode cfg = upper().put("password", SECRET);
        cfg.set("network", network("0.0.0.0", 15161).put("advertisedIp", "192.168.0.11"));
        denied(cfg, 403, "TARGET_DENIED");
        properties.setProperty("v2.allowOpenRegistration", "true");
        open();
        denied(upper().set("network", cfg.path("network")), 422, "MISSING_REFERENCE");
        String id = create(cfg);
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(gateway.last().allowedGbIds()).isEmpty();
    }

    @Test
    void explicitOpenDenialAlsoAppliesOnLoopback() {
        properties.setProperty("v2.allowOpenRegistration", "false");
        open();
        denied(upper().put("password", SECRET), 403, "TARGET_DENIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "34", "34020000001320000007,broken", "34020000001320000007,"})
    void missingOrInvalidAllowlistNeverBecomesOpen(String configured) {
        properties.setProperty("v2.allowlist.lab", configured);
        open();
        ObjectNode cfg = upper().put("registrationPolicy", "ALLOWLIST").put("password", SECRET);
        denied(cfg.put("allowlistRef", "absent"), 422, "MISSING_REFERENCE");
        denied(cfg.put("allowlistRef", "lab"), 422, "MISSING_REFERENCE");
    }

    @Test
    void allowlistAndResponsePolicyReachLaunchWithTheSelectedAlias() throws Exception {
        properties.setProperty("v2.allowPrivate", "true");
        properties.setProperty("v2.allowlist.lab", "34020000001320000007, 34020000001320000008");
        properties.setProperty("v2.credential.owner.scope", "LOCAL");
        properties.setProperty("v2.credential.owner.passwordFile", Files.writeString(dir.resolve("owner"), SECRET + "\n").toString());
        open();
        ObjectNode cfg = upper().put("realm", "lab.example").put("responsePolicy", "REJECT_BUSY")
                .put("registrationPolicy", "ALLOWLIST").put("allowlistRef", "lab").put("credentialRef", "owner");
        cfg.set("network", network("0.0.0.0", 15162).put("advertisedIp", "192.168.0.12"));
        String id = create(cfg);
        power(id, "START");
        assertThat(gateway.last()).isNotNull();
        assertThat(gateway.last().allowedGbIds()).containsExactlyInAnyOrder("34020000001320000007", "34020000001320000008");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(gateway.effective.path("realm").asText()).isEqualTo("lab.example");
        assertThat(gateway.effective.path("responsePolicy").asText()).isEqualTo("REJECT_BUSY");
        assertThat(gateway.effective.toString()).doesNotContain(SECRET);
        assertThat(StrictJson.MAPPER.writeValueAsString(gateway.last())).doesNotContain(SECRET);
        Files.delete(dir.resolve("owner"));
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> power(id, "RESTART")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThat(gateway.stops).isEmpty();
    }

    @Test
    void sourceAndRoleAreCheckedForBothCreationPaths() {
        open();
        for (String role : new String[]{"GB_DEVICE", "ONVIF_DEVICE", "unknown"}) {
            ObjectNode invalid = obj().put("source", "LOCAL").put("role", role).put("name", "误用本地角色");
            denied(invalid, 422, "ROLE_MISMATCH");
            assertThatThrownBy(() -> service.createPeerDirectly(SCENE, invalid, true))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("ROLE_MISMATCH");
        }
        denied(upper().put("source", "DYNAMIC_EXTERNAL"), 422, "ROLE_MISMATCH");
        denied(upper().put("source", "EXTERNAL").put("role", "GB_DEVICE").put("targetRef", "denied"), 403, "TARGET_DENIED");
    }

    @Test
    void unsupportedTransportsVersionsAndUnimplementedRoutesCannotBecomeActive() throws Exception {
        open();
        denied(upper().put("version", "2011"), 422, "UNSUPPORTED");
        denied(upper().put("source", "EXTERNAL").set("address", obj().put("ip", "0.0.0.0").put("port", 5060)),
                403, "TARGET_DENIED");
        denied(upper().put("source", "EXTERNAL").put("role", "GB_DEVICE").put("upperPeerId", "P1"),
                422, "MISSING_REFERENCE");

        // Phase 3B: local and external SIP TCP peers are accepted, while mismatched GB_LOWER <-> GB_UPPER transport is rejected
        String tcpUpper = create(upper().put("password", SECRET)
                .set("network", network("127.0.0.1", 10018).put("transport", "TCP")));
        String extTcpUpper = create(upper().put("source", "EXTERNAL").put("transport", "TCP")
                .set("address", obj().put("ip", "127.0.0.1").put("port", 5060)));
        assertThat(peer(extTcpUpper).at("/active/transport").asText()).isEqualTo("TCP");

        ObjectNode mismatchedLower = obj().put("name", "mismatched-lower").put("source", "LOCAL").put("role", "GB_LOWER");
        mismatchedLower.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("transport", "UDP");
        mismatchedLower.putArray("uppers").addObject().put("peerId", tcpUpper).put("transport", "UDP");
        denied(mismatchedLower, 422, "UNSUPPORTED");

        power(tcpUpper, "START");
        assertThat(peer(tcpUpper).at("/status/transport").asText()).isEqualTo("TCP");
    }
}
