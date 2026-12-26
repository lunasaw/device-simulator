package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.header.ExpiresHeader;
import javax.sip.header.WWWAuthenticateHeader;
import java.net.InetSocketAddress;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.*;

class UpperRegistrationPolicyTest {
    private UpperSipFixture f;

    @BeforeEach void setup() throws Exception { f = new UpperSipFixture(); }
    @AfterEach void cleanup() { f.close(); }

    @Test void legacyDigestUsesTheEffectiveRealmAndTheLaunchSecret() throws Exception {
        f.start(config().put("realm", "upper.realm"), launch(SECRET));
        var initial = register(1, 600);
        var challenge = f.udp.reply(initial);
        assertThat(challenge.getStatusCode()).isEqualTo(401);
        var auth = (WWWAuthenticateHeader) challenge.getHeader(WWWAuthenticateHeader.NAME);
        assertThat(auth.getRealm()).isEqualTo("upper.realm");
        assertThat(f.gateway.registrations("U1", 3)).isEmpty();
        var challenged = f.event();
        assertThat(challenged.sipStatus()).isEqualTo(401);
        assertThat(challenged.leaseId()).isNull();
        assertThat(challenged.method()).isEqualTo("REGISTER");

        var retry = authorize(register(2, 600), challenge, DEVICE, SECRET);
        var accepted = f.udp.reply(retry);
        assertThat(accepted.getStatusCode()).isEqualTo(200);
        assertThat(((ExpiresHeader) accepted.getHeader(ExpiresHeader.NAME)).getExpires()).isEqualTo(600);
        assertThat(f.gateway.upperRegisteredCount("U1")).isOne();
        var row = f.gateway.registrations("U1", 3).get(0);
        var ok = f.event();
        assertThat(ok.sipStatus()).isEqualTo(200);
        assertThat(ok.leaseId()).isEqualTo(row.path("leaseId").asText());
        assertThat(ok.bindingId()).isEqualTo(row.at("/state/bindingId").asText());
        assertThat(ok.sceneId()).isEqualTo("S1");
        assertThat(ok.runId()).isEqualTo("run-1");
        assertThat(ok.upperGeneration()).isEqualTo(3);
        assertThat(ok.upperPeerId()).isEqualTo("U1");
        assertThat(ok.deviceGbId()).isEqualTo(DEVICE);
        assertThat(ok.observation()).isIn("SENT", "RECEIVED", "CONFIRMED");
        assertThat(row.path("authenticated").asBoolean()).isTrue();
        assertThat(ok.toString() + challenged + row + launch(SECRET) + StrictJson.MAPPER.writeValueAsString(launch(SECRET)))
                .doesNotContain(SECRET, "Authorization", "nonce", auth.getNonce(), "Digest", CALL);
    }

    @Test void defaultRealmFollowsTheServerId() throws Exception {
        String server = "33010000002000000002";
        f.start(config().put("gbId", server), launch(SECRET));
        var challenge = f.udp.reply(register(DEVICE, server, 1, 30, CALL));
        var auth = (WWWAuthenticateHeader) challenge.getHeader(WWWAuthenticateHeader.NAME);
        assertThat(auth.getRealm()).isEqualTo("3301000000");
    }

