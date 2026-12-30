package io.github.lunasaw.devicesimulator.v2.domain;

import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.lab.PreviewService;
import io.github.lunasaw.devicesimulator.v2.media.SourceCatalog;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;

import java.util.LinkedHashMap;
import java.util.Map;

/** Registers all 30 Milestone-3 endpoints on V2Router. */
public final class M3Routes {
    private M3Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                DeviceService devices, PhysicalStateService physical,
                                PreviewService previews, StagedFileStore files) {
        router.register("devices", ctx -> M1Routes.paged(cursors, "devices:" + ctx.pathParam("sceneId"), ctx,
                devices.listDevices(ctx.pathParam("sceneId"), ctx.query("kind"), ctx.query("power"),
                        ctx.query("groupId"), ctx.query("search"))));

        router.register("device", ctx -> devices.getDevice(ctx.pathParam("sceneId"), ctx.pathParam("deviceId")));

        router.register("createDevice", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewCreate(sid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeCreate(ops, ctx.requestId(), ctx.requestFingerprint(), sid, ctx.planId(), ctx.body());
        });

        router.register("copyDevice", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewCopy(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeCopy(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("configureDevice", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewConfigure(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeConfigure(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("applyDevice", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewApply(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeApply(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("power", ctx -> devices.power(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.body().path("action").asText()));

        router.register("protocolPower", ctx -> devices.protocolPower(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("protocol"),
                ctx.body().path("action").asText()));

        router.register("registration", ctx -> devices.registration(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("bindingId"), ctx.body()));

        router.register("clock", ctx -> devices.clock(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.ifMatchRevision(), ctx.body()));

        router.register("factoryReset", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewFactoryReset(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeFactoryReset(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("deleteDevice", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewDelete(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("applyTemplate", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return devices.previewApplyTemplate(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return devices.executeApplyTemplate(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("channel", ctx -> devices.getChannel(
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId")));

        router.register("channelPower", ctx -> devices.channelPower(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"),
                ctx.body().path("online").asBoolean()));

        router.register("ptz", ctx -> physical.ptz(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"), ctx.body()));

        router.register("position", ctx -> physical.position(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.body()));

        router.register("track", ctx -> physical.trackControl(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.body()));

        router.register("importTrack", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return physical.previewImportTrack(sid, did, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return physical.executeImportTrack(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("alarms", ctx -> M1Routes.paged(cursors, "alarms:" + ctx.pathParam("deviceId"), ctx,
                physical.listAlarms(ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"))));

        router.register("alarm", ctx -> physical.alarm(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"), ctx.body()));

        router.register("faults", ctx -> M1Routes.paged(cursors, "faults:" + ctx.pathParam("deviceId"), ctx,
                physical.listFaults(ctx.pathParam("sceneId"), ctx.pathParam("deviceId"))));

        router.register("injectFault", ctx -> {
            String sid = ctx.pathParam("sceneId"), did = ctx.pathParam("deviceId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return physical.previewInjectFault(sid, did, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return physical.executeInjectFault(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, did, ctx.planId(), ctx.body());
        });

        router.register("recoverFault", ctx -> physical.recoverFault(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("faultId")));

        router.register("segments", ctx -> M1Routes.paged(cursors, "segments:" + ctx.pathParam("deviceId"), ctx,
                physical.segments(ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"),
                        ctx.query("from"), ctx.query("to"))));

        router.register("snapshot", ctx -> {
            String stream = ctx.query("stream");
            String role = stream == null || stream.isBlank() || "MAIN".equals(stream)
                    ? SourceCatalog.ROLE_MAIN
                    : "SUB".equals(stream) ? SourceCatalog.ROLE_SUB : null;
            if (role == null) {
                throw V2Exception.invalidInput("stream 仅支持 MAIN 或 SUB", "/stream");
            }
            return files.createTransientSnapshot(previews.snapshotJpeg(
                    ctx.pathParam("sceneId"), ctx.pathParam("deviceId"), ctx.pathParam("channelId"), role));
        });

        router.register("openPreview", ctx -> previews.openPreview(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.body()));

        router.register("preview", ctx -> previews.getPreview(
                ctx.pathParam("sceneId"), ctx.pathParam("previewId"), ctx.query("viewId")));

        router.registerRaw("previewContent", ctx -> {
            var payload = previews.readContent(
                    ctx.pathParam("sceneId"), ctx.pathParam("previewId"), ctx.query("viewId"));
            Map<String, String> headers = new LinkedHashMap<>();
            if (payload.codecHeader() != null) headers.put("X-DS-Media-Codec", payload.codecHeader());
            return V2Router.Response.binary(200, payload.contentType(), payload.bytes(), headers);
        });

        router.register("previewLease", ctx -> previews.previewLease(ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("previewId"), ctx.body()));
    }
}
