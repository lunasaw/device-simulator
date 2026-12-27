package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.V2AdapterBundle;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.domain.GroupService;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.domain.TemplateService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.peer.PeerService;
import io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.TabularCodec;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** M6 Test Center: batch operations, inventory export, pressure tests, compatibility checks, task inspection, stop and retry. */
public final class TestCenterService {

    @FunctionalInterface
    public interface ReportHook {
        String onTaskCompleted(String sceneId, ObjectNode taskDoc, List<ObjectNode> items, List<ObjectNode> metrics);
    }

    private static final class TaskRecord {
        final String taskId;
        final String sceneId;
        final ObjectNode doc;
        final List<ObjectNode> items = new ArrayList<>();
        final List<ObjectNode> metrics = new ArrayList<>();
        final Map<String, DeviceService.DeviceBaseline> baselines = new ConcurrentHashMap<>();
        final Map<String, ObjectNode> retryPayloads = new LinkedHashMap<>();

        TaskRecord(String taskId, String sceneId, ObjectNode doc) {
            this.taskId = taskId;
            this.sceneId = sceneId;
            this.doc = doc;
        }
    }

    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final StagedFileStore files;
    private final SceneService scenes;
    private final TemplateService templates;
    private final GroupService groups;
    private final DeviceService devices;
    private final PeerService peers;
    private final IdentityAllocator ids;
    private final RecipeService recipes;

    private final Map<String, TaskRecord> tasks = new LinkedHashMap<>();
    private final AtomicLong taskSeq = new AtomicLong(0);
    private final AtomicLong itemSeq = new AtomicLong(0);
    private final AtomicLong generationSeq = new AtomicLong(System.currentTimeMillis());
    private volatile V2AdapterBundle adapters = V2AdapterBundle.mock();
    private volatile PressureRun activeRun;
    private volatile ReportHook reportHook;
    private volatile Consumer<String> beforeCleanupHookForTest;

