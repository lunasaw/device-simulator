package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Global device, trajectory, and fault templates: built-in read-only + custom persisted snapshots. */
public final class TemplateService {
    private final V2FileStore store;
    private final Path templatesDir;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final Map<String, ObjectNode> builtIns = new LinkedHashMap<>();
    private final Map<String, ObjectNode> customs = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    public TemplateService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans) {
        this.store = store;
        this.templatesDir = store.resolve("templates");
        this.runtime = runtime;
        this.plans = plans;
        initBuiltIns();
        reloadFromDisk();
    }

    private void initBuiltIns() {
        addBuiltInDevice("fixed", "固定枪机", "IPC", 1, false, false);
        addBuiltInDevice("ptz", "云台球机", "IPC", 1, true, false);
        addBuiltInDevice("mobile", "车载移动终端", "IPC", 1, true, true);
        addBuiltInDevice("nvr-4", "4 路 NVR", "NVR", 4, true, false);
        addBuiltInDevice("nvr-8", "8 路 NVR", "NVR", 8, true, false);
        addBuiltInDevice("nvr-16", "16 路 NVR", "NVR", 16, true, false);

        ObjectNode trackVal = StrictJson.obj().put("type", "TRACK");
        ObjectNode track = StrictJson.obj().put("mode", "ROUTE").put("speedMps", 5.0).put("repeat", "LOOP");
        ArrayNode pts = track.putArray("points");
        pts.add(StrictJson.obj().put("longitude", 120.1551).put("latitude", 30.2741).put("altitudeM", 15).put("dwellSeconds", 2));
        pts.add(StrictJson.obj().put("longitude", 120.1651).put("latitude", 30.2841).put("altitudeM", 15).put("dwellSeconds", 2));
        trackVal.set("track", track);
        builtIns.put("route-patrol", StrictJson.obj().put("templateId", "route-patrol").put("name", "园区巡逻路线")
                .put("revision", 1).put("builtIn", true).set("value", trackVal));

        ObjectNode faultVal = StrictJson.obj().put("type", "FAULT");
        ObjectNode fRule = StrictJson.obj().put("type", "HEARTBEAT_PAUSE").put("durationSeconds", 30);
        fRule.set("schedule", StrictJson.obj().put("trigger", "MANUAL"));
        faultVal.set("fault", fRule);
        builtIns.put("fault-heartbeat", StrictJson.obj().put("templateId", "fault-heartbeat").put("name", "心跳暂停模板")
                .put("revision", 1).put("builtIn", true).set("value", faultVal));
    }

    private void addBuiltInDevice(String id, String name, String kind, int channelCount, boolean ptz, boolean mobile) {
        ObjectNode defaults = StrictJson.obj().put("name", name).put("autoStart", false);
        defaults.putArray("protocols").add("GB28181").add("ONVIF");
        defaults.putArray("profiles").add("S");
        ArrayNode channels = defaults.putArray("channels");
        for (int i = 1; i <= channelCount; i++) {
            ObjectNode ch = StrictJson.obj()
                    .put("channelId", "C" + i)
                    .put("name", channelCount == 1 ? "主通道" : "通道 " + i)
                    .put("enabled", true);
            ch.set("source", StrictJson.obj().put("type", "BUILTIN"));
            ArrayNode caps = ch.putArray("capabilities");
            caps.add("AUDIO").add("EVENTS").add("REPLAY");
            if (ptz) caps.add("PTZ").add("PRESET").add("CRUISE").add("SCAN");
            if (mobile) caps.add("POSITION");
            channels.add(ch);
        }
        defaults.set("media", SettingsService.defaultSettings().path("media").deepCopy());
        ObjectNode archive = StrictJson.obj().put("enabled", true).put("capacityBytes", 1073741824L).put("health", "HEALTHY");
        archive.putArray("windows").add(StrictJson.obj()
                .put("start", "2026-12-23T08:00:00Z").put("end", "2026-12-23T12:00:00Z"));
        archive.putArray("gaps");
        defaults.set("archive", archive);
        defaults.set("clock", StrictJson.obj().put("offsetMs", 0).put("timeZone", "UTC"));
        if (mobile) {
            ObjectNode tr = StrictJson.obj().put("mode", "FIXED");
            tr.putArray("points").add(StrictJson.obj().put("longitude", 120.1551).put("latitude", 30.2741));
            defaults.set("track", tr);
        }
        defaults.putArray("alarmRules");
        ObjectNode val = StrictJson.obj().put("type", "DEVICE").put("kind", kind).put("channelCount", channelCount);
        val.set("defaults", defaults);
        ObjectNode tpl = StrictJson.obj().put("templateId", id).put("name", name).put("revision", 1).put("builtIn", true);
        tpl.set("value", val);
        builtIns.put(id, tpl);
    }

    public synchronized void reloadFromDisk() {
        customs.clear();
        long max = 0;
        try {
            Files.createDirectories(templatesDir);
            try (var files = Files.list(templatesDir)) {
                for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                    ObjectNode doc = store.readObject(f);
                    if (doc != null) {
                        String id = doc.path("templateId").asText();
                        customs.put(id, doc);
                        if (id.startsWith("T")) {
                            try { max = Math.max(max, Long.parseLong(id.substring(1))); } catch (NumberFormatException ignored) {}
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw V2Exception.persistFailed("加载自定义模板失败");
        }
        seq.set(max);
    }

    public synchronized List<ObjectNode> list(String typeFilter, Boolean builtInFilter) {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode t : builtIns.values()) {
            if (matches(t, typeFilter, builtInFilter)) out.add(t.deepCopy());
        }
        for (ObjectNode t : customs.values()) {
            if (matches(t, typeFilter, builtInFilter)) out.add(t.deepCopy());
        }
        out.sort(Comparator.comparing(n -> n.path("templateId").asText()));
        return out;
    }

    private static boolean matches(ObjectNode t, String typeFilter, Boolean builtInFilter) {
        if (typeFilter != null && !typeFilter.equals(t.path("value").path("type").asText())) return false;
        if (builtInFilter != null && builtInFilter != t.path("builtIn").asBoolean()) return false;
        return true;
    }

    public synchronized ObjectNode getTemplate(String templateId) {
        ObjectNode t = builtIns.get(templateId);
        if (t == null) t = customs.get(templateId);
        if (t == null) throw V2Exception.notFound("未找到模板: " + templateId);
        return t.deepCopy();
    }

    public synchronized boolean isBuiltIn(String templateId) {
        return builtIns.containsKey(templateId);
    }

    public ObjectNode createTemplate(OperationEngine ops, String requestId, String fingerprint, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "TEMPLATE").put("id", "new");
        return ops.submit(requestId, fingerprint, "createTemplate", List.of(target), () -> {
            if (body.path("name").asText("").isBlank()) throw V2Exception.invalidInput("模板名称不能为空白", "/name");
        }, handle -> {
            synchronized (this) {
                String id = "T" + seq.incrementAndGet();
                ObjectNode doc = StrictJson.obj()
                        .put("templateId", id)
                        .put("name", body.path("name").asText())
                        .put("revision", 1)
                        .put("builtIn", false);
                doc.set("value", body.path("value").deepCopy());
                store.writeAtomic(templatesDir.resolve(id + ".json"), doc);
                customs.put(id, doc);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "TEMPLATE").put("id", id));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            }
        });
    }

    public ObjectNode copyTemplate(OperationEngine ops, String requestId, String fingerprint,
                                   String sourceId, Long ifMatch, String name) {
        ObjectNode target = StrictJson.obj().put("kind", "TEMPLATE").put("id", sourceId);
        return ops.submit(requestId, fingerprint, "copyTemplate", List.of(target), () -> {
            ObjectNode src = getTemplate(sourceId);
            RevisionGuard.requireMatch(ifMatch, src.path("revision").asLong(), StrictJson::arr);
            if (name == null || name.isBlank()) throw V2Exception.invalidInput("模板名称不能为空白", "/name");
        }, handle -> {
            synchronized (this) {
                ObjectNode src = getTemplate(sourceId);
                String id = "T" + seq.incrementAndGet();
                ObjectNode doc = StrictJson.obj()
                        .put("templateId", id)
                        .put("name", name)
                        .put("revision", 1)
                        .put("builtIn", false);
                doc.set("value", src.path("value").deepCopy());
                store.writeAtomic(templatesDir.resolve(id + ".json"), doc);
                customs.put(id, doc);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "TEMPLATE").put("id", id));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            }
        });
    }

    public ObjectNode editTemplate(OperationEngine ops, String requestId, String fingerprint,
                                   String templateId, Long ifMatch, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "TEMPLATE").put("id", templateId);
        return ops.submit(requestId, fingerprint, "editTemplate", List.of(target), () -> {
            if (builtIns.containsKey(templateId)) {
                throw V2Exception.targetDenied("内置模板只读，不能直接修改，请先复制为自定义模板");
            }
            ObjectNode cur = getTemplate(templateId);
            RevisionGuard.requireMatch(ifMatch, cur.path("revision").asLong(), () -> RevisionGuard.diff(cur, body));
            if (body.path("name").asText("").isBlank()) throw V2Exception.invalidInput("模板名称不能为空白", "/name");
        }, handle -> {
            synchronized (this) {
                ObjectNode cur = customs.get(templateId);
                long nextRev = cur.path("revision").asLong() + 1;
                ObjectNode doc = StrictJson.obj()
                        .put("templateId", templateId)
                        .put("name", body.path("name").asText())
                        .put("revision", nextRev)
                        .put("builtIn", false);
                doc.set("value", body.path("value").deepCopy());
                store.writeAtomic(templatesDir.resolve(templateId + ".json"), doc);
                customs.put(templateId, doc);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            }
        });
    }

    public synchronized ObjectNode previewDelete(String templateId, Long ifMatch, ObjectNode body, String bodyFp) {
        if (builtIns.containsKey(templateId)) {
            throw V2Exception.targetDenied("内置模板不可删除");
        }
        ObjectNode cur = getTemplate(templateId);
        long rev = cur.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        ObjectNode target = StrictJson.obj().put("kind", "TEMPLATE").put("id", templateId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("deleteTemplate", bodyFp, "deltpl:" + templateId + ":" + rev,
                true, false, true, List.of(target), List.of(), StrictJson.arr(), List.of(),
                List.of("删除模板不会修改已应用该模板的现有设备"), List.of(), List.of(revNode), "IMMEDIATE", false, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String templateId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "TEMPLATE").put("id", templateId);
        return ops.submit(requestId, fingerprint, "deleteTemplate", List.of(target), () -> {
            if (builtIns.containsKey(templateId)) throw V2Exception.targetDenied("内置模板不可删除");
            ObjectNode cur = getTemplate(templateId);
            long rev = cur.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "deleteTemplate", fingerprint, "deltpl:" + templateId + ":" + rev, confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除模板必须 confirm=DELETE");
        }, handle -> {
            synchronized (this) {
                customs.remove(templateId);
                store.deleteIfExists(templatesDir.resolve(templateId + ".json"));
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
            }
        });
    }
}
