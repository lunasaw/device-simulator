package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class PeerDeploymentPolicyTest {
    @ParameterizedTest
    @ValueSource(strings = {"https://user:private-marker@127.0.0.1/view", "http://127.0.0.1/view?session=private-marker",
            "http://127.0.0.1/view#private-marker", "file:///private-marker"})
    void unsafeDiagnosticLinksDoNotReachCatalogOrLab(String url) {
        Properties props = new Properties();
        props.setProperty("gb.upper.diagnosticViewUrl", url);
        props.setProperty("v2.endpoint.extra.diagnosticViewUrl", url);
        props.setProperty("v2.endpoint.extra.address", url);
        DeploymentPolicy policy = new DeploymentPolicy(props);
        ObjectNode ep = StrictJson.obj().put("targetRef", "found").put("diagnosticViewUrl", url).put("address", url);
        policy.registerDiscoveredEndpoint(ep);
        assertThat(policy.listEndpoints().toString()).doesNotContain("private-marker");
        for (String key : new String[]{"upper", "extra"}) {
            assertThat(policy.endpoint(key).has("diagnosticViewUrl")).isFalse();
            assertThat(policy.endpoint(key).toString()).doesNotContain("private-marker");
        }
    }

    @Test
    void credentialAvailabilityTracksTheFileAndExplicitDenial(@TempDir Path dir) throws Exception {
        Path source = Files.writeString(dir.resolve("secret"), "synthetic-only\n");
        Properties props = new Properties();
        props.setProperty("v2.credential.owner.passwordFile", source.toString());
        props.setProperty("v2.credential.owner.ready", "true");
        props.setProperty("v2.credential.disabled.passwordFile", source.toString());
        props.setProperty("v2.credential.disabled.ready", "false");
        props.setProperty("gb.upper.passwordFile", source.toString());
        DeploymentPolicy policy = new DeploymentPolicy(props);
        assertThat(policy.hasReadyCredential("owner")).isTrue();
        assertThat(policy.hasReadyCredential("disabled")).isFalse();
        assertThat(policy.listCredentials().toString()).doesNotContain("synthetic-only", source.toString());
        Files.writeString(source, "  \n");
        assertThat(policy.hasReadyCredential("owner")).isFalse();
        assertThat(policy.credential("owner").path("ready").asBoolean()).isFalse();
        assertThat(policy.endpoint("upper").path("credentialReady").asBoolean()).isFalse();
        Files.delete(source);
        assertThat(policy.hasReadyCredential("owner")).isFalse();
        Files.writeString(source, "changed\n");
        assertThat(policy.hasReadyCredential("owner")).isTrue();
        Files.move(source, dir.resolve("other"));
        Files.createSymbolicLink(source, dir.resolve("other"));
        assertThat(policy.hasReadyCredential("owner")).isFalse();
    }
}
