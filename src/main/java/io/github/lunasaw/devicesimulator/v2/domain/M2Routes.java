package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Registers the 22 Milestone-2 endpoints on V2Router. */
public final class M2Routes {
    private M2Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                SceneService scenes, TemplateService templates, GroupService groups,
                                Function<String, Integer> activeStreamsByScene) {
        router.register("resolve", ctx -> M1Routes.paged(cursors, "resolve", ctx,
                scenes.resolve(ctx.query("kind"), ctx.query("name"), ctx.query("sceneId"))));

        router.register("workspace", ctx -> {
            String sceneId = ctx.pathParam("sceneId");
            int streams = activeStreamsByScene == null ? 0 : activeStreamsByScene.apply(sceneId);
            return scenes.workspace(sceneId, List.of(), List.of(), streams);
        });

        router.register("demo", ctx -> scenes.startDemo(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.body().path("protocol").asText(),
                ctx.body().has("viewId") ? ctx.body().path("viewId").asText() : null));

        router.register("resetDemo", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return scenes.previewResetDemo(sid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return scenes.executeResetDemo(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("scenes", ctx -> M1Routes.paged(cursors, "scenes", ctx,
                scenes.listScenes(ctx.queryBool("demo"), ctx.query("state"), ctx.query("search"))));

        router.register("scene", ctx -> scenes.getScene(ctx.pathParam("sceneId")));

        router.register("createScene", ctx -> scenes.createScene(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.body().path("name").asText(),
                ctx.body().path("template").asText("EMPTY")));

        router.register("editScene", ctx -> scenes.editScene(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.ifMatchRevision(),
                ctx.body().has("name") ? ctx.body().path("name").asText() : null,
                ctx.body().has("autoStart") ? ctx.body().path("autoStart").asBoolean() : null));

        router.register("importScene", ctx -> {
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return scenes.previewImport(ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return scenes.executeImport(ops, ctx.requestId(), ctx.requestFingerprint(), ctx.planId(), ctx.body());
        });

        router.register("copyScene", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return scenes.previewCopy(sid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return scenes.executeCopy(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("runScene", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return scenes.previewRunScene(sid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return scenes.executeRunScene(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("deleteScene", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return scenes.previewDelete(sid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return scenes.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("groups", ctx -> M1Routes.paged(cursors, "groups:" + ctx.pathParam("sceneId"), ctx,
                groups.list(ctx.pathParam("sceneId"))));

        router.register("createGroup", ctx -> groups.createGroup(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.body().path("name").asText(),
                toStringList(ctx.body().path("deviceIds"))));

        router.register("editGroup", ctx -> groups.editGroup(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("sceneId"), ctx.pathParam("groupId"), ctx.ifMatchRevision(),
                ctx.body().has("name") ? ctx.body().path("name").asText() : null,
                ctx.body().has("deviceIds") ? toStringList(ctx.body().path("deviceIds")) : null));

        router.register("deleteGroup", ctx -> {
            String sid = ctx.pathParam("sceneId"), gid = ctx.pathParam("groupId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return groups.previewDelete(sid, gid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return groups.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, gid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("templates", ctx -> M1Routes.paged(cursors, "templates", ctx,
                templates.list(ctx.query("type"), ctx.queryBool("builtIn"))));

        router.register("template", ctx -> templates.getTemplate(ctx.pathParam("templateId")));

        router.register("createTemplate", ctx -> templates.createTemplate(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.body()));

        router.register("copyTemplate", ctx -> templates.copyTemplate(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("templateId"), ctx.ifMatchRevision(), ctx.body().path("name").asText()));

        router.register("editTemplate", ctx -> templates.editTemplate(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("templateId"), ctx.ifMatchRevision(), ctx.body()));

        router.register("deleteTemplate", ctx -> {
            String tid = ctx.pathParam("templateId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return templates.previewDelete(tid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return templates.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    tid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });
    }

    private static List<String> toStringList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) arr.forEach(n -> out.add(n.asText()));
        return out;
    }
}
