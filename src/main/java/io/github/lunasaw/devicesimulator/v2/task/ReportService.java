package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.lab.LabService;
import io.github.lunasaw.devicesimulator.v2.lab.TimelineService;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.ReportExporter;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** M7 Instance-Level Reports: survives parent scene deletion, supports export/import, comparison, retest, and retention eviction. */
public final class ReportService {
    private static final class ReportRecord {
        final String reportId;
        final ObjectNode report;
        final List<ObjectNode> findings = new ArrayList<>();
        final List<ObjectNode> evidence = new ArrayList<>();

        ReportRecord(String reportId, ObjectNode report) {
            this.reportId = reportId;
            this.report = Redaction.clean(report);
        }

        ObjectNode toDocument() {
            ObjectNode doc = StrictJson.obj().put("formatVersion", "2");
            doc.set("report", report.deepCopy());
            ArrayNode fArr = doc.putArray("findings");
            findings.forEach(f -> fArr.add(f.deepCopy()));
            ArrayNode eArr = doc.putArray("evidence");
            evidence.forEach(e -> eArr.add(e.deepCopy()));
            return doc;
        }
    }

    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final StagedFileStore files;
    private final SceneService scenes;
    private final DeviceService devices;
    private final LabService labs;
    private final TimelineService timeline;
    private final TestCenterService tc;

    private final Map<String, ReportRecord> reports = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong(0);
    private volatile int maxReports = 500;

