package io.github.lunasaw.devicesimulator.v2.task;

import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.runtime.M1Routes;

/** Registers all 14 M6 Test Center routes on V2Router. */
public final class M6Routes {
    private M6Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                RecipeService recipes, TestCenterService tc) {
        // 1. batch
        router.register("batch", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return tc.previewBatch(sid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return tc.executeBatch(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.planId(), ctx.confirmed(), ctx.body());
        });

        // 2. recipes
        router.register("recipes", ctx -> M1Routes.paged(cursors, "recipes:" + ctx.pathParam("sceneId"), ctx,
                recipes.listRecipes(ctx.pathParam("sceneId"))));

        // 3. saveRecipe
        router.register("saveRecipe", ctx -> recipes.saveRecipe(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        // 4. editRecipe
        router.register("editRecipe", ctx -> recipes.editRecipe(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"),
                ctx.pathParam("recipeId"), ctx.ifMatchRevision(), ctx.body()));

        // 5. deleteRecipe
        router.register("deleteRecipe", ctx -> {
            String sid = ctx.pathParam("sceneId"), rid = ctx.pathParam("recipeId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return recipes.previewDelete(sid, rid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return recipes.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, rid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        // 6. exportInventory
        router.register("exportInventory", ctx -> tc.exportInventory(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        // 7. startPressure
        router.register("startPressure", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return tc.previewPressure(sid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return tc.executePressure(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.planId(), ctx.body());
        });

        // 8. checkCompatibility
        router.register("checkCompatibility", ctx -> {
            String sid = ctx.pathParam("sceneId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return tc.previewCompatibility(sid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return tc.executeCompatibility(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, ctx.planId(), ctx.body());
        });

        // 9. tasks
        router.register("tasks", ctx -> M1Routes.paged(cursors, "tasks", ctx,
                tc.listTasks(ctx.query("sceneId"), ctx.query("type"),
                        ctx.query("active") == null ? null : Boolean.valueOf(ctx.query("active")),
                        ctx.query("deviceId"))));

        // 10. task
        router.register("task", ctx -> tc.getTask(ctx.pathParam("sceneId"), ctx.pathParam("taskId")));

        // 11. taskItems
        router.register("taskItems", ctx -> M1Routes.paged(cursors, "taskItems:" + ctx.pathParam("taskId"), ctx,
                tc.listTaskItems(ctx.pathParam("sceneId"), ctx.pathParam("taskId"),
                        ctx.query("itemId"), ctx.query("deviceId"),
                        parseInt(ctx.query("ordinal")), parseInt(ctx.query("row")),
                        ctx.query("rowId"),
                        ctx.query("failedOnly") == null ? null : Boolean.valueOf(ctx.query("failedOnly")),
                        ctx.query("cleanupPending") == null ? null : Boolean.valueOf(ctx.query("cleanupPending")))));

        // 12. metrics
        router.register("metrics", ctx -> M1Routes.paged(cursors, "metrics:" + ctx.pathParam("taskId"), ctx,
                tc.listMetrics(ctx.pathParam("sceneId"), ctx.pathParam("taskId"),
                        ctx.query("since"), ctx.query("until"))));

        // 13. stopTask
        router.register("stopTask", ctx -> tc.stopTask(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"),
                ctx.pathParam("taskId"), ctx.body()));

        // 14. retryItems
        router.register("retryItems", ctx -> {
            String sid = ctx.pathParam("sceneId"), tid = ctx.pathParam("taskId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return tc.previewRetryItems(sid, tid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return tc.executeRetryItems(ops, ctx.requestId(), ctx.requestFingerprint(),
                    sid, tid, ctx.planId(), ctx.body());
        });
    }

    private static Integer parseInt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Integer.parseInt(raw.trim());
    }
}
