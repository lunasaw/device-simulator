package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs the DS2 router and operation engine in memory. No listener, SIP stack or media process. */
abstract class PeerLabFixture {
    static final String SCENE = "S1";
    static final String VIEW = "V1";

    enum End {
        IPC, SPARE, UPPER, LOWER, CLIENT, EXT_UPPER, EXT_LOWER, EXT_DEVICE, EXT_ONVIF, EXT_CLIENT;

        boolean device() { return this == IPC || this == SPARE; }
    }

    enum Route {
        C1(IPC, UPPER, "C1"), C2(IPC, EXT_UPPER, "C1"),
        C3(EXT_DEVICE, UPPER, "34020000001320000801"),
        C4(LOWER, UPPER, "L7"), C5(LOWER, EXT_UPPER, "L7"),
        C6(EXT_LOWER, UPPER, "34020000001320000802"),
        C7a(IPC, CLIENT, "C1"), C7b(EXT_ONVIF, CLIENT, "video-main"), C8(IPC, EXT_CLIENT, "C1");

        final End managed;
        final End controller;
        final String channel;

        Route(End managed, End controller, String channel) {
            this.managed = managed;
            this.controller = controller;
            this.channel = channel;
        }

        boolean onvif() { return controller == CLIENT || controller == EXT_CLIENT; }
        boolean externalController() { return controller == EXT_UPPER || controller == EXT_CLIENT; }
        String protocol() { return onvif() ? "ONVIF" : "GB28181"; }
        ObjectNode query() { return obj().put("type", onvif() ? "PROFILES" : "CATALOG"); }

        ObjectNode live(boolean withChannel) {
            ObjectNode body = obj().put("transport", onvif() ? "RTSP_TCP" : "UDP").put("observationMs", 3000);
            ObjectNode media = body.putObject("media").put("type", "LIVE").put("stream", "MAIN");
            if (onvif() && withChannel) media.put("profileToken", this == C7b ? "token-main" : "prof-C1");
            return body;
        }
    }

