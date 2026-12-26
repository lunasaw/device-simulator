package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;

/** Exercises SIP parsing through the actual router/read models with DatagramChannel fully intercepted. */
class UpperCaseMockTest {
    private UpperSipFixture sip;
    private V2Application app;
    private OpenApiSchemaValidator validator;

    @BeforeEach void open(@TempDir Path dir) throws Exception {
        sip = new UpperSipFixture();
        Properties props = new Properties();
        props.setProperty("v2.allowNoAuth", "true");
        app = new V2Application(dir, "run-1", "test", "page", false, props,
                DeviceProtocolGateway.defaultLocalGateway(), sip.gateway, PreviewStreamGateway.defaultSyntheticGateway(),
                MediaSessionGateway.defaultLocalGateway(), Clock.systemUTC());
        validator = new OpenApiSchemaValidator(app.catalog());
    }

    @AfterEach void close() {
        try { if (app != null) app.close(); }
        finally { if (sip != null) sip.close(); }
    }

    private String start(boolean digest) {
        ObjectNode cfg = config().put("name", "测试上级");
        cfg.putObject("network").put("mode", "SHARED_IP").put("bindIp", "127.0.0.1").put("sipPort", 5060);
        if (digest) cfg.put("authMode", "DIGEST").put("password", SECRET);
        else cfg.put("authMode", "NONE");
        return app.peers().createPeerDirectly("S1", cfg, true);
    }

    private JsonNode cases(String id, long after) throws Exception {
        var op = app.catalog().operation("timeline");
        var path = op.pathTemplate().replace("{sceneId}", "S1");
        var request = new V2Router.RequestContext(op, "GET", path, path, Map.of("sceneId", "S1"),
                Map.of("peerId", id, "after", Long.toString(after), "includeHeartbeat", "true", "waitMs", "350"),
                Map.of(), null, "run-1", "observation", null, null, null, false);
        var page = StrictJson.MAPPER.readTree(app.router().handler("timeline").handle(request).body());
        assertThat(validator.validate(app.catalog().schema("DS2EventPage"), page)).isEmpty();
        assertThat(page.toString()).doesNotContain(SECRET, "Authorization:", "nonce=", "response=");
        return page;
    }

    private long observed(String id, long after, String method, int status) throws Exception {
        long next = after;
        for (int i = 0; i < 5; i++) {
            JsonNode page = cases(id, next);
            next = page.path("nextAfter").asLong();
            for (JsonNode event : page.path("items")) {
                if (event.path("message").asText().contains(method) && event.path("message").asText().contains("" + status)) {
                    assertThat(event.at("/actor/id").asText()).isEqualTo(id);
                    assertThat(event.path("upperGeneration").asLong()).isPositive();
                    assertThat(event.has("labId")).isFalse();
                    return next;
                }
            }
        }
        throw new AssertionError(method + " " + status + " missing from peer timeline");
    }

    @Test void noneAcceptsWithoutClaimingAuthenticationAndCountsHeartbeatAlarmAndUnregister() throws Exception {
        String id = start(false);
        assertThat(sip.udp.reply(register(1, 120)).getStatusCode()).isEqualTo(200);
        long cursor = observed(id, 0, "REGISTER", 200);
        var regs = app.peers().registrations("S1", id);
        assertThat(regs).hasSize(1);
        var row = regs.get(0);
        assertThat(validator.validate(app.catalog().schema("DS2Registration"), row)).isEmpty();
        assertThat(row.path("authenticated").asBoolean(true)).isFalse();
        assertThat(row.path("origin").asText()).isEqualTo("DYNAMIC_EXTERNAL");
        assertThat(row.has("resolvedRole")).isFalse();
        assertThat(row.at("/target/id").asText()).isNotBlank();
        assertThat(sip.udp.reply(UpperInboundMessageTest.heartbeat(DEVICE, 2)).getStatusCode()).isEqualTo(200);
        cursor = observed(id, cursor, "KEEPALIVE", 200);
        assertThat(sip.udp.reply(UpperInboundMessageTest.alarm(DEVICE, 3)).getStatusCode()).isEqualTo(200);
        cursor = observed(id, cursor, "ALARM", 200);
        var state = app.peers().getPeer("S1", id).path("status");
        assertThat(state.path("registeredCount").asInt()).isOne();
        assertThat(state.path("alarmCount").asInt()).isOne();
        assertThat(state.path("lastHeartbeatAt").asText()).isNotBlank();
        assertThat(sip.udp.reply(register(4, 0)).getStatusCode()).isEqualTo(200);
        observed(id, cursor, "UNREGISTER", 200);
        assertThat(app.peers().getPeer("S1", id).at("/status/registeredCount").asInt(-1)).isZero();
        assertThat(app.peers().registrations("S1", id)).singleElement().satisfies(old ->
                assertThat(old.at("/state/state").asText()).isNotEqualTo("REGISTERED"));
    }

    @Test void challengeAndRejectionStayInTheTimelineWithoutCreatingARegistration() throws Exception {
        String id = start(true);
        var challenge = sip.udp.reply(register(1, 120));
        assertThat(challenge.getStatusCode()).isEqualTo(401);
        long cursor = observed(id, 0, "REGISTER", 401);
        assertThat(app.peers().registrations("S1", id)).isEmpty();
        var rejected = sip.udp.reply(authorize(register(2, 120), challenge, DEVICE, "wrong"));
        assertThat(rejected.getStatusCode()).isEqualTo(403);
        observed(id, cursor, "REGISTER", 403);
        assertThat(app.peers().registrations("S1", id)).isEmpty();
        assertThat(app.peers().getPeer("S1", id).at("/status/registeredCount").asInt(-1)).isZero();
    }
}
