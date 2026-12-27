package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import io.github.lunasaw.devicesimulator.v2.store.StagedFileStore;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Multi-scene lifecycle, built-in templates, copy/import remapping, isolated demo, and workspace summary. */
public final class SceneService {
    /** Built-in scene templates defined by DS2CreateSceneInput.template. */
    public static final Set<String> BUILTIN_TEMPLATES = Set.of(
            "EMPTY", "DEMO", "GB28181", "ONVIF", "DUAL", "NVR", "CASCADE", "MOBILE", "ALARM", "FAULT", "LOAD");

    public interface SceneHooks {
        int deviceCount(String sceneId);
        int runningDeviceCount(String sceneId);
        int peerCount(String sceneId);
        List<String> activeSessions(String sceneId);
        List<ObjectNode> previewStartIssues(String sceneId);
        default void checkStartPorts(String sceneId) {}
        void startSceneObjects(String sceneId);
        void stopSceneObjects(String sceneId);
        void deleteSceneObjects(String sceneId);
        void copySceneObjects(String sourceSceneId, String targetSceneId, String identityMode);
        default void validateImportedPeers(JsonNode configs) {}
        void importSceneObjects(String targetSceneId, ObjectNode sceneDocument, String identityMode);
        Map<String, String> provisionDemoObjects(String sceneId, String protocol, String viewId);
        default void provisionTemplateObjects(String sceneId, String template) {}
        List<ObjectNode> resolveCandidates(String kind, String name, String sceneId);
    }

    /** Collect immutable allocation inputs before taking the registry lock. No gateway runs in a preview. */
    public static final class StartPorts {
        private record Reservation(String ownerId, Runnable reserve) {}
        private final List<Reservation> requested = new ArrayList<>();

        public void add(String ownerId, Runnable reserve) {
            requested.add(new Reservation(ownerId, reserve));
        }

        public void check(String sceneId, ResourceRegistry ports) {
            // Scene IDs own no listeners. The outer preview protects and resets the automatic port cursor.
            ports.previewReplacement(sceneId, () -> {
                Deque<ResourceRegistry.Change> staged = new ArrayDeque<>();
                try {
                    for (var item : requested) staged.push(ports.extend(item.ownerId(), item.reserve()));
                } finally {
                    while (!staged.isEmpty()) staged.pop().close();
                }
            });
        }
    }

    private static final SceneHooks NOOP_HOOKS = new SceneHooks() {
        @Override public int deviceCount(String s) { return 0; }
        @Override public int runningDeviceCount(String s) { return 0; }
        @Override public int peerCount(String s) { return 0; }
        @Override public List<String> activeSessions(String s) { return List.of(); }
        @Override public List<ObjectNode> previewStartIssues(String s) { return List.of(); }
        @Override public void startSceneObjects(String s) {}
        @Override public void stopSceneObjects(String s) {}
        @Override public void deleteSceneObjects(String s) {}
        @Override public void copySceneObjects(String src, String dst, String mode) {}
        @Override public void importSceneObjects(String dst, ObjectNode doc, String mode) {}
        @Override public Map<String, String> provisionDemoObjects(String s, String p, String v) { return Map.of(); }
        @Override public List<ObjectNode> resolveCandidates(String k, String n, String s) { return List.of(); }
    };

    private final V2FileStore store;
    private final Path scenesDir;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SettingsService settings;
    private final StagedFileStore files;
    private final Map<String, ObjectNode> scenes = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private volatile SceneHooks hooks = NOOP_HOOKS;