    V2Application app;
    LabService labs;
    final Map<End, String> ids = new EnumMap<>(End.class);
    final List<String> outbound = new ArrayList<>();
    final List<Boolean> receiverFlags = new ArrayList<>();
    boolean queryTimeout;
    java.util.function.Consumer<PeerProtocolGateway.UpperEvent> upperEvents = ignored -> {};
    private OpenApiSchemaValidator validator;
    private int requests;

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        Properties props = new Properties();
        Map<End, String> external = Map.of(EXT_UPPER, "GB_UPPER", EXT_LOWER, "GB_LOWER",
                EXT_DEVICE, "GB_DEVICE", EXT_CLIENT, "ONVIF_CLIENT", EXT_ONVIF, "ONVIF_DEVICE");
        for (var entry : external.entrySet()) {
            String prefix = "v2.endpoint." + entry.getKey() + ".";
            props.setProperty(prefix + "role", entry.getValue());
            props.setProperty(prefix + "address", entry.getValue().startsWith("ONVIF")
                    ? "http://127.0.0.1:18080/onvif/device_service" : "127.0.0.1:15060");
        }
        app = new V2Application(dir, "run-peer-lab", "test", "test-page", false, props,
                DeviceProtocolGateway.defaultLocalGateway(), new SilentPeer(), PreviewStreamGateway.defaultSyntheticGateway(),
                mediaGateway(), Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC));
        labs = app.labs();
        validator = new OpenApiSchemaValidator(app.catalog());
        peer(UPPER, config("LOCAL", "GB_UPPER").put("gbId", "34020000002000000701"));
        peer(CLIENT, config("LOCAL", "ONVIF_CLIENT"));
        for (End end : List.of(EXT_UPPER, EXT_LOWER, EXT_DEVICE, EXT_CLIENT, EXT_ONVIF)) {
            ObjectNode cfg = config("EXTERNAL", external.get(end)).put("targetRef", end.name());
            if (end == EXT_DEVICE) cfg.put("gbId", "34020000001320000702");
            if (end == EXT_LOWER) cfg.put("gbId", "34020000002000000703");
            if (end == EXT_UPPER) cfg.put("gbId", "34020000002000000704");
            peer(end, cfg);
        }
        ObjectNode ipc = obj().put("templateId", "ptz").put("startNow", true);
        ObjectNode overrides = ipc.putObject("overrides");
        overrides.putArray("protocols").add("GB28181").add("ONVIF");
        overrides.putArray("uppers").add(obj().put("peerId", ids.get(UPPER))).add(obj().put("peerId", ids.get(EXT_UPPER)));
        ids.put(IPC, app.devices().createDeviceDirectly(SCENE, valid("createDevice", ipc), null));
        ids.put(SPARE, app.devices().createDeviceDirectly(SCENE, obj().put("templateId", "ptz").put("startNow", true), null));
        assertThat(app.devices().getDevice(SCENE, ids.get(IPC)).at("/status/bindings")).hasSize(2)
                .allSatisfy(b -> assertThat(b.path("state").asText()).isEqualTo("REGISTERED"));

        ObjectNode lower = config("LOCAL", "GB_LOWER").put("gbId", "34020000002000000705");
        lower.putArray("sharedSources").addObject().put("channelId", "L7").put("deviceId", ids.get(IPC))
                .put("sourceChannelId", "C1");
        var uppers = lower.putArray("uppers");
        for (End upper : List.of(UPPER, EXT_UPPER)) {
            uppers.addObject().put("peerId", ids.get(upper)).putArray("grants").addObject().put("channelId", "L7")
                    .put("gbId", upper == UPPER ? "34020000001320000803" : "34020000001320000804");
        }
        peer(LOWER, lower);
        for (JsonNode binding : app.peers().getPeer(SCENE, ids.get(LOWER)).at("/status/bindings")) {
            success(request("lowerRegistration", Map.of("sceneId", SCENE, "peerId", ids.get(LOWER),
                    "bindingId", binding.path("bindingId").asText()), Map.of(), obj().put("action", "REGISTER")));
        }
        assertThat(app.peers().registrations(SCENE, ids.get(LOWER))).hasSize(2)
                .allSatisfy(r -> assertThat(r.at("/state/state").asText()).isEqualTo("REGISTERED"));
        outbound.clear();
        // Alias configuration never proves registration. The injected adapter supplies separate lease snapshots.
    }

    MediaSessionGateway mediaGateway() {
        return (session, protocol, input, window, observable) -> {
            outbound.add("play");
            receiverFlags.add(observable);
            return observable ? MediaSessionGateway.Observation.decoded(25, 2048, 25, 2048, 12)
                    : MediaSessionGateway.Observation.receiverUnobservable(25, 2048);
        };
    }

    @AfterEach
    void close() {
        if (app != null) app.close();
    }

    static ObjectNode config(String source, String role) {
        return obj().put("name", source + "-" + role).put("source", source).put("role", role);
    }

    private void peer(End end, ObjectNode config) {
        String id = app.peers().createPeerDirectly(SCENE, valid("createPeer", config),
                "LOCAL".equals(config.path("source").asText()));
        ids.put(end, id);
        schema("DS2Peer", app.peers().getPeer(SCENE, id));
    }

    ObjectNode valid(String action, ObjectNode body) {
        assertThat(validator.validate(app.catalog().operation(action).requestBodySchema(), body)).as(action).isEmpty();
        return body;
    }

    ObjectNode schema(String name, ObjectNode value) {
        assertThat(validator.validate(app.catalog().schema(name), value)).as(name).isEmpty();
        return value;
    }

    ObjectNode target(End end) {
        return obj().put("kind", end.device() ? "DEVICE" : "PEER").put("sceneId", SCENE).put("id", ids.get(end));
    }

    ObjectNode pairing(String protocol, End initiator, End responder) {
        ObjectNode body = obj().put("viewId", VIEW);
        ObjectNode pair = body.putObject("pair").put("protocol", protocol);
        pair.set("initiator", target(initiator));
        pair.set("responder", target(responder));
        return body;
    }

    String open(Route route, boolean channel) throws Exception {
        ObjectNode body = route.onvif() ? pairing(route.protocol(), route.controller, route.managed)
                : pairing(route.protocol(), route.managed, route.controller);
        if (channel) ((ObjectNode) body.path("pair")).put("channelId", route.channel);
        return open(body);
    }

    String open(ObjectNode body) throws Exception {
        String id = success(write("openLab", null, body)).path("labId").asText();
        ObjectNode lab = schema("DS2Lab", labs.getLab(SCENE, id));
        assertThat(lab.path("pair")).isEqualTo(body.path("pair"));
        return id;
    }

    ObjectNode write(String action, String labId, ObjectNode body) throws Exception {
        return request(action, labId == null ? Map.of("sceneId", SCENE) : Map.of("sceneId", SCENE, "labId", labId),
                Map.of(), body);
    }

    ObjectNode read(String action, Map<String, String> query) throws Exception {
        return request(action, action.equals("timeline") ? Map.of("sceneId", SCENE) : Map.of(), query, null);
    }

    String lastRequestId() { return "req-" + requests; }

    ObjectNode request(String action, Map<String, String> path, Map<String, String> query, ObjectNode body) throws Exception {
        var op = app.catalog().operation(action);
        if (body != null) valid(action, body);
        assertThat(path.keySet()).as("%s path", action).isEqualTo(op.pathParams().keySet());
        assertThat(op.queryParams().keySet()).as("%s filters", action).containsAll(query.keySet());
        String url = op.pathTemplate();
        for (var p : path.entrySet()) url = url.replace("{" + p.getKey() + "}", p.getValue());
        var ctx = new V2Router.RequestContext(op, op.method(), url, url, path, query, Map.of(), body, app.runtime().runId(),
                "req-" + ++requests, null, op.supportsPreview() ? "PREVIEW" : null, null, false);
        if (body != null) PlanEngine.setHttpBodyFingerprint(M1Routes.bodyFp(ctx));
        try {
            var response = app.router().handler(action).handle(ctx);
            ObjectNode value = (ObjectNode) StrictJson.MAPPER.readTree(response.body());
            if (response.status() != 202) return value;
            ObjectNode result = app.operations().awaitTerminal(value.path("operationId").asText(), 3000);
            assertThat(result.path("state").asText()).isNotIn("ACCEPTED", "RUNNING");
            return result;
        } finally {
            PlanEngine.clearHttpBodyFingerprint();
        }
    }

    static ObjectNode success(ObjectNode op) {
        assertThat(op.path("state").asText()).as("operation %s", op).isEqualTo("SUCCEEDED");
        return op;
    }

    /** No business reply. Only registration is acknowledged, exactly as in M4. */
    PeerProtocolGateway.SubscriptionHandle acceptSubscription(String scene, String peer, String device, int seconds) {
        return null;
    }

    private final class SilentPeer implements PeerProtocolGateway {
        private final PeerProtocolGateway local = PeerProtocolGateway.defaultLocalGateway();

        @Override
        public void startPeer(String id, String role, ObjectNode config, long generation) {
            outbound.add("startPeer");
            local.startPeer(id, role, config, generation);
        }

        @Override
        public void stopPeer(String id, String role, long generation) {
            local.stopPeer(id, role, generation);
        }

        @Override
        public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String binding, ObjectNode upper, long gen) {
            outbound.add("lowerRegistration");
            return local.registerLowerBinding(id, binding, upper, gen);
        }

        @Override
        public void unregisterLowerBinding(String id, String binding, long generation) {
            local.unregisterLowerBinding(id, binding, generation);
        }

        @Override
        public List<ObjectNode> discoverOnvif(String id, String ref, int timeout) {
            return local.discoverOnvif(id, ref, timeout);
        }

        @Override
        public void onUpperEvent(java.util.function.Consumer<UpperEvent> callback) {
            upperEvents = callback;
        }

        @Override
        public List<ObjectNode> registrations(String upper, long generation) {
            if (!upper.equals(ids.get(UPPER)) || !ids.containsKey(EXT_LOWER) || !ids.containsKey(EXT_DEVICE)) return List.of();
            return List.of(snapshot(Route.C3, upper, generation), snapshot(Route.C6, upper, generation));
        }

        private ObjectNode snapshot(Route route, String upper, long generation) {
            boolean lower = route == Route.C6;
            String gbId = lower ? "34020000002000000703" : "34020000001320000702";
            String lease = "lease-" + route.name();
            ObjectNode row = obj().put("upperPeerId", upper).put("runId", app.runtime().runId())
                    .put("upperGeneration", generation).put("leaseId", lease).put("deviceGbId", gbId)
                    .put("origin", "EXTERNAL_PEER").put("transport", "UDP").put("authenticated", true)
                    .put("resolvedRole", lower ? "GB_LOWER" : "GB_DEVICE").put("channelCount", 1)
                    .put("catalogComplete", true);
            row.set("target", target(route.managed));
            row.putObject("state").put("bindingId", "binding-" + route.name()).put("peerId", upper)
                    .put("gbId", gbId).put("generation", generation).put("leaseId", lease)
                    .put("state", "REGISTERED").put("heartbeat", "FRESH").putArray("sharedChannels")
                    .addObject().put("channelId", route.channel).put("gbId", route.channel);
            row.putArray("catalogChannels").addObject().put("name", route.name()).put("sharedCode", route.channel)
                    .putObject("target").put("kind", "CHANNEL").put("sceneId", SCENE)
                    .put("id", route.channel).put("peerId", ids.get(route.managed));
            return schema("DS2Registration", row);
        }

        @Override
        public List<ObjectNode> onvifProfiles(String scene, String client, String managed) {
            if (!SCENE.equals(scene) || !client.equals(ids.get(CLIENT))) return List.of();
            boolean localDevice = managed.equals(ids.get(IPC));
            if (!localDevice && !managed.equals(ids.get(EXT_ONVIF))) return List.of();
            ObjectNode row = obj().put("name", "Main").put("profileToken", localDevice ? "prof-C1" : "token-main");
            row.putObject("target").put("kind", "CHANNEL").put("sceneId", scene)
                    .put("id", localDevice ? "C1" : "video-main").put(localDevice ? "deviceId" : "peerId", managed);
            return List.of(schema("DS2QueryEntry", row));
        }

        @Override
        public QueryOutcome queryPeerDetailed(String scene, String peer, String device, String channel,
                                              String protocol, String type, ObjectNode body) {
            outbound.add("query");
            return queryTimeout ? QueryOutcome.failed("TIMEOUT", "未收到业务答复", true, "重试查询")
                    : local.queryPeerDetailed(scene, peer, device, channel, protocol, type, body);
        }

        @Override
        public boolean sendRemotePtz(String scene, String peer, String device, String channel, String protocol, ObjectNode cmd) {
            outbound.add("remotePtz");
            return local.sendRemotePtz(scene, peer, device, channel, protocol, cmd);
        }

        @Override
        public boolean sendRemoteDevice(String scene, String peer, String device, String protocol, ObjectNode body) {
            outbound.add("remoteDevice");
            return local.sendRemoteDevice(scene, peer, device, protocol, body);
        }

        @Override
        public SubscriptionHandle subscribeOnvifEvents(String scene, String peer, String device, int leaseSeconds) {
            outbound.add("subscribe");
            return acceptSubscription(scene, peer, device, leaseSeconds);
        }
    }
}
