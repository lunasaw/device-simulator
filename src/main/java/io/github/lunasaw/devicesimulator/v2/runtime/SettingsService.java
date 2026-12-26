package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** Instance-level DS2Settings with saved/active split, optimistic locking, and atomic rollback on apply failure. */
public final class SettingsService {
    private final V2FileStore store;
    private final Path file;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final Consumer<ObjectNode> runtimeApplier;
    private volatile Consumer<ObjectNode> dynamicRuntimeApplier;
    private volatile java.util.function.Function<ObjectNode, List<ObjectNode>> settingsValidator;
    private ObjectNode active;
    private ObjectNode saved;
    private long revision;
    private long activeRevision;
    private String applyState;

    public SettingsService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans,
                           Consumer<ObjectNode> runtimeApplier) {
        this.store = store;
        this.file = store.resolve("settings.json");
        this.runtime = runtime;
        this.plans = plans;
        this.runtimeApplier = runtimeApplier == null ? cfg -> {} : runtimeApplier;
        reloadFromDisk();
    }

    public synchronized void reloadFromDisk() {
        ObjectNode persisted = store.readObject(file);
        if (persisted == null) {
            ObjectNode defaults = defaultSettings();
            Properties props = runtime.deploymentProps();
            String defaultScenesDir = props.getProperty("v2.defaultScenesDir", "").strip();
            if (!defaultScenesDir.isEmpty()) {
                defaults.put("scenesDir", defaultScenesDir);
            }
            String defaultFixturePwd = props.getProperty("v2.defaultNativeFixturePasswordFile", "").strip();
            if (!defaultFixturePwd.isEmpty()) {
                defaults.put("nativeFixturePasswordFile", defaultFixturePwd);
            }
            this.active = defaults.deepCopy();
            this.saved = defaults.deepCopy();
            this.revision = 1L;
            this.activeRevision = 1L;
            this.applyState = "ACTIVE";
            persistLocked();
        } else {
            this.active = (ObjectNode) persisted.path("active").deepCopy();
            this.saved = (ObjectNode) persisted.path("saved").deepCopy();
            this.revision = persisted.path("revision").asLong(1L);
            this.activeRevision = persisted.path("activeRevision").asLong(1L);
            String loadedApply = persisted.path("applyState").asText("ACTIVE");
            this.applyState = "APPLIED".equals(loadedApply) ? "ACTIVE" : loadedApply;
        }
    }

    public static ObjectNode defaultSettings() {
        ObjectNode cfg = StrictJson.obj();
        cfg.set("network", StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", "0.0.0.0"));
        cfg.put("portFirst", 5000);
        cfg.put("portLast", 19000);
        cfg.put("gbVersion", "2016");
        cfg.putArray("profiles").add("S");
        ObjectNode media = StrictJson.obj().put("mode", "ON_DEMAND").put("audio", "BUILTIN");
        media.set("main", StrictJson.obj().put("codec", "H264").put("width", 1280).put("height", 720).put("fps", 25).put("bitrateKbps", 1500));
        media.set("sub", StrictJson.obj().put("codec", "H264").put("width", 640).put("height", 360).put("fps", 25).put("bitrateKbps", 512));
        cfg.set("media", media);
        cfg.put("maxDevices", 50);
        cfg.put("maxSessions", 20);
        cfg.put("maxConcurrent", 10);
        cfg.put("reportDays", 30);
        cfg.put("storageBytes", 100_000_000L);
        cfg.put("historySeconds", 3600);
        cfg.put("logLevel", "INFO");
        cfg.put("logDays", 7);
        cfg.putArray("autoStartSceneIds");
        cfg.put("observationMs", 3000);
        cfg.put("scenesDir", "");
        cfg.put("nativeFixturePasswordFile", "");
        return cfg;
    }

    public synchronized void setRuntimeApplier(Consumer<ObjectNode> applier) {
        this.dynamicRuntimeApplier = applier;
    }

    public synchronized void setSettingsValidator(java.util.function.Function<ObjectNode, List<ObjectNode>> validator) {
        this.settingsValidator = validator;
    }

    private void invokeRuntimeApplier(ObjectNode cfg) {
        runtimeApplier.accept(cfg.deepCopy());
        Consumer<ObjectNode> dyn = dynamicRuntimeApplier;
        if (dyn != null) dyn.accept(cfg.deepCopy());
    }

    public synchronized ObjectNode getState() {
        ObjectNode out = StrictJson.obj();
        out.set("active", active.deepCopy());
        out.set("saved", saved.deepCopy());
        out.put("revision", revision);
        out.put("activeRevision", activeRevision);
        out.put("applyState", applyState);
        return out;
    }

    public synchronized ObjectNode activeSettings() { return active.deepCopy(); }
    public synchronized long revision() { return revision; }

    public synchronized void syncSceneAutoStart(String sceneId, boolean autoStart) {
        ArrayNode nextIds = StrictJson.arr();
        boolean exists = false;
        for (JsonNode n : active.path("autoStartSceneIds")) {
            String id = n.asText();
            if (id.equals(sceneId)) {
                exists = true;
                if (autoStart) nextIds.add(id);
            } else {
                nextIds.add(id);
            }
        }
        if (autoStart && !exists) nextIds.add(sceneId);
        active.set("autoStartSceneIds", nextIds.deepCopy());
        saved.set("autoStartSceneIds", nextIds);
        revision++;
        activeRevision = revision;
        applyState = "ACTIVE";
        persistLocked();
        runtime.bumpInstanceRevision();
    }

    public synchronized ObjectNode previewConfigure(Long ifMatch, ObjectNode body, String bodyFingerprint) {
        RevisionGuard.requireMatch(ifMatch, revision, () -> configureConflictDiff(body));
        ObjectNode candidate = (ObjectNode) body.path("config");
        List<ObjectNode> issues = validateSettings(candidate);
        ArrayNode changes = RevisionGuard.diff(saved, candidate);
        boolean executable = issues.isEmpty();
        ObjectNode target = StrictJson.obj().put("kind", "SETTINGS").put("id", "instance");
        ObjectNode rev = StrictJson.obj().put("revision", revision);
        rev.set("target", target.deepCopy());
        String applies = "NOW".equals(body.path("apply").asText()) ? "IMMEDIATE" : "DEFERRED";
        return plans.create("configureSettings", bodyFingerprint, "settings:" + revision,
                executable, false, false, List.of(target), List.of(), changes, issues, List.of(),
                List.of(), List.of(rev), applies, false, null);
    }

    public ObjectNode executeConfigure(OperationEngine ops, String requestId, String fingerprint,
                                       Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SETTINGS").put("id", "instance");
        return ops.submit(requestId, fingerprint, "configureSettings", List.of(target), () -> {
            synchronized (this) {
                RevisionGuard.requireMatch(ifMatch, revision, () -> configureConflictDiff(body));
                plans.verify(planId, "configureSettings", fingerprint, "settings:" + revision, false);
            }
        }, handle -> applyConfigureInternal(body, target));
    }

    private ArrayNode configureConflictDiff(ObjectNode body) {
        JsonNode candidate = body == null ? null : body.path("config");
        if (candidate != null && candidate.isObject()) {
            try {
                ArrayNode candidateDiff = RevisionGuard.diff(saved, candidate);
                if (!candidateDiff.isEmpty()) return candidateDiff;
            } catch (RuntimeException ignored) {
                // Keep STALE_REVISION (412) intact when a stale caller also carries malformed config.
            }
        }
        return RevisionGuard.diff(active, saved);
    }

    private synchronized OperationEngine.Outcome applyConfigureInternal(ObjectNode body, ObjectNode target) {
        ObjectNode candidate = (ObjectNode) body.path("config").deepCopy();
        String applyMode = body.path("apply").asText("LATER");
        ObjectNode previousActive = active.deepCopy();
        saved = candidate.deepCopy();
        revision++;
        if ("LATER".equals(applyMode)) {
            applyState = "PENDING";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "PENDING");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("PENDING", List.of(res));
        }
        try {
            invokeRuntimeApplier(candidate);
            active = candidate.deepCopy();
            activeRevision = revision;
            applyState = "ACTIVE";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        } catch (RuntimeException ex) {
            // Rollback with new revision so stale clients cannot overwrite rolled-back state
            active = previousActive.deepCopy();
            saved = previousActive.deepCopy();
            revision++;
            activeRevision = revision;
            applyState = "ROLLED_BACK";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED",
                    "应用设置失败，已回退至原有效配置: " + ex.getMessage(),
                    "APPLY", true, "检查占用端口与网络配置后以最新 revision 重试").toIssueNode();
            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
            res.set("target", target.deepCopy());
            res.set("issue", issue.deepCopy());
            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
        }
    }

    public synchronized ObjectNode previewApply(Long ifMatch, ObjectNode body, String bodyFingerprint) {
        long bodyRev = body.path("revision").asLong(-1);
        RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, bodyRev);
        RevisionGuard.requireMatch(ifMatch, revision, () -> RevisionGuard.diff(active, saved));
        ObjectNode target = StrictJson.obj().put("kind", "SETTINGS").put("id", "instance");
        ObjectNode rev = StrictJson.obj().put("revision", revision);
        rev.set("target", target.deepCopy());
        ArrayNode changes = RevisionGuard.diff(active, saved);
        return plans.create("applySettings", bodyFingerprint, "settings:" + revision + ":" + applyState,
                true, false, false, List.of(target), List.of(), changes, List.of(), List.of(),
                List.of(), List.of(rev), "IMMEDIATE", false, null);
    }

    public ObjectNode executeApply(OperationEngine ops, String requestId, String fingerprint,
                                   Long ifMatch, String planId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SETTINGS").put("id", "instance");
        return ops.submit(requestId, fingerprint, "applySettings", List.of(target), () -> {
            synchronized (this) {
                long bodyRev = body.path("revision").asLong(-1);
                RevisionGuard.requireHeaderBodyRevisionMatch(ifMatch, bodyRev);
                RevisionGuard.requireMatch(ifMatch, revision, () -> RevisionGuard.diff(active, saved));
                plans.verify(planId, "applySettings", fingerprint, "settings:" + revision + ":" + applyState, false);
            }
        }, handle -> applyPendingInternal(body.path("action").asText(), target));
    }

    private synchronized OperationEngine.Outcome applyPendingInternal(String action, ObjectNode target) {
        if ("DISCARD".equals(action)) {
            saved = active.deepCopy();
            revision++;
            activeRevision = revision;
            applyState = "ACTIVE";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        }
        ObjectNode previousActive = active.deepCopy();
        try {
            invokeRuntimeApplier(saved);
            active = saved.deepCopy();
            activeRevision = revision;
            applyState = "ACTIVE";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        } catch (RuntimeException ex) {
            active = previousActive.deepCopy();
            saved = previousActive.deepCopy();
            revision++;
            activeRevision = revision;
            applyState = "ROLLED_BACK";
            persistLocked();
            runtime.bumpInstanceRevision();
            ObjectNode issue = V2Exception.of(200, "APPLY_FAILED",
                    "应用待生效设置失败，已回退原配置并生成新版本: " + ex.getMessage(),
                    "APPLY", true, "检查占用端口与配置冲突后重试").toIssueNode();
            ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
            res.set("target", target.deepCopy());
            res.set("issue", issue.deepCopy());
            return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
        }
    }

    private List<ObjectNode> validateSettings(ObjectNode cfg) {
        List<ObjectNode> issues = new ArrayList<>();
        int p1 = cfg.path("portFirst").asInt();
        int p2 = cfg.path("portLast").asInt();
        if (p1 >= p2) {
            issues.add(V2Exception.invalidInput("portFirst 必须小于 portLast", "/config/portFirst").toIssueNode());
        }
        String scenesDirRaw = cfg.path("scenesDir").asText("").strip();
        if (!scenesDirRaw.isEmpty()) {
            try {
                Path p = V2FileStore.expandPath(scenesDirRaw);
                if (java.nio.file.Files.exists(p) && !java.nio.file.Files.isDirectory(p)) {
                    issues.add(V2Exception.invalidInput("场景目录路径不是目录: " + p, "/config/scenesDir").toIssueNode());
                }
            } catch (V2Exception ex) {
                issues.add(V2Exception.invalidInput(ex.getMessage(), "/config/scenesDir").toIssueNode());
            }
        }
        String fixturePwdRaw = cfg.path("nativeFixturePasswordFile").asText("").strip();
        if (!fixturePwdRaw.isEmpty()) {
            try {
                Path p = V2FileStore.expandPath(fixturePwdRaw);
                if (java.nio.file.Files.exists(p) && java.nio.file.Files.isDirectory(p)) {
                    issues.add(V2Exception.invalidInput("口令文件路径不能是目录: " + p, "/config/nativeFixturePasswordFile").toIssueNode());
                }
            } catch (V2Exception ex) {
                issues.add(V2Exception.invalidInput(ex.getMessage(), "/config/nativeFixturePasswordFile").toIssueNode());
            }
        }
        var validator = settingsValidator;
        if (validator != null) {
            issues.addAll(validator.apply(cfg));
        }
        return issues;
    }

    private void persistLocked() {
        ObjectNode doc = StrictJson.obj();
        doc.set("active", active);
        doc.set("saved", saved);
        doc.put("revision", revision);
        doc.put("activeRevision", activeRevision);
        doc.put("applyState", applyState);
        store.writeAtomic(file, doc);
    }
}
