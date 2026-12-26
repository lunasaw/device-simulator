package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.engine.PlanEngine;
import io.github.lunasaw.devicesimulator.v2.engine.RevisionGuard;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.InstanceRuntime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Instance-wide local backup/restore excluding credentials, live sessions, and staged files. */
public final class BackupManager {
    private static final Set<String> BACKUP_ENTRIES = Set.of("manifest.json", "settings.json", "templates", "scenes", "reports");

    private final V2FileStore store;
    private final Path backupsDir;
    private final InstanceRuntime runtime;
    private final PlanEngine plans;
    private final Runnable onAfterRestore;
    private volatile Runnable preRestoreStopper = () -> {};
    private volatile Supplier<List<ObjectNode>> objectInventorySupplier = List::of;
    private volatile Supplier<List<String>> activeSessionsSupplier = List::of;
    private final AtomicLong seq = new AtomicLong();

    public BackupManager(V2FileStore store, InstanceRuntime runtime, PlanEngine plans, Runnable onAfterRestore) {
        this.store = store;
        this.backupsDir = store.resolve("backups");
        this.runtime = runtime;
        this.plans = plans;
        this.onAfterRestore = onAfterRestore == null ? () -> {} : onAfterRestore;
        try {
            Files.createDirectories(backupsDir);
        } catch (IOException e) {
            throw V2Exception.persistFailed("初始化备份目录失败");
        }
        initSeq();
    }

    public void setHooks(Runnable preRestoreStopper, Supplier<List<ObjectNode>> inventory, Supplier<List<String>> activeSessions) {
        if (preRestoreStopper != null) this.preRestoreStopper = preRestoreStopper;
        if (inventory != null) this.objectInventorySupplier = inventory;
        if (activeSessions != null) this.activeSessionsSupplier = activeSessions;
    }

    private void initSeq() {
        long max = 0;
        for (ObjectNode bk : listBackups()) {
            String id = bk.path("backupId").asText();
            if (id.startsWith("BK")) {
                try { max = Math.max(max, Long.parseLong(id.substring(2))); } catch (NumberFormatException ignored) {}
            }
        }
        seq.set(max);
    }

    public List<ObjectNode> listBackups() {
        List<ObjectNode> out = new ArrayList<>();
        if (!Files.isDirectory(backupsDir)) return out;
        try (var dirs = Files.list(backupsDir)) {
            dirs.filter(Files::isDirectory).forEach(d -> {
                ObjectNode meta = store.readObject(d.resolve("meta.json"));
                if (meta != null) out.add(meta);
            });
        } catch (IOException e) {
            throw V2Exception.persistFailed("读取备份列表失败");
        }
        out.sort(Comparator.comparing((ObjectNode n) -> n.path("createdAt").asText())
                .thenComparing(n -> n.path("backupId").asText()));
        return out;
    }

    public ObjectNode getBackup(String backupId) {
        Path metaFile = backupsDir.resolve(backupId).resolve("meta.json");
        ObjectNode meta = store.readObject(metaFile);
        if (meta == null) throw V2Exception.notFound("未找到备份: " + backupId);
        return meta;
    }