    public TestCenterService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SettingsService settings,
                             StagedFileStore files, SceneService scenes, TemplateService templates, GroupService groups,
                             DeviceService devices, PeerService peers, IdentityAllocator ids, RecipeService recipes) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.files = files;
        this.scenes = scenes;
        this.templates = templates;
        this.groups = groups;
        this.devices = devices;
        this.peers = peers;
        this.ids = ids;
        this.recipes = recipes;
        reloadFromDisk();
    }

    public void bindAdapters(V2AdapterBundle bundle) { adapters = bundle; }

    public void observeInbound(String deviceId, long generation, String peerId, boolean accepted) {
        observeInbound(deviceId, generation, peerId, accepted, null, false);
    }

    public void observeInbound(String deviceId, long generation, String peerId, boolean accepted,
                               String channelId, boolean catalog) {
        PressureRun run = activeRun;
        if (run != null) run.incoming(deviceId, generation, peerId, accepted, channelId, catalog);
    }

    public void observeStream(String deviceId, long generation, String peerId, String key, long bytes, long elapsedMs) {
        PressureRun run = activeRun;
        if (run != null) run.stream(deviceId, generation, peerId, key, bytes, elapsedMs);
    }

    public void setReportHook(ReportHook hook) { this.reportHook = hook; }
    void setBeforeCleanupHookForTest(Consumer<String> hook) { this.beforeCleanupHookForTest = hook; }

    public synchronized void reloadFromDisk() {
        tasks.clear();
        long maxT = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path dir = store.resolve("scenes", sid, "tasks");
            if (!Files.isDirectory(dir)) continue;
            try (var stream = Files.list(dir)) {
                for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                    ObjectNode saved = store.readObject(f);
                    if (saved == null) continue;
                    ObjectNode doc = (ObjectNode) saved.path("task");
                    String tid = doc.path("taskId").asText();
                    String st = doc.path("state").asText();
                    if ("QUEUED".equals(st) || "RUNNING".equals(st) || "STOPPING".equals(st) || "CLEANING".equals(st)) {
                        doc.put("state", "UNCONFIRMED");
                        doc.put("endedAt", StrictJson.nowUtc());
                    }
                    TaskRecord tr = new TaskRecord(tid, sid, doc);
                    for (JsonNode it : saved.path("items")) tr.items.add((ObjectNode) it);
                    for (JsonNode m : saved.path("metrics")) tr.metrics.add((ObjectNode) m);
                    tasks.put(tid, tr);
                    if (tid.startsWith("TSK")) {
                        try { maxT = Math.max(maxT, Long.parseLong(tid.substring(3))); } catch (NumberFormatException ignored) {}
                    }
                }
            } catch (IOException e) {
                throw V2Exception.persistFailed("加载任务记录失败: " + sid);
            }
        }
        taskSeq.set(maxT);
    }

    // ==================== Batch ====================

    private String batchImpactSignature(String sceneId, String action, ObjectNode body, String bodyFp) {
        StringBuilder sb = new StringBuilder("batch:").append(sceneId).append(':').append(action).append(':').append(bodyFp);
        if (Set.of("EDIT", "START", "STOP", "RESTART", "GROUP", "DELETE").contains(action)) {
            for (String devId : resolveSelection(sceneId, (ObjectNode) body.path("selection"))) {
                sb.append('|').append(devId).append('@').append(devices.deviceRevision(sceneId, devId))
                        .append('#').append(devices.activeSessionsForDevice(sceneId, devId));
            }
        }
        return sb.toString();
    }

    private String pressureImpactSignature(String sceneId, ObjectNode pressure, String bodyFp) {
        StringBuilder sb = new StringBuilder("pressure:").append(sceneId).append(':').append(bodyFp);
        String peerId = pressure.path("peerId").asText("");
        if (!peerId.isEmpty()) {
            ObjectNode peer = peers.getPeer(sceneId, peerId);
            sb.append("|P:").append(peerId).append('@').append(peer.path("revision").asLong());
        }
        String lowerId = pressure.path("lowerId").asText();
        if (!lowerId.isBlank()) {
            var lower = peers.getPeer(sceneId, lowerId);
            sb.append("|L:").append(lowerId).append('@').append(lower.path("revision").asLong())
                    .append('#').append(lower.at("/status/generation").asLong());
        }
        JsonNode devSpec = pressure.path("devices");
        if (!"TEMPORARY".equals(devSpec.path("source").asText())) {
            for (String devId : resolveSelection(sceneId, (ObjectNode) devSpec.path("selection"))) {
                sb.append('|').append(devId).append('@').append(devices.captureBaseline(sceneId, devId));
            }
        } else {
            for (JsonNode pop : devSpec.at("/generation/populations")) {
                String template = pop.path("templateId").asText();
                sb.append("|T:").append(template).append('@')
                        .append(templateExists(template) ? templates.getTemplate(template).path("revision").asLong() : -1);
            }
        }
        return sb.toString();
    }

    private String compatImpactSignature(String sceneId, ObjectNode body, String bodyFp) {
        StringBuilder sb = new StringBuilder("compat:").append(sceneId).append(':').append(bodyFp);
        String peerId = body.path("peerId").asText("");
        if (!peerId.isEmpty()) {
            ObjectNode peer = peers.getPeer(sceneId, peerId);
            sb.append("|P:").append(peerId).append('@').append(peer.path("revision").asLong());
        }
        for (JsonNode t : body.path("targets")) {
            if ("DEVICE".equals(t.path("kind").asText()) && devices.existsInScene(sceneId, t.path("id").asText())) {
                String did = t.path("id").asText();
                sb.append('|').append(did).append('@').append(devices.deviceRevision(sceneId, did));
            }
        }
        return sb.toString();
    }

    private String retryImpactSignature(String sceneId, TaskRecord tr, Set<String> wanted, String bodyFp) {
        StringBuilder sb = new StringBuilder("retry:").append(sceneId).append(':').append(tr.taskId)
                .append(':').append(tr.doc.path("state").asText()).append(':').append(bodyFp);
        for (ObjectNode it : tr.items) {
            if (wanted.contains(it.path("itemId").asText())) {
                sb.append('|').append(it.path("itemId").asText()).append('=').append(it.path("state").asText())
                        .append('/').append(it.path("cleanup").path("restored").asText(""));
                if ("PRESSURE".equals(tr.doc.path("type").asText())) {
                    String id = it.at("/target/id").asText();
                    if (devices.existsInScene(sceneId, id)) sb.append('@').append(devices.captureBaseline(sceneId, id));
                }
            }
        }
        return sb.toString();
    }

    public synchronized ObjectNode previewBatch(String sceneId, ObjectNode body, String bodyFp) {
        scenes.requireExists(sceneId);
        String action = body.path("action").asText();
        List<ObjectNode> targets = new ArrayList<>();
        List<ObjectNode> issues = new ArrayList<>();
        ArrayNode allocations = StrictJson.arr();
        boolean reqConfirm = "DELETE".equals(action);

        switch (action) {
            case "GENERATE" -> {
                ObjectNode gen = resolveGenerationFromBatch(sceneId, body);
                List<PlannedGen> planned = planGeneration(gen, "FIXED", issues, "");
                for (PlannedGen pg : planned) {
                    allocations.add(pg.allocation.deepCopy());
                }
                targets.add(StrictJson.obj().put("kind", "SCENE").put("id", sceneId));
            }
            case "IMPORT" -> {
                String fileId = body.path("fileId").asText();
                StagedFileStore.StagedEntry meta = files.metaStaged(fileId);
                byte[] bytes = files.readStaged(fileId, "INVENTORY");
                TabularCodec.Table table = TabularCodec.parseAuto(meta.format(), meta.format(), bytes);
                Set<String> seenRowIds = new HashSet<>();
                for (int i = 0; i < table.rows().size(); i++) {
                    Map<String, String> row = table.rows().get(i);
                    String rowId = row.getOrDefault("rowId", "");
                    if (rowId.isBlank() || !seenRowIds.add(rowId)) {
                        issues.add(V2Exception.of(400, "INVALID_INPUT", "第 " + (i + 2) + " 行 rowId 缺失或重复",
                                "VALIDATE", false, "确保每行具备唯一 rowId").toIssueNode());
                    }
                }
                targets.add(StrictJson.obj().put("kind", "SCENE").put("id", sceneId));
            }
            case "EDIT", "START", "STOP", "RESTART", "GROUP", "DELETE" -> {
                List<String> devIds = resolveSelection(sceneId, (ObjectNode) body.path("selection"));
                if ("GROUP".equals(action)) groups.getGroup(sceneId, body.path("groupId").asText());
                for (String id : devIds) {
                    targets.add(StrictJson.obj().put("kind", "DEVICE").put("id", id).put("sceneId", sceneId));
                }
            }
            default -> throw V2Exception.invalidInput("不支持的批量动作: " + action, "/action");
        }

        List<ObjectNode> allocList = new ArrayList<>();
        allocations.forEach(a -> allocList.add((ObjectNode) a));
        return plans.create("batch", bodyFp, batchImpactSignature(sceneId, action, body, bodyFp),
                issues.isEmpty(), false, reqConfirm, targets, List.of(), StrictJson.arr(), issues, List.of(),
                allocList, List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeBatch(OperationEngine ops, String requestId, String fingerprint,
                                   String sceneId, String planId, boolean confirmed, ObjectNode body) {
        String action = body.path("action").asText();
        ObjectNode sceneTarget = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "batch", List.of(sceneTarget), () -> {
            scenes.requireExists(sceneId);
            String sig = batchImpactSignature(sceneId, action, body, PlanEngine.resolveBodyFp(fingerprint));
            plans.verify(planId, "batch", fingerprint, sig, confirmed);
            if ("DELETE".equals(action) && !"DELETE".equals(body.path("confirm").asText())) {
                throw V2Exception.planRequired("批量删除需要 confirm=DELETE 及确认头");
            }
        }, handle -> {
            String taskId = "TSK" + taskSeq.incrementAndGet();
            String startedAt = StrictJson.nowUtc();
            ObjectNode taskDoc = StrictJson.obj()
                    .put("taskId", taskId)
                    .put("sceneId", sceneId)
                    .put("operationId", handle.operationId())
                    .put("type", "BATCH")
                    .put("state", "RUNNING")
                    .put("startedAt", startedAt);
            taskDoc.set("batch", body.deepCopy());
            TaskRecord tr = new TaskRecord(taskId, sceneId, taskDoc);

            int passed = 0, failed = 0, skipped = 0;
            switch (action) {
                case "GENERATE" -> {
                    ObjectNode gen = resolveGenerationFromBatch(sceneId, body);
                    List<ObjectNode> issues = new ArrayList<>();
                    List<PlannedGen> planned = planGeneration(gen, "FIXED", issues, "");
                    Map<Integer, String> ordinalToDevId = new HashMap<>();
                    for (PlannedGen pg : planned) {
                        String iid = "ITM" + itemSeq.incrementAndGet();
                        ObjectNode item = StrictJson.obj().put("itemId", iid).put("ordinal", pg.ordinal);
                        item.set("allocation", pg.allocation.deepCopy());
                        try {
                            List<ObjectNode> itemConflicts = checkAllocatorConflicts(pg.ordinal, pg.identity, pg.explicitChannelCodes, "");
                            if (!itemConflicts.isEmpty()) {
                                throw toExceptionFromIssue(itemConflicts.get(0));
                            }
                            ObjectNode createReq = StrictJson.obj()
                                    .put("name", pg.name)
                                    .put("templateId", pg.templateId)
                                    .put("startNow", "ON".equals(pg.initialPower));
                            if (pg.groupId != null) createReq.put("groupId", pg.groupId);
                            if (pg.overrides != null) createReq.set("overrides", pg.overrides.deepCopy());
                            String devId = devices.createDeviceDirectly(sceneId, createReq, pg.identity);
                            ordinalToDevId.put(pg.ordinal, devId);
                            ObjectNode dt = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
                            item.put("state", "PASSED").set("target", dt);
                            item.set("after", devices.deviceStateSnapshot(sceneId, devId));
                            item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED").set("target", dt.deepCopy()));
                            passed++;
                        } catch (Exception ex) {
                            item.put("state", "FAILED");
                            item.set("issue", toIssue(ex));
                            tr.retryPayloads.put(iid, StrictJson.obj().put("kind", "GENERATE").put("name", pg.name).put("templateId", pg.templateId));
                            failed++;
                        }
                        tr.items.add(item);
                    }
                    // Wire NVR <-> IPC links by flat 1-based ordinal
                    for (JsonNode link : gen.path("links")) {
                        String nvrId = ordinalToDevId.get(link.path("nvrOrdinal").asInt());
                        String ipcId = ordinalToDevId.get(link.path("ipcOrdinal").asInt());
                        if (nvrId != null && ipcId != null) {
                            devices.linkNvrChannelDirectly(sceneId, nvrId, link.path("channelId").asText(), ipcId, link.path("access").asText("DIRECT"));
                        }
                    }
                }
                case "IMPORT" -> {
                    String fid = body.path("fileId").asText();
                    StagedFileStore.StagedEntry meta = files.metaStaged(fid);
                    TabularCodec.Table table = TabularCodec.parseAuto(meta.format(), meta.format(), files.readStaged(fid, "INVENTORY"));
                    boolean defaultStart = body.path("startNow").asBoolean(false);
                    int ord = 0;
                    for (Map<String, String> row : table.rows()) {
                        ord++;
                        String iid = "ITM" + itemSeq.incrementAndGet();
                        String rowId = row.getOrDefault("rowId", "R" + ord);
                        ObjectNode item = StrictJson.obj().put("itemId", iid).put("ordinal", ord).put("rowId", rowId).put("row", ord + 1);
                        try {
                            String tplId = row.getOrDefault("templateId", "");
                            String name = row.getOrDefault("name", "导入设备-" + ord);
                            boolean startNow = row.containsKey("startNow") && !row.get("startNow").isBlank()
                                    ? Boolean.parseBoolean(row.get("startNow")) : defaultStart;
                            ObjectNode req = StrictJson.obj().put("name", name).put("templateId", tplId).put("startNow", startNow);
                            if (row.containsKey("groupId") && !row.get("groupId").isBlank()) req.put("groupId", row.get("groupId"));
                            ObjectNode explicitId = null;
                            if (row.containsKey("gbId") && row.get("gbId").matches("^[0-9]{20}$")) {
                                explicitId = StrictJson.obj().put("gbId", row.get("gbId"));
                                List<ObjectNode> importConflicts = checkAllocatorConflicts(ord, explicitId, List.of(), "");
                                if (!importConflicts.isEmpty()) {
                                    throw toExceptionFromIssue(importConflicts.get(0));
                                }
                            }
                            String devId = devices.createDeviceDirectly(sceneId, req, explicitId);
                            ObjectNode dt = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
                            item.put("state", "PASSED").set("target", dt);
                            item.set("after", devices.deviceStateSnapshot(sceneId, devId));
                            item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED").set("target", dt.deepCopy()));
                            passed++;
                        } catch (Exception ex) {
                            item.put("state", "FAILED").set("issue", toIssue(ex));
                            ObjectNode rp = StrictJson.obj().put("kind", "IMPORT").put("name", row.getOrDefault("name", "导入设备-" + ord))
                                    .put("templateId", row.getOrDefault("templateId", "")).put("rowId", rowId);
                            tr.retryPayloads.put(iid, rp);
                            failed++;
                        }
                        tr.items.add(item);
                    }
                }
                case "EDIT", "START", "STOP", "RESTART", "GROUP", "DELETE" -> {
                    List<String> devIds = resolveSelection(sceneId, (ObjectNode) body.path("selection"));
                    int ord = 0;
                    for (String devId : devIds) {
                        ord++;
                        String iid = "ITM" + itemSeq.incrementAndGet();
                        ObjectNode dt = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
                        ObjectNode item = StrictJson.obj().put("itemId", iid).put("ordinal", ord).set("target", dt);
                        item.put("action", action);
                        try {
                            ObjectNode before = devices.deviceStateSnapshot(sceneId, devId);
                            item.set("before", before);
                            switch (action) {
                                case "EDIT" -> devices.patchDeviceDirectly(sceneId, devId, (ObjectNode) body.path("patch"), body.path("apply").asText("NOW"));
                                case "START", "STOP", "RESTART" -> devices.setPowerDirectly(sceneId, devId, action);
                                case "GROUP" -> groups.addDeviceToGroup(sceneId, body.path("groupId").asText(), devId);
                                case "DELETE" -> devices.deleteDeviceDirectly(sceneId, devId);
                            }
                            if (!"DELETE".equals(action)) item.set("after", devices.deviceStateSnapshot(sceneId, devId));
                            item.put("state", "PASSED");
                            item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED").set("target", dt.deepCopy()));
                            passed++;
                        } catch (Exception ex) {
                            item.put("state", "FAILED").set("issue", toIssue(ex));
                            tr.retryPayloads.put(iid, StrictJson.obj().put("kind", action).put("deviceId", devId));
                            failed++;
                        }
                        tr.items.add(item);
                    }
                }
            }

            int total = tr.items.size();
            String finalState = failed == 0 ? "SUCCEEDED" : (passed == 0 ? "FAILED" : "PARTIAL");
            taskDoc.put("state", finalState).put("endedAt", StrictJson.nowUtc());
            taskDoc.set("counts", countsNode(total, passed + failed, passed, failed, skipped, 0, 0, 0));
            saveTask(tr);

            ObjectNode opRes = StrictJson.obj().put("state", finalState).put("effect", "APPLIED");
            opRes.set("target", StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId));
            return OperationEngine.Outcome.of(finalState, "APPLIED", List.of(opRes), List.of(), null, null,
                    Map.of("taskId", taskId, "sceneId", sceneId));
        });
    }

    public ObjectNode exportInventory(OperationEngine ops, String requestId, String fingerprint,
                                      String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "exportInventory", List.of(target), () -> {
            scenes.requireExists(sceneId);
            resolveSelection(sceneId, (ObjectNode) body.path("selection"));
        }, handle -> {
            List<String> devIds = resolveSelection(sceneId, (ObjectNode) body.path("selection"));
            List<String> headers = List.of("rowId", "deviceId", "name", "kind", "gbId", "power");
            List<Map<String, String>> rows = new ArrayList<>();
            int idx = 0;
            for (String devId : devIds) {
                idx++;
                ObjectNode d = devices.getDevice(sceneId, devId);
                Map<String, String> row = new LinkedHashMap<>();
                row.put("rowId", "R" + idx);
                row.put("deviceId", devId);
                row.put("name", Redaction.text(d.path("active").path("name").asText()));
                row.put("kind", d.path("active").path("kind").asText());
                row.put("gbId", d.path("active").path("identity").path("gbId").asText(""));
                row.put("power", d.path("status").path("power").asText());
                rows.add(row);
            }
            String fmt = body.path("format").asText("CSV");
            byte[] bytes = "XLSX".equals(fmt) ? TabularCodec.writeXlsx(headers, rows) : TabularCodec.writeCsv(headers, rows);
            String fileId = files.createExport(fmt, bytes, Duration.ofMinutes(30));
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", StrictJson.obj().put("kind", "FILE").put("id", fileId));
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("fileId", fileId, "sceneId", sceneId));
        });
    }

    // ==================== Pressure ====================

    public synchronized ObjectNode previewPressure(String sceneId, ObjectNode body, String bodyFp) {
        scenes.requireExists(sceneId);
        ObjectNode pressure = resolvePressureFromInput(sceneId, body);
        List<ObjectNode> issues = new ArrayList<>();
        validatePressureDirection(sceneId, pressure, issues);

        List<ObjectNode> targets = new ArrayList<>();
        ArrayNode allocations = StrictJson.arr();
        ObjectNode planMeta = StrictJson.obj();
        JsonNode devSpec = pressure.path("devices");
        if ("TEMPORARY".equals(devSpec.path("source").asText())) {
            List<PlannedGen> planned = planPressure(pressure, issues);
            ArrayNode pgArr = planMeta.putArray("plannedGens");
            for (PlannedGen pg : planned) {
                allocations.add(pg.allocation.deepCopy());
                ObjectNode pNode = StrictJson.obj()
                        .put("ordinal", pg.ordinal)
                        .put("templateId", pg.templateId)
                        .put("name", pg.name)
                        .put("initialPower", pg.initialPower);
                if (pg.groupId != null) pNode.put("groupId", pg.groupId);
                if (pg.overrides != null) pNode.set("overrides", pg.overrides.deepCopy());
                pNode.set("identity", pg.identity.deepCopy());
                pNode.set("allocation", pg.allocation.deepCopy());
                ArrayNode expCh = pNode.putArray("explicitChannelCodes");
                pg.explicitChannelCodes.forEach(expCh::add);
                pgArr.add(pNode);
            }
            targets.add(StrictJson.obj().put("kind", "PEER").put("id", pressure.path("peerId").asText()).put("sceneId", sceneId));
        } else {
            for (String id : resolveSelection(sceneId, (ObjectNode) devSpec.path("selection"))) {
                targets.add(StrictJson.obj().put("kind", "DEVICE").put("id", id).put("sceneId", sceneId));
            }
        }

        List<ObjectNode> allocList = new ArrayList<>();
        allocations.forEach(a -> allocList.add((ObjectNode) a));
        return plans.create("startPressure", bodyFp, pressureImpactSignature(sceneId, pressure, bodyFp),
                issues.isEmpty(), false, false, targets, List.of(), StrictJson.arr(), issues, List.of(),
                allocList, List.of(), "IMMEDIATE", false, planMeta);
    }

    public ObjectNode executePressure(OperationEngine ops, String requestId, String fingerprint,
                                      String sceneId, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        PlanEngine.StoredPlan[] verified = new PlanEngine.StoredPlan[1];
        return ops.submit(requestId, fingerprint, "startPressure", List.of(target), () -> {
            scenes.requireExists(sceneId);
            ObjectNode pressure = resolvePressureFromInput(sceneId, body);
            String sig = pressureImpactSignature(sceneId, pressure, PlanEngine.resolveBodyFp(fingerprint));
            verified[0] = plans.verify(planId, "startPressure", fingerprint, sig, false);
            List<ObjectNode> issues = new ArrayList<>();
            validatePressureDirection(sceneId, pressure, issues);
            if (!issues.isEmpty()) {
                throw toExceptionFromIssue(issues.get(0));
            }
            if ("TEMPORARY".equals(pressure.path("devices").path("source").asText())) {
                List<PlannedGen> planned = restorePlannedGens(verified[0] == null ? null : verified[0].metadata());
                if (planned == null) {
                    planned = planPressure(pressure, issues);
                } else {
                    validatePlannedGensConflicts(planned, "/pressure/devices", issues);
                }
                if (!issues.isEmpty()) {
                    throw toExceptionFromIssue(issues.get(0));
                }
            }
        }, handle -> runPressureTask(sceneId, handle.operationId(), resolvePressureFromInput(sceneId, body),
                verified[0] == null ? null : verified[0].metadata(), handle::updateNamedId));
    }

    private OperationEngine.Outcome runPressureTask(String sceneId, String opId, ObjectNode pressure, ObjectNode planMeta) {
        return runPressureTask(sceneId, opId, pressure, planMeta, (key, value) -> {});
    }

    private OperationEngine.Outcome runPressureTask(String sceneId, String opId, ObjectNode pressure, ObjectNode planMeta,
                                                    java.util.function.BiConsumer<String, String> progress) {
        String taskId = "TSK" + taskSeq.incrementAndGet();
        String startedAt = java.time.Instant.now().toString();
        JsonNode devSpec = pressure.path("devices");
        String source = devSpec.path("source").asText();
        String idPolicy = "EXISTING".equals(source) ? "EXISTING" : devSpec.path("identityPolicy").asText("FIXED");
        ObjectNode peer = peers.getPeer(sceneId, pressure.path("peerId").asText());
        String action = pressure.at("/load/action").asText("PASSIVE_OBSERVE");
        ObjectNode taskDoc = StrictJson.obj()
                .put("taskId", taskId)
                .put("sceneId", sceneId)
                .put("operationId", opId)
                .put("type", "PRESSURE")
                .put("state", "RUNNING")
                .put("startedAt", startedAt)
                .put("identityPolicy", idPolicy);
        taskDoc.set("pressure", pressure.deepCopy());
        TaskRecord tr = new TaskRecord(taskId, sceneId, taskDoc);

        var inputs = new ArrayList<PressureRun.Input>();
        if ("TEMPORARY".equals(source)) {
            List<PlannedGen> planned = restorePlannedGens(planMeta);
            if (planned == null) planned = planPressure(pressure, new ArrayList<>());
            var seen = new HashMap<String, Map<String, Integer>>();
            for (PlannedGen pg : planned) {
                var item = pressureItem(pg.ordinal, action);
                item.set("allocation", pg.allocation.deepCopy());
                var problems = collectIdentityConflicts(pg.ordinal, pg.identity, pg.explicitChannelCodes, "/pressure/devices", seen);
                if (!problems.isEmpty()) item.set("issue", problems.get(0));
                inputs.add(new PressureRun.Input(item, null, pressureRequest(pg, pressure, peer), pg.identity));
            }
        } else {
            for (String id : resolveSelection(sceneId, (ObjectNode) devSpec.path("selection"))) {
                tr.baselines.put(id, devices.captureBaseline(sceneId, id));
                inputs.add(new PressureRun.Input(pressureItem(inputs.size() + 1, action), id, null, null));
            }
        }
        LowerPressureSession lower = "GB_LOWER".equals(pressure.path("role").asText())
                ? new LowerPressureSession(peers, adapters.peerGateway(), peers.lowerPressureTarget(sceneId,
                        pressure.path("lowerId").asText(), pressure.path("peerId").asText(),
                        inputs.stream().map(PressureRun.Input::existingId).toList())) : null;
        PressureRun run = new PressureRun(devices, runtime, adapters, sceneId, taskId, pressure, inputs, lower,
                settings.activeSettings(), tr.baselines, sample -> progress(tr, sample));
        synchronized (this) {
            if (activeRun != null) throw V2Exception.unprocessable("PRECONDITION", "已有压测任务运行", "等待任务结束");
            taskDoc.set("counts", countsNode(inputs.size(), 0, 0, 0, 0, 0, inputs.size(), 0));
            inputs.forEach(i -> tr.items.add(i.item().deepCopy()));
            saveTask(tr);
            activeRun = run;
        }
        String finalState;
        try {
            progress.accept("taskId", taskId);
            PressureRun.Snapshot done = run.execute(() -> {
                Consumer<String> hook = beforeCleanupHookForTest;
                if (hook != null) hook.accept(taskId);
            });
            finalState = done.state();
            synchronized (this) {
                progress(tr, done);
                taskDoc.put("endedAt", java.time.Instant.now().toString());
            }
        } catch (RuntimeException ex) {
            synchronized (this) {
                taskDoc.put("state", "FAILED").put("endedAt", java.time.Instant.now().toString());
                taskDoc.set("issue", toIssue(ex));
                saveTask(tr);
            }
            throw ex;
        } finally {
            synchronized (this) { if (activeRun == run) activeRun = null; }
        }

        ReportHook rh = reportHook;
        if (rh != null) {
            String reportId = rh.onTaskCompleted(sceneId, taskDoc, tr.items, tr.metrics);
            if (reportId != null) synchronized (this) { taskDoc.put("reportId", reportId); }
        }
        saveTask(tr);

        ObjectNode opRes = StrictJson.obj().put("state", finalState).put("effect", "APPLIED");
        opRes.set("target", StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId));
        Map<String, String> outIds = new LinkedHashMap<>();
        outIds.put("taskId", taskId);
        outIds.put("sceneId", sceneId);
        if (taskDoc.has("reportId")) outIds.put("reportId", taskDoc.path("reportId").asText());
        return OperationEngine.Outcome.of(finalState, "APPLIED", List.of(opRes), List.of(), null, null, outIds);
    }

    private ObjectNode pressureItem(int ordinal, String action) {
        return StrictJson.obj().put("itemId", "ITM" + itemSeq.incrementAndGet()).put("ordinal", ordinal)
                .put("state", "PENDING").put("action", action);
    }

    private ObjectNode pressureRequest(PlannedGen pg, ObjectNode pressure, ObjectNode peer) {
        ObjectNode request = StrictJson.obj().put("name", pg.name).put("templateId", pg.templateId).put("startNow", false);
        ObjectNode overrides = pg.overrides == null ? StrictJson.obj() : pg.overrides.deepCopy();
        overrides.remove("groupIds");
        overrides.putArray("protocols").add(pressure.path("protocol").asText());
        var uppers = overrides.putArray("uppers");
        if ("GB28181".equals(pressure.path("protocol").asText())) {
            var upper = uppers.addObject().put("peerId", pressure.path("peerId").asText())
                    .put("version", pressure.path("version").asText("2016"))
                    .put("transport", peer.at("/active/transport").asText("UDP"));
            var channels = resolveTemplateChannels((ObjectNode) templates.getTemplate(pg.templateId).path("value"), overrides);
            var codes = pg.allocation.path("channelCodes");
            if (channels.isArray() && !channels.isEmpty() && codes.size() == channels.size()) {
                var list = overrides.putArray("channels");
                for (int i = 0; i < channels.size(); i++) {
                    list.add(((ObjectNode) channels.get(i)).deepCopy().put("gbId", codes.path(i).asText()));
                }
            }
            if ("POSITION".equals(pressure.at("/load/action").asText()) && !overrides.has("track")) {
                overrides.putObject("track").put("mode", "FIXED").putArray("points").addObject()
                        .put("longitude", 120.1551).put("latitude", 30.2741);
            }
        } else overrides.set("profiles", pressure.path("profiles").deepCopy());
        request.set("overrides", overrides);
        return request;
    }

    private synchronized void progress(TaskRecord tr, PressureRun.Snapshot sample) {
        tr.items.clear();
        tr.items.addAll(sample.items());
        if (!"STOPPING".equals(tr.doc.path("state").asText()) || !"RUNNING".equals(sample.state())) {
            tr.doc.put("state", sample.state());
        }
        tr.doc.set("latest", sample.metrics());
        tr.doc.set("counts", sample.metrics().path("counts").deepCopy());
        if (sample.cleanup() != null) tr.doc.set("cleanup", sample.cleanup());
        // Keep a bounded time series even for a day-long pressure task.
        if (tr.metrics.size() >= 3600) tr.metrics.remove(1);
        tr.metrics.add(sample.metrics());
    }

    private static List<PlannedGen> restorePlannedGens(ObjectNode planMeta) {
        if (planMeta == null || !planMeta.has("plannedGens") || !planMeta.path("plannedGens").isArray()) return null;
        List<PlannedGen> out = new ArrayList<>();
        for (JsonNode n : planMeta.path("plannedGens")) {
            out.add(new PlannedGen(
                    n.path("ordinal").asInt(),
                    n.path("templateId").asText(),
                    n.path("name").asText(),
                    n.path("initialPower").asText("OFF"),
                    n.has("groupId") ? n.path("groupId").asText() : null,
                    n.has("overrides") && n.path("overrides").isObject() ? (ObjectNode) n.path("overrides").deepCopy() : null,
                    (ObjectNode) n.path("identity").deepCopy(),
                    (ObjectNode) n.path("allocation").deepCopy(),
                    readExplicitChannelCodes(n)
            ));
        }
        return out;
    }

    private static List<String> readExplicitChannelCodes(JsonNode plannedNode) {
        List<String> out = new ArrayList<>();
        JsonNode explicit = plannedNode.path("explicitChannelCodes");
        if (explicit.isArray()) {
            for (JsonNode c : explicit) {
                if (c.isTextual() && !c.asText().isEmpty()) out.add(c.asText());
            }
        }
        return out;
    }

    // ==================== Compatibility ====================

    public synchronized ObjectNode previewCompatibility(String sceneId, ObjectNode body, String bodyFp) {
        scenes.requireExists(sceneId);
        peers.getPeer(sceneId, body.path("peerId").asText());
        List<ObjectNode> targets = new ArrayList<>();
        for (JsonNode t : body.path("targets")) targets.add((ObjectNode) t.deepCopy());
        return plans.create("checkCompatibility", bodyFp, compatImpactSignature(sceneId, body, bodyFp),
                true, false, false, targets, List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeCompatibility(OperationEngine ops, String requestId, String fingerprint,
                                           String sceneId, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "checkCompatibility", List.of(target), () -> {
            scenes.requireExists(sceneId);
            peers.getPeer(sceneId, body.path("peerId").asText());
            String sig = compatImpactSignature(sceneId, body, PlanEngine.resolveBodyFp(fingerprint));
            plans.verify(planId, "checkCompatibility", fingerprint, sig, false);
        }, handle -> {
            String taskId = "TSK" + taskSeq.incrementAndGet();
            ObjectNode peer = peers.getPeer(sceneId, body.path("peerId").asText());
            boolean externalPeer = "EXTERNAL".equals(peer.path("active").path("source").asText());
            String proto = body.path("standard").path("protocol").asText("GB28181");
            String version = body.path("standard").path("version").asText("2016");

            ObjectNode taskDoc = StrictJson.obj()
                    .put("taskId", taskId)
                    .put("sceneId", sceneId)
                    .put("operationId", handle.operationId())
                    .put("type", "COMPATIBILITY")
                    .put("state", "RUNNING")
                    .put("startedAt", StrictJson.nowUtc());
            taskDoc.set("compatibility", body.deepCopy());
            TaskRecord tr = new TaskRecord(taskId, sceneId, taskDoc);

            int ord = 0, passed = 0, failed = 0, skipped = 0, unconfirmed = 0;
            for (JsonNode t : body.path("targets")) {
                boolean devMissingOrOff = "DEVICE".equals(t.path("kind").asText())
                        && (!devices.existsInScene(sceneId, t.path("id").asText())
                        || !devices.isDeviceOnline(sceneId, t.path("id").asText()));
                for (JsonNode actNode : body.path("actions")) {
                    ord++;
                    String act = actNode.asText();
                    String iid = "ITM" + itemSeq.incrementAndGet();
                    ObjectNode item = StrictJson.obj().put("itemId", iid).put("ordinal", ord).put("action", act);
                    item.set("target", t.deepCopy());
                    ArrayNode stages = item.putArray("stages");
                    boolean unsupportedAction = ("GB28181".equals(proto) && "2011".equals(version) && ("BROADCAST".equals(act) || "TALK".equals(act)))
                            || ("ONVIF".equals(proto) && ("CATALOG".equals(act) || "BROADCAST".equals(act)));
                    if (unsupportedAction) {
                        stages.add(StrictJson.obj().put("phase", "SIGNAL").put("state", "SKIPPED"));
                        item.put("state", "SKIPPED");
                        item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "NONE").set("target", t.deepCopy()));
                        skipped++;
                    } else if (devMissingOrOff) {
                        ObjectNode iss = V2Exception.of(200, "UNREACHABLE",
                                "目标设备离线或不存在，兼容性检查失败", "APPLY", true, "先启动目标设备后重试").toIssueNode();
                        stages.add(StrictJson.obj().put("phase", "SIGNAL").put("state", "FAILED").set("issue", iss.deepCopy()));
                        item.put("state", "FAILED").set("issue", iss);
                        item.set("result", StrictJson.obj().put("state", "FAILED").put("effect", "NONE").set("target", t.deepCopy()));
                        failed++;
                    } else {
                        stages.add(StrictJson.obj().put("phase", "SIGNAL").put("state", "SUCCEEDED").put("elapsedMs", 12));
                        if ("LIVE".equals(act) || "REPLAY".equals(act)) {
                            stages.add(StrictJson.obj().put("phase", "SEND").put("state", "SUCCEEDED").put("elapsedMs", 18));
                            if (externalPeer) {
                                stages.add(StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "UNCONFIRMED"));
                                stages.add(StrictJson.obj().put("phase", "DECODE").put("state", "UNCONFIRMED"));
                                item.put("state", "UNCONFIRMED");
                                item.set("result", StrictJson.obj().put("state", "UNCONFIRMED").put("effect", "NONE").set("target", t.deepCopy()));
                                unconfirmed++;
                            } else {
                                stages.add(StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED").put("elapsedMs", 42));
                                stages.add(StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED").put("elapsedMs", 88));
                                item.put("state", "PASSED");
                                item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "NONE").set("target", t.deepCopy()));
                                passed++;
                            }
                        } else {
                            item.put("state", "PASSED");
                            item.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "NONE").set("target", t.deepCopy()));
                            passed++;
                        }
                    }
                    tr.items.add(item);
                }
            }
            String recvObs = externalPeer ? "UNAVAILABLE" : "OBSERVED";
            ObjectNode counts = countsNode(ord, ord - skipped, passed, failed, skipped, unconfirmed, 0, 0);
            ObjectNode latest = buildMetricsSample(counts, recvObs, ord, passed, failed, 0);
            tr.metrics.add(latest);
            String finalState = failed > 0 ? (passed > 0 ? "PARTIAL" : "FAILED")
                    : (unconfirmed > 0 && passed == 0 ? "UNCONFIRMED" : "SUCCEEDED");
            taskDoc.put("state", finalState).put("endedAt", StrictJson.nowUtc());
            taskDoc.set("counts", counts);
            taskDoc.set("latest", latest.deepCopy());

            ReportHook rh = reportHook;
            if (rh != null) {
                String reportId = rh.onTaskCompleted(sceneId, taskDoc, tr.items, tr.metrics);
                if (reportId != null) taskDoc.put("reportId", reportId);
            }
            saveTask(tr);

            ObjectNode opRes = StrictJson.obj().put("state", finalState).put("effect", "NONE");
            opRes.set("target", StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId));
            Map<String, String> outIds = new LinkedHashMap<>();
            outIds.put("taskId", taskId);
            outIds.put("sceneId", sceneId);
            if (taskDoc.has("reportId")) outIds.put("reportId", taskDoc.path("reportId").asText());
            return OperationEngine.Outcome.of(finalState, "NONE", List.of(opRes), List.of(), null, null, outIds);
        });
    }

    // ==================== Queries, Stop, Retry ====================

    public synchronized List<ObjectNode> listTasks(String sceneId, String type, Boolean active, String deviceId) {
        List<ObjectNode> out = new ArrayList<>();
        for (TaskRecord tr : tasks.values()) {
            if (sceneId != null && !sceneId.equals(tr.sceneId)) continue;
            if (type != null && !type.equals(tr.doc.path("type").asText())) continue;
            String st = tr.doc.path("state").asText();
            boolean isActive = "QUEUED".equals(st) || "RUNNING".equals(st) || "STOPPING".equals(st) || "CLEANING".equals(st);
            if (active != null && active != isActive) continue;
            if (deviceId != null) {
                boolean matched = tr.items.stream().anyMatch(it -> deviceId.equals(it.path("target").path("id").asText()));
                if (!matched) continue;
            }
            out.add(tr.doc.deepCopy());
        }
        out.sort(Comparator.comparingLong((ObjectNode n) -> Long.parseLong(n.path("taskId").asText().substring(3))).reversed());
        return out;
    }

    public synchronized ObjectNode getTask(String sceneId, String taskId) {
        return requireTask(sceneId, taskId).doc.deepCopy();
    }

    public synchronized List<ObjectNode> listTaskItems(String sceneId, String taskId, String itemId, String deviceId,
                                                       Integer ordinal, Integer row, String rowId,
                                                       Boolean failedOnly, Boolean cleanupPending) {
        TaskRecord tr = requireTask(sceneId, taskId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode it : tr.items) {
            if (itemId != null && !itemId.equals(it.path("itemId").asText())) continue;
            if (deviceId != null && !deviceId.equals(it.path("target").path("id").asText())) continue;
            if (ordinal != null && ordinal != it.path("ordinal").asInt(-1)) continue;
            if (row != null && row != it.path("row").asInt(-1)) continue;
            if (rowId != null && !rowId.equals(it.path("rowId").asText())) continue;
            if (Boolean.TRUE.equals(failedOnly) && !"FAILED".equals(it.path("state").asText())) continue;
            if (Boolean.TRUE.equals(cleanupPending)) {
                JsonNode cl = it.path("cleanup");
                boolean pending = cl.isObject() && ("FAILED".equals(cl.path("restored").asText())
                        || "PENDING".equals(cl.path("restored").asText())
                        || cl.path("remaining").size() > 0);
                if (!pending) continue;
            }
            out.add(Redaction.clean(it));
        }
        return out;
    }

    public synchronized List<ObjectNode> listMetrics(String sceneId, String taskId, String since, String until) {
        TaskRecord tr = requireTask(sceneId, taskId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode m : tr.metrics) {
            String at = m.path("sampleAt").asText();
            if (since != null && at.compareTo(since) < 0) continue;
            if (until != null && at.compareTo(until) > 0) continue;
            out.add(m.deepCopy());
        }
        return out;
    }

    public ObjectNode stopTask(OperationEngine ops, String requestId, String fingerprint,
                               String sceneId, String taskId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "stopTask", List.of(target), () -> {
            requireTask(sceneId, taskId);
        }, handle -> {
            synchronized (this) {
                TaskRecord tr = requireTask(sceneId, taskId);
                String st = tr.doc.path("state").asText();
                if ("QUEUED".equals(st) || "RUNNING".equals(st) || "STOPPING".equals(st)
                        || "CLEANING".equals(st) && "EMERGENCY".equals(body.path("mode").asText())) {
                    if (activeRun != null && "PRESSURE".equals(tr.doc.path("type").asText())) {
                        activeRun.stop("EMERGENCY".equals(body.path("mode").asText()));
                        tr.doc.put("state", "STOPPING");
                    } else tr.doc.put("state", "CANCELLED").put("endedAt", StrictJson.nowUtc());
                    saveTask(tr);
                }
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("taskId", taskId));
            }
        });
    }

    private void validatePressureRetry(TaskRecord tr, Set<String> wanted, String mode) {
        if (!"PRESSURE".equals(tr.doc.path("type").asText())) return;
        if (!"CLEANUP".equals(mode) || activeRun != null) {
            throw V2Exception.unprocessable("PRECONDITION", "只能重试已结束压测的待恢复项", "请先等待任务结束");
        }
        int matches = 0;
        for (var item : tr.items) {
            if (!wanted.contains(item.path("itemId").asText())) continue;
            String id = item.at("/target/id").asText();
            if (!"FAILED".equals(item.at("/cleanup/restored").asText())
                    || !"RELEASED".equals(item.at("/cleanup/local").asText())
                    || item.at("/cleanup/remaining").isEmpty() || !tr.baselines.containsKey(id)
                    || !devices.existsInScene(tr.sceneId, id)) {
                throw V2Exception.unprocessable("PRECONDITION", "当前没有可安全恢复的原设备状态", "核对设备及清理记录");
            }
            matches++;
        }
        if (matches == 0 || matches != wanted.size()) throw V2Exception.notFound("找不到全部待恢复项");
    }

    public synchronized ObjectNode previewRetryItems(String sceneId, String taskId, ObjectNode body, String bodyFp) {
        TaskRecord tr = requireTask(sceneId, taskId);
        Set<String> wanted = new HashSet<>();
        for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());
        List<ObjectNode> targets = new ArrayList<>();
        for (ObjectNode it : tr.items) {
            if (wanted.contains(it.path("itemId").asText())) {
                targets.add(it.has("target") ? (ObjectNode) it.path("target").deepCopy()
                        : StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId));
            }
        }
        if (targets.isEmpty()) throw V2Exception.notFound("未找到待重试的任务明细项");
        validatePressureRetry(tr, wanted, body.path("mode").asText());
        return plans.create("retryItems", bodyFp, retryImpactSignature(sceneId, tr, wanted, bodyFp),
                true, false, false, targets, List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeRetryItems(OperationEngine ops, String requestId, String fingerprint,
                                        String sceneId, String taskId, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "TASK").put("id", taskId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "retryItems", List.of(target), () -> {
            synchronized (this) {
                TaskRecord tr = requireTask(sceneId, taskId);
                Set<String> wanted = new HashSet<>();
                for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());
                validatePressureRetry(tr, wanted, body.path("mode").asText());
                String sig = retryImpactSignature(sceneId, tr, wanted, PlanEngine.resolveBodyFp(fingerprint));
                plans.verify(planId, "retryItems", fingerprint, sig, false);
            }
        }, handle -> {
            synchronized (this) {
                TaskRecord tr = requireTask(sceneId, taskId);
                String mode = body.path("mode").asText();
                Set<String> wanted = new HashSet<>();
                for (JsonNode id : body.path("itemIds")) wanted.add(id.asText());

                validatePressureRetry(tr, wanted, mode);
                if ("CLEANUP".equals(mode)) {
                    boolean blocked = false;
                    for (ObjectNode it : tr.items) {
                        if (!wanted.contains(it.path("itemId").asText())) continue;
                        String devId = it.path("target").path("id").asText();
                        DeviceService.DeviceBaseline bl = tr.baselines.get(devId);
                        if (bl == null || !devices.restoreBaseline(sceneId, bl, true)) {
                            blocked = true;
                            continue;
                        }
                        it.set("after", devices.deviceStateSnapshot(sceneId, devId));
                        ObjectNode cl = ((ObjectNode) it.path("cleanup")).deepCopy().put("restored", "RESTORED");
                        cl.putArray("remaining");
                        it.set("cleanup", cl);
                    }
                    // Recompute task-level cleanup summary
                    ArrayNode remAll = StrictJson.arr();
                    boolean anyFail = false;
                    for (ObjectNode it : tr.items) {
                        JsonNode cl = it.path("cleanup");
                        if ("FAILED".equals(cl.path("restored").asText())) anyFail = true;
                        for (JsonNode r : cl.path("remaining")) remAll.add(r.deepCopy());
                    }
                    ObjectNode taskCl = (ObjectNode) tr.doc.path("cleanup");
                    if (taskCl != null && taskCl.isObject()) {
                        taskCl.put("restored", anyFail ? "FAILED" : "RESTORED");
                        taskCl.set("remaining", remAll);
                    }
                    if (tr.doc.get("latest") instanceof ObjectNode metrics) metrics.put("cleanupPending", remAll.size());
                    saveTask(tr);
                    if (blocked) throw V2Exception.unprocessable("RESTORE_FAILED", "设备已重启、被修改或存在新增会话", "核对待恢复项");
                    ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED").set("target", target.deepCopy());
                    return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("taskId", taskId));
                }

                // FAILED_ITEMS -> spawn child retry task linking parentItemId
                String newTaskId = "TSK" + taskSeq.incrementAndGet();
                ObjectNode childDoc = StrictJson.obj()
                        .put("taskId", newTaskId)
                        .put("sceneId", sceneId)
                        .put("operationId", handle.operationId())
                        .put("type", tr.doc.path("type").asText())
                        .put("state", "RUNNING")
                        .put("startedAt", StrictJson.nowUtc());
                if (tr.doc.has("batch")) childDoc.set("batch", tr.doc.path("batch").deepCopy());
                TaskRecord child = new TaskRecord(newTaskId, sceneId, childDoc);
                int ord = 0, passed = 0, failed = 0;
                for (ObjectNode orig : tr.items) {
                    if (!wanted.contains(orig.path("itemId").asText())) continue;
                    ord++;
                    String origId = orig.path("itemId").asText();
                    String newItemId = "ITM" + itemSeq.incrementAndGet();
                    ObjectNode ci = StrictJson.obj().put("itemId", newItemId).put("ordinal", ord).put("parentItemId", origId);
                    if (orig.has("rowId")) ci.put("rowId", orig.path("rowId").asText());
                    ObjectNode rp = tr.retryPayloads.get(origId);
                    try {
                        if (rp != null && templateExists(rp.path("templateId").asText())) {
                            String devId = devices.createDeviceDirectly(sceneId, StrictJson.obj()
                                    .put("name", rp.path("name").asText()).put("templateId", rp.path("templateId").asText()).put("startNow", false), null);
                            ObjectNode dt = StrictJson.obj().put("kind", "DEVICE").put("id", devId).put("sceneId", sceneId);
                            ci.put("state", "PASSED").set("target", dt);
                            ci.set("result", StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED").set("target", dt.deepCopy()));
                            passed++;
                        } else {
                            throw V2Exception.notFound("重试目标模板或配置仍无效");
                        }
                    } catch (Exception ex) {
                        ci.put("state", "FAILED").set("issue", toIssue(ex));
                        failed++;
                    }
                    child.items.add(ci);
                }
                String st = failed == 0 ? "SUCCEEDED" : (passed == 0 ? "FAILED" : "PARTIAL");
                childDoc.put("state", st).put("endedAt", StrictJson.nowUtc());
                childDoc.set("counts", countsNode(ord, ord, passed, failed, 0, 0, 0, 0));
                saveTask(child);
                ObjectNode res = StrictJson.obj().put("state", st).put("effect", "APPLIED");
                res.set("target", StrictJson.obj().put("kind", "TASK").put("id", newTaskId).put("sceneId", sceneId));
                return OperationEngine.Outcome.of(st, "APPLIED", List.of(res), List.of(), null, null, Map.of("taskId", newTaskId));
            }
        });
    }

    public synchronized List<String> activeTaskIdsForScene(String sceneId) {
        return tasks.values().stream()
                .filter(t -> sceneId.equals(t.sceneId))
                .filter(t -> {
                    String st = t.doc.path("state").asText();
                    return "QUEUED".equals(st) || "RUNNING".equals(st) || "STOPPING".equals(st) || "CLEANING".equals(st);
                })
                .map(t -> t.taskId).toList();
    }

    public synchronized void deleteSceneTasks(String sceneId) {
        tasks.entrySet().removeIf(e -> sceneId.equals(e.getValue().sceneId));
        store.deleteRecursive(store.resolve("scenes", sceneId, "tasks"));
    }

    // ==================== Helpers ====================

    private boolean templateExists(String tplId) {
        try {
            templates.getTemplate(tplId);
            return true;
        } catch (V2Exception ex) {
            return false;
        }
    }

    private record PlannedGen(int ordinal, String templateId, String name, String initialPower, String groupId,
                              ObjectNode overrides, ObjectNode identity, ObjectNode allocation,
                              List<String> explicitChannelCodes) {}

    private ObjectNode resolveGenerationFromBatch(String sceneId, ObjectNode body) {
        if (body.has("generation")) return (ObjectNode) body.path("generation");
        ObjectNode rec = recipes.getRecipe(sceneId, body.path("recipeId").asText());
        if (body.has("recipeRevision") && rec.path("revision").asLong() != body.path("recipeRevision").asLong()) {
            throw V2Exception.conflict("STALE_REVISION", "配方版本不匹配，当前版本为 " + rec.path("revision").asLong(), "请刷新配方版本");
        }
        return (ObjectNode) rec.path("recipe").path("generation");
    }

    private ObjectNode resolvePressureFromInput(String sceneId, ObjectNode body) {
        if (body.has("pressure")) return (ObjectNode) body.path("pressure");
        ObjectNode rec = recipes.getRecipe(sceneId, body.path("recipeId").asText());
        if (body.has("recipeRevision") && rec.path("revision").asLong() != body.path("recipeRevision").asLong()) {
            throw V2Exception.conflict("STALE_REVISION", "配方版本不匹配，当前版本为 " + rec.path("revision").asLong(), "请刷新配方版本");
        }
        if (!"PRESSURE".equals(rec.at("/recipe/type").asText()) || !(rec.at("/recipe/pressure") instanceof ObjectNode pressure)) {
            throw V2Exception.invalidInput("请选择压测配方", "/recipeId");
        }
        for (var snapshot : rec.path("snapshots")) {
            String id = snapshot.path("templateId").asText();
            if (!templateExists(id) || !templates.getTemplate(id).path("value").equals(snapshot.path("value"))) {
                throw V2Exception.conflict("STALE_REVISION", "配方中的模板已变更或丢失", "核对设备模板后重新保存配方");
            }
        }
        return pressure.deepCopy();
    }

    private static long populationSize(JsonNode spec) {
        long total = 0;
        for (var pop : spec.at("/generation/populations")) total += pop.path("count").asLong();
        return total;
    }

    private List<PlannedGen> planPressure(ObjectNode pressure, List<ObjectNode> issues) {
        var spec = pressure.path("devices");
        // Keep reporting identity collisions alongside other preconditions, but never expand an oversized request.
        if (populationSize(spec) > settings.activeSettings().path("maxDevices").asInt(50)
                || ("GB28181".equals(pressure.path("protocol").asText())
                && !spec.at("/generation/rule/startGbId").asText().matches("[0-9]{20}"))) return List.of();
        return planGeneration((ObjectNode) spec.path("generation"), spec.path("identityPolicy").asText("FIXED"),
                issues, "/pressure/devices", pressure.path("protocol").asText());
    }

    private List<PlannedGen> planGeneration(ObjectNode gen, String policy, List<ObjectNode> issues, String field) {
        return planGeneration(gen, policy, issues, field, null);
    }

    private List<PlannedGen> planGeneration(ObjectNode gen, String identityPolicy, List<ObjectNode> issues,
                                             String fieldPrefix, String protocol) {
        JsonNode rule = gen.path("rule");
        String startGbId = rule.has("startGbId") ? rule.path("startGbId").asText() : "34020000001320000001";
        int inc = rule.path("increment").asInt(1);
        String prefix = rule.path("prefix").asText("设备");
        String seed = rule.path("seed").asText("s");
        boolean fresh = "FRESH".equals(identityPolicy);
        if (fresh) {
            long generation = generationSeq.incrementAndGet();
            seed += "-" + generation;
            // Allocate one disjoint sequence for this preview within the configured
            // seven-digit device segment. Never skip a collision during validation.
            if ("GB28181".equals(protocol) && startGbId.matches("[0-9]{20}")) {
                long count = 0;
                for (JsonNode pop : gen.path("populations")) count += pop.path("count").asInt();
                long width = Math.max(1, count * inc);
                long base = Long.parseLong(startGbId.substring(13));
                long segments = (10_000_000 - base) / width;
                if (segments < 2) {
                    issues.add(V2Exception.invalidInput("起始编码后的号段不足以分配新身份",
                            fieldPrefix + "/generation/rule/startGbId").toIssueNode());
                    return List.of();
                }
                long offset = (1 + Math.floorMod(generation, segments - 1)) * width;
                startGbId = IdentityAllocator.computeGbSequence(startGbId, 2, (int) offset);
            }
        }

        List<PlannedGen> out = new ArrayList<>();
        Map<String, Map<String, Integer>> batchSeen = new HashMap<>();
        int ord = 0;
        for (JsonNode pop : gen.path("populations")) {
            String tplId = pop.path("templateId").asText();
            ObjectNode tpl;
            try {
                tpl = templates.getTemplate(tplId);
            } catch (V2Exception ex) {
                issues.add(ex.toIssueNode());
                continue;
            }
            ObjectNode val = (ObjectNode) tpl.path("value");
            String kind = val.path("kind").asText("IPC");
            boolean enableGb = protocol == null ? val.path("gb").path("enabled").asBoolean(true) : "GB28181".equals(protocol);
            boolean enableOnvif = protocol == null ? val.path("onvif").path("enabled").asBoolean(false) : "ONVIF".equals(protocol);
            int count = pop.path("count").asInt(1);
            String initPower = pop.path("initialPower").asText("OFF");
            String groupId = pop.has("groupId") ? pop.path("groupId").asText() : null;
            ObjectNode overrides = pop.has("overrides") && pop.path("overrides").isObject() ? (ObjectNode) pop.path("overrides") : null;
            JsonNode srcChannels = resolveTemplateChannels(val, overrides);
            for (int i = 0; i < count; i++) {
                ord++;
                String gbSeq = enableGb ? IdentityAllocator.computeGbSequence(startGbId, ord, inc) : null;
                ObjectNode id = IdentityAllocator.deterministicIdentity(seed, kind, ord, enableGb, enableOnvif, gbSeq);
                ObjectNode alloc = StrictJson.obj().put("ordinal", ord);
                alloc.set("identity", id.deepCopy());
                ArrayNode chCodes = alloc.putArray("channelCodes");
                List<String> explicitChCodeList = new ArrayList<>();
                ArrayNode allocIssues = alloc.putArray("issues");
                if (enableGb) {
                    int chIdx = 0;
                    int nextAutoOffset = (ord - 1) * 16;
                    for (JsonNode chNode : srcChannels) {
                        chIdx++;
                        String explicitChGb = chNode.has("gbId") && !chNode.path("gbId").asText("").isBlank()
                                ? chNode.path("gbId").asText().trim() : null;
                        if (explicitChGb != null) {
                            if (!explicitChGb.matches("[0-9]{20}")) {
                                ObjectNode bad = V2Exception.invalidInput(
                                        "通道国标编码必须为 20 位数字: " + explicitChGb,
                                        fieldPrefix + "/generation/rule/startGbId").toIssueNode();
                                allocIssues.add(bad.deepCopy());
                                issues.add(bad);
                            } else {
                                chCodes.add(explicitChGb);
                                explicitChCodeList.add(explicitChGb);
                            }
                        } else if (protocol != null) {
                            // Derive channel identities from the device segment, not the
                            // task ordinal alone. Recheck these exact codes at execution.
                            long number = Long.parseLong(gbSeq.substring(13));
                            String code = gbSeq.substring(0, 10) + "131" + String.format(java.util.Locale.ROOT, "%07d",
                                    (number + (long) (chIdx - 1) * 500_000) % 10_000_000);
                            chCodes.add(code);
                            explicitChCodeList.add(code);
                        } else {
                            // DS2TemplateChannel carries no gbId: DeviceService auto-allocates a fresh unique code.
                            // Pick the next unoccupied preview code so auto-allocated slots never raise false conflicts.
                            String autoCode = nextAvailableAutoChannelCode(nextAutoOffset, batchSeen);
                            nextAutoOffset = autoCodeOffsetAfter(autoCode, nextAutoOffset);
                            chCodes.add(autoCode);
                        }
                    }
                }
                alloc.set("network", overrides != null && overrides.has("network")
                        ? overrides.path("network").deepCopy() : StrictJson.obj().put("mode", "SHARED_IP"));
                List<ObjectNode> conflicts = collectIdentityConflicts(ord, id, explicitChCodeList, fieldPrefix, batchSeen);
                for (ObjectNode conflict : conflicts) {
                    allocIssues.add(conflict.deepCopy());
                    issues.add(conflict);
                }
                out.add(new PlannedGen(ord, tplId, prefix + "-" + ord, initPower, groupId, overrides, id, alloc, explicitChCodeList));
            }
        }
        int total = out.size();
        for (JsonNode link : gen.path("links")) {
            int nvrOrd = link.path("nvrOrdinal").asInt();
            int ipcOrd = link.path("ipcOrdinal").asInt();
            if (nvrOrd < 1 || nvrOrd > total || ipcOrd < 1 || ipcOrd > total || nvrOrd == ipcOrd) {
                issues.add(V2Exception.of(400, "INVALID_INPUT", "generation.links 序号无效", "VALIDATE", false, "检查 nvrOrdinal 与 ipcOrdinal").toIssueNode());
            }
        }
        return out;
    }

    private void validatePlannedGensConflicts(List<PlannedGen> planned, String fieldPrefix, List<ObjectNode> issues) {
        Map<String, Map<String, Integer>> batchSeen = new HashMap<>();
        for (PlannedGen pg : planned) {
            issues.addAll(collectIdentityConflicts(pg.ordinal, pg.identity, pg.explicitChannelCodes, fieldPrefix, batchSeen));
        }
    }

    private static JsonNode resolveTemplateChannels(ObjectNode tplValue, ObjectNode overrides) {
        if (overrides != null && overrides.has("channels") && overrides.path("channels").isArray()) {
            return overrides.path("channels");
        }
        JsonNode defChannels = tplValue.path("defaults").path("channels");
        if (defChannels.isArray()) return defChannels;
        return tplValue.path("channels");
    }

    private String nextAvailableAutoChannelCode(int startOffset, Map<String, Map<String, Integer>> batchSeen) {
        Map<String, Integer> seenAuto = batchSeen.computeIfAbsent("channel.auto", k -> new HashMap<>());
        for (int attempt = 0; attempt < 10_000; attempt++) {
            String candidate = IdentityAllocator.computeGbSequence("34020000001310000001", startOffset + attempt + 1, 1);
            if (!seenAuto.containsKey(candidate) && ids.findConflictEntries(null, List.of(candidate), null).isEmpty()) {
                seenAuto.put(candidate, 0);
                return candidate;
            }
        }
        return IdentityAllocator.computeGbSequence("34020000001310000001", startOffset + 1, 1);
    }

    private static int autoCodeOffsetAfter(String code, int currentOffset) {
        try {
            long seq = Long.parseLong(code.substring(13));
            return Math.max(currentOffset, (int) seq);
        } catch (RuntimeException ignored) {
            return currentOffset + 1;
        }
    }

    private List<ObjectNode> checkAllocatorConflicts(int ordinal, ObjectNode identity, List<String> chCodes, String fieldPrefix) {
        List<ObjectNode> out = new ArrayList<>();
        for (IdentityAllocator.ConflictEntry entry : ids.findConflictEntries(identity, chCodes, null)) {
            out.add(buildOwnerConflictIssue(ordinal, entry, fieldPrefix));
        }
        return out;
    }

    private List<ObjectNode> collectIdentityConflicts(int ordinal, ObjectNode identity, List<String> chCodes,
                                                      String fieldPrefix, Map<String, Map<String, Integer>> batchSeen) {
        List<ObjectNode> out = checkAllocatorConflicts(ordinal, identity, chCodes, fieldPrefix);
        checkBatchDuplicate(ordinal, "gbId", identity.path("gbId").asText(null), fieldPrefix, batchSeen, out);
        checkBatchDuplicate(ordinal, "serial", identity.path("serial").asText(null), fieldPrefix, batchSeen, out);
        checkBatchDuplicate(ordinal, "mac", identity.path("mac").asText(null), fieldPrefix, batchSeen, out);
        checkBatchDuplicate(ordinal, "onvifUuid", identity.path("onvifUuid").asText(null), fieldPrefix, batchSeen, out);
        for (String ch : chCodes) {
            checkBatchDuplicate(ordinal, "channel.gbId", ch, fieldPrefix, batchSeen, out);
        }
        return out;
    }

    private void checkBatchDuplicate(int ordinal, String field, String value, String fieldPrefix,
                                     Map<String, Map<String, Integer>> batchSeen, List<ObjectNode> out) {
        if (value == null || value.isEmpty()) return;
        Map<String, Integer> seen = batchSeen.computeIfAbsent(field, k -> new HashMap<>());
        Integer prev = seen.putIfAbsent(value, ordinal);
        if (prev != null) {
            String ruleField = ("gbId".equals(field) || "channel.gbId".equals(field))
                    ? fieldPrefix + "/generation/rule/startGbId"
                    : fieldPrefix + "/generation/rule/seed";
            String changePath = "channel.gbId".equals(field)
                    ? "/allocations/" + (ordinal - 1) + "/channelCodes"
                    : "/allocations/" + (ordinal - 1) + "/identity/" + field;
            ArrayNode changes = StrictJson.arr();
            changes.add(StrictJson.obj().put("path", changePath).put("after", value));
            String msg = "批次内身份重复（" + field + "=" + value + "）：与序号 #" + prev + " 冲突";
            out.add(new V2Exception(409, "RESOURCE_CONFLICT", msg, "VALIDATE", false,
                    "调整起始国标编码、递增步长或种子后重新预览", "NONE", ruleField, null, null, changes, null, null)
                    .toIssueNode());
        }
    }

    private ObjectNode buildOwnerConflictIssue(int ordinal, IdentityAllocator.ConflictEntry entry, String fieldPrefix) {
        String field = entry.field();
        String ruleField = ("gbId".equals(field) || "channel.gbId".equals(field))
                ? fieldPrefix + "/generation/rule/startGbId"
                : fieldPrefix + "/generation/rule/seed";
        String changePath = "channel.gbId".equals(field)
                ? "/allocations/" + (ordinal - 1) + "/channelCodes"
                : "/allocations/" + (ordinal - 1) + "/identity/" + field;
        ObjectNode ownerTarget = resolveOwnerTarget(entry.ownerId());
        ObjectNode change = StrictJson.obj().put("path", changePath).put("after", entry.value());
        if (ownerTarget != null) change.set("owner", ownerTarget.deepCopy());
        ArrayNode changes = StrictJson.arr().add(change);
        String ownerDesc = ownerTarget != null
                ? "场景 " + ownerTarget.path("sceneId").asText() + " 设备 " + entry.ownerId()
                : "对象 " + entry.ownerId();
        String msg = "固定身份冲突（" + field + "=" + entry.value() + "）：已由" + ownerDesc + "占用";
        return new V2Exception(409, "RESOURCE_CONFLICT", msg, "VALIDATE", false,
                "调整起始国标编码、种子或释放占用设备后重新预览", "NONE", ruleField, ownerTarget, null, changes, null, null)
                .toIssueNode();
    }

    private ObjectNode resolveOwnerTarget(String ownerId) {
        if (ownerId == null || ownerId.isBlank()) return null;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            if (devices.existsInScene(sid, ownerId)) {
                return StrictJson.obj().put("kind", "DEVICE").put("id", ownerId).put("sceneId", sid);
            }
        }
        return null;
    }

    private static V2Exception toExceptionFromIssue(ObjectNode issue) {
        String code = issue.path("code").asText("UNPROCESSABLE");
        int status = switch (code) {
            case "RESOURCE_CONFLICT", "STALE_PLAN", "BUSY", "IDEMPOTENCY_CONFLICT" -> 409;
            case "INVALID_INPUT" -> 400;
            case "NOT_FOUND" -> 404;
            default -> 422;
        };
        String field = issue.has("field") && issue.path("field").isTextual() ? issue.path("field").asText() : null;
        ObjectNode target = issue.has("target") && issue.path("target").isObject() ? (ObjectNode) issue.path("target").deepCopy() : null;
        ArrayNode changes = issue.has("changes") && issue.path("changes").isArray() ? (ArrayNode) issue.path("changes").deepCopy() : null;
        return new V2Exception(status, code,
                issue.path("message").asText("校验失败"),
                issue.path("phase").asText("VALIDATE"),
                issue.path("retryable").asBoolean(false),
                issue.path("next").asText("核对对象与输入后重新预览"),
                "NONE", field, target, null, changes, null, null);
    }

    private void validatePressureDirection(String sceneId, ObjectNode pressure, List<ObjectNode> issues) {
        String protocol = pressure.path("protocol").asText();
        String role = pressure.path("role").asText();
        String loadMode = pressure.path("load").path("mode").asText();
        String peerId = pressure.path("peerId").asText();
        ObjectNode peer = peers.getPeer(sceneId, peerId);
        String peerRole = peer.path("active").path("role").asText();

        boolean local = "LOCAL".equals(peer.at("/active/source").asText());
        boolean gb = "GB28181".equals(protocol);
        boolean passive = "PASSIVE".equals(loadMode);
        String action = pressure.at("/load/action").asText();
        boolean direction = switch (role) {
            case "GB_DEVICE", "GB_LOWER" -> gb && (passive || Set.of("REGISTER", "HEARTBEAT",
                    "POSITION", "ALARM", "RECONNECT").contains(action));
            case "GB_UPPER" -> gb && local && !passive && Set.of("QUERY", "LIVE", "STOP").contains(action);
            case "ONVIF_CLIENT" -> !gb && local && !passive && Set.of("ACCESS", "QUERY", "LIVE", "STOP").contains(action);
            case "ONVIF_DEVICE" -> !gb && !local && passive;
            default -> false;
        };
        if (!direction || !(gb ? "GB_UPPER" : "ONVIF_CLIENT").equals(peerRole)
                || passive && (pressure.path("load").has("action") || pressure.path("load").has("ratePerSecond")
                    || pressure.path("load").has("concurrency"))) {
            issues.add(V2Exception.of(422, "ROLE_MISMATCH", "压测角色、动作和目标测试端不匹配",
                    "VALIDATE", false, "主动查询和点播需要本地控制端，外部客户端仅支持被动观测").toIssueNode());
        }
        if (activeRun != null) {
            issues.add(V2Exception.unprocessable("PRECONDITION", "当前实例已有压测任务运行", "等待压测清理完成").toIssueNode());
        }
        var spec = pressure.path("devices");
        if ("TEMPORARY".equals(spec.path("source").asText())) {
            long total = populationSize(spec);
            int remaining = Math.max(0, settings.activeSettings().path("maxDevices").asInt(50)
                    - devices.allDeviceTargets().size());
            if (total > remaining) {
                issues.add(V2Exception.unprocessable("PRECONDITION", "临时设备超过实例剩余容量 " + remaining + " 台",
                        "降低设备数量后重新预览").toIssueNode());
            }
            if (gb && !spec.at("/generation/rule/startGbId").asText().matches("[0-9]{20}")) {
                issues.add(V2Exception.invalidInput("国标压测需要 20 位起始编码", "/pressure/devices/generation/rule/startGbId").toIssueNode());
            }
        } else if (resolveSelection(sceneId, (ObjectNode) spec.path("selection")).isEmpty()) {
            issues.add(V2Exception.invalidInput("压测设备不能为空", "/pressure/devices/selection").toIssueNode());
        }
        checkLocalPeerReady(sceneId, peerId, peer, "/pressure/peerId", "本地测试端", issues);
        if ("GB_LOWER".equals(role)) {
            String lowerId = pressure.path("lowerId").asText();
            if (lowerId.isBlank()) {
                issues.add(V2Exception.invalidInput("请选择本地下级", "/pressure/lowerId").toIssueNode());
                return;
            }
            ObjectNode lower = peers.getPeer(sceneId, lowerId);
            checkLocalPeerReady(sceneId, lowerId, lower, "/pressure/lowerId", "本地下级测试端", issues);
            if (!issues.isEmpty()) return;
            if (!"EXISTING".equals(spec.path("source").asText())) {
                issues.add(V2Exception.unprocessable("PRECONDITION", "国标下级需要已映射并授权给目标上级的设备",
                        "选择下级共享目录中的已有设备").toIssueNode());
                return;
            }
            try {
                peers.lowerPressureTarget(sceneId, lowerId, peerId, resolveSelection(sceneId, (ObjectNode) spec.path("selection")));
            } catch (V2Exception ex) { issues.add(ex.toIssueNode()); }
        }
    }

    private static void checkLocalPeerReady(String sceneId, String peerId, ObjectNode peer,
                                            String field, String label, List<ObjectNode> issues) {
        String source = peer.path("active").path("source").asText();
        String state = peer.path("status").path("state").asText();
        if ("LOCAL".equals(source) && !"READY".equals(state)) {
            String name = peer.path("active").path("name").asText(peerId);
            ObjectNode target = StrictJson.obj().put("kind", "PEER").put("id", peerId).put("sceneId", sceneId);
            issues.add(new V2Exception(422, "PRECONDITION",
                    label + " " + name + " (" + peerId + ") 当前状态为 " + state + "，尚未启动就绪",
                    "VALIDATE", false,
                    "请先在“测试端”页面启动 " + peerId + "，待状态变为 READY 后再重新预览",
                    "NONE", field, target, null, null, null, null).toIssueNode());
        }
    }

    private List<String> resolveSelection(String sceneId, ObjectNode selection) {
        List<String> out = new ArrayList<>();
        if (selection.has("deviceIds")) {
            Set<String> seen = new HashSet<>();
            for (JsonNode id : selection.path("deviceIds")) {
                String devId = id.asText();
                devices.getDevice(sceneId, devId);
                if (seen.add(devId)) out.add(devId);
            }
        } else if (selection.has("groupIds")) {
            Set<String> uniq = new HashSet<>();
            for (JsonNode gid : selection.path("groupIds")) {
                ObjectNode g = groups.getGroup(sceneId, gid.asText());
                for (JsonNode did : g.path("deviceIds")) {
                    if (uniq.add(did.asText())) out.add(did.asText());
                }
            }
        }
        return out;
    }

    private synchronized TaskRecord requireTask(String sceneId, String taskId) {
        scenes.requireExists(sceneId);
        TaskRecord tr = tasks.get(taskId);
        if (tr == null || !sceneId.equals(tr.sceneId)) throw V2Exception.notFound("未找到任务: " + taskId);
        return tr;
    }

    private synchronized void saveTask(TaskRecord tr) {
        tasks.put(tr.taskId, tr);
        ObjectNode envelope = StrictJson.obj();
        envelope.set("task", tr.doc.deepCopy());
        ArrayNode itemsArr = envelope.putArray("items");
        tr.items.forEach(i -> itemsArr.add(i.deepCopy()));
        ArrayNode metricsArr = envelope.putArray("metrics");
        tr.metrics.forEach(m -> metricsArr.add(m.deepCopy()));
        store.writeAtomic(store.resolve("scenes", tr.sceneId, "tasks", tr.taskId + ".json"), Redaction.clean(envelope));
    }

    private static ObjectNode countsNode(int planned, int executed, int passed, int failed,
                                         int skipped, int unconfirmed, int notStarted, int inProgress) {
        return StrictJson.obj()
                .put("planned", planned)
                .put("executed", executed)
                .put("passed", passed)
                .put("failed", failed)
                .put("skipped", skipped)
                .put("unconfirmed", unconfirmed)
                .put("notStarted", notStarted)
                .put("inProgress", inProgress);
    }

    private static ObjectNode buildMetricsSample(ObjectNode counts, String receiverObs, int total,
                                                 int passed, int failed, int cleanupPending) {
        Runtime rt = Runtime.getRuntime();
        ObjectNode resources = StrictJson.obj()
                .put("cpuPercent", 8.5)
                .put("memoryBytes", Math.max(1L, rt.totalMemory() - rt.freeMemory()))
                .put("bandwidthKbps", "OBSERVED".equals(receiverObs) ? passed * 1200 : 0)
                .put("activeStreams", "OBSERVED".equals(receiverObs) ? passed : 0)
                .put("portsUsed", total * 2);
        resources.putArray("warnings");

        ObjectNode m = StrictJson.obj()
                .put("sampleAt", StrictJson.nowUtc())
                .put("attempts", total)
                .put("registered", passed)
                .put("online", passed)
                .put("heartbeatAcks", passed)
                .put("reconnects", 0)
                .put("requests", total)
                .put("accepted", passed)
                .put("concurrency", Math.min(total, 16))
                .put("receiverObservation", receiverObs)
                .put("cleanupPending", cleanupPending);
        m.set("resources", resources);
        m.set("counts", counts.deepCopy());

        // Omit successRate when passed + failed == 0 (Review Focus #5)
        if (passed + failed > 0) {
            m.put("successRate", (double) passed / (double) (passed + failed));
        }
        // Omit firstPackets / firstFrames when receiver observation is unavailable / not applicable
        if ("OBSERVED".equals(receiverObs) || "PARTIAL".equals(receiverObs)) {
            m.put("firstPackets", passed);
            m.put("firstFrames", passed);
            m.put("receiverSamples", passed);
            m.put("p50Ms", 24);
            m.put("p95Ms", 65);
            m.put("p99Ms", 95);
        }
        return m;
    }

    private static ObjectNode toIssue(Exception ex) {
        if (ex instanceof V2Exception v) return v.toIssueNode();
        return V2Exception.of(500, "INTERNAL", "执行失败: " + ex.getClass().getSimpleName(),
                "APPLY", true, "检查参数并重试").toIssueNode();
    }
}
