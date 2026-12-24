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
import io.github.lunasaw.devicesimulator.v2.store.V2FileStore;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** Scene-scoped device groups enforcing same-scene device membership and non-destructive deletion. */
public final class GroupService {
    private final V2FileStore store;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final SceneService scenes;
    private final Map<String, Map<String, ObjectNode>> byScene = new LinkedHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private volatile BiPredicate<String, String> deviceExistsInScene = (sceneId, deviceId) -> false;
    private volatile Function<String, List<ObjectNode>> referencingRecipesSupplier = groupId -> List.of();

    public GroupService(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, SceneService scenes) {
        this.store = store;
        this.runtime = runtime;
        this.plans = plans;
        this.scenes = scenes;
        reloadFromDisk();
    }

    public void setHooks(BiPredicate<String, String> deviceExistsInScene,
                         Function<String, List<ObjectNode>> referencingRecipesSupplier) {
        if (deviceExistsInScene != null) this.deviceExistsInScene = deviceExistsInScene;
        if (referencingRecipesSupplier != null) this.referencingRecipesSupplier = referencingRecipesSupplier;
    }

    public synchronized void reloadFromDisk() {
        byScene.clear();
        long max = 0;
        for (ObjectNode sc : scenes.listScenes(null, null, null)) {
            String sid = sc.path("sceneId").asText();
            Path f = groupsFile(sid);
            ObjectNode doc = store.readObject(f);
            Map<String, ObjectNode> map = new LinkedHashMap<>();
            if (doc != null) {
                for (JsonNode g : doc.path("groups")) {
                    String gid = g.path("groupId").asText();
                    map.put(gid, (ObjectNode) g.deepCopy());
                    if (gid.startsWith("G")) {
                        try { max = Math.max(max, Long.parseLong(gid.substring(1))); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            byScene.put(sid, map);
        }
        seq.set(max);
    }

    public synchronized List<ObjectNode> list(String sceneId) {
        scenes.requireExists(sceneId);
        return byScene.getOrDefault(sceneId, Map.of()).values().stream()
                .sorted(Comparator.comparing(n -> n.path("groupId").asText()))
                .map(ObjectNode::deepCopy).toList();
    }

    public synchronized ObjectNode getGroup(String sceneId, String groupId) {
        scenes.requireExists(sceneId);
        ObjectNode g = byScene.getOrDefault(sceneId, Map.of()).get(groupId);
        if (g == null) throw V2Exception.notFound("未找到设备分组: " + groupId);
        return g.deepCopy();
    }

    public synchronized void addDeviceToGroup(String sceneId, String groupId, String deviceId) {
        Map<String, ObjectNode> map = byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>());
        ObjectNode g = map.get(groupId);
        if (g == null) return;
        ArrayNode ids = (ArrayNode) g.path("deviceIds");
        for (JsonNode n : ids) if (deviceId.equals(n.asText())) return;
        ids.add(deviceId);
        g.put("revision", g.path("revision").asLong() + 1);
        persistSceneGroupsLocked(sceneId);
    }

    public synchronized void removeDeviceFromAllGroups(String sceneId, String deviceId) {
        Map<String, ObjectNode> map = byScene.get(sceneId);
        if (map == null) return;
        boolean changed = false;
        for (ObjectNode g : map.values()) {
            ArrayNode ids = (ArrayNode) g.path("deviceIds");
            for (int i = ids.size() - 1; i >= 0; i--) {
                if (deviceId.equals(ids.get(i).asText())) {
                    ids.remove(i);
                    changed = true;
                }
            }
        }
        if (changed) persistSceneGroupsLocked(sceneId);
    }

    public synchronized Map<String, String> copyGroups(String srcSceneId, String dstSceneId, Map<String, String> deviceIdMap) {
        Map<String, String> groupIdMap = new LinkedHashMap<>();
        Map<String, ObjectNode> dstMap = byScene.computeIfAbsent(dstSceneId, k -> new LinkedHashMap<>());
        for (ObjectNode src : byScene.getOrDefault(srcSceneId, Map.of()).values()) {
            String srcGid = src.path("groupId").asText();
            String newGid = "G" + seq.incrementAndGet();
            groupIdMap.put(srcGid, newGid);
            ObjectNode copy = StrictJson.obj()
                    .put("groupId", newGid)
                    .put("sceneId", dstSceneId)
                    .put("revision", 1)
                    .put("name", src.path("name").asText());
            ArrayNode ids = copy.putArray("deviceIds");
            for (JsonNode d : src.path("deviceIds")) {
                String mapped = deviceIdMap.get(d.asText());
                if (mapped != null) ids.add(mapped);
            }
            dstMap.put(newGid, copy);
        }
        persistSceneGroupsLocked(dstSceneId);
        return groupIdMap;
    }

    public synchronized void deleteSceneGroups(String sceneId) {
        byScene.remove(sceneId);
    }

    public ObjectNode createGroup(OperationEngine ops, String requestId, String fingerprint,
                                  String sceneId, String name, List<String> deviceIds) {
        ObjectNode target = StrictJson.obj().put("kind", "GROUP").put("id", "new").put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "createGroup", List.of(target), () -> {
            scenes.requireExists(sceneId);
            if (name == null || name.isBlank()) throw V2Exception.invalidInput("分组名称不能为空白", "/name");
            validateMembers(sceneId, deviceIds);
        }, handle -> {
            synchronized (this) {
                String gid = "G" + seq.incrementAndGet();
                ObjectNode g = StrictJson.obj()
                        .put("groupId", gid)
                        .put("sceneId", sceneId)
                        .put("revision", 1)
                        .put("name", name);
                ArrayNode arr = g.putArray("deviceIds");
                new LinkedHashSet<>(deviceIds).forEach(arr::add);
                byScene.computeIfAbsent(sceneId, k -> new LinkedHashMap<>()).put(gid, g);
                persistSceneGroupsLocked(sceneId);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", StrictJson.obj().put("kind", "GROUP").put("id", gid).put("sceneId", sceneId));
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            }
        });
    }

    public ObjectNode editGroup(OperationEngine ops, String requestId, String fingerprint,
                                String sceneId, String groupId, Long ifMatch, String name, List<String> deviceIds) {
        ObjectNode target = StrictJson.obj().put("kind", "GROUP").put("id", groupId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "editGroup", List.of(target), () -> {
            ObjectNode cur = getGroup(sceneId, groupId);
            RevisionGuard.requireMatch(ifMatch, cur.path("revision").asLong(), StrictJson::arr);
            if (name != null && name.isBlank()) throw V2Exception.invalidInput("分组名称不能为空白", "/name");
            if (deviceIds != null) validateMembers(sceneId, deviceIds);
        }, handle -> {
            synchronized (this) {
                ObjectNode cur = byScene.get(sceneId).get(groupId);
                if (name != null) cur.put("name", name);
                if (deviceIds != null) {
                    ArrayNode arr = cur.putArray("deviceIds");
                    new LinkedHashSet<>(deviceIds).forEach(arr::add);
                }
                cur.put("revision", cur.path("revision").asLong() + 1);
                persistSceneGroupsLocked(sceneId);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            }
        });
    }

    public synchronized ObjectNode previewDelete(String sceneId, String groupId, Long ifMatch, ObjectNode body, String bodyFp) {
        ObjectNode cur = getGroup(sceneId, groupId);
        long rev = cur.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        List<ObjectNode> affected = referencingRecipesSupplier.apply(groupId);
        ObjectNode target = StrictJson.obj().put("kind", "GROUP").put("id", groupId).put("sceneId", sceneId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        ObjectNode plan = plans.create("deleteGroup", bodyFp, "delgrp:" + sceneId + ":" + groupId + ":" + rev,
                true, false, true, List.of(target), List.of(), StrictJson.arr(), List.of(),
                List.of("删除分组仅移除成员关系，不会删除或停止设备"), List.of(), List.of(revNode), "IMMEDIATE", false, null);
        if (!affected.isEmpty()) {
            ArrayNode aff = plan.putArray("affected");
            affected.forEach(a -> aff.add(a.deepCopy()));
        }
        return plan;
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String sceneId, String groupId, Long ifMatch, String planId,
                                    boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "GROUP").put("id", groupId).put("sceneId", sceneId);
        return ops.submit(requestId, fingerprint, "deleteGroup", List.of(target), () -> {
            ObjectNode cur = getGroup(sceneId, groupId);
            long rev = cur.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "deleteGroup", fingerprint, "delgrp:" + sceneId + ":" + groupId + ":" + rev, confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除分组必须 confirm=DELETE");
        }, handle -> {
            synchronized (this) {
                Map<String, ObjectNode> map = byScene.get(sceneId);
                if (map != null) map.remove(groupId);
                persistSceneGroupsLocked(sceneId);
                runtime.bumpInstanceRevision();
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
                res.set("target", target.deepCopy());
                return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
            }
        });
    }

    private void validateMembers(String sceneId, List<String> deviceIds) {
        if (deviceIds == null) return;
        for (String did : deviceIds) {
            if (!deviceExistsInScene.test(sceneId, did)) {
                throw V2Exception.unprocessable("MISSING_REFERENCE", "设备不属于当前场景或不存在: " + did, "核对目标场景与设备 ID");
            }
        }
    }

    private Path groupsFile(String sceneId) {
        return store.resolve("scenes", sceneId, "groups.json");
    }

    private void persistSceneGroupsLocked(String sceneId) {
        ObjectNode doc = StrictJson.obj().put("sceneId", sceneId);
        ArrayNode arr = doc.putArray("groups");
        byScene.getOrDefault(sceneId, Map.of()).values().forEach(g -> arr.add(g.deepCopy()));
        store.writeAtomic(groupsFile(sceneId), doc);
    }
}