    public ObjectNode createBackup(OperationEngine ops, String requestId, String fingerprint, String name) {
        ObjectNode target = StrictJson.obj().put("kind", "BACKUP").put("id", "instance");
        return ops.submit(requestId, fingerprint, "backup", List.of(target), () -> {
            if (name == null || name.isBlank()) throw V2Exception.invalidInput("备份名称不能为空白", "/name");
        }, handle -> {
            runtime.restoreFence().readLock().lock();
            try {
                String backupId = "BK" + seq.incrementAndGet();
                Path bkDir = backupsDir.resolve(backupId);
                Files.createDirectories(bkDir);
                byte[] zipBytes = packPersistentState();
                String sha = StrictJson.sha256Hex(zipBytes);
                store.writeBytesAtomic(bkDir.resolve("archive.zip"), zipBytes);
                ObjectNode meta = StrictJson.obj()
                        .put("backupId", backupId)
                        .put("name", name)
                        .put("createdAt", StrictJson.nowUtc())
                        .put("formatVersion", "2")
                        .put("sha256", sha)
                        .put("revision", runtime.instanceRevision())
                        .put("sizeBytes", zipBytes.length);
                ArrayNode objs = meta.putArray("objects");
                for (ObjectNode o : objectInventorySupplier.get()) objs.add(o.deepCopy());
                store.writeAtomic(bkDir.resolve("meta.json"), meta);

                ObjectNode bkTarget = StrictJson.obj().put("kind", "BACKUP").put("id", backupId);
                ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "SAVED");
                res.set("target", bkTarget.deepCopy());
                return OperationEngine.Outcome.succeeded("SAVED", List.of(res));
            } catch (IOException e) {
                throw V2Exception.persistFailed("创建备份失败: " + e.getMessage());
            } finally {
                runtime.restoreFence().readLock().unlock();
            }
        });
    }

    public ObjectNode previewRestore(String backupId, ObjectNode body, String bodyFingerprint) {
        ObjectNode meta = getBackup(backupId);
        List<String> sessions = activeSessionsSupplier.get();
        List<ObjectNode> currentObjs = objectInventorySupplier.get();
        String impact = buildRestoreImpactSignature(backupId, runtime.instanceRevision(), sessions, currentObjs);

        ObjectNode target = StrictJson.obj().put("kind", "BACKUP").put("id", backupId);
        ObjectNode rev = StrictJson.obj().put("revision", runtime.instanceRevision());
        rev.set("target", StrictJson.obj().put("kind", "SETTINGS").put("id", "instance"));

        List<String> warnings = new ArrayList<>();
        warnings.add("覆盖恢复将停止全部活动场景与任务，且不复活旧会话");
        if (currentObjs.size() > meta.path("objects").size()) {
            warnings.add("当前实例存在备份中不包含的对象，恢复后将被覆盖移除");
        }
        return plans.create("restore", bodyFingerprint, impact, true, true, true,
                List.of(target), sessions, StrictJson.arr(), List.of(), warnings,
                List.of(), List.of(rev), "IMMEDIATE", true, null);
    }

    public ObjectNode executeRestore(OperationEngine ops, String requestId, String fingerprint,
                                     String backupId, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "BACKUP").put("id", backupId);
        return ops.submit(requestId, fingerprint, "restore", List.of(target), () -> {
            getBackup(backupId);
            String impact = buildRestoreImpactSignature(backupId, runtime.instanceRevision(),
                    activeSessionsSupplier.get(), objectInventorySupplier.get());
            plans.verify(planId, "restore", fingerprint, impact, confirmed);
            if (!"RESTORE".equals(body.path("confirm").asText())) {
                throw V2Exception.planRequired("覆盖恢复正文 confirm 必须为 RESTORE");
            }
        }, handle -> performRestoreAtomic(backupId, target));
    }

    private OperationEngine.Outcome performRestoreAtomic(String backupId, ObjectNode target) {
        runtime.restoreFence().writeLock().lock();
        Path rollbackDir = store.root().resolve(".restore-rollback-" + UUID.randomUUID());
        try {
            ObjectNode meta = getBackup(backupId);
            Path archive = backupsDir.resolve(backupId).resolve("archive.zip");
            byte[] zipBytes = Files.readAllBytes(archive);
            if (!StrictJson.sha256Hex(zipBytes).equals(meta.path("sha256").asText())) {
                throw V2Exception.of(200, "RESTORE_FAILED", "备份文件摘要校验失败", "RESTORE", false, "检查备份完整性");
            }
            if (!"2".equals(meta.path("formatVersion").asText())) {
                throw V2Exception.of(200, "RESTORE_FAILED", "不支持的备份格式版本", "RESTORE", false, "使用 formatVersion=2 备份");
            }
            preRestoreStopper.run();
            Files.createDirectories(rollbackDir);
            for (String entry : BACKUP_ENTRIES) {
                Path src = entryPath(entry);
                if (Files.exists(src)) {
                    moveOrCopyReplace(src, rollbackDir.resolve(entry));
                }
            }
            try {
                unpackPersistentState(zipBytes);
                runtime.reloadManifest();
                runtime.bumpInstanceRevision();
                onAfterRestore.run();
                store.deleteRecursive(rollbackDir);
            } catch (Exception unpackErr) {
                // Roll back to pre-restore state
                for (String entry : BACKUP_ENTRIES) {
                    Path dst = entryPath(entry);
                    store.deleteRecursive(dst);
                    Path saved = rollbackDir.resolve(entry);
                    if (Files.exists(saved)) {
                        moveOrCopyReplace(saved, dst);
                    }
                }
                store.deleteRecursive(rollbackDir);
                runtime.reloadManifest();
                onAfterRestore.run();
                ObjectNode issue = V2Exception.of(200, "RESTORE_FAILED",
                        "恢复失败并已回退原目录: " + unpackErr.getMessage(),
                        "RESTORE", true, "检查备份文件或磁盘空间后重试").toIssueNode();
                ObjectNode res = StrictJson.obj().put("state", "FAILED").put("effect", "ROLLED_BACK");
                res.set("target", target.deepCopy());
                res.set("issue", issue.deepCopy());
                return OperationEngine.Outcome.of("FAILED", "ROLLED_BACK", List.of(res), List.of(), issue, null, Map.of());
            }
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        } catch (IOException e) {
            throw V2Exception.of(200, "RESTORE_FAILED", "恢复 I/O 错误: " + e.getMessage(), "RESTORE", true, "重试恢复");
        } finally {
            runtime.restoreFence().writeLock().unlock();
        }
    }

    public ObjectNode previewDelete(String backupId, Long ifMatch, ObjectNode body, String bodyFingerprint) {
        ObjectNode meta = getBackup(backupId);
        long rev = meta.path("revision").asLong();
        RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
        ObjectNode target = StrictJson.obj().put("kind", "BACKUP").put("id", backupId);
        ObjectNode revNode = StrictJson.obj().put("revision", rev);
        revNode.set("target", target.deepCopy());
        return plans.create("deleteBackup", bodyFingerprint, "delbk:" + backupId + ":" + rev,
                true, false, true, List.of(target), List.of(), StrictJson.arr(), List.of(), List.of(),
                List.of(), List.of(revNode), "IMMEDIATE", false, null);
    }

    public ObjectNode executeDelete(OperationEngine ops, String requestId, String fingerprint,
                                    String backupId, Long ifMatch, String planId, boolean confirmed, ObjectNode body) {
        ObjectNode target = StrictJson.obj().put("kind", "BACKUP").put("id", backupId);
        return ops.submit(requestId, fingerprint, "deleteBackup", List.of(target), () -> {
            ObjectNode meta = getBackup(backupId);
            long rev = meta.path("revision").asLong();
            RevisionGuard.requireMatch(ifMatch, rev, StrictJson::arr);
            plans.verify(planId, "deleteBackup", fingerprint, "delbk:" + backupId + ":" + rev, confirmed);
            if (!"DELETE".equals(body.path("confirm").asText())) throw V2Exception.planRequired("删除备份必须 confirm=DELETE");
        }, handle -> {
            store.deleteRecursive(backupsDir.resolve(backupId));
            ObjectNode res = StrictJson.obj().put("state", "SUCCEEDED").put("effect", "APPLIED");
            res.set("target", target.deepCopy());
            return OperationEngine.Outcome.succeeded("APPLIED", List.of(res));
        });
    }

    private Path entryPath(String entry) {
        return "scenes".equals(entry) ? store.scenesDir() : store.root().resolve(entry);
    }

    private void moveOrCopyReplace(Path src, Path dst) throws IOException {
        Files.createDirectories(dst.getParent());
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        } catch (FileSystemException ex) {
            if (Files.isDirectory(src)) {
                store.copyDirectoryRecursive(src, dst);
                store.deleteRecursive(src);
            } else {
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(src);
            }
        }
    }

    private byte[] packPersistentState() throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String top : BACKUP_ENTRIES) {
                Path p = entryPath(top);
                if (!Files.exists(p)) continue;
                if (Files.isRegularFile(p)) {
                    zos.putNextEntry(new ZipEntry(top));
                    zos.write(Files.readAllBytes(p));
                    zos.closeEntry();
                } else if (Files.isDirectory(p)) {
                    try (var walk = Files.walk(p)) {
                        for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                            String rel = top + "/" + p.relativize(file).toString().replace('\\', '/');
                            zos.putNextEntry(new ZipEntry(rel));
                            zos.write(Files.readAllBytes(file));
                            zos.closeEntry();
                        }
                    }
                }
            }
        }
        return baos.toByteArray();
    }

    private void unpackPersistentState(byte[] zipBytes) throws IOException {
        Path scenesRoot = store.scenesDir().toAbsolutePath().normalize();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                Path target;
                if (name.startsWith("scenes/")) {
                    String rel = name.substring("scenes/".length());
                    target = scenesRoot.resolve(rel).normalize();
                    if (!target.startsWith(scenesRoot)) throw new IOException("Illegal zip entry: " + entry.getName());
                } else {
                    target = store.root().resolve(name).normalize();
                    if (!target.startsWith(store.root())) throw new IOException("Illegal zip entry: " + entry.getName());
                }
                Files.createDirectories(target.getParent());
                Files.write(target, zis.readAllBytes());
            }
        }
    }

    private static String buildRestoreImpactSignature(String backupId, long instanceRev,
                                                      List<String> sessions, List<ObjectNode> objs) {
        return StrictJson.sha256Hex(backupId + "|" + instanceRev + "|" + String.join(",", sessions) + "|" + objs.size());
    }
}
