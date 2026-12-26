package io.github.lunasaw.devicesimulator.v2.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.SceneService;
import io.github.lunasaw.devicesimulator.v2.domain.TemplateService;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.IdentityAllocator;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Manages saved GENERATION and PRESSURE recipes per scene with template snapshots and allocation versions. */
public final class RecipeService {
    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SceneService scenes;
    private final TemplateService templates;
    private final IdentityAllocator ids;
    private final Map<String, Map<String, ObjectNode>> byScene = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong(0);

    public RecipeService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans,
                         SceneService scenes, TemplateService templates, IdentityAllocator ids) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.scenes = scenes;
        this.templates = templates;
        this.ids = ids;
        reloadFromDisk();
    }

    public synchronized void reloadFromDisk() {
        byScene.clear();
        long max = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path dir = store.resolve("scenes", sid, "recipes");
            Map<String, ObjectNode> map = new LinkedHashMap<>();
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    for (Path f : stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList()) {
                        ObjectNode doc = store.readObject(f);
                        if (doc == null) continue;
                        String id = doc.path("recipeId").asText();
                        map.put(id, doc);
                        if (id.startsWith("RCP")) {
                            try { max = Math.max(max, Long.parseLong(id.substring(3))); } catch (NumberFormatException ignored) {}
                        }
                    }
                } catch (IOException e) {
                    throw V2Exception.persistFailed("加载配方失败: " + sid);
                }
            }
            byScene.put(sid, map);
        }
        seq.set(max);
    }

    public synchronized List<ObjectNode> listRecipes(String sceneId) {
        scenes.requireExists(sceneId);
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode r : byScene.getOrDefault(sceneId, Map.of()).values()) out.add(r.deepCopy());
        out.sort(Comparator.comparing(n -> n.path("recipeId").asText()));
        return out;
    }

    public synchronized ObjectNode getRecipe(String sceneId, String recipeId) {
        scenes.requireExists(sceneId);
        ObjectNode r = byScene.getOrDefault(sceneId, Map.of()).get(recipeId);
        if (r == null) throw V2Exception.notFound("未找到配方: " + recipeId);
        return r.deepCopy();
    }

    /** Persists a recipe directly inside another control-plane operation (e.g. scene template provisioning). */
    public synchronized String saveRecipeDirectly(String sceneId, String name, ObjectNode recipe) {
        scenes.requireExists(sceneId);
        validateRecipeSpec(recipe);
        String rid = "RCP" + seq.incrementAndGet();
        ObjectNode doc = buildRecipeDoc(rid, sceneId, 1L, name, recipe);
        byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(rid, doc);
        persist(sceneId, rid, doc);
        return rid;
    }

    public ObjectNode saveRecipe(OperationEngine ops, String requestId, String fingerprint,
                                 String sceneId, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "SCENE").put("id", sceneId);
        return ops.submit(requestId, fingerprint, "saveRecipe", List.of(target), () -> {
            scenes.requireExists(sceneId);
            validateRecipeSpec(body.path("recipe"));
        }, handle -> {
            synchronized (this) {
                String rid = "RCP" + seq.incrementAndGet();
                ObjectNode doc = buildRecipeDoc(rid, sceneId, 1L, body.path("name").asText(), (ObjectNode) body.path("recipe"));
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(rid, doc);
                persist(sceneId, rid, doc);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "RULE").put("id", rid).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", sceneId));
            }
        });
    }

    public ObjectNode editRecipe(OperationEngine ops, String requestId, String fingerprint,
                                 String sceneId, String recipeId, Long ifMatch, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "RULE").put("id", recipeId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "editRecipe", List.of(target), () -> {
            ObjectNode cur = getRecipe(sceneId, recipeId);
            RevisionGuard.requireMatch(ifMatch, cur.path("revision").asLong(), () -> RevisionGuard.diff(cur.path("recipe"), body.path("recipe")));
            validateRecipeSpec(body.path("recipe"));
        }, handle -> {
            synchronized (this) {
                ObjectNode cur = getRecipe(sceneId, recipeId);
                long nextRev = cur.path("revision").asLong() + 1;
                ObjectNode doc = buildRecipeDoc(recipeId, sceneId, nextRev, body.path("name").asText(), (ObjectNode) body.path("recipe"));
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(recipeId, doc);
                persist(sceneId, recipeId, doc);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res), Map.of("sceneId", sceneId));
            }
        });
    }

    public synchronized ObjectNode previewDelete(String sceneId, String recipeId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode cur = getRecipe(sceneId, recipeId);
        RevisionGuard.requireMatch(ifMatch, cur.path("revision").asLong(), StrictJson::arr);
        ObjectNode target = StrictJson.obj().put("kind", "RULE").put("id", recipeId).put("sceneId", sceneId);
        return plans.create("deleteRecipe", bodyFp, "delRec:" + sceneId + ":" + recipeId + ":" + cur.path("revision").asLong(),
                true, false, true, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(), "IMMEDIATE", false, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String recipeId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "RULE").put("id", recipeId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "deleteRecipe", List.of(target), () -> {
            ObjectNode cur = getRecipe(sceneId, recipeId);
            RevisionGuard.requireMatch(ifMatch, cur.path("revision").asLong(), StrictJson::arr);
            plans.verify(planId, "deleteRecipe", fingerprint, "delRec:" + sceneId + ":" + recipeId + ":" + cur.path("revision").asLong(), confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除配方必须 confirm=DELETE");
        }, handle -> {
            synchronized (this) {
                byScene.getOrDefault(sceneId, Map.of()).remove(recipeId);
                store.deleteIfExists(store.resolve("scenes", sceneId, "recipes", recipeId + ".json"));
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res), Map.of("sceneId", sceneId));
            }
        });
    }

    public synchronized void deleteSceneRecipes(String sceneId) {
        byScene.remove(sceneId);
        store.deleteRecursive(store.resolve("scenes", sceneId, "recipes"));
    }

    public synchronized void copySceneRecipes(String srcSceneId, String dstSceneId) {
        Map<String, ObjectNode> src = byScene.getOrDefault(srcSceneId, Map.of());
        Map<String, ObjectNode> dst = byScene.computeIfAbsent(dstSceneId, k -> new LinkedHashMap<>());
        for (var e : src.entrySet()) {
            ObjectNode copy = e.getValue().deepCopy();
            copy.put("sceneId", dstSceneId);
            dst.put(e.getKey(), copy);
            persist(dstSceneId, e.getKey(), copy);
        }
    }

    private void validateRecipeSpec(JsonNode recipe) {
        String type = recipe.path("type").asText();
        JsonNode gen = "GENERATION".equals(type) ? recipe.path("generation") : recipe.path("pressure").path("devices").path("generation");
        if (gen != null && !gen.isMissingNode() && gen.isObject()) {
            int total = 0;
            for (JsonNode p : gen.path("populations")) {
                templates.getTemplate(p.path("templateId").asText());
                total += p.path("count").asInt();
            }
            for (JsonNode link : gen.path("links")) {
                int nvrOrd = link.path("nvrOrdinal").asInt();
                int ipcOrd = link.path("ipcOrdinal").asInt();
                if (nvrOrd < 1 || nvrOrd > total || ipcOrd < 1 || ipcOrd > total || nvrOrd == ipcOrd) {
                    throw V2Exception.invalidInput("generation.links 序号越界或自引用", "/recipe");
                }
            }
        }
    }

    private ObjectNode buildRecipeDoc(String recipeId, String sceneId, long rev, String name, ObjectNode recipe) {
        ObjectNode doc = StrictJson.obj()
                .put("recipeId", recipeId)
                .put("sceneId", sceneId)
                .put("name", name)
                .put("revision", rev);
        doc.set("recipe", recipe.deepCopy());
        ArrayNode snaps = doc.putArray("snapshots");
        JsonNode gen = "GENERATION".equals(recipe.path("type").asText())
                ? recipe.path("generation")
                : recipe.path("pressure").path("devices").path("generation");
        if (gen != null && gen.isObject()) {
            Map<String, ObjectNode> seen = new LinkedHashMap<>();
            for (JsonNode p : gen.path("populations")) {
                String tid = p.path("templateId").asText();
                if (!seen.containsKey(tid)) {
                    ObjectNode tpl = templates.getTemplate(tid);
                    ObjectNode snap = StrictJson.obj()
                            .put("templateId", tid)
                            .put("revision", tpl.path("revision").asLong(1));
                    snap.set("value", tpl.path("value").deepCopy());
                    seen.put(tid, snap);
                }
            }
            seen.values().forEach(snaps::add);
            String seed = gen.path("rule").path("seed").asText("default");
            doc.put("allocationVersion", "alloc-" + seed + "-r" + rev);
        }
        return doc;
    }

    private void persist(String sceneId, String recipeId, ObjectNode doc) {
        store.writeAtomic(store.resolve("scenes", sceneId, "recipes", recipeId + ".json"), doc);
    }
}