    public SceneService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans,
                        SettingsService settings, StagedFileStore files) {
        this.store = store;
        this.scenesDir = store.resolve("scenes");
        this.runtime = runtime;
        this.plans = plans;
        this.settings = settings;
        this.files = files;
        reloadFromDisk();
    }

    public void setHooks(SceneHooks hooks) {
        this.hooks = hooks == null ? NOOP_HOOKS : hooks;
    }

    public synchronized void reloadFromDisk() {
        scenes.clear();
        long max = 0;
        try {
            Files.createDirectories(scenesDir);
            try (var dirs = Files.list(scenesDir)) {
                for (Path d : dirs.filter(Files::isDirectory).toList()) {
                    ObjectNode sc = store.readObject(d.resolve("scene.json"));
                    if (sc != null) {
                        sc.put("state", "STOPPED");
                        String id = sc.path("sceneId").asText();
                        scenes.put(id, sc);
                        if (id.startsWith("S")) {
                            try { max = Math.max(max, Long.parseLong(id.substring(1))); } catch (NumberFormatException ignored) {}
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw V2Exception.persistFailed("加载场景目录失败");
        }
        if (scenes.isEmpty()) {
            ObjectNode def = createSceneRecord("S1", "默认场景", false, false);
            scenes.put("S1", def);
            persistSceneLocked(def);
            max = 1;
        }
        seq.set(Math.max(max, 1));
    }

    private ObjectNode createSceneRecord(String sceneId, String name, boolean autoStart, boolean demo) {
        return StrictJson.obj()
                .put("sceneId", sceneId)
                .put("name", name)
                .put("revision", 1)
                .put("autoStart", autoStart)
                .put("demo", demo)
                .put("state", "STOPPED")
                .put("deviceCount", 0)
                .put("peerCount", 0);
    }

    public synchronized boolean exists(String sceneId) { return scenes.containsKey(sceneId); }

    public synchronized void requireExists(String sceneId) {
        if (!scenes.containsKey(sceneId)) throw V2Exception.notFound("未找到场景: " + sceneId);
    }

    public ObjectNode getScene(String sceneId) {
        ObjectNode copy;
        synchronized (this) {
            ObjectNode sc = scenes.get(sceneId);
            if (sc == null) throw V2Exception.notFound("未找到场景: " + sceneId);
            copy = sc.deepCopy();
        }
        // Enrich outside SceneService monitor to avoid SceneService <-> DeviceService/PeerService deadlocks.
        return enrichScene(copy);
    }

    public List<ObjectNode> listScenes(Boolean demoFilter, String stateFilter, String search) {
        List<ObjectNode> snapshots = new ArrayList<>();
        synchronized (this) {
            for (ObjectNode sc : scenes.values()) {
                snapshots.add(sc.deepCopy());
            }
        }
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode sc : snapshots) {
            if (demoFilter != null && demoFilter != sc.path("demo").asBoolean()) continue;
            if (stateFilter != null && !stateFilter.equals(sc.path("state").asText())) continue;
            if (search != null && !sc.path("name").asText().contains(search) && !sc.path("sceneId").asText().equals(search)) continue;
            out.add(enrichScene(sc));
        }
        out.sort(Comparator.comparing(n -> n.path("sceneId").asText()));
        return out;
    }

    private ObjectNode enrichScene(ObjectNode copy) {
        String id = copy.path("sceneId").asText();
        copy.put("deviceCount", hooks.deviceCount(id));
        copy.put("peerCount", hooks.peerCount(id));
        return copy;
    }

    public ObjectNode createScene(OperationEngine ops, String requestId, String fingerprint, String name, String template) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", "new");
        String tpl = (template == null || template.isBlank()) ? "EMPTY" : template;
        return ops.submit(requestId, fingerprint, "createScene", List.of(target), () -> {
            if (name == null || name.isBlank()) throw V2Exception.invalidInput("场景名称不能为空白", "/name");
            if (!BUILTIN_TEMPLATES.contains(tpl)) {
                throw V2Exception.invalidInput("不支持的场景模板: " + tpl, "/template");
            }
        }, handle -> {
            String id;
            synchronized (this) {
                id = "S" + seq.incrementAndGet();
                ObjectNode sc = createSceneRecord(id, name, false, "DEMO".equals(tpl));
                scenes.put(id, sc);
                persistSceneLocked(sc);
            }
            try {
                hooks.provisionTemplateObjects(id, tpl);
            } catch (RuntimeException ex) {
                try { hooks.deleteSceneObjects(id); } catch (RuntimeException ignored) {}
                synchronized (this) {
                    scenes.remove(id);
                    try { store.deleteRecursive(scenesDir.resolve(id)); } catch (RuntimeException ignored) {}
                }
                throw ex;
            }
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", StrictJson.obj().put("kind", "SCENE").put("id", id));
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", id));
        });
    }

    public ObjectNode editScene(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, Long ifMatch, String name, Boolean autoStart) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "editScene", List.of(target), () -> {
            ObjectNode sc = getScene(sceneId);
            RevisionGuard.requireMatch(ifMatch, sc.path("revision").asLong(), StrictJson::arr);
            if (name != null && name.isBlank()) throw V2Exception.invalidInput("场景名称不能为空白", "/name");
        }, handle -> {
            synchronized (this) {
                ObjectNode sc = scenes.get(sceneId);
                if (sc == null) throw V2Exception.notFound("未找到场景: " + sceneId);
                if (name != null) sc.put("name", name);
                if (autoStart != null) sc.put("autoStart", autoStart);
                sc.put("revision", sc.path("revision").asLong() + 1);
                persistSceneLocked(sc);
            }
            if (autoStart != null) settings.syncSceneAutoStart(sceneId, autoStart);
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", sceneId));
        });
    }

    public ObjectNode previewCopy(String sceneId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode src = getScene(sceneId);
        long rev = src.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        if (body.path("name").asText("").isBlank()) throw V2Exception.invalidInput("副本名称不能为空白", "/name");
        String identityMode = body.path("identity").asText("REALLOCATE");
        List<String> warnings = new ArrayList<>();
        if ("PRESERVE".equals(identityMode)) {
            warnings.add("保留原协议身份与端口：副本将以停止状态保存，启动前须先释放冲突占用");
        }
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("copyScene", bodyFp, "copy:" + sceneId + ":" + rev,
                true, false, false, List.of(target), List.of(), StrictJson.arr(), List.of(), warnings,
                List.of(), List.of(revNode), "STOPPED", false, null);
    }

    public ObjectNode executeCopy(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "copyScene", List.of(target), () -> {
            ObjectNode src = getScene(sceneId);
            long rev = src.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "copyScene", fingerprint, "copy:" + sceneId + ":" + rev, false);
        }, handle -> {
            String newId;
            String mode = body.path("identity").asText("REALLOCATE");
            synchronized (this) {
                newId = "S" + seq.incrementAndGet();
                ObjectNode sc = createSceneRecord(newId, body.path("name").asText(), false, false);
                scenes.put(newId, sc);
                persistSceneLocked(sc);
            }
            hooks.copySceneObjects(sceneId, newId, mode);
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", StrictJson.obj().put("kind", "SCENE").put("id", newId));
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", newId));
        });
    }

    /** Check portable input before creating any objects. Only pass peer configs to the creation hook. */
    private void prepareImport(ObjectNode doc) {
        if (!doc.equals(Redaction.clean(doc)) || doc.findValue("address") != null
                || doc.findValue("registrationRef") != null
                || doc.findValue("leaseId") != null || doc.findValue("registrations") != null) {
            throw V2Exception.invalidInput("场景文件不能包含直连地址、口令、登录态或临时注册信息", "/fileId");
        }
        if (!doc.has("peers")) return;
        if (!doc.path("peers").isArray()) throw V2Exception.invalidInput("测试端必须为数组", "/peers");
        var catalog = OpenApiCatalog.load();
        var validator = new OpenApiSchemaValidator(catalog);
        var policy = new DeploymentPolicy(runtime.deploymentProps());
        ArrayNode configs = StrictJson.arr();
        for (JsonNode peer : doc.path("peers")) {
            String pointer = "/peers/" + configs.size();
            // Also accept the original flat form, with the same restricted schema.
            JsonNode config = peer;
            if (peer.has("config")) {
                if (peer.size() != 2 || !peer.path("peerId").isTextual()) {
                    throw V2Exception.invalidInput("测试端条目仅允许 peerId 和 config", pointer);
                }
                config = peer.path("config");
                pointer += "/config";
            }
            if (!validator.validate(catalog.schema("DS2ImportedPeer"), config).isEmpty()) {
                throw V2Exception.invalidInput("测试端仅允许导入可移植配置，外部目标须使用别名", pointer);
            }
            ObjectNode cfg = (ObjectNode) config;
            if ("EXTERNAL".equals(cfg.path("source").asText())) {
                ObjectNode endpoint = policy.endpoint(cfg.path("targetRef").asText());
                if (endpoint == null || !endpoint.path("role").equals(cfg.path("role"))) {
                    throw V2Exception.targetDenied("外部目标别名或角色未获部署授权");
                }
            } else {
                cfg.remove("autoStart");
            }
            configs.add(cfg);
        }
        hooks.validateImportedPeers(configs);
        doc.set("peers", configs);
    }

    public ObjectNode previewImport(ObjectNode body, String bodyFp) {
        String fileId = body.path("fileId").asText();
        byte[] raw = files.readStaged(fileId, "SCENE");
        ObjectNode doc = StrictJson.parseRequestObject(raw, StagedFileStore.MAX_DECODED_BYTES);
        List<ObjectNode> issues = new ArrayList<>();
        try {
            prepareImport(doc);
        } catch (V2Exception ex) {
            issues.add(ex.toIssueNode());
        }
        if (!"2".equals(doc.path("formatVersion").asText())) {
            issues.add(V2Exception.invalidInput("仅支持 formatVersion=2 的场景导入文件", "/formatVersion").toIssueNode());
        }
        String name = body.has("name") ? body.path("name").asText() : doc.path("name").asText("");
        if (name.isBlank()) {
            issues.add(V2Exception.invalidInput("场景名称不能为空白", "/name").toIssueNode());
        }
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", "import");
        return plans.create("importScene", bodyFp, "import:" + fileId + ":" + StrictJson.sha256Hex(raw),
                issues.isEmpty(), false, false, List.of(target), List.of(), StrictJson.arr(), issues,
                List.of("导入场景初始保持停止且不自动向外部平台注册"), List.of(), List.of(), "STOPPED", false, null);
    }

    public ObjectNode executeImport(OperationEngine ops, String requestId, String fingerprint, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", "import");
        ObjectNode doc = StrictJson.obj();
        return ops.submit(requestId, fingerprint, "importScene", List.of(target), () -> {
            String fileId = body.path("fileId").asText();
            byte[] raw = files.readStaged(fileId, "SCENE");
            plans.verify(planId, "importScene", fingerprint, "import:" + fileId + ":" + StrictJson.sha256Hex(raw), false);
            // Use exactly the verified bytes in the worker, even if the staged file changes or expires.
            doc.setAll(StrictJson.parseRequestObject(raw, StagedFileStore.MAX_DECODED_BYTES));
            prepareImport(doc);
        }, handle -> {
            String name = body.has("name") ? body.path("name").asText() : doc.path("name").asText("导入场景");
            String mode = body.path("identity").asText("REALLOCATE");
            String newId;
            synchronized (this) {
                newId = "S" + seq.incrementAndGet();
                ObjectNode sc = createSceneRecord(newId, name, false, false);
                scenes.put(newId, sc);
                persistSceneLocked(sc);
            }
            hooks.importSceneObjects(newId, doc, mode);
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
            res.set("target", StrictJson.obj().put("kind", "SCENE").put("id", newId));
            return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", newId));
        });
    }

    public ObjectNode previewRunScene(String sceneId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode sc = getScene(sceneId);
        long rev = sc.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        String action = body.path("action").asText();
        List<ObjectNode> issues = new ArrayList<>();
        if ("START".equals(action)) {
            issues.addAll(hooks.previewStartIssues(sceneId));
            try {
                hooks.checkStartPorts(sceneId);
            } catch (V2Exception unavailable) {
                issues.add(unavailable.toIssueNode());
            }
        }
        List<String> sessions = hooks.activeSessions(sceneId);
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("runScene", bodyFp, "run:" + sceneId + ":" + rev + ":" + action + ":" + sessions,
                issues.isEmpty(), false, false, List.of(target), sessions, StrictJson.arr(), issues, List.of(),
                List.of(), List.of(revNode), "IMMEDIATE", "STOP".equals(action), null);
    }

    public ObjectNode executeRunScene(OperationEngine ops, String requestId, String fingerprint,
                                      String sceneId, Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "runScene", List.of(target), () -> {
            ObjectNode sc = getScene(sceneId);
            long rev = sc.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            String action = body.path("action").asText();
            plans.verify(planId, "runScene", fingerprint, "run:" + sceneId + ":" + rev + ":" + action + ":" + hooks.activeSessions(sceneId), false);
            if ("START".equals(action)) {
                if (!hooks.previewStartIssues(sceneId).isEmpty()) {
                    throw V2Exception.resourceConflict("场景启动存在端口或身份冲突，请先释放占用", "/sceneId", target);
                }
                hooks.checkStartPorts(sceneId);
            }
        }, handle -> {
            String action = body.path("action").asText();
            if ("START".equals(action)) {
                hooks.startSceneObjects(sceneId);
                synchronized (this) {
                    ObjectNode sc = scenes.get(sceneId);
                    if (sc != null) sc.put("state", "RUNNING");
                }
            } else {
                hooks.stopSceneObjects(sceneId);
                synchronized (this) {
                    ObjectNode sc = scenes.get(sceneId);
                    if (sc != null) sc.put("state", "STOPPED");
                }
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("sceneId", sceneId));
        });
    }

    public ObjectNode previewDelete(String sceneId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode sc = getScene(sceneId);
        long rev = sc.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        List<String> sessions = hooks.activeSessions(sceneId);
        List<String> warnings = new ArrayList<>();
        if (sceneId.equals(runtime.defaultSceneId())) {
            warnings.add("将自动创建替代空默认场景，已有独立报告仍可按 /sim/v2/reports/{reportId} 访问");
        }
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("deleteScene", bodyFp, "delscene:" + sceneId + ":" + rev + ":" + sessions,
                true, false, true, List.of(target), sessions, StrictJson.arr(), List.of(), warnings,
                List.of(), List.of(revNode), "IMMEDIATE", true, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "deleteScene", List.of(target), () -> {
            ObjectNode sc = getScene(sceneId);
            long rev = sc.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "deleteScene", fingerprint, "delscene:" + sceneId + ":" + rev + ":" + hooks.activeSessions(sceneId), confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除场景必须 confirm=DELETE");
        }, handle -> {
            hooks.stopSceneObjects(sceneId);
            hooks.deleteSceneObjects(sceneId);
            synchronized (this) {
                scenes.remove(sceneId);
                store.deleteRecursive(scenesDir.resolve(sceneId));
                if (sceneId.equals(runtime.defaultSceneId())) {
                    String replacement = scenes.isEmpty() ? "S" + seq.incrementAndGet() : scenes.keySet().iterator().next();
                    if (!scenes.containsKey(replacement)) {
                        ObjectNode emptyDef = createSceneRecord(replacement, "默认场景", false, false);
                        scenes.put(replacement, emptyDef);
                        persistSceneLocked(emptyDef);
                    }
                    runtime.setDefaultSceneId(replacement);
                }
                runtime.bumpInstanceRevision();
            }
            settings.syncSceneAutoStart(sceneId, false);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        });
    }

    public ObjectNode startDemo(OperationEngine ops, String requestId, String fingerprint, String protocol, String viewId) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", "demo");
        return ops.submit(requestId, fingerprint, "demo", List.of(target), () -> {}, handle -> {
            String demoId;
            synchronized (this) {
                demoId = "S" + seq.incrementAndGet();
                ObjectNode sc = createSceneRecord(demoId, "快速体验 · " + protocol, false, true);
                sc.put("state", "RUNNING");
                scenes.put(demoId, sc);
                persistSceneLocked(sc);
                runtime.bumpInstanceRevision();
            }
            Map<String, String> named = new LinkedHashMap<>(hooks.provisionDemoObjects(demoId, protocol, viewId));
            named.put("sceneId", demoId);
            if (viewId != null) named.put("viewId", viewId);
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", StrictJson.obj().put("kind", "SCENE").put("id", demoId));
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), named);
        });
    }

    public ObjectNode previewResetDemo(String sceneId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode sc = getScene(sceneId);
        if (!sc.path("demo").asBoolean()) {
            throw V2Exception.unprocessable("PRECONDITION", "resetDemo 仅适用于体验场景", "普通场景请使用 deleteScene");
        }
        long rev = sc.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        List<String> sessions = hooks.activeSessions(sceneId);
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("resetDemo", bodyFp, "resetdemo:" + sceneId + ":" + rev + ":" + sessions,
                true, false, true, List.of(target), sessions, StrictJson.arr(), List.of(),
                List.of("仅清理本次体验环境，不影响长期场景与另存副本"), List.of(), List.of(revNode), "IMMEDIATE", true, null);
    }

    public ObjectNode executeResetDemo(OperationEngine ops, String requestId, String fingerprint,
                                       String sceneId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "resetDemo", List.of(target), () -> {
            ObjectNode sc = getScene(sceneId);
            if (!sc.path("demo").asBoolean()) {
                throw V2Exception.unprocessable("PRECONDITION", "resetDemo 仅适用于体验场景", "普通场景请使用 deleteScene");
            }
            long rev = sc.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "resetDemo", fingerprint, "resetdemo:" + sceneId + ":" + rev + ":" + hooks.activeSessions(sceneId), confirmed);
            if (!"RESET".equals(body.path("confirm").asText())) throw V2Exception.planRequired("重置体验必须 confirm=RESET");
        }, handle -> {
            hooks.stopSceneObjects(sceneId);
            hooks.deleteSceneObjects(sceneId);
            synchronized (this) {
                scenes.remove(sceneId);
                store.deleteRecursive(scenesDir.resolve(sceneId));
                runtime.bumpInstanceRevision();
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        });
    }

    public ObjectNode workspace(String sceneId, List<ObjectNode> alerts, List<String> recentOpIds, int activeStreams) {
        ObjectNode sc = getScene(sceneId);
        int configured = hooks.deviceCount(sceneId);
        int running = hooks.runningDeviceCount(sceneId);
        ObjectNode ws = StrictJson.obj();
        ws.set("scene", sc);
        ws.put("configured", configured);
        ws.put("running", running);
        ws.put("offline", Math.max(0, configured - running));
        ArrayNode aArr = ws.putArray("alerts");
        if (alerts != null) alerts.forEach(a -> aArr.add(a.deepCopy()));
        ArrayNode opArr = ws.putArray("recentOperationIds");
        if (recentOpIds != null) recentOpIds.forEach(opArr::add);
        ws.put("activeStreams", activeStreams);
        return ws;
    }

    public List<ObjectNode> resolve(String kind, String name, String sceneId) {
        List<ObjectNode> out = new ArrayList<>();
        if (kind == null || "SCENE".equals(kind)) {
            synchronized (this) {
                for (ObjectNode sc : scenes.values()) {
                    String id = sc.path("sceneId").asText();
                    String nm = sc.path("name").asText();
                    if (sceneId != null && !sceneId.equals(id)) continue;
                    if (name != null && !nm.contains(name) && !id.equals(name)) continue;
                    ObjectNode c = StrictJson.obj().put("name", nm).put("sceneName", nm).put("state", sc.path("state").asText());
                    c.set("target", StrictJson.obj().put("kind", "SCENE").put("id", id));
                    out.add(c);
                }
            }
        }
        out.addAll(hooks.resolveCandidates(kind, name, sceneId));
        return out;
    }

    public void stopAllScenes() {
        List<String> ids;
        synchronized (this) {
            ids = List.copyOf(scenes.keySet());
        }
        for (String id : ids) {
            hooks.stopSceneObjects(id);
            synchronized (this) {
                ObjectNode sc = scenes.get(id);
                if (sc != null) sc.put("state", "STOPPED");
            }
        }
    }

    private void persistSceneLocked(ObjectNode sc) {
        String id = sc.path("sceneId").asText();
        store.writeAtomic(scenesDir.resolve(id).resolve("scene.json"), sc);
    }
}
