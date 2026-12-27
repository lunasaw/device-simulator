package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Purpose-scoped staged input files (15 min TTL) and downloadable export files (16 MiB decoded limit). */
public final class StagedFileStore {
    public static final int MAX_DECODED_BYTES = 16 * 1024 * 1024;
    private static final Duration STAGING_TTL = Duration.ofMinutes(15);

    public record StagedEntry(String fileId, String purpose, String format, String sha256,
                              int sizeBytes, Instant expiresAt, Path path) {}
    public record ExportEntry(String fileId, String format, String sha256, int sizeBytes,
                              Instant expiresAt, Path path, byte[] transientBytes) {}

    private final V2FileStore store;
    private final Clock clock;
    private final Path stagingDir;
    private final Path exportsDir;
    private final Map<String, StagedEntry> staged = new ConcurrentHashMap<>();
    private final Map<String, ExportEntry> exports = new ConcurrentHashMap<>();

    public StagedFileStore(V2FileStore store) {
        this(store, Clock.systemUTC());
    }

    public StagedFileStore(V2FileStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
        this.stagingDir = store.resolve("files", "staging");
        this.exportsDir = store.resolve("files", "exports");
        try {
            Files.createDirectories(stagingDir);
            Files.createDirectories(exportsDir);
        } catch (IOException e) {
            throw V2Exception.persistFailed("初始化文件暂存目录失败");
        }
    }

    public String stage(String purpose, String format, String expectedSha256, String contentBase64) {
        if (contentBase64 == null || contentBase64.isEmpty()) {
            throw V2Exception.invalidInput("暂存文件内容不能为空", "/contentBase64");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(contentBase64);
        } catch (IllegalArgumentException e) {
            throw V2Exception.invalidInput("无效的 Base64 编码", "/contentBase64");
        }
        if (decoded.length == 0) {
            throw V2Exception.invalidInput("解码后文件大小不能为 0", "/contentBase64");
        }
        if (decoded.length > MAX_DECODED_BYTES) {
            throw V2Exception.tooLarge("解码后文件大小超过 16 MiB 上限");
        }
        String actualSha = StrictJson.sha256Hex(decoded);
        if (!actualSha.equalsIgnoreCase(expectedSha256)) {
            throw V2Exception.invalidInput("文件 SHA-256 摘要不匹配", "/sha256");
        }
        String id = "F" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Path file = stagingDir.resolve(id + ".bin");
        store.writeBytesAtomic(file, decoded);
        Instant expires = clock.instant().plus(STAGING_TTL);
        staged.put(id, new StagedEntry(id, purpose, format, actualSha, decoded.length, expires, file));
        return id;
    }

    public StagedEntry metaStaged(String fileId) {
        StagedEntry entry = staged.get(fileId);
        if (entry == null) throw V2Exception.notFound("未找到暂存文件: " + fileId);
        if (clock.instant().isAfter(entry.expiresAt())) {
            staged.remove(fileId);
            store.deleteIfExists(entry.path());
            throw V2Exception.expired("暂存文件已过期: " + fileId);
        }
        return entry;
    }

    public byte[] readStaged(String fileId, String expectedPurpose) {
        StagedEntry entry = metaStaged(fileId);
        if (expectedPurpose != null && !expectedPurpose.equals(entry.purpose())) {
            throw V2Exception.invalidInput("文件用途不匹配，期望 " + expectedPurpose + "，实际 " + entry.purpose(), "/fileId");
        }
        try {
            return Files.readAllBytes(entry.path());
        } catch (IOException e) {
            throw V2Exception.persistFailed("读取暂存文件失败");
        }
    }

    public String createExport(String format, byte[] data, Duration ttl) {
        if (data.length == 0) throw V2Exception.internal("导出内容不能为空");
        if (data.length > MAX_DECODED_BYTES) {
            throw V2Exception.tooLarge("单次导出文件超过 16 MiB，请按时间或选中项拆分导出");
        }
        if ("JSON".equals(format)) {
            // Both report and history exports must be safe before bytes, length and checksum are published.
            ObjectNode doc = StrictJson.parseRequestObject(data, MAX_DECODED_BYTES);
            data = StrictJson.toBytes(Redaction.clean(doc));
        }
        String id = "E" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String sha = StrictJson.sha256Hex(data);
        Path file = exportsDir.resolve(id + ".bin");
        store.writeBytesAtomic(file, data);
        exports.put(id, new ExportEntry(id, format, sha, data.length, clock.instant().plus(ttl), file, null));
        return id;
    }

    /** Transient in-memory snapshot fileId (never persisted to disk). */
    public ObjectNode createTransientSnapshot(byte[] jpegBytes) {
        String id = "S" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String sha = StrictJson.sha256Hex(jpegBytes);
        Instant exp = clock.instant().plus(Duration.ofMinutes(5));
        exports.put(id, new ExportEntry(id, "JPEG", sha, jpegBytes.length, exp, null, jpegBytes));
        return StrictJson.obj()
                .put("fileId", id)
                .put("format", "JPEG")
                .put("sizeBytes", jpegBytes.length)
                .put("sha256", sha)
                .put("expiresAt", StrictJson.formatUtc(exp))
                .put("contentBase64", Base64.getEncoder().encodeToString(jpegBytes));
    }

    public ObjectNode readExport(String fileId) {
        ExportEntry entry = exports.get(fileId);
        if (entry == null) {
            throw V2Exception.notFound("未找到可下载的输出文件: " + fileId);
        }
        if (clock.instant().isAfter(entry.expiresAt())) {
            exports.remove(fileId);
            if (entry.path() != null) store.deleteIfExists(entry.path());
            throw V2Exception.expired("导出文件已过期: " + fileId);
        }
        byte[] bytes;
        if (entry.transientBytes() != null) {
            bytes = entry.transientBytes();
        } else {
            try {
                bytes = Files.readAllBytes(entry.path());
            } catch (IOException e) {
                throw V2Exception.persistFailed("读取导出文件失败");
            }
        }
        if (!StrictJson.sha256Hex(bytes).equals(entry.sha256())) {
            throw V2Exception.persistFailed("导出文件摘要校验失败");
        }
        return StrictJson.obj()
                .put("fileId", entry.fileId())
                .put("format", entry.format())
                .put("sizeBytes", bytes.length)
                .put("sha256", entry.sha256())
                .put("expiresAt", StrictJson.formatUtc(entry.expiresAt()))
                .put("contentBase64", Base64.getEncoder().encodeToString(bytes));
    }
}
