package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;

/** Registers all 29 Milestone-5 endpoints on V2Router. */
public final class M5Routes {
    private M5Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                LabService labs, TimelineService timeline) {
        router.register("labs", ctx -> M1Routes.paged(cursors, "labs:" + ctx.pathParam("sceneId"), ctx,
                labs.listLabs(ctx.pathParam("sceneId"), ctx.query("viewId"), ctx.query("sessionId"))));

        router.register("labView", ctx -> labs.getLab(ctx.pathParam("sceneId"), ctx.pathParam("labId")));

        router.register("openLab", ctx -> labs.openLab(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        router.register("quickPair", ctx -> labs.quickPair(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        router.register("closeLab", ctx -> labs.closeLab(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("labExternalView", ctx -> labs.externalView(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("query", ctx -> labs.query(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("queryResult", ctx -> labs.getQueryResult(
                ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.pathParam("operationId"),
                cursors, ctx.filterHash(), ctx.queryInt("limit", 50), ctx.query("cursor")));

        router.register("remotePtz", ctx -> labs.remotePtz(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("remoteDevice", ctx -> {
            String sid = ctx.pathParam("sceneId"), lid = ctx.pathParam("labId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return labs.previewRemoteDevice(sid, lid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return labs.executeRemoteDevice(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, lid, ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("play", ctx -> labs.play(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("localPlayback", ctx -> labs.localPlayback(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"), ctx.body()));

        router.register("sessions", ctx -> M1Routes.paged(cursors, "sessions:" + ctx.pathParam("sceneId"), ctx,
                labs.listSessions(ctx.pathParam("sceneId"), ctx.query("deviceId"), ctx.query("labId"), ctx.query("state"))));

        router.register("session", ctx -> labs.getSession(ctx.pathParam("sceneId"), ctx.pathParam("sessionId")));

        router.register("playbackControl", ctx -> labs.playbackControl(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("sessionId"), ctx.body()));

        router.register("stopSession", ctx -> labs.stopSession(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("sessionId")));

        router.register("subscribe", ctx -> labs.subscribe(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("subscriptions", ctx -> M1Routes.paged(cursors, "subs:" + ctx.pathParam("sceneId"), ctx,
                labs.listSubscriptions(ctx.pathParam("sceneId"), ctx.query("labId"), ctx.query("state"))));

        router.register("subscriptionControl", ctx -> labs.subscriptionControl(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("subscriptionId"), ctx.body()));

        router.register("notifications", ctx -> labs.listNotifications(
                ctx.pathParam("sceneId"), ctx.pathParam("subscriptionId"),
                ctx.query("after") == null ? null : Long.parseLong(ctx.query("after")),
                ctx.query("cursor"), ctx.queryInt("limit", 50), cursors, ctx.filterHash()));

        router.register("timeline", ctx -> timeline.query(
                ctx.pathParam("sceneId"), ctx.queryLong("after", 0L), ctx.queryInt("limit", 50),
                ctx.query("labId"), ctx.query("operationId"), ctx.query("sessionId"),
                ctx.query("protocol"), ctx.queryBool("includeHeartbeat"), ctx.queryInt("waitMs", 0), ctx.queryParams()));

        router.register("evidence", ctx -> timeline.getEvidence(
                ctx.pathParam("sceneId"), ctx.pathParam("evidenceId")));

        router.register("startCapture", ctx -> labs.startCapture(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("captures", ctx -> M1Routes.paged(cursors, "captures:" + ctx.pathParam("labId"), ctx,
                labs.listCaptures(ctx.pathParam("sceneId"), ctx.pathParam("labId"),
                        ctx.query("viewId"), ctx.query("operationId"), ctx.query("state"))));

        router.register("capture", ctx -> labs.getCapture(
                ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.pathParam("captureId")));

        router.register("stopCapture", ctx -> labs.stopCapture(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"),
                ctx.pathParam("captureId"), ctx.body()));

        router.register("noteManualStep", ctx -> labs.noteManualStep(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("extract", ctx -> labs.extract(
                ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("exportHistory", ctx -> labs.exportHistory(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));
    }
}
