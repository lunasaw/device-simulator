package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs the real request router, operation ledger and state files. Only the protocol gateway is observed. */
abstract class PeerConfigFixture {
    static final String SCENE = "S1";
    static final String GB = "31011500002000000041";
    static final String SECRET = "fixture-only-credential-A";
    static final String ROTATED = "fixture-only-credential-B";
    @TempDir Path dir;
    final Properties properties = new Properties();
    final Gateway gateway = new Gateway();
    V2Application app;
    PeerService service;
    int requests;
    private int run;

    void open() {
        if (app != null) app.close();
        app = new V2Application(dir.resolve("state"), "run-upper-" + ++run, "test", "test", false, properties,
                DeviceProtocolGateway.defaultLocalGateway(), gateway, PreviewStreamGateway.defaultSyntheticGateway(),
                MediaSessionGateway.defaultLocalGateway(), Clock.systemUTC());
        service = app.peers();
    }

    @AfterEach
    void close() {
        if (app != null) app.close();
    }

    static ObjectNode upper() {
        return obj().put("source", "LOCAL").put("role", "GB_UPPER").put("name", "测试上级").put("gbId", GB);
    }

    static ObjectNode network(String ip, int port) {
        return obj().put("mode", "SHARED_IP").put("bindIp", ip).put("sipPort", port).put("transport", "UDP");
    }

    static ObjectNode edit(ObjectNode config, String apply) {
        return obj().put("apply", apply).set("config", config);
    }

    ObjectNode checkSchema(String name, ObjectNode value) {
        assertThat(new OpenApiSchemaValidator(app.catalog()).validate(app.catalog().schema(name), value))
                .as(name).isEmpty();
        return value;
    }

    ObjectNode peer(String id) {
        return checkSchema("DS2Peer", service.getPeer(SCENE, id));
    }

    ObjectNode request(String action, String id, ObjectNode body) throws Exception {
        return request(action, id, body, null, null, false);
    }

    ObjectNode request(String action, String id, ObjectNode body, Long revision, String plan, boolean confirm) throws Exception {
        var op = app.catalog().operation(action);
        if (body != null) {
            assertThat(new OpenApiSchemaValidator(app.catalog()).validate(op.requestBodySchema(), body)).as(action).isEmpty();
        }
        Map<String, String> path = new HashMap<>();
        if (op.pathParams().containsKey("sceneId")) path.put("sceneId", SCENE);
        if (id != null) path.put(action.equals("restore") ? "backupId" : "peerId", id);
        String url = op.pathTemplate();
        for (var p : path.entrySet()) url = url.replace("{" + p.getKey() + "}", p.getValue());
        String mode = op.supportsPreview() ? (plan == null ? "PREVIEW" : "EXECUTE") : null;
        var ctx = new V2Router.RequestContext(op, op.method(), url, url, path, Map.of(), Map.of(), body,
                app.runtime().runId(), "peer-req-" + ++requests, revision == null ? null : revision.toString(), mode,
                plan, confirm);
        if (body != null) PlanEngine.setHttpBodyFingerprint(M1Routes.bodyFp(ctx));
        try {
            var response = app.router().handler(action).handle(ctx);
            ObjectNode value = (ObjectNode) StrictJson.MAPPER.readTree(response.body());
            if (response.status() != 202) return value;
            var result = app.operations().awaitTerminal(value.path("operationId").asText(), 3000);
            return checkSchema("DS2Operation", result);
        } finally {
            PlanEngine.clearHttpBodyFingerprint();
        }
    }

    static ObjectNode success(ObjectNode result) {
        assertThat(result.path("state").asText()).as("issue %s", result.at("/issue/code")).isEqualTo("SUCCEEDED");
        return result;
    }

    String create(ObjectNode cfg) throws Exception {
        return success(request("createPeer", null, cfg)).required("peerId").asText();
    }

    void power(String id, String action) throws Exception {
        success(request("peerPower", id, obj().put("action", action)));
    }

    ObjectNode change(String id, ObjectNode body) throws Exception {
        String action = body.has("config") ? "configurePeer" : "applyPeer";
        long revision = peer(id).required("revision").asLong();
        ObjectNode plan = checkSchema("DS2Plan", request(action, id, body, revision, null, false));
        assertThat(plan.required("executable").asBoolean()).isTrue();
        assertThat(plan.toString()).doesNotContain(SECRET, ROTATED);
        return request(action, id, body, revision, plan.required("planId").asText(), false);
    }

    static final class Gateway implements PeerProtocolGateway {
        final List<Launch> launches = new ArrayList<>();
        final List<Long> generations = new ArrayList<>();
        final List<String> stops = new ArrayList<>();
        ObjectNode effective;
        boolean failNext;
        Integer actualPort;
        Runnable whileStarting;

        @Override public void startPeer(String id, String role, ObjectNode config, long generation) {
            startPeer(id, role, config, generation, null);
        }

        @Override public void startPeer(String id, String role, ObjectNode config, long generation, Launch launch) {
            launches.add(launch);
            generations.add(generation);
            effective = config.deepCopy();
            if (whileStarting != null) whileStarting.run();
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("private failure detail " + ROTATED);
            }
        }

        Launch last() { return launches.get(launches.size() - 1); }

        @Override public Integer boundSipPort(String id) { return actualPort; }
        @Override public void stopPeer(String id, String role, long generation) { stops.add(id); }
        @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String binding,
                ObjectNode upper, long generation) {
            return new DeviceProtocolGateway.RegistrationResult("REGISTERED", "FRESH", null);
        }
        @Override public void unregisterLowerBinding(String id, String binding, long generation) {}
        @Override public List<ObjectNode> discoverOnvif(String id, String target, int timeout) { return List.of(); }
    }
}
