package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.zip.ZipFile;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerCredentialTest extends PeerConfigFixture {
    private Path vault() { return dir.resolve("state/.ds2-peer-secrets"); }

    private List<Path> sealed() throws IOException {
        try (var children = Files.list(vault())) {
            return children.filter(p -> p.toString().endsWith(".sealed")).toList();
        }
    }

    private void assertNoPlaintext() throws IOException {
        try (var tree = Files.walk(dir.resolve("state"))) {
            for (var file : tree.filter(Files::isRegularFile).toList()) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).as(file.getFileName().toString())
                        .doesNotContain(SECRET, ROTATED);
            }
        }
    }

    @Test
    void secretIsPrivateAndDurableAndExcludedFromBackupsAndAllProjections() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        ObjectNode detail = peer(id);
        for (String key : List.of("active", "saved", "status")) {
            assertThat(detail.path(key).required("passwordConfigured").asBoolean()).isTrue();
            assertThat(detail.path(key).required("credentialReady").asBoolean()).isTrue();
            assertThat(detail.path(key).has("password")).isFalse();
        }
        assertThat(detail.toString()).doesNotContain(SECRET, "clearPassword");
        assertThat(service.peerActiveConfigById(id).toString()).doesNotContain(SECRET);
        assertThat(service.listPeers(SCENE, null, null, null, null).toString()).doesNotContain(SECRET);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(vault()))).isEqualTo("rwx------");
        assertThat(sealed()).hasSize(1);
        try (var entries = Files.list(vault())) {
            for (Path path : entries.toList()) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(path))).isEqualTo("rw-------");
            }
        }
        success(request("backup", null, obj().put("name", "无凭据备份")));
        try (var zip = new ZipFile(dir.resolve("state/v2/backups/BK1/archive.zip").toFile())) {
            for (var entry : zip.stream().toList()) {
                assertThat(entry.getName()).doesNotContain(".sealed", ".ds2-peer-secrets");
                assertThat(new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8))
                        .doesNotContain(SECRET, ROTATED);
            }
        }
        open();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(gateway.last().runId()).isEqualTo("run-upper-2");
        assertThat(gateway.effective.toString()).doesNotContain(SECRET);
        assertNoPlaintext();
    }

    @Test
    void replacingOmittingAndClearingCannotChangeRuntimeUntilApplied() throws Exception {
        properties.setProperty("v2.credential.owner.passwordFile", Files.writeString(dir.resolve("alias"), "other-file").toString());
        properties.setProperty("v2.credential.owner.scope", "LOCAL");
        open();
        String id = create(upper().put("password", SECRET).put("credentialRef", "owner"));
        power(id, "START");
        assertThat(gateway.last()).isNotNull();
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        success(change(id, edit(upper().put("password", ROTATED), "LATER")));
        assertThat(peer(id).path("applyState").asText()).isEqualTo("PENDING");
        assertThat(gateway.launches).hasSize(1);
        assertThat(sealed()).hasSize(2);
        open();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        success(change(id, edit(upper().put("name", "新名称"), "LATER")));
        success(change(id, obj().put("action", "APPLY").put("revision", 3)));
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
        assertThat(sealed()).hasSize(1);
        success(change(id, edit(upper().put("clearPassword", true).put("credentialRef", "owner"), "LATER")));
        ObjectNode pending = peer(id);
        assertThat(pending.at("/saved/passwordConfigured").asBoolean(true)).isFalse();
        assertThat(pending.at("/saved/credentialReady").asBoolean()).isTrue();
        assertThat(pending.at("/active/passwordConfigured").asBoolean()).isTrue();
        assertThat(pending.at("/status/passwordConfigured").asBoolean()).isTrue();
        assertThat(pending.toString()).doesNotContain("clearPassword", SECRET, ROTATED);
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
        success(change(id, obj().put("action", "APPLY").put("revision", 4)));
        assertThat(gateway.last().secret()).isEqualTo("other-file");
        assertThat(peer(id).at("/status/passwordConfigured").asBoolean(true)).isFalse();
        assertThat(sealed()).isEmpty();
        assertNoPlaintext();
    }

    @Test
    void discardedPendingVersionAndDeleteReleaseOnlyTheirOwnFiles() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        success(change(id, edit(upper().put("password", ROTATED), "LATER")));
        success(change(id, obj().put("action", "DISCARD").put("revision", 2)));
        power(id, "START");
        assertThat(gateway.last()).isNotNull();
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(sealed()).hasSize(1);
        ObjectNode delete = obj().put("confirm", "DELETE");
        String plan = request("deletePeer", id, delete, 3L, null, false).required("planId").asText();
        assertThatThrownBy(() -> request("deletePeer", id, delete, 3L, plan, false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PLAN_REQUIRED");
        assertThat(sealed()).hasSize(1);
        success(request("deletePeer", id, delete, 3L, plan, true));
        assertThat(sealed()).isEmpty();
        assertThat(service.countPeers(SCENE)).isZero();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        assertNoPlaintext();
    }

    @Test
    void clearingDigestNeedsAnAlternativeAndNoneRequiresDeliberateRemoval() throws Exception {
        properties.setProperty("v2.allowNoAuth", "true");
        open();
        String id = create(upper().put("password", SECRET));
        assertThatThrownBy(() -> change(id, edit(upper().put("clearPassword", true), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThatThrownBy(() -> change(id, edit(upper().put("authMode", "NONE"), "NOW")))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("INVALID_INPUT");
        success(change(id, edit(upper().put("authMode", "NONE").put("clearPassword", true), "NOW")));
        power(id, "START");
        assertThat(gateway.last().secret()).isNull();
        assertThat(sealed()).isEmpty();
    }

    @Test
    void passwordUpdateIsBoundToThePlanAndStaleDiffHasNoCredential() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        ObjectNode body = edit(upper().put("password", ROTATED), "LATER");
        var plan = request("configurePeer", id, body, 1L, null, false);
        assertThat(plan.toString()).doesNotContain(SECRET, ROTATED);
        assertThat(plan.path("changes")).isNotEmpty();
        String key = plan.required("planId").asText();
        assertThatThrownBy(() -> request("configurePeer", id, edit(upper().put("password", "different"), "LATER"),
                1L, key, false)).isInstanceOf(V2Exception.class).extracting("code").isEqualTo("STALE_PLAN");
        success(request("configurePeer", id, body, 1L, key, false));
        assertThatThrownBy(() -> request("configurePeer", id, body, 1L, null, false))
                .isInstanceOfSatisfying(V2Exception.class, error -> {
                    assertThat(error.code).isEqualTo("STALE_REVISION");
                    assertThat(error.toIssueNode().toString()).doesNotContain(SECRET, ROTATED);
                });
        assertNoPlaintext();
    }

    @Test
    void failedActivationAfterRotationRestoresThePriorSecretAndRuntime() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        power(id, "START");
        success(change(id, edit(upper().put("password", ROTATED), "LATER")));
        gateway.failNext = true;
        ObjectNode failed = change(id, obj().put("action", "APPLY").put("revision", 2));
        assertThat(failed.path("state").asText()).isEqualTo("FAILED");
        assertThat(failed.path("effect").asText()).isEqualTo("ROLLED_BACK");
        assertThat(failed.toString()).doesNotContain(SECRET, ROTATED);
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
        assertThat(gateway.generations).containsExactly(1L, 2L, 3L);
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("READY");
        assertThat(peer(id).path("applyState").asText()).isEqualTo("ROLLED_BACK");
        assertThat(sealed()).hasSize(1);
        assertNoPlaintext();
        open();
        power(id, "START");
        assertThat(gateway.last().secret()).isEqualTo(SECRET);
    }

    @Test
    void privateDirectorySymlinkAndFailedConfigWriteLeaveNoCredentialsOrPeer() throws Exception {
        open();
        Path outside = Files.createDirectory(dir.resolve("outside"));
        Files.createSymbolicLink(vault(), outside);
        ObjectNode result = request("createPeer", null, upper().put("password", SECRET));
        assertThat(result.at("/issue/code").asText()).isEqualTo("PERSIST_FAILED");
        assertThat(service.countPeers(SCENE)).isZero();
        assertThat(outside).isEmptyDirectory();
        Files.delete(vault());
        Path peers = dir.resolve("state/v2/scenes/S1/peers");
        Files.createDirectories(peers.getParent());
        Files.writeString(peers, "blocked");
        assertThat(request("createPeer", null, upper().put("password", SECRET)).at("/issue/code").asText())
                .isEqualTo("PERSIST_FAILED");
        assertThat(service.countPeers(SCENE)).isZero();
        assertThat(sealed()).isEmpty();
        assertNoPlaintext();
    }

    @Test
    void missingOrUnsafeProtectedFileNeverRevivesADefaultOrAlias() throws Exception {
        properties.setProperty("v2.credential.owner.passwordFile", Files.writeString(dir.resolve("other"), "fallback").toString());
        properties.setProperty("v2.credential.owner.scope", "LOCAL");
        open();
        String id = create(upper().put("password", SECRET).put("credentialRef", "owner"));
        assertThat(vault()).isDirectory();
        Path file = sealed().get(0);
        Files.write(file, new byte[42]);
        open();
        assertThat(peer(id).at("/status/passwordConfigured").asBoolean()).isTrue();
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> power(id, "START")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        Files.delete(file);
        Files.createSymbolicLink(file, dir.resolve("other"));
        assertThatThrownBy(() -> power(id, "START")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        assertThat(gateway.launches).isEmpty();
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @Test
    void copyingAndRestoringAfterDeletionCannotResurrectTheLocalPassword() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        success(request("backup", null, obj().put("name", "场景备份")));
        ObjectNode copy = success(request("createScene", null, obj().put("name", "副本").put("template", "EMPTY")));
        String other = copy.required("sceneId").asText();
        String cloned = service.copyScenePeers(SCENE, other).get(id);
        ObjectNode view = service.getPeer(other, cloned);
        assertThat(view.toString()).doesNotContain(SECRET);
        assertThat(view.at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> service.startScenePeers(other)).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        ObjectNode delete = obj().put("confirm", "DELETE");
        String plan = request("deletePeer", id, delete, 1L, null, false).required("planId").asText();
        success(request("deletePeer", id, delete, 1L, plan, true));
        String digest = request("backups", null, null).at("/items/0/sha256").asText();
        ObjectNode restore = obj().put("confirm", "RESTORE").put("sha256", digest);
        String restorePlan = request("restore", "BK1", restore).required("planId").asText();
        success(request("restore", "BK1", restore, null, restorePlan, true));
        assertThat(peer(id).at("/status/credentialReady").asBoolean(true)).isFalse();
        assertThatThrownBy(() -> power(id, "START")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
        assertNoPlaintext();
    }
}
