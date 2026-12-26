package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.PreviewStreamGateway;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.*;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.junit.jupiter.api.Assertions.*;

/** Isolated reader lifecycle with a movable clock, in-memory media and the real operation engine. */
class PreviewLeaseRegressionTest {
    private final List<String> released = new CopyOnWriteArrayList<>();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final CountDownLatch reading = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CountDownLatch releasing = new CountDownLatch(1);
    private final CountDownLatch allowRelease = new CountDownLatch(1);
    private volatile Instant now = Instant.parse("2026-12-26T00:00:00.500Z");
    private volatile boolean fail, block, pauseRelease;
    private V2Application app;
    private PreviewService previews;
    private String device;
    private int seq;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        app = new V2Application(dir, "run", "test", "page", false, new Properties());
        device = app.devices().createDeviceDirectly("S1", obj().put("templateId", "ptz").put("startNow", true), null);
        previews = new PreviewService(app.scenes(), app.devices(), new PreviewStreamGateway() {
            public byte[] snapshotJpeg(String scene, String device, String channel) { throw new AssertionError(); }
            public StreamPayload openStream(String scene, ObjectNode input) {
                reading.countDown();
                if (block) {
                    try { assertTrue(resume.await(4, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return new StreamPayload("video/mp4", null, new byte[0]);
            }
            public void onLeaseReleased(String id) {
                if (pauseRelease) {
                    releasing.countDown();
                    try { assertTrue(allowRelease.await(4, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                if (fail) throw new IllegalStateException("reader busy");
                released.add(id);
                closed.countDown();
            }
        }, new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return now; }
        });
    }

    @AfterEach
    void tearDown() {
        resume.countDown();
        allowRelease.countDown();
        pauseRelease = false;
        fail = false;
        try { previews.clearAll(); } finally { app.close(); }
    }

    private ObjectNode terminal(ObjectNode receipt) throws Exception {
        return app.operations().awaitTerminal(receipt.required("operationId").asText(), 3000);
    }

    private String open() throws Exception {
        return openLocal(device, "C1", "L1");
    }

    private String openLocal(String deviceId, String channelId, String labId) throws Exception {
        var req = obj().put("viewId", "V1");
        if (labId != null) req.put("labId", labId);
        req.putObject("source").put("source", "LOCAL").put("deviceId", deviceId).put("channelId", channelId);
        return terminal(previews.openPreview(app.operations(), "request-" + ++seq, "open", "S1", req))
                .required("previewId").asText();
    }

    private ObjectNode change(String id, String action) throws Exception {
        var req = obj().put("viewId", "V1").put("action", action);
        return terminal(previews.previewLease(app.operations(), "request-" + ++seq, action, "S1", id, req));
    }

    @Test
    void renewMovesTheDeadlineAndExpiryIsFinalAtTheAdvertisedSecond() throws Exception {
        String id = open();
        now = now.plusSeconds(25);
        assertEquals("SUCCEEDED", change(id, "RENEW").path("state").asText());
        now = now.plusSeconds(6);
        var info = previews.getPreview("S1", id, "V1");
        assertEquals("READY", info.path("state").asText());
        assertEquals("2026-12-26T00:00:55Z", info.path("expiresAt").asText());
        now = Instant.parse("2026-12-26T00:00:55Z");
        assertEquals(403, assertThrows(V2Exception.class, () -> previews.getPreview("S1", id, "other")).httpStatus);
        assertTrue(released.isEmpty());
        var expired = previews.getPreview("S1", id, "V1");
        assertEquals("RELEASED", expired.path("state").asText());
        assertFalse(expired.has("mediaPath"));
        assertEquals(List.of(id), released);
        assertEquals(410, assertThrows(V2Exception.class, () -> previews.readContent("S1", id, "V1")).httpStatus);
        assertEquals(410, assertThrows(V2Exception.class, () -> change(id, "RENEW")).httpStatus);
        assertEquals("SUCCEEDED", change(id, "RELEASE").path("state").asText());
        previews.releaseForViewAndLab("S1", "V1", "L1");
        previews.clearAll();
        assertEquals(List.of(id), released);
    }

    @Test
    void labReadAloneDropsDisconnectedPreviewAndSchedulesRelease() throws Exception {
        String id = open();
        now = now.plusSeconds(31);
        assertTrue(previews.previewIdsForLab("S1", "L1").isEmpty());
        assertTrue(closed.await(3, TimeUnit.SECONDS));
        assertEquals(List.of(id), released);
    }

    @Test
    void failedReleaseCannotBeRenewedOrConsumedAndCanBeRetried() throws Exception {
        String id = open();
        fail = true;
        var result = change(id, "RELEASE");
        assertEquals("FAILED", result.path("state").asText());
        assertEquals("RELEASE_PENDING", result.at("/issue/code").asText());
        assertTrue(result.at("/issue/retryable").asBoolean());
        assertThrows(V2Exception.class, () -> previews.readContent("S1", id, "V1"));
        assertThrows(V2Exception.class, () -> change(id, "RENEW"));
        assertEquals(1, reading.getCount());
        fail = false;
        assertEquals("SUCCEEDED", change(id, "RELEASE").path("state").asText());
        assertEquals(List.of(id), released);
    }

    @Test
    void expiryCannotReportReleasedUntilTheGatewayConfirms() throws Exception {
        String id = open();
        now = now.plusSeconds(31);
        fail = true;
        assertEquals("RELEASE_PENDING", assertThrows(V2Exception.class,
                () -> previews.getPreview("S1", id, "V1")).code);
        fail = false;
        assertEquals("RELEASED", previews.getPreview("S1", id, "V1").path("state").asText());
        assertEquals(List.of(id), released);
    }

    @Test
    void contentReturningAfterViewClosureIsDiscarded() throws Exception {
        String id = open();
        block = true;
        var result = CompletableFuture.supplyAsync(() -> previews.readContent("S1", id, "V1"));
        assertTrue(reading.await(3, TimeUnit.SECONDS));
        try { previews.releaseForViewAndLab("S1", "V1", "L1"); }
        finally { resume.countDown(); }
        var late = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
        assertEquals(410, assertInstanceOf(V2Exception.class, late.getCause()).httpStatus);
        assertEquals(List.of(id), released);
    }

    @Test
    void detachedLocalPreviewRejectsAMissingChannelBeforeReadingOrRenewing() throws Exception {
        String id = open();
        var patch = obj();
        patch.putArray("channels").addObject().put("channelId", "C2").put("name", "new")
                .put("gbId", "34020000001320000801").put("enabled", true).putObject("source").put("type", "BUILTIN");
        app.devices().patchDeviceDirectly("S1", device, patch, "NOW");
        assertThrows(V2Exception.class, () -> app.devices().getChannel("S1", device, "C1"));
        assertThrows(V2Exception.class, () -> previews.getPreview("S1", id, "V1"));
        assertThrows(V2Exception.class, () -> previews.readContent("S1", id, "V1"));
        assertThrows(V2Exception.class, () -> change(id, "RENEW"));
        assertEquals(1, reading.getCount());
    }

    @Test
    void disabledLocalChannelRetiresPreviewBeforeReadOrRenew() throws Exception {
        String idForRead = open();
        String idForRenew = open();
        var patch = obj();
        patch.putArray("channels").addObject().put("channelId", "C1").put("name", "disabled")
                .put("gbId", "34020000001320000802").put("enabled", false).putObject("source").put("type", "BUILTIN");
        app.devices().patchDeviceDirectly("S1", device, patch, "NOW");
        assertEquals(410, assertThrows(V2Exception.class, () -> previews.readContent("S1", idForRead, "V1")).httpStatus);
        assertEquals(410, assertThrows(V2Exception.class, () -> change(idForRenew, "RENEW")).httpStatus);
        assertEquals(410, assertThrows(V2Exception.class, () -> previews.getPreview("S1", idForRead, "V1")).httpStatus);
        assertEquals(1, reading.getCount());
        assertEquals(List.of(idForRead, idForRenew), released);
    }

    @Test
    void releaseLocalIsIdempotentScopesByChannelAndRetriesAfterFailure() throws Exception {
        var patch = obj();
        var chs = patch.putArray("channels");
        chs.addObject().put("channelId", "C1").put("name", "ch1")
                .put("gbId", "34020000001320000811").put("enabled", true).putObject("source").put("type", "BUILTIN");
        chs.addObject().put("channelId", "C2").put("name", "ch2")
                .put("gbId", "34020000001320000812").put("enabled", true).putObject("source").put("type", "BUILTIN");
        app.devices().patchDeviceDirectly("S1", device, patch, "NOW");
        String otherDevice = app.devices().createDeviceDirectly("S1",
                obj().put("templateId", "ptz").put("startNow", true), null);

        String pvC1 = openLocal(device, "C1", "L1");
        String pvC2 = openLocal(device, "C2", "L1");
        String pvOther = openLocal(otherDevice, "C1", "L2");

        previews.releaseLocal("S1", device, "C1");
        previews.releaseLocal("S1", device, "C1");
        assertEquals(List.of(pvC1), released);
        assertEquals(List.of(pvC2), previews.previewIdsForLab("S1", "L1"));
        assertEquals("READY", previews.getPreview("S1", pvC2, "V1").path("state").asText());
        assertEquals("READY", previews.getPreview("S1", pvOther, "V1").path("state").asText());

        fail = true;
        var pending = assertThrows(V2Exception.class, () -> previews.releaseLocal("S1", device, null));
        assertEquals("RELEASE_PENDING", pending.code);
        assertTrue(pending.retryable);
        assertThrows(V2Exception.class, () -> previews.readContent("S1", pvC2, "V1"));
        assertThrows(V2Exception.class, () -> change(pvC2, "RENEW"));
        assertEquals("READY", previews.getPreview("S1", pvOther, "V1").path("state").asText());

        fail = false;
        previews.releaseLocal("S1", device, null);
        previews.releaseLocal("S1", device, null);
        assertEquals(List.of(pvC1, pvC2), released);
        assertTrue(previews.previewIdsForLab("S1", "L1").isEmpty());
        assertEquals(List.of(pvOther), previews.previewIdsForLab("S1", "L2"));

        previews.releaseLocal("S1", otherDevice, null);
        assertEquals(List.of(pvC1, pvC2, pvOther), released);
    }

    @Test
    void failedExplicitReleaseCanBeReplayedByGetPreviewAndOnlyReleasesOnce() throws Exception {
        String id = open();
        fail = true;
        var failed = change(id, "RELEASE");
        assertEquals("FAILED", failed.path("state").asText());
        assertEquals("RELEASE_PENDING", failed.at("/issue/code").asText());
        assertEquals("RELEASE_PENDING", assertThrows(V2Exception.class,
                () -> previews.getPreview("S1", id, "V1")).code);

        fail = false;
        var info = previews.getPreview("S1", id, "V1");
        assertEquals("RELEASED", info.path("state").asText());
        assertFalse(info.has("mediaPath"));
        assertEquals("SUCCEEDED", change(id, "RELEASE").path("state").asText());
        assertEquals(List.of(id), released);
    }

    @Test
    void concurrentExpiryReapAndCloseReleaseTheReaderOnlyOnce() throws Exception {
        String id = open();
        now = now.plusSeconds(31);
        pauseRelease = true;
        assertTrue(previews.previewIdsForLab("S1", "L1").isEmpty());
        assertTrue(releasing.await(3, TimeUnit.SECONDS));
        var closer = CompletableFuture.runAsync(() -> previews.releaseForViewAndLab("S1", "V1", "L1"));
        allowRelease.countDown();
        closer.get(3, TimeUnit.SECONDS);
        assertTrue(closed.await(3, TimeUnit.SECONDS));
        assertEquals(List.of(id), released);
    }
}
