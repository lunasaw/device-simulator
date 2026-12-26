package io.github.lunasaw.devicesimulator.v2.runtime;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerCredentialFileTest {
    @TempDir Path dir;

    @Test
    void readsExactlyOneUtf8LineWithoutTrimmingPasswordSpaces() throws Exception {
        Path file = Files.writeString(dir.resolve("value"), "  synthetic  \r\n");
        Properties properties = new Properties();
        properties.setProperty("v2.credential.test.passwordFile", file.toString());
        DeploymentPolicy policy = new DeploymentPolicy(properties);
        assertThat(policy.requireCredential("test", "GB28181", "EXTERNAL")).isEqualTo("  synthetic  ");
        for (String invalid : new String[]{"first\nsecond", "first\rsecond", "first\n\n", "first\0second", " ".repeat(5)}) {
            Files.writeString(file, invalid);
            assertThat(policy.hasReadyCredential("test")).isFalse();
            assertThatThrownBy(() -> policy.requireCredential("test", "GB28181", "EXTERNAL"))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("MISSING_REFERENCE");
        }
        Files.write(file, new byte[]{(byte) 0xc3, 0x28});
        assertThat(policy.hasReadyCredential("test")).isFalse();
    }

    @Test
    void anExplicitCredentialForTheImplicitAliasMatchesReadinessAndResolution() throws Exception {
        var file = Files.writeString(dir.resolve("value"), "synthetic");
        Properties properties = new Properties();
        properties.setProperty("gb.upper.host", "127.0.0.1");
        properties.setProperty("v2.credential.gb-upper.passwordFile", file.toString());
        DeploymentPolicy policy = new DeploymentPolicy(properties);
        assertThat(policy.endpoint("upper").path("credentialReady").asBoolean()).isTrue();
        assertThat(policy.externalGbCredential("upper")).isEqualTo("synthetic");
        Files.delete(file);
        assertThat(policy.endpoint("upper").path("credentialReady").asBoolean()).isFalse();
        assertThatThrownBy(() -> policy.externalGbCredential("upper")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("MISSING_REFERENCE");
    }

    @Test
    void aDottedDeploymentIdCannotAuthorizeItsShortPrefix() throws Exception {
        var file = Files.writeString(dir.resolve("value"), "synthetic");
        Properties properties = new Properties();
        properties.setProperty("v2.credential.test.owner.passwordFile", file.toString());
        properties.setProperty("v2.endpoint.lab.upper.address", "127.0.0.1:16001");
        properties.setProperty("v2.endpoint.lab.upper.credentialRef", "test.owner");
        DeploymentPolicy policy = new DeploymentPolicy(properties);
        assertThat(policy.endpoint("lab")).isNull();
        assertThat(policy.credential("test")).isNull();
        assertThat(policy.externalGbCredential("lab.upper")).isEqualTo("synthetic");
        assertThatThrownBy(() -> policy.validateTargetRef("lab")).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("TARGET_DENIED");
    }

    @Test
    void incompatibleCredentialIsNotReportedAsReadyForAnExternalGbTarget() throws Exception {
        var file = Files.writeString(dir.resolve("value"), "synthetic");
        for (String mismatch : new String[]{"scope", "protocol"}) {
            Properties properties = new Properties();
            properties.setProperty("v2.credential.owner.passwordFile", file.toString());
            properties.setProperty("v2.credential.owner." + mismatch, "scope".equals(mismatch) ? "LOCAL" : "ONVIF");
            properties.setProperty("v2.endpoint.upper.credentialRef", "owner");
            DeploymentPolicy policy = new DeploymentPolicy(properties);
            assertThat(policy.hasReadyCredential("owner")).isTrue();
            assertThat(policy.endpoint("upper").path("credentialReady").asBoolean()).isFalse();
            assertThatThrownBy(() -> policy.externalGbCredential("upper")).isInstanceOf(V2Exception.class)
                    .extracting("code").isEqualTo("MISSING_REFERENCE");
        }
    }
}