    public ReportService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SettingsService settings,
                         StagedFileStore files, SceneService scenes, DeviceService devices, LabService labs,
                         TimelineService timeline, TestCenterService tc) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.files = files;
        this.scenes = scenes;
        this.devices = devices;
        this.labs = labs;
        this.timeline = timeline;
        this.tc = tc;
        reloadFromDisk();
    }

    void setMaxReportsForTest(int max) { this.maxReports = Math.max(1, max); }

    public synchronized void reloadFromDisk() {
        reports.clear();
        long max = 0;
        Path dir = store.resolve("reports");
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                    ObjectNode doc = Redaction.clean(store.readObject(f));
                    if (doc == null) continue;
                    ObjectNode r = (ObjectNode) doc.path("report");
                    String rid = r.path("reportId").asText();
                    ReportRecord rr = new ReportRecord(rid, r);
                    for (JsonNode fn : doc.path("findings")) rr.findings.add((ObjectNode) fn);
                    for (JsonNode ev : doc.path("evidence")) rr.evidence.add((ObjectNode) ev);
                    reports.put(rid, rr);
                    if (rid.startsWith("RPT")) {
                        try { max = Math.max(max, Long.parseLong(rid.substring(3))); } catch (NumberFormatException ignored) {}
                    }
                }
            } catch (IOException e) {
                throw V2Exception.persistFailed("加载实例报告失败: " + e.getMessage());
            }
        }
        seq.set(max);
    }

    /** Hook invoked automatically when PRESSURE or COMPATIBILITY task finishes. */
    public synchronized String createReportFromTask(String sceneId, ObjectNode taskDoc,
                                                    List<ObjectNode> items, List<ObjectNode> metrics) {
        String type = taskDoc.path("type").asText();
        if (!"PRESSURE".equals(type) && !"COMPATIBILITY".equals(type)) return null;
        String rid = "RPT" + seq.incrementAndGet();
        ObjectNode report = buildReportFromTask(rid, sceneId, type + "-" + taskDoc.path("taskId").asText(), taskDoc, items);
        ReportRecord rr = new ReportRecord(rid, report);
        buildFindingsFromTaskItems(rr, sceneId, taskDoc, items);
        storeReportLocked(rr);
        return rid;
    }

    public synchronized List<ObjectNode> listReports(String sceneId, String type, Boolean favorite,
                                                     String name, String since, String until) {
        List<ObjectNode> out = new ArrayList<>();
        for (ReportRecord rr : reports.values()) {
            ObjectNode r = rr.report;
            if (sceneId != null && !sceneId.equals(r.path("sceneId").asText())) continue;
            if (type != null && !type.equals(r.path("type").asText())) continue;
            if (favorite != null && favorite != r.path("favorite").asBoolean()) continue;
            if (name != null && !r.path("name").asText().contains(name)) continue;
            String at = r.path("createdAt").asText();
            if (since != null && at.compareTo(since) < 0) continue;
            if (until != null && at.compareTo(until) > 0) continue;
            out.add(r.deepCopy());
        }
        out.sort(Comparator.comparing((ObjectNode n) -> n.path("createdAt").asText()).reversed()
                .thenComparing(Comparator.comparingInt((ObjectNode n) -> n.path("reportId").asText().length()).reversed())
                .thenComparing(n -> n.path("reportId").asText(), Comparator.reverseOrder()));
        return out;
    }

    public synchronized ObjectNode getReport(String reportId) {
        return requireReport(reportId).report.deepCopy();
    }

    public synchronized List<ObjectNode> listFindings(String reportId, String verdict, String itemId) {
        ReportRecord rr = requireReport(reportId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode f : rr.findings) {
            if (verdict != null && !verdict.equals(f.path("verdict").asText())) continue;
            if (itemId != null && !itemId.equals(f.path("itemId").asText())) continue;
            out.add(f.deepCopy());
        }
        return out;
    }

    public synchronized List<ObjectNode> listEvidence(String reportId, String itemId, String evidenceId) {
        ReportRecord rr = requireReport(reportId);
        Set<String> allowedEvIds = null;
        if (itemId != null) {
            allowedEvIds = new HashSet<>();
            for (ObjectNode f : rr.findings) {
                if (itemId.equals(f.path("itemId").asText())) {
                    for (JsonNode eid : f.path("evidenceIds")) allowedEvIds.add(eid.asText());
                }
            }
        }
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode ev : rr.evidence) {
            String eid = ev.path("evidenceId").asText();
            if (evidenceId != null && !evidenceId.equals(eid)) continue;
            if (allowedEvIds != null && !allowedEvIds.contains(eid)) continue;
            out.add(ev.deepCopy());
        }
        return out;
    }

    private ObjectNode reportTarget(String reportId) {
        ReportRecord rr = reports.get(reportId);
        String sid = rr != null && rr.report.has("sceneId") ? rr.report.path("sceneId").asText("S1") : "S1";
        return StrictJson.obj().put("kind", "REPORT").put("id", reportId).put("sceneId", sid);
    }

    public ObjectNode markReport(OperationEngine ops, String requestId, String fingerprint,
                                 String reportId, Long ifMatch, ObjectNode body) {
        ObjectNode target = reportTarget(reportId);
        return ops.submit(requestId, fingerprint, "markReport", List.of(target), () -> {
            ReportRecord rr = requireReport(reportId);
            RevisionGuard.requireMatch(ifMatch, rr.report.path("revision").asLong(), StrictJson::arr);
        }, handle -> {
            synchronized (this) {
                ReportRecord rr = requireReport(reportId);
                rr.report.put("favorite", body.path("favorite").asBoolean());
                rr.report.put("baseline", body.path("baseline").asBoolean());
                rr.report.put("revision", rr.report.path("revision").asLong() + 1);
                persist(rr);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED")
                        .set("target", StrictJson.obj().put("kind", "REPORT").put("id", reportId).put("sceneId", rr.report.path("sceneId").asText()));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("reportId", reportId));
            }
        });
    }

    public ObjectNode saveReport(OperationEngine ops, String requestId, String fingerprint,
                                 String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "saveReport", List.of(target), () -> {
            scenes.requireExists(sceneId);
            if (body.has("taskId")) tc.getTask(sceneId, body.path("taskId").asText());
            else labs.getLab(sceneId, body.path("labId").asText());
        }, handle -> {
            synchronized (this) {
                String rid = "RPT" + seq.incrementAndGet();
                String name = body.path("name").asText();
                ReportRecord rr;
                if (body.has("taskId")) {
                    String tid = body.path("taskId").asText();
                    ObjectNode taskDoc = tc.getTask(sceneId, tid);
                    List<ObjectNode> items = tc.listTaskItems(sceneId, tid, null, null, null, null, null, null, null);
                    ObjectNode rep = buildReportFromTask(rid, sceneId, name, taskDoc, items);
                    rr = new ReportRecord(rid, rep);
                    buildFindingsFromTaskItems(rr, sceneId, taskDoc, items);
                } else {
                    String labId = body.path("labId").asText();
                    ObjectNode extracted = labs.extract(sceneId, labId, (ObjectNode) body.path("selection"));
                    int stepCount = extracted.path("steps").size();
                    ObjectNode counts = StrictJson.obj()
                            .put("planned", stepCount).put("executed", stepCount)
                            .put("passed", stepCount).put("failed", 0)
                            .put("skipped", 0).put("unconfirmed", 0).put("notStarted", 0).put("inProgress", 0);
                    ObjectNode conditions = defaultConditions(sceneId, "GB_DEVICE", null, null);
                    ObjectNode rep = StrictJson.obj()
                            .put("reportId", rid).put("sceneId", sceneId).put("name", name)
                            .put("type", "MANUAL").put("revision", 1L)
                            .put("favorite", false).put("baseline", false)
                            .put("createdAt", StrictJson.nowUtc());
                    rep.set("counts", counts);
                    rep.set("conditions", conditions);
                    rr = new ReportRecord(rid, rep);
                    int idx = 0;
                    for (JsonNode st : extracted.path("steps")) {
                        idx++;
                        ObjectNode f = StrictJson.obj()
                                .put("itemId", "F" + idx)
                                .put("action", st.path("action").asText())
                                .put("verdict", "PASSED");
                        f.set("target", st.path("target").deepCopy());
                        f.set("stages", st.path("observed").deepCopy());
                        f.set("evidenceIds", st.path("evidenceIds").deepCopy());
                        rr.findings.add(f);
                    }
                    for (JsonNode ev : extracted.path("evidence")) rr.evidence.add((ObjectNode) ev.deepCopy());
                }
                storeReportLocked(rr);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED")
                        .set("target", StrictJson.obj().put("kind", "REPORT").put("id", rid).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("reportId", rid, "sceneId", sceneId));
            }
        });
    }

    public ObjectNode importReport(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "importReport", List.of(target), () -> {
            scenes.requireExists(sceneId);
            byte[] raw = files.readStaged(body.path("fileId").asText(), "REPORT");
            ObjectNode doc = StrictJson.parseRequestObject(raw, StagedFileStore.MAX_DECODED_BYTES);
            if (!"2".equals(doc.path("formatVersion").asText()) || !doc.path("report").isObject()) {
                throw V2Exception.invalidInput("报告文档格式无效，需符合 DS2ReportDocument formatVersion=2", "/fileId");
            }
        }, handle -> {
            synchronized (this) {
                byte[] raw = files.readStaged(body.path("fileId").asText(), "REPORT");
                ObjectNode doc = StrictJson.parseRequestObject(raw, StagedFileStore.MAX_DECODED_BYTES);
                ObjectNode orig = (ObjectNode) doc.path("report").deepCopy();
                String origId = orig.path("reportId").asText();
                String newId = "RPT" + seq.incrementAndGet();
                orig.put("reportId", newId)
                        .put("sceneId", sceneId)
                        .put("revision", 1L)
                        .put("sourceReportId", origId)
                        .put("createdAt", StrictJson.nowUtc());
                ReportRecord rr = new ReportRecord(newId, orig);
                for (JsonNode fn : doc.path("findings")) rr.findings.add((ObjectNode) fn.deepCopy());
                for (JsonNode ev : doc.path("evidence")) rr.evidence.add((ObjectNode) ev.deepCopy());
                storeReportLocked(rr);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED")
                        .set("target", StrictJson.obj().put("kind", "REPORT").put("id", newId).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("reportId", newId, "sceneId", sceneId));
            }
        });
    }

    public ObjectNode exportReport(OperationEngine ops, String requestId, String fingerprint,
                                   String reportId, ObjectNode body) {
        ObjectNode target = reportTarget(reportId);
        return ops.submit(requestId, fingerprint, "exportReport", List.of(target), () -> {
            requireReport(reportId);
        }, handle -> {
            synchronized (this) {
                ReportRecord rr = requireReport(reportId);
                String fmt = body.path("format").asText("JSON");
                byte[] bytes = ReportExporter.export(fmt, rr.toDocument());
                String fileId = files.createExport(fmt, bytes, Duration.ofMinutes(30));
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED")
                        .set("target", StrictJson.obj().put("kind", "FILE").put("id", fileId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("fileId", fileId, "reportId", reportId));
            }
        });
    }

    public synchronized ObjectNode compareReports(String currentId, String baselineId, String since, String until) {
        ReportRecord cur = requireReport(currentId);
        ReportRecord base = requireReport(baselineId);

        ObjectNode out = StrictJson.obj()
                .put("baselineId", baselineId)
                .put("currentId", currentId);
        ArrayNode diffs = out.putArray("differences");
        ArrayNode newFailures = out.putArray("newFailures");
        ArrayNode recovered = out.putArray("recovered");
        ArrayNode incomparable = out.putArray("incomparable");
        ArrayNode trend = out.putArray("trend");

        JsonNode bc = base.report.path("conditions");
        JsonNode cc = cur.report.path("conditions");
        String basePolicy = bc.path("identityPolicy").asText("");
        String curPolicy = cc.path("identityPolicy").asText("");
        boolean identityMismatch = !basePolicy.equals(curPolicy) || "FRESH".equals(curPolicy) || "FRESH".equals(basePolicy);
        addDiffIfChanged(diffs, "/conditions/identityPolicy", basePolicy, curPolicy);
        addDiffIfChanged(diffs, "/type", base.report.path("type").asText(""), cur.report.path("type").asText(""));
        addDiffIfChanged(diffs, "/conditions/standard/protocol", bc.path("standard").path("protocol").asText(""), cc.path("standard").path("protocol").asText(""));
        addDiffIfChanged(diffs, "/conditions/standard/version", bc.path("standard").path("version").asText(""), cc.path("standard").path("version").asText(""));
        addDiffIfChanged(diffs, "/conditions/role", bc.path("role").asText(""), cc.path("role").asText(""));
        addDiffIfChanged(diffs, "/conditions/networkMode", bc.path("networkMode").asText(""), cc.path("networkMode").asText(""));

        boolean fixed = "FIXED".equals(curPolicy);
        for (var key : List.of("/pressure/peerId", "/pressure/lowerId", "/pressure/load/action",
                "/pressure/load/mode", "/pressure/load/ratePerSecond", "/pressure/load/concurrency", "/durationMs")) {
            addDiffIfChanged(diffs, "/conditions" + key, bc.at(key).asText(""), cc.at(key).asText(""));
        }
        boolean sameTarget = base.report.path("sceneId").equals(cur.report.path("sceneId"))
                && bc.at("/pressure/peerId").equals(cc.at("/pressure/peerId"))
                && bc.at("/pressure/lowerId").equals(cc.at("/pressure/lowerId"))
                && bc.path("role").equals(cc.path("role"));
        boolean sameGeneration = bc.at("/pressure/devices/generation").equals(cc.at("/pressure/devices/generation"));
        if (!sameGeneration) addDiffIfChanged(diffs, "/conditions/pressure/devices/generation", "原生成规则", "生成规则已更改");
        if (cc.has("pressure") && (!sameTarget || fixed && !sameGeneration)) identityMismatch = true;
        Map<String, ObjectNode> baseByKey = new HashMap<>();
        for (ObjectNode f : base.findings) baseByKey.put(findingKey(f, fixed), f);

        for (ObjectNode f : cur.findings) {
            if (identityMismatch) {
                incomparable.add(f.deepCopy());
                continue;
            }
            ObjectNode bf = baseByKey.get(findingKey(f, fixed));
            if (bf == null) {
                incomparable.add(f.deepCopy());
                continue;
            }
            String bv = bf.path("verdict").asText();
            String cv = f.path("verdict").asText();
            if (!"FAILED".equals(bv) && "FAILED".equals(cv)) newFailures.add(f.deepCopy());
            else if ("FAILED".equals(bv) && "PASSED".equals(cv)) recovered.add(f.deepCopy());
        }

        for (ReportRecord rr : List.of(base, cur)) {
            String at = rr.report.path("createdAt").asText();
            if (since != null && at.compareTo(since) < 0) continue;
            if (until != null && at.compareTo(until) > 0) continue;
            ObjectNode pt = StrictJson.obj().put("reportId", rr.reportId).put("at", at);
            pt.set("counts", rr.report.path("counts").deepCopy());
            trend.add(pt);
        }
        return out;
    }

    private static void addDiffIfChanged(ArrayNode diffs, String path, String before, String after) {
        if (!before.equals(after)) {
            diffs.add(StrictJson.obj().put("path", path)
                    .put("before", before.isEmpty() ? "NONE" : before)
                    .put("after", after.isEmpty() ? "NONE" : after));
        }
    }

    private String retestImpactSignature(String sceneId, ReportRecord rr, Set<String> wanted) {
        StringBuilder sb = new StringBuilder("retest:").append(rr.reportId).append(":").append(rr.report.path("revision").asLong());
        for (ObjectNode f : rr.findings) {
            if (wanted.contains(f.path("itemId").asText())) {
                JsonNode t = f.path("target");
                sb.append('|').append(f.path("itemId").asText()).append('=').append(t.path("kind").asText()).append(':').append(t.path("id").asText());
                if ("DEVICE".equals(t.path("kind").asText()) && devices.existsInScene(sceneId, t.path("id").asText())) {
                    sb.append('@').append(devices.deviceRevision(sceneId, t.path("id").asText()));
                }
            }
        }
        return sb.toString();
    }

    public synchronized ObjectNode previewRetest(String reportId, ObjectNode body, String bodyFp) {
        ReportRecord rr = requireReport(reportId);
        String sceneId = rr.report.path("sceneId").asText();
        if (!scenes.exists(sceneId)) {
            throw V2Exception.unprocessable("MISSING_REFERENCE",
                    "报告所属场景 " + sceneId + " 已删除，无法原样重测", "可查看/导出报告，或导入到现有场景重新编排测试");
        }
        Set<String> wanted = new HashSet<>();
        for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());
        List<ObjectNode> targets = new ArrayList<>();
        for (ObjectNode f : rr.findings) {
            if (wanted.contains(f.path("itemId").asText())) {
                ObjectNode t = (ObjectNode) f.path("target").deepCopy();
                if ("DEVICE".equals(t.path("kind").asText()) && !devices.existsInScene(sceneId, t.path("id").asText())) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE",
                            "重测目标设备 " + t.path("id").asText() + " 已不存在", "请移除已删除对象后重试");
                }
                targets.add(t);
            }
        }
        if (targets.isEmpty()) throw V2Exception.notFound("未找到要重测的报告明细项");
        return plans.create("retest", bodyFp, retestImpactSignature(sceneId, rr, wanted),
                true, false, false, targets, List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeRetest(OperationEngine ops, String requestId, String fingerprint,
                                    String reportId, String planId, ObjectNode body) {
        ObjectNode target = reportTarget(reportId);
        return ops.submit(requestId, fingerprint, "retest", List.of(target), () -> {
            synchronized (this) {
                ReportRecord rr = requireReport(reportId);
                String sceneId = rr.report.path("sceneId").asText();
                if (!scenes.exists(sceneId)) {
                    throw V2Exception.unprocessable("MISSING_REFERENCE", "报告所属场景已删除，无法重测", "请核对场景存在性");
                }
                Set<String> wanted = new HashSet<>();
                for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());
                for (ObjectNode f : rr.findings) {
                    if (wanted.contains(f.path("itemId").asText())) {
                        JsonNode t = f.path("target");
                        if ("DEVICE".equals(t.path("kind").asText()) && !devices.existsInScene(sceneId, t.path("id").asText())) {
                            throw V2Exception.unprocessable("MISSING_REFERENCE",
                                    "重测目标设备 " + t.path("id").asText() + " 已不存在", "请移除已删除对象后重试");
                        }
                    }
                }
                plans.verify(planId, "retest", fingerprint, retestImpactSignature(sceneId, rr, wanted), false);
            }
        }, handle -> {
            synchronized (this) {
                ReportRecord rr = requireReport(reportId);
                String sceneId = rr.report.path("sceneId").asText();
                String newId = "RPT" + seq.incrementAndGet();
                ObjectNode rep = rr.report.deepCopy();
                rep.put("reportId", newId).put("revision", 1L).put("sourceReportId", reportId)
                        .put("createdAt", StrictJson.nowUtc());
                ReportRecord child = new ReportRecord(newId, rep);
                Set<String> wanted = new HashSet<>();
                for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());
                int passed = 0, failed = 0;
                for (ObjectNode f : rr.findings) {
                    if (wanted.contains(f.path("itemId").asText())) {
                        ObjectNode cf = f.deepCopy();
                        JsonNode t = cf.path("target");
                        boolean ok = true;
                        if ("DEVICE".equals(t.path("kind").asText())) {
                            ok = devices.existsInScene(sceneId, t.path("id").asText())
                                    && devices.isDeviceOnline(sceneId, t.path("id").asText());
                        }
                        if (ok) {
                            cf.put("verdict", "PASSED").put("executedAt", StrictJson.nowUtc());
                            passed++;
                        } else {
                            cf.put("verdict", "FAILED").put("executedAt", StrictJson.nowUtc());
                            cf.set("issue", V2Exception.of(200, "UNREACHABLE",
                                    "重测目标设备处于离线状态", "APPLY", true, "先启动目标设备再重测").toIssueNode());
                            failed++;
                        }
                        child.findings.add(cf);
                    }
                }
                int n = child.findings.size();
                rep.set("counts", StrictJson.obj().put("planned", n).put("executed", n).put("passed", passed)
                        .put("failed", failed).put("skipped", 0).put("unconfirmed", 0).put("notStarted", 0).put("inProgress", 0));
                storeReportLocked(child);
                ObjectNode res = StrictJson.obj().put("state", failed == 0 ? "SUCCEEDED" : (passed == 0 ? "FAILED" : "PARTIAL")).put("effect", "SAVED")
                        .set("target", StrictJson.obj().put("kind", "REPORT").put("id", newId).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("reportId", newId, "sceneId", sceneId));
            }
        });
    }

    public synchronized ObjectNode previewDelete(String reportId, Long ifMatch, ObjectNode body, String bodyFp) {
        ReportRecord rr = requireReport(reportId);
        RevisionGuard.requireMatch(ifMatch, rr.report.path("revision").asLong(), StrictJson::arr);
        ObjectNode target = StrictJson.obj().put("kind", "REPORT").put("id", reportId).put("sceneId", rr.report.path("sceneId").asText());
        return plans.create("deleteReport", bodyFp, "delRpt:" + reportId + ":" + rr.report.path("revision").asLong(),
                true, false, true, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String reportId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = reportTarget(reportId);
        return ops.submit(requestId, fingerprint, "deleteReport", List.of(target), () -> {
            ReportRecord rr = requireReport(reportId);
            RevisionGuard.requireMatch(ifMatch, rr.report.path("revision").asLong(), StrictJson::arr);
            plans.verify(planId, "deleteReport", fingerprint, "delRpt:" + reportId + ":" + rr.report.path("revision").asLong(), confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) {
                throw V2Exception.planRequired("删除报告必须 confirm=DELETE");
            }
        }, handle -> {
            synchronized (this) {
                ReportRecord rr = reports.remove(reportId);
                store.deleteIfExists(store.resolve("reports", reportId + ".json"));
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED")
                        .set("target", StrictJson.obj().put("kind", "REPORT").put("id", reportId)
                                .put("sceneId", rr == null ? "S1" : rr.report.path("sceneId").asText()));
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("reportId", reportId));
            }
        });
    }

    public synchronized void evictIfNeeded() {
        evictToCapacityLocked(maxReports);
    }

    private void evictToCapacityLocked(int limit) {
        while (reports.size() > limit) {
            String victim = reports.values().stream()
                    .filter(r -> !r.report.path("favorite").asBoolean(false))
                    .min(Comparator.comparing(r -> r.report.path("createdAt").asText()))
                    .map(r -> r.reportId)
                    .orElse(null);
            if (victim == null) {
                throw V2Exception.persistFailed("报告存储已达上限且全部为收藏报告，无法自动淘汰");
            }
            reports.remove(victim);
            store.deleteIfExists(store.resolve("reports", victim + ".json"));
        }
    }

    // ==================== Helpers ====================

    private void storeReportLocked(ReportRecord rr) {
        evictToCapacityLocked(Math.max(0, maxReports - 1));
        rr.findings.replaceAll(Redaction::clean);
        rr.evidence.replaceAll(Redaction::clean);
        reports.put(rr.reportId, rr);
        persist(rr);
    }

    private void persist(ReportRecord rr) {
        store.writeAtomic(store.resolve("reports", rr.reportId + ".json"), rr.toDocument());
    }

    private ReportRecord requireReport(String reportId) {
        ReportRecord rr = reports.get(reportId);
        if (rr == null) throw V2Exception.notFound("未找到报告: " + reportId);
        return rr;
    }

    private ObjectNode buildReportFromTask(String reportId, String sceneId, String name,
                                           ObjectNode taskDoc, List<ObjectNode> items) {
        String type = taskDoc.path("type").asText("COMPATIBILITY");
        if (!"PRESSURE".equals(type) && !"COMPATIBILITY".equals(type)) type = "MANUAL";
        ObjectNode rep = StrictJson.obj()
                .put("reportId", reportId)
                .put("sceneId", sceneId)
                .put("name", name)
                .put("type", type)
                .put("revision", 1L)
                .put("favorite", false)
                .put("baseline", false)
                .put("createdAt", StrictJson.nowUtc())
                .put("taskId", taskDoc.path("taskId").asText());
        rep.set("counts", taskDoc.path("counts").deepCopy());
        if (taskDoc.has("cleanup")) rep.set("cleanup", taskDoc.path("cleanup").deepCopy());
        if (taskDoc.has("latest")) rep.set("metrics", taskDoc.path("latest").deepCopy());

        String role = "GB_DEVICE";
        ObjectNode standard = StrictJson.obj().put("protocol", "GB28181").put("version", "2022");
        if (taskDoc.has("pressure")) {
            JsonNode pr = taskDoc.path("pressure");
            role = pr.path("role").asText("GB_DEVICE");
            if ("ONVIF".equals(pr.path("protocol").asText())) {
                standard = StrictJson.obj().put("protocol", "ONVIF").set("profiles", pr.has("profiles") ? pr.path("profiles").deepCopy() : StrictJson.arr().add("S"));
            } else {
                standard = StrictJson.obj().put("protocol", "GB28181").put("version", pr.path("version").asText("2022"));
            }
        } else if (taskDoc.has("compatibility")) {
            JsonNode cm = taskDoc.path("compatibility");
            role = cm.path("role").asText("GB_DEVICE");
            if (cm.has("standard")) standard = (ObjectNode) cm.path("standard").deepCopy();
        }
        ObjectNode cond = defaultConditions(sceneId, role, standard,
                taskDoc.has("identityPolicy") ? taskDoc.path("identityPolicy").asText() : null);
        if (taskDoc.has("pressure")) {
            var pressure = taskDoc.path("pressure");
            cond.set("pressure", pressure.deepCopy());
            cond.put("durationMs", pressure.at("/load/durationSeconds").asLong() * 1000L);
            if (taskDoc.hasNonNull("endedAt") && taskDoc.hasNonNull("startedAt")) {
                var start = java.time.Instant.parse(taskDoc.path("startedAt").asText());
                var end = java.time.Instant.parse(taskDoc.path("endedAt").asText());
                cond.put("actualDurationMs", Math.max(0L, Duration.between(start, end).toMillis()));
            }
            cond.putObject("peer").put("kind", "PEER").put("sceneId", sceneId).put("id", pressure.path("peerId").asText());
            var targets = cond.putArray("targets");
            for (var item : items) if (item.has("target")) targets.add(item.path("target").deepCopy());
            if (targets.isEmpty()) targets.add(cond.path("peer").deepCopy());
        }
        rep.set("conditions", cond);
        return rep;
    }

    private ObjectNode defaultConditions(String sceneId, String role, ObjectNode standard, String idPolicy) {
        ObjectNode cond = StrictJson.obj()
                .put("role", role)
                .put("durationMs", 1000)
                .put("runId", runtime.runId());
        cond.set("standard", standard != null ? standard : StrictJson.obj().put("protocol", "GB28181").put("version", "2022"));
        cond.putArray("targets").add(StrictJson.obj().put("kind", "SCENE").put("id", sceneId));
        cond.putArray("configuration");
        cond.putArray("versions").add(StrictJson.obj().put("key", "simulator").put("value", OpenApiCatalog.load().contractVersion()));
        if (idPolicy != null) cond.put("identityPolicy", idPolicy);
        return cond;
    }

    private void buildFindingsFromTaskItems(ReportRecord rr, String sceneId, ObjectNode taskDoc, List<ObjectNode> items) {
        for (ObjectNode it : items) {
            String st = it.path("state").asText("PASSED");
            String verdict = switch (st) {
                case "PASSED", "FAILED", "SKIPPED", "UNCONFIRMED", "NOT_STARTED" -> st;
                default -> "UNCONFIRMED";
            };
            ObjectNode f = StrictJson.obj()
                    .put("itemId", it.path("itemId").asText())
                    .put("action", it.path("action").asText("EXECUTE"))
                    .put("verdict", verdict)
                    .put("executedAt", StrictJson.nowUtc());
            f.set("target", it.has("target") ? it.path("target").deepCopy()
                    : StrictJson.obj().put("kind", "SCENE").put("id", sceneId));
            f.set("stages", it.has("stages") ? it.path("stages").deepCopy() : StrictJson.arr());
            f.putArray("evidenceIds");
            if (it.has("issue")) f.set("issue", it.path("issue").deepCopy());
            if (it.has("cleanup")) f.set("cleanup", it.path("cleanup").deepCopy());
            if (it.has("ordinal")) f.put("ordinal", it.path("ordinal").asInt());
            if (it.has("rowId")) f.put("rowId", it.path("rowId").asText());
            rr.findings.add(f);
        }
    }

    private static String findingKey(ObjectNode f, boolean fixed) {
        String target = fixed && f.has("ordinal") ? "ordinal:" + f.path("ordinal").asInt() : f.path("target").path("id").asText();
        return target + "::" + f.path("action").asText();
    }
}
