package io.github.lunasaw.devicesimulator.v2.lab;

import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import io.github.lunasaw.devicesimulator.v2.peer.RelationIndex;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Set;

/** Registers all 29 Milestone-5 endpoints on V2Router. */
public final class M5Routes {
    private M5Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                LabService labs, TimelineService timeline) {
        router.register("labs", ctx -> M1Routes.paged(cursors, "labs:" + ctx.pathParam("sceneId"), ctx,
                labs.listLabs(ctx.pathParam("sceneId"), ctx.query("viewId"), ctx.query("sessionId")).stream()
                        .filter(lab -> matchLab(ctx, lab)).toList()));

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
                labs.listSessions(ctx.pathParam("sceneId"), ctx.query("deviceId"), ctx.query("labId"), ctx.query("state")).stream()
                        .filter(session -> matchSession(ctx, session)).toList()));

        router.register("session", ctx -> labs.getSession(ctx.pathParam("sceneId"), ctx.pathParam("sessionId")));

        router.register("playbackControl", ctx -> labs.playbackControl(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("sessionId"), ctx.body()));

        router.register("stopSession", ctx -> labs.stopSession(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("sessionId")));

        router.register("subscribe", ctx -> labs.subscribe(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.pathParam("labId"), ctx.body()));

        router.register("subscriptions", ctx -> M1Routes.paged(cursors, "subs:" + ctx.pathParam("sceneId"), ctx,
                labs.listSubscriptions(ctx.pathParam("sceneId"), ctx.query("labId"), ctx.query("state")).stream()
                        .filter(sub -> matches(ctx, "type", sub.path("type")))
                        .filter(sub -> matches(ctx, "subscriptionId", sub.path("subscriptionId"))).toList()));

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

    private static boolean matches(V2Router.RequestContext ctx, String field, JsonNode value) {
        return ctx.query(field) == null || ctx.query(field).equals(value.asText(null));
    }

    private static boolean matchLab(V2Router.RequestContext ctx, JsonNode lab) {
        JsonNode pair = lab.path("pair");
        Instant opened = Instant.parse(lab.path("openedAt").asText());
        return RelationIndex.matches(pair, "DEVICE", ctx.query("deviceId"))
                && RelationIndex.matches(pair, "PEER", ctx.query("peerId"))
                && matches(ctx, "protocol", pair.path("protocol"))
                && matches(ctx, "channelId", pair.path("channelId"))
                && matches(ctx, "relationId", lab.path("relationId"))
                && (ctx.query("since") == null || !opened.isBefore(Instant.parse(ctx.query("since"))))
                && (ctx.query("until") == null || opened.isBefore(Instant.parse(ctx.query("until"))));
    }

    private static boolean matchSession(V2Router.RequestContext ctx, JsonNode session) {
        JsonNode target = session.path("target");
        Boolean active = ctx.queryBool("active");
        return (matches(ctx, "peerId", session.path("peerId")) || matches(ctx, "peerId", target.path("peerId")))
                && (ctx.query("channelId") == null || ("CHANNEL".equals(target.path("kind").asText())
                    && matches(ctx, "channelId", target.path("id"))))
                && matches(ctx, "taskId", session.path("taskId"))
                && (active == null || active == Set.of("NEGOTIATING", "ACTIVE", "PAUSED", "INTERRUPTED", "STOPPING")
                    .contains(session.path("state").asText()));
    }
}
