package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;

/** Registers all 11 Milestone-4 endpoints on V2Router. */
public final class M4Routes {
    private M4Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors, PeerService peers) {
        router.register("peers", ctx -> M1Routes.paged(cursors, "peers:" + ctx.pathParam("sceneId"), ctx,
                peers.listPeers(ctx.pathParam("sceneId"), ctx.query("source"), ctx.query("role"),
                        ctx.query("state"), ctx.query("name")).stream()
                        .map(peer -> (ObjectNode) peer.path("status")).toList()));

        router.register("peer", ctx -> peers.getPeer(ctx.pathParam("sceneId"), ctx.pathParam("peerId")));

        router.register("createPeer", ctx -> peers.createPeer(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        router.register("configurePeer", ctx -> {
            String sid = ctx.pathParam("sceneId"), pid = ctx.pathParam("peerId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return peers.previewConfigure(sid, pid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return peers.executeConfigure(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, pid, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("applyPeer", ctx -> {
            String sid = ctx.pathParam("sceneId"), pid = ctx.pathParam("peerId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return peers.previewApply(sid, pid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return peers.executeApply(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, pid, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("peerPower", ctx -> peers.peerPower(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("peerId"), ctx.body().path("action").asText()));

        router.register("lowerRegistration", ctx -> peers.lowerRegistration(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("peerId"), ctx.pathParam("bindingId"), ctx.body()));

        router.register("deletePeer", ctx -> {
            String sid = ctx.pathParam("sceneId"), pid = ctx.pathParam("peerId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return peers.previewDelete(sid, pid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return peers.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, pid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("registrations", ctx -> M1Routes.paged(cursors, "regs:" + ctx.pathParam("peerId"), ctx,
                peers.registrations(ctx.pathParam("sceneId"), ctx.pathParam("peerId")).stream()
                        .filter(r -> ctx.query("bindingId") == null || ctx.query("bindingId").equals(r.at("/state/bindingId").asText()))
                        .filter(r -> ctx.query("gbId") == null || ctx.query("gbId").equals(r.path("deviceGbId").asText()))
                        .toList()));

        router.register("discover", ctx -> peers.discover(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("peerId"), ctx.body()));

        router.register("relations", ctx -> M1Routes.paged(cursors, "relations:" + ctx.pathParam("sceneId"), ctx,
                peers.relations(ctx.pathParam("sceneId"), ctx.query("deviceId"), ctx.query("channelId"),
                        ctx.query("peerId"), Boolean.TRUE.equals(ctx.queryBool("includeCandidates"))).stream()
                        .filter(row -> ctx.query("protocol") == null || ctx.query("protocol").equals(row.at("/pair/protocol").asText()))
                        .filter(row -> ctx.query("relationId") == null || ctx.query("relationId").equals(row.path("relationId").asText()))
                        .toList()));
    }
}
