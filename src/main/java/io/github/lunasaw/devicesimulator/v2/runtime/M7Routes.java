package io.github.lunasaw.devicesimulator.v2.runtime;

import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.CursorCodec;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import io.github.lunasaw.devicesimulator.v2.task.ReportService;

/** Registers all 15 M7 routes (11 instance-level Reports + 4 Runtime Center) on V2Router. */
public final class M7Routes {
    private M7Routes() {}

    public static void register(V2Router router, OperationEngine ops, CursorCodec cursors,
                                ReportService reports, RuntimeCenterService rtCenter) {
        // 1. reports
        router.register("reports", ctx -> M1Routes.paged(cursors, "reports", ctx,
                reports.listReports(ctx.query("sceneId"), ctx.query("type"),
                        ctx.query("favorite") == null ? null : Boolean.valueOf(ctx.query("favorite")),
                        ctx.query("name"), ctx.query("since"), ctx.query("until"))));

        // 2. report
        router.register("report", ctx -> reports.getReport(ctx.pathParam("reportId")));

        // 3. markReport
        router.register("markReport", ctx -> reports.markReport(
                ops, ctx.requestId(), ctx.requestFingerprint(),
                ctx.pathParam("reportId"), ctx.ifMatchRevision(), ctx.body()));

        // 4. findings
        router.register("findings", ctx -> M1Routes.paged(cursors, "findings:" + ctx.pathParam("reportId"), ctx,
                reports.listFindings(ctx.pathParam("reportId"), ctx.query("verdict"), ctx.query("itemId"))));

        // 5. reportEvidence
        router.register("reportEvidence", ctx -> M1Routes.paged(cursors, "reportEvidence:" + ctx.pathParam("reportId"), ctx,
                reports.listEvidence(ctx.pathParam("reportId"), ctx.query("itemId"), ctx.query("evidenceId"))));

        // 6. saveReport
        router.register("saveReport", ctx -> reports.saveReport(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        // 7. importReport
        router.register("importReport", ctx -> reports.importReport(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("sceneId"), ctx.body()));

        // 8. exportReport
        router.register("exportReport", ctx -> reports.exportReport(
                ops, ctx.requestId(), ctx.requestFingerprint(), ctx.pathParam("reportId"), ctx.body()));

        // 9. compareReports
        router.register("compareReports", ctx -> reports.compareReports(
                ctx.pathParam("reportId"), ctx.query("baselineId"), ctx.query("since"), ctx.query("until")));

        // 10. retest
        router.register("retest", ctx -> {
            String rid = ctx.pathParam("reportId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return reports.previewRetest(rid, ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return reports.executeRetest(ops, ctx.requestId(), ctx.requestFingerprint(),
                    rid, ctx.planId(), ctx.body());
        });

        // 11. deleteReport
        router.register("deleteReport", ctx -> {
            String rid = ctx.pathParam("reportId");
            if (ctx.isPreview()) {
                ops.assertNotConsumedForPreview(ctx.requestId());
                return reports.previewDelete(rid, ctx.ifMatchRevision(), ctx.body(), M1Routes.bodyFp(ctx));
            }
            M1Routes.requireExecute(ctx);
            return reports.executeDelete(ops, ctx.requestId(), ctx.requestFingerprint(),
                    rid, ctx.ifMatchRevision(), ctx.planId(), ctx.confirmed(), ctx.body());
        });

        // 12. runtime
        router.register("runtime", ctx -> rtCenter.runtimeOverview());

        // 13. ports
        router.register("ports", ctx -> M1Routes.paged(cursors, "ports", ctx,
                rtCenter.listPorts(ctx.query("ip"), parseInt(ctx.query("port")), ctx.query("transport"),
                        ctx.query("sceneId"), ctx.query("deviceId"), ctx.query("taskId"))));

        // 14. streams
        router.register("streams", ctx -> M1Routes.paged(cursors, "streams", ctx,
                rtCenter.listStreams(ctx.query("sceneId"), ctx.query("sessionId"), ctx.query("taskId"),
                        ctx.query("deviceId"),
                        ctx.query("active") == null ? null : Boolean.valueOf(ctx.query("active")))));

        // 15. logs
        router.register("logs", ctx -> rtCenter.queryLogs(
                ctx.query("sceneId"), ctx.query("operationId"), ctx.query("sessionId"), ctx.query("deviceId"),
                ctx.query("since"), ctx.query("until"), ctx.query("level"),
                parseLong(ctx.query("after")), ctx.query("cursor"),
                ctx.queryInt("limit", 50), cursors, ctx.filterHash()));
    }

    private static Integer parseInt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Integer.parseInt(raw.trim());
    }

    private static Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Long.parseLong(raw.trim());
    }
}
