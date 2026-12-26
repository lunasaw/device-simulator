package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.*;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.junit.jupiter.api.Assertions.*;

/** C1 only. No sockets, protocol runtime, media data or application HTTP server. */
class LabCleanupRegressionTest {
    static final String S = "S1", V = "V1", CODE = "34020000001320000809";
    V2Application app;
    LabService labs;
    OperationEngine ops;
    String peer, dev, binding, lab;
    int seq;
    final Peer peerWire = new Peer();
    final Media media = new Media();
    final Preview preview = new Preview();
    final MutableClock clock = new MutableClock();

    static class MutableClock extends Clock {
        volatile Instant now = Instant.now();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }

    static class Peer implements PeerProtocolGateway {
        final CountDownLatch renewing = new CountDownLatch(1), reply = new CountDownLatch(1);
        final List<String> cancelled = new CopyOnWriteArrayList<>();
        final AtomicInteger renewals = new AtomicInteger();
        volatile boolean wait, rejectCancel;
        volatile Instant until = Instant.now().plusSeconds(180);
        public void startPeer(String id, String role, ObjectNode cfg, long gen) {}
        public void stopPeer(String id, String role, long gen) {}
        public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String binding, ObjectNode upper, long gen) { throw new AssertionError(); }
        public void unregisterLowerBinding(String id, String binding, long gen) { throw new AssertionError(); }
        public List<ObjectNode> discoverOnvif(String id, String target, int ms) { throw new AssertionError(); }
        public SubscriptionHandle subscribeGb(String scene, String upper, String device, String type, int lease) {
            return new SubscriptionHandle("initial", until.toString(), null, null);
        }
        public SubscriptionHandle renewGb(String upper, String device, String ref, int seconds) {
            renewals.incrementAndGet();
            renewing.countDown();
            if (wait) await(reply);
            return new SubscriptionHandle("renewed", Instant.now().plusSeconds(seconds).toString(), null, null);
        }
        public boolean unsubscribeGb(String upper, String device, String ref) {
            if (!rejectCancel) cancelled.add(ref);
            return !rejectCancel;
        }
    }

    static class Media implements MediaSessionGateway {
        final Set<String> held = ConcurrentHashMap.newKeySet();
        final CountDownLatch starting = new CountDownLatch(1), reply = new CountDownLatch(1);
        volatile boolean pending, exportFailure, wait;
        public Observation observe(String id, String protocol, ObjectNode media, int ms, boolean observable) {
            held.add(id);
            starting.countDown();
            if (wait) await(reply);
            return Observation.decoded(3, 300, 3, 300, 1);
        }
        public ObjectNode stopSession(String id, boolean external) {
            if (!pending) held.remove(id);
            var result = obj().put("local", pending ? "PENDING" : "RELEASED")
                    .put("remote", "CONFIRMED").put("restored", "NOT_NEEDED");
            result.putArray("remaining");
            return result;
        }
        public byte[] exportSessionRecordingMp4(String id) {
            if (exportFailure) throw new IllegalStateException("export failed");
            return null;
        }
    }

    static class Preview implements PreviewStreamGateway {
        final List<String> ended = new CopyOnWriteArrayList<>();
        volatile boolean pending;
        public byte[] snapshotJpeg(String scene, String device, String channel) { throw new AssertionError(); }
        public StreamPayload openStream(String scene, ObjectNode input) { return new StreamPayload("video/mp4", null, new byte[0]); }
        public void onLeaseReleased(String id) {
            if (pending) throw new IllegalStateException("reader held");
            ended.add(id);
        }
    }

    static void await(CountDownLatch latch) {
        try { if (!latch.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("gate timeout"); }
        catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    @BeforeEach void init(@TempDir Path dir) throws Exception {
        app = new V2Application(dir, "run", "test", "page", false, new Properties(), null, peerWire, preview, media, clock);
        labs = app.labs();
        ops = app.operations();
        peer = app.peers().createPeerDirectly(S,
                obj().put("source", "LOCAL").put("role", "GB_UPPER").put("name", "upper"), true);
        var create = obj().put("templateId", "ptz").put("startNow", true);
        create.putObject("overrides").putArray("uppers").add(grant());
        dev = app.devices().createDeviceDirectly(S, valid("createDevice", create), null);
        binding = app.devices().getDevice(S, dev).at("/status/bindings/0/bindingId").asText();
        lab = open("C1");
    }

    @AfterEach void finish() {
        peerWire.reply.countDown(); media.reply.countDown();
        media.pending = false; preview.pending = false; peerWire.rejectCancel = false;
        if (app != null) app.close();
    }

    ObjectNode grant() {
        var upper = obj().put("peerId", peer);
        upper.putArray("grants").addObject().put("channelId", "C1").put("gbId", CODE);
        return upper;
    }
    String key() { return "r" + ++seq; }
    ObjectNode valid(String action, ObjectNode body) {
        var errors = new OpenApiSchemaValidator(app.catalog()).validate(app.catalog().operation(action).requestBodySchema(), body);
        assertTrue(errors.isEmpty(), () -> action + errors);
        return body;
    }
    ObjectNode terminal(ObjectNode receipt) throws Exception {
        var op = ops.awaitTerminal(receipt.required("operationId").asText(), 3000);
        assertTrue(op.has("finishedAt"), op::toString);
        return op;
    }
    ObjectNode ok(ObjectNode receipt) throws Exception {
        var op = terminal(receipt);
        assertEquals("SUCCEEDED", op.path("state").asText(), op::toString);
        return op;
    }
    String open(String channel) throws Exception {
        var pair = LabPairPolicy.pair("GB28181", LabPairPolicy.target(S, "DEVICE", dev),
                LabPairPolicy.target(S, "PEER", peer), channel);
        var req = valid("openLab", obj().put("viewId", V).set("pair", pair));
        return ok(labs.openLab(ops, key(), "open", S, req)).required("labId").asText();
    }
    void revoke() throws Exception {
        var body = valid("registration", obj().put("action", "UNREGISTER").put("labId", lab));
        ok(app.devices().registration(ops, key(), "unregister", S, dev, binding, body));
        assertFalse(app.devices().hasRegisteredUpper(S, dev, peer));
    }
    void configure(ObjectNode upper) throws Exception {
        var req = obj().put("apply", "NOW");
        req.putObject("patch").putArray("uppers").add(upper);
        valid("configureDevice", req);
        long revision = app.devices().deviceRevision(S, dev);
        String plan = app.devices().previewConfigure(S, dev, revision, req, "edit").required("planId").asText();
        ok(app.devices().executeConfigure(ops, key(), "edit", S, dev, revision, plan, req));
    }
    ObjectNode start(String lab) {
        ObjectNode req = obj();
        req.putObject("media").put("type", "LIVE");
        return labs.play(ops, key(), "live", S, lab, valid("play", req));
    }
    String live() throws Exception { return ok(start(lab)).required("sessionId").asText(); }
    ObjectNode stop(String session) { return labs.stopSession(ops, key(), "stop", S, session); }
    String subscribe(String lab) throws Exception {
        var body = valid("subscribe", obj().put("type", "ALARM").put("leaseSeconds", 180));
        return ok(labs.subscribe(ops, key(), "sub", S, lab, body)).required("subscriptionId").asText();
    }
    ObjectNode control(String id, String action) {
        ObjectNode body = obj().put("action", action);
        if ("RENEW".equals(action)) body.put("leaseSeconds", 300);
        return labs.subscriptionControl(ops, key(), action, S, id, valid("subscriptionControl", body));
    }
    String state(String lab) {
        return labs.listSubscriptions(S, lab, null).get(0).path("state").asText();
    }
    ObjectNode route(String action, String id, ObjectNode body) throws Exception {
        var op = app.catalog().operation(action);
        if (body != null) valid(action, body);
        var path = id == null ? Map.of("sceneId", S) : Map.of("sceneId", S, "previewId", id);
        var query = body == null ? Map.of("viewId", V) : Map.<String, String>of();
        var ctx = new V2Router.RequestContext(op, op.method(), op.pathTemplate(), op.pathTemplate(), path, query,
                Map.of(), body, "run", key(), null, null, null, false);
        var response = app.router().handler(action).handle(ctx);
        return (ObjectNode) StrictJson.MAPPER.readTree(response.body());
    }
    String receiver(String session, boolean withLab) throws Exception {
        var req = obj().put("viewId", V);
        if (withLab) req.put("labId", lab);
        req.putObject("source").put("source", "RECEIVER").put("sessionId", session);
        return ok(route("openPreview", null, req)).required("previewId").asText();
    }

    @Test void revocationDuringMediaStartDiscardsLateResult() throws Exception {
        media.wait = true;
        var playing = start(lab);
        await(media.starting);
        try { revoke(); } finally { media.reply.countDown(); }
        assertEquals("FAILED", terminal(playing).path("state").asText());
        assertTrue(media.held.isEmpty());
        assertTrue(labs.activeSessionIdsForScene(S).isEmpty());
    }

    @Test void renewalReplyCannotResurrectRevokedLease() throws Exception {
        String id = subscribe(lab);
        peerWire.wait = true;
        var renewing = control(id, "RENEW");
        await(peerWire.renewing);
        try { revoke(); } finally { peerWire.reply.countDown(); }
        var result = terminal(renewing);
        assertAll(() -> assertNotEquals("SUCCEEDED", result.path("state").asText()),
                () -> assertNotEquals("ACTIVE", state(lab)),
                () -> assertTrue(peerWire.cancelled.contains("renewed"), peerWire.cancelled::toString));
    }

    @Test void subscriptionBySharedCodeIsRevokedWithCanonicalChannel() throws Exception {
        String byCode = open(CODE);
        subscribe(byCode);
        var upper = obj().put("peerId", peer);
        upper.putArray("grants");
        configure(upper);
        assertTrue(app.devices().grantedChannelsForPeer(S, dev, peer).isEmpty());
        assertEquals("CANCELLED", state(byCode));
    }

    @Test void canonicalSubscriptionIsRevoked() throws Exception {
        subscribe(lab);
        var upper = obj().put("peerId", peer);
        upper.putArray("grants");
        configure(upper);
        assertEquals("CANCELLED", state(lab));
    }

    @Test void changedBindingGbIdMustRetireOldSessionAndBeVisible() throws Exception {
        String session = live();
        String changed = "34020000001320000711";
        configure(grant().put("gbId", changed));
        var device = app.devices().getDevice(S, dev);
        assertEquals(changed, device.at("/active/uppers/0/gbId").asText());
        assertEquals(binding, device.at("/status/bindings/0/bindingId").asText());
        assertAll(() -> assertEquals(changed, device.at("/status/bindings/0/gbId").asText()),
                () -> assertEquals("RELEASED", labs.getSession(S, session).path("state").asText()));
    }

    @Test void elapsedSubscriptionCannotRenewOrRemainActive() throws Exception {
        peerWire.until = Instant.now().plusMillis(600);
        String id = subscribe(lab);
        clock.now = peerWire.until.plusSeconds(1);
        // Test both wall-clock and injected-clock implementations after the actual returned deadline.
        long ms = Duration.between(Instant.now(), peerWire.until).toMillis();
        if (ms >= 0) Thread.sleep(ms + 10);
        String before = state(lab);
        String outcome;
        try { outcome = terminal(control(id, "RENEW")).path("state").asText(); }
        catch (V2Exception expired) { outcome = expired.code; }
        String result = outcome;
        assertAll(() -> assertEquals("EXPIRED", before),
                () -> assertNotEquals("SUCCEEDED", result),
                () -> assertEquals(0, peerWire.renewals.get()));
    }

    @Test void pendingSceneCleanupCannotRemoveTheOnlyRetryPath() throws Exception {
        String session = live();
        media.pending = true;
        var req = valid("deleteScene", obj().put("confirm", "DELETE"));
        long rev = app.scenes().getScene(S).path("revision").asLong();
        String plan = app.scenes().previewDelete(S, rev, req, "delete").required("planId").asText();
        var result = terminal(app.scenes().executeDelete(ops, key(), "delete", S, rev, plan, true, req));
        assertTrue(media.held.contains(session));
        assertAll(() -> assertNotEquals("SUCCEEDED", result.path("state").asText()),
                () -> assertTrue(app.scenes().exists(S)),
                () -> assertEquals("STOPPING", labs.getSession(S, session).path("state").asText()));
    }

    @Test void aReaderReleaseFailureMustBeRetriedBeforeReportingReleased() throws Exception {
        String session = live();
        String id = receiver(session, true);
        preview.pending = true;
        assertEquals("FAILED", terminal(stop(session)).path("state").asText());
        preview.pending = false;
        ok(stop(session));
        assertEquals("RELEASED", labs.getSession(S, session).path("state").asText());
        assertEquals(List.of(id), preview.ended);
    }

    @Test void expiredPreviewMustDisappearFromLabAndFreeItsReader() throws Exception {
        String id = receiver(live(), true);
        clock.now = clock.now.plusSeconds(31);
        var info = route("preview", id, null);
        assertEquals("RELEASED", info.path("state").asText());
        assertAll(() -> assertTrue(labs.getLab(S, lab).path("previewIds").isEmpty()),
                () -> assertEquals(List.of(id), preview.ended));
    }

    @Test void labSessionPreviewWithoutOptionalLabIdMustStillCloseWithItsOwner() throws Exception {
        String session = live();
        String id;
        try { id = receiver(session, false); }
        catch (V2Exception rejected) { return; }
        ok(labs.closeLab(ops, key(), "close", S, lab, obj().put("viewId", V)));
        assertEquals("ACTIVE", labs.getSession(S, session).path("state").asText());
        assertEquals(List.of(id), preview.ended);
    }

    @Test void exceptionAfterGatewayStartCannotLeaveAnOrphan() throws Exception {
        media.exportFailure = true;
        var body = obj();
        body.putObject("media").put("type", "DOWNLOAD").putObject("window")
                .put("start", "2026-12-24T00:00:00Z").put("end", "2026-12-24T00:00:05Z");
        var result = terminal(labs.play(ops, key(), "download", S, lab, valid("play", body)));
        assertEquals("FAILED", result.path("state").asText());
        revoke();
        labs.stopSceneSessions(S);
        assertTrue(media.held.isEmpty(), () -> "orphaned resources " + media.held + ", tracked " + labs.listAllSessions(null));
    }
}
