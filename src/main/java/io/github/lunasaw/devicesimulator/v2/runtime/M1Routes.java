package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.*;
import io.github.lunasaw.devicesimulator.v2.store.BackupManager;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;

import java.util.List;
import java.util.Map;

/** Registers the 17 Milestone-1 endpoints on V2Router. */
public final class M1Routes {
    private M1Routes() {}

    public static void register(V2Router router, OpenApiCatalog catalog, InstanceRuntime runtime,
                                OperationEngine ops, PlanEngine plans, CursorCodec cursors,
                                SettingsService settings, DeploymentPolicy policy,
                                StagedFileStore files, BackupManager backups, CapabilityCatalog caps) {
        router.register("instance", ctx -> runtime.instanceView(catalog));

        router.register("capabilities", ctx -> {
            var list = caps.query(ctx.query("sceneId"), ctx.query("deviceId"), ctx.query("peerId"),
                    ctx.query("action"), ctx.query("version"), ctx.query("networkMode"));
            return paged(cursors, "capabilities", ctx, list);
        });

        router.register("operation", ctx -> ops.getOperation(ctx.pathParam("operationId")));

        router.register("byRequest", ctx -> ops.getByRequest(ctx.pathParam("requestId")));

        router.register("operations", ctx -> ops.listOperations(
                cursors, ctx.filterHash(), ctx.query("sceneId"), ctx.query("deviceId"),
                ctx.query("action"), ctx.query("state"), ctx.query("since"),
                ctx.queryInt("limit", 50), ctx.query("cursor")));

        router.register("allocations", ctx -> plans.listAllocations(
                ctx.pathParam("planId"), cursors, ctx.filterHash(),
                ctx.queryInt("limit", 50), ctx.query("cursor")));

        router.register("credentials", ctx -> {
            String protocol = ctx.query("protocol");
            String scope = ctx.query("scope");
            Boolean ready = ctx.queryBool("ready");
            var list = policy.listCredentials().stream().filter(c ->
                    (protocol == null || protocol.equals(c.path("protocol").asText())) &&
                    (scope == null || scope.equals(c.path("scope").asText())) &&
                    (ready == null || ready == c.path("ready").asBoolean())
            ).toList();
            return paged(cursors, "credentials", ctx, list);
        });

        router.register("endpoints", ctx -> {
            String role = ctx.query("role");
            String search = ctx.query("search");
            var list = policy.listEndpoints().stream().filter(ep ->
                    (role == null || role.equals(ep.path("role").asText())) &&
                    (search == null || ep.path("alias").asText().contains(search) || ep.path("targetRef").asText().contains(search))
            ).toList();
            return paged(cursors, "endpoints", ctx, list);
        });

        router.register("settings", ctx -> settings.getState());

        router.register("configureSettings", ctx -> {
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return settings.previewConfigure(ctx.ifMatchRevision(), ctx.body(), bodyFp(ctx));
            }
            requireExecute(ctx);
            return settings.executeConfigure(ops, ctx.requestId(), ctx.requestFingerprint(),
                    ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("applySettings", ctx -> {
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return settings.previewApply(ctx.ifMatchRevision(), ctx.body(), bodyFp(ctx));
            }
            requireExecute(ctx);
            return settings.executeApply(ops, ctx.requestId(), ctx.requestFingerprint(),
                    ctx.ifMatchRevision(), ctx.planId(), ctx.body());
        });

        router.register("backups", ctx -> paged(cursors, "backups", ctx, backups.listBackups()));

        router.register("backup", ctx -> backups.createBackup(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.body().path("name").asText()));

        router.register("restore", ctx -> {
            String bkId = ctx.pathParam("backupId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return backups.previewRestore(bkId, ctx.body(), bodyFp(ctx));
            }
            requireExecute(ctx);
            return backups.executeRestore(ops, ctx.requestId(), ctx.requestFingerprint(),
                    bkId, ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("deleteBackup", ctx -> {
            String bkId = ctx.pathParam("backupId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return backups.previewDelete(bkId, ctx.ifMatchRevision(), ctx.body(), bodyFp(ctx));
            }
            requireExecute(ctx);
            return backups.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    bkId, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        router.register("stageFile", ctx -> {
            ObjectNode body = ctx.body();
            String purpose = body.path("purpose").asText();
            String format = body.path("format").asText();
            String sha = body.path("sha256").asText();
            String b64 = body.path("contentBase64").asText();
            ObjectNode target = StrictJson.obj().put("kind", "FILE").put("id", "staging");
            return ops.submit(ctx.requestId(), ctx.requestFingerprint(), "stageFile", List.of(target),
                    () -> {
                        if (b64 == null || b64.isEmpty()) throw V2Exception.invalidInput("文件内容不能为空", "/contentBase64");
                        byte[] decoded;
                        try {
                            decoded = java.util.Base64.getDecoder().decode(b64);
                        } catch (IllegalArgumentException e) {
                            throw V2Exception.invalidInput("contentBase64 不是有效的 Base64 编码", "/contentBase64");
                        }
                        if (decoded.length == 0) throw V2Exception.invalidInput("解码后的文件内容为空", "/contentBase64");
                        if (decoded.length > StagedFileStore.MAX_DECODED_BYTES) {
                            throw V2Exception.tooLarge("解码后文件大小超过 16 MiB 上限");
                        }
                        String actualSha = StrictJson.sha256Hex(decoded);
                        if (!actualSha.equalsIgnoreCase(sha)) {
                            throw V2Exception.invalidInput("文件 sha256 校验不匹配", "/sha256");
                        }
                    },
                    handle -> {
                        String fileId = files.stage(purpose, format, sha, b64);
                        ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                        res.set("target", StrictJson.obj().put("kind", "FILE").put("id", fileId));
                        return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("fileId", fileId));
                    });
        });

        router.register("file", ctx -> files.readExport(ctx.pathParam("fileId")));
    }

    public static void requireExecute(V2Router.RequestContext ctx) {
        if (!ctx.isExecute()) {
            throw V2Exception.planRequired("该操作必须显式传入 X-DS-Mode: EXECUTE");
        }
    }

    public static String bodyFp(V2Router.RequestContext ctx) {
        return StrictJson.sha256Hex(ctx.method() + "\n" + ctx.rawPath() + "\n" + StrictJson.canonical(ctx.body()));
    }

    public static ObjectNode paged(CursorCodec cursors, String scope, V2Router.RequestContext ctx, List<ObjectNode> items) {
        var slice = cursors.paginate(scope, ctx.filterHash(), items, ctx.queryInt("limit", 50), ctx.query("cursor"));
        ObjectNode out = StrictJson.obj();
        ArrayNode arr = out.putArray("items");
        slice.items().forEach(arr::add);
        out.put("total", slice.total());
        out.put("asOf", slice.asOf());
        if (slice.nextCursor() != null) out.put("nextCursor", slice.nextCursor());
        return out;
    }
}
