package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V2FileStoreTest {

    @Test
    void atomicJsonFilePreservesPreviousContentOnWriteFailure(@TempDir Path dir) throws Exception {
        V2FileStore store = new V2FileStore(dir);
        Path target = store.root().resolve("settings.json");
        store.writeAtomic(target, StrictJson.obj().put("revision", 1));
        assertThat(store.readObject(target).path("revision").asInt()).isEqualTo(1);

        // 1) Parent path is an existing regular file -> fails deterministically even under root (Docker)
        assertThatThrownBy(() -> store.writeAtomic(target.resolve("nested.json"), StrictJson.obj().put("revision", 2)))
                .isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("PERSIST_FAILED");
        assertThat(store.readObject(target).path("revision").asInt()).isEqualTo(1);

        // 2) Target path is a non-empty directory -> atomic move fails even under root and cleans up .tmp file
        Path blockedDir = store.root().resolve("blocked");
        Files.createDirectories(blockedDir);
        Path preserved = blockedDir.resolve("doc.json");
        store.writeAtomic(preserved, StrictJson.obj().put("v", "safe"));
        assertThatThrownBy(() -> store.writeAtomic(blockedDir, StrictJson.obj().put("v", "broken")))
                .isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("PERSIST_FAILED");
        assertThat(store.readObject(preserved).path("v").asText()).isEqualTo("safe");
        try (var entries = Files.list(store.root())) {
            assertThat(entries.map(p -> p.getFileName().toString())).noneMatch(n -> n.endsWith(".tmp"));
        }
    }

    @Test
    void stagedFileValidatesDigestSizeTtlAndPurposeIsolation(@TempDir Path dir) throws Exception {
        Instant[] now = {Instant.parse("2026-12-24T10:00:00Z")};
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now[0]; }
        };
        V2FileStore store = new V2FileStore(dir);
        StagedFileStore files = new StagedFileStore(store, clock);

        byte[] csv = "rowId,name,templateId,groupId,startNow,overrides\nR1,Cam1,ptz,,false,{}\n".getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.getEncoder().encodeToString(csv);
        String sha = StrictJson.sha256Hex(csv);

        // Empty content rejected
        assertThatThrownBy(() -> files.stage("INVENTORY", "CSV", StrictJson.sha256Hex(new byte[0]), ""))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

        // SHA mismatch rejected
        assertThatThrownBy(() -> files.stage("INVENTORY", "CSV", "0".repeat(64), b64))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(400, "INVALID_INPUT");

        // Valid stage succeeds, cannot be downloaded via export endpoint
        String stagedId = files.stage("INVENTORY", "CSV", sha, b64);
        assertThat(files.readStaged(stagedId, "INVENTORY")).isEqualTo(csv);
        assertThatThrownBy(() -> files.readExport(stagedId))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(404, "NOT_FOUND");

        // Expires after 15 minutes
        now[0] = now[0].plus(Duration.ofMinutes(16));
        assertThatThrownBy(() -> files.readStaged(stagedId, "INVENTORY"))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(410, "EXPIRED");

        // Export file readable with SHA256 and Base64
        String exportId = files.createExport("CSV", csv, Duration.ofMinutes(10));
        ObjectNode exportDoc = files.readExport(exportId);
        assertThat(exportDoc.path("fileId").asText()).isEqualTo(exportId);
        assertThat(exportDoc.path("sha256").asText()).isEqualTo(sha);
        assertThat(exportDoc.path("sizeBytes").asInt()).isEqualTo(csv.length);
    }

    @Test
    void deploymentPolicyExposesCredentialsWithoutSecretsAndValidatesOnvifPaths(@TempDir Path dir) throws Exception {
        Path pwFile = dir.resolve("gb.pw");
        Files.writeString(pwFile, "super-secret-password");
        Properties props = new Properties();
        props.setProperty("gb.voglander.host", "127.0.0.1");
        props.setProperty("gb.voglander.port", "5060");
        props.setProperty("gb.voglander.serverId", "34020000002000000001");
        props.setProperty("gb.voglander.passwordFile", pwFile.toString());
        props.setProperty("gb.voglander.diagnosticViewUrl", "https://voglander.local/diagnostics");
        props.setProperty("gb.voglander.embedSupport", "SUPPORTED");

        DeploymentPolicy policy = new DeploymentPolicy(props);
        var creds = policy.listCredentials();
        assertThat(creds).isNotEmpty();
        String serialized = StrictJson.MAPPER.writeValueAsString(creds);
        assertThat(serialized).doesNotContain("super-secret-password");

        var endpoints = policy.listEndpoints();
        assertThat(endpoints).anySatisfy(ep -> {
            assertThat(ep.path("targetRef").asText()).isEqualTo("voglander");
            assertThat(ep.path("diagnosticViewUrl").asText()).isEqualTo("https://voglander.local/diagnostics");
            assertThat(ep.path("embedSupport").asText()).isEqualTo("SUPPORTED");
        });

        // ONVIF address path allows '.' (e.g. .cgi) and rejects '..'
        policy.validateOnvifAddress("127.0.0.1", 8080, "HTTP", "/onvif/device_service.cgi");
        assertThatThrownBy(() -> policy.validateOnvifAddress("127.0.0.1", 8080, "HTTP", "/onvif/../secret"))
                .isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("INVALID_INPUT");
    }
}