    @Test void noneCreatesAnUnauthenticatedLeaseWithoutInventingHeartbeatOrRole() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var rows = f.gateway.registrations("U1", 3);
        assertThat(rows).hasSize(1);
        var row = rows.get(0);
        var catalog = OpenApiCatalog.load();
        assertThat(new OpenApiSchemaValidator(catalog).validate(catalog.schema("DS2Registration"), row)).isEmpty();
        assertThat(row.path("authenticated").asBoolean(true)).isFalse();
        assertThat(row.path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");
        assertThat(row.has("resolvedRole")).isFalse();
        assertThat(row.has("lastHeartbeatAt")).isFalse();
        assertThat(row.path("deviceGbId").asText()).isEqualTo(DEVICE);
        assertThat(row.path("upperPeerId").asText()).isEqualTo("U1");
        assertThat(row.path("upperGeneration").asLong()).isEqualTo(3);
        assertThat(row.path("runId").asText()).isEqualTo("run-1");
        assertThat(row.at("/target/kind").asText()).isEqualTo("PEER");
        assertThat(row.at("/target/sceneId").asText()).isEqualTo("S1");
        assertThat(row.at("/target/generation").asLong()).isEqualTo(3);
        assertThat(row.at("/target/id").asText()).isNotBlank().isNotIn(DEVICE, "U1");
        assertThat(row.at("/state/state").asText()).isEqualTo("REGISTERED");
        assertThat(row.at("/state/heartbeat").asText()).isEqualTo("NONE");
        assertThat(row.at("/state/peerId").asText()).isEqualTo("U1");
        assertThat(row.path("leaseId").asText()).isNotBlank().isEqualTo(row.at("/state/leaseId").asText());
        assertThat(row.at("/remoteAddress/ip").asText()).isEqualTo("127.0.0.1");
        assertThat(row.at("/remoteAddress/port").asInt()).isEqualTo(5062);
        assertThat(row.path("transport").asText()).isEqualTo("UDP");
        assertThat(row.has("catalogComplete")).isFalse();
        row.removeAll();
        assertThat(f.gateway.registrations("U1", 3).get(0).has("deviceGbId")).isTrue();
        assertThat(f.gateway.registrations("U1", 4)).isEmpty();
    }

    @ParameterizedTest @CsvSource({"REJECT_AUTH,403", "REJECT_BUSY,486"})
    void responsePoliciesRejectBeforeLeasing(String policy, int status) throws Exception {
        f.start(config().put("responsePolicy", policy), launch(SECRET));
        assertThat(f.udp.reply(register(1, 600)).getStatusCode()).isEqualTo(status);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
        assertThat(f.event().sipStatus()).isEqualTo(status);
    }

    @Test void allowlistIsCheckedBeforeDigestAndDoesNotDisableAuthentication() throws Exception {
        f.start(config().put("registrationPolicy", "ALLOWLIST").put("allowlistRef", "devices"), launch(SECRET, DEVICE));
        assertThat(f.udp.reply(register(OTHER, SERVER, 1, 90, CALL)).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(register(2, 90)).getStatusCode()).isEqualTo(401);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }

    @Test void sourceAndRecipientMustBeAllowedEvenUnderOpen() throws Exception {
        f.startNone();
        assertThat(f.udp.reply(register(1, 300), new InetSocketAddress("203.0.113.7", 5501)).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(register(DEVICE, OTHER, 2, 300, CALL)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperRegisteredCount("U1")).isZero();
    }

    @ParameterizedTest @ValueSource(strings = {"NONE", "ALLOWLIST", "bogus-ref", "TLS", "missing-secret", "bad-realm"})
    void unsafeConfigurationCannotSilentlyDowngrade(String condition) {
        var config = config();
        switch (condition) {
            case "NONE" -> config.put("authMode", "NONE").put("credentialRef", "gb-local-default");
            case "ALLOWLIST" -> config.put("registrationPolicy", "ALLOWLIST").put("allowlistRef", "empty");
            case "bogus-ref" -> config.put("credentialRef", "unknown");
            case "TLS" -> config.putObject("network").put("transport", "TLS");
            case "bad-realm" -> config.put("realm", "test\r\nX-Synthetic: value");
        }
        assertThatThrownBy(() -> f.start(config,
                launch("missing-secret".equals(condition) || "bogus-ref".equals(condition) ? null : SECRET)))
                .isInstanceOf(V2Exception.class).hasMessageNotContaining(SECRET);
        assertThat(f.registry.activePeerCount()).isZero();
        assertThat(f.registry.openSocketCount()).isZero();
    }

    @Test void legacyEntryCannotBypassPolicyChecks() {
        assertThatThrownBy(() -> f.gateway.startPeer("U1", ROLE, config().put("authMode", "NONE"), 3))
                .isInstanceOf(V2Exception.class);
        assertThat(f.registry.activePeerCount()).isZero();
    }
}
