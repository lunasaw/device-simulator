package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.*;

/** Atomic JSON file storage isolated under stateDir/v2/. Never touches legacy v1 devices.json. */
public final class V2FileStore {
    private final Path stateDir;
    private final Path v2Root;
    private volatile Path scenesDir;

    public V2FileStore(Path stateDir) {
        this.stateDir = stateDir.toAbsolutePath();
        this.v2Root = this.stateDir.resolve("v2");
        this.scenesDir = this.v2Root.resolve("scenes");
        try {
            Files.createDirectories(v2Root);
            cleanTmpFiles(v2Root);
        } catch (IOException e) {
            throw V2Exception.persistFailed("无法初始化 v2 状态目录: " + e.getMessage());
        }
    }

    public Path stateDir() { return stateDir; }
    public Path root() { return v2Root; }
    public Path defaultScenesDir() { return v2Root.resolve("scenes"); }
    public Path scenesDir() { return scenesDir; }

    /** Expands leading "~" or "~/" to user.home and normalizes to an absolute path. */
    public static Path expandPath(String raw) {
        if (raw == null) throw V2Exception.invalidInput("路径不能为空", "/");
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) throw V2Exception.invalidInput("路径不能为空白", "/");
        if (trimmed.indexOf('\0') >= 0) throw V2Exception.invalidInput("路径不能包含空字符", "/");
        String expanded;
        if (trimmed.equals("~")) {
            expanded = System.getProperty("user.home", "");
        } else if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
            expanded = System.getProperty("user.home", "") + trimmed.substring(1);
        } else {
            expanded = trimmed;
        }
        Path path;
        try {
            path = Path.of(expanded);
        } catch (InvalidPathException e) {
            throw V2Exception.invalidInput("非法路径: " + trimmed, "/");
        }
        if (!path.isAbsolute()) {
            throw V2Exception.invalidInput("请填写绝对路径或以 ~/ 开头的路径: " + trimmed, "/");
        }
        return path.normalize();
    }

    /** Switches the active scenes storage directory, creating it if needed. */
    public void setScenesDir(Path dir) {
        Path target = (dir == null ? defaultScenesDir() : dir).toAbsolutePath().normalize();
        if (Files.exists(target) && !Files.isDirectory(target)) {
            throw V2Exception.invalidInput("场景目录路径不是目录: " + target, "/config/scenesDir");
        }
        try {
            Files.createDirectories(target);
            cleanTmpFiles(target);
        } catch (IOException e) {
            throw V2Exception.persistFailed("无法初始化场景目录: " + target + " (" + e.getMessage() + ")");
        }
        this.scenesDir = target;
    }

    public Path resolve(String... parts) {
        Path p = v2Root;
        for (String part : parts) p = p.resolve(part);
        if (!p.normalize().startsWith(v2Root)) {
            throw V2Exception.invalidInput("非法相对路径", "/");
        }
        return p;
    }

    public Path resolveScene(String... parts) {
        Path base = this.scenesDir;
        Path p = base;
        for (String part : parts) p = p.resolve(part);
        if (!p.normalize().startsWith(base)) {
            throw V2Exception.invalidInput("非法场景相对路径", "/");
        }
        return p;
    }

    public void copyDirectoryRecursive(Path source, Path target) {
        if (!Files.isDirectory(source)) return;
        try {
            Files.createDirectories(target);
            try (var stream = Files.walk(source)) {
                for (Path p : stream.toList()) {
                    Path rel = source.relativize(p);
                    Path dst = target.resolve(rel);
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(dst);
                    } else if (Files.isRegularFile(p) && !p.getFileName().toString().endsWith(".tmp")) {
                        Files.createDirectories(dst.getParent());
                        Files.copy(p, dst, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw V2Exception.persistFailed("复制目录失败: " + e.getMessage());
        }
    }

    public ObjectNode readObject(Path file) {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            JsonNode node = StrictJson.MAPPER.readTree(Files.readAllBytes(file));
            if (!(node instanceof ObjectNode obj)) {
                throw V2Exception.persistFailed("持久文件格式损坏: " + file.getFileName());
            }
            return obj;
        } catch (IOException e) {
            throw V2Exception.persistFailed("读取持久文件失败: " + file.getFileName());
        }
    }

    public void writeAtomic(Path target, JsonNode content) {
        writeBytesAtomic(target, StrictJson.toBytes(content));
    }

    public void writeBytesAtomic(Path target, byte[] data) {
        Path parent = target.getParent();
        Path tmp = null;
        try {
            if (parent != null) Files.createDirectories(parent);
            tmp = (parent == null ? v2Root : parent).resolve("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
            try (FileChannel ch = FileChannel.open(tmp, CREATE_NEW, WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) ch.write(buf);
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
            throw V2Exception.persistFailed("原子写入失败: " + target.getFileName());
        }
    }

    public void deleteIfExists(Path target) {
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            throw V2Exception.persistFailed("删除文件失败: " + target.getFileName());
        }
    }

    public void deleteRecursive(Path dir) {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            List<Path> paths = new ArrayList<>();
            stream.forEach(paths::add);
            for (int i = paths.size() - 1; i >= 0; i--) {
                Files.deleteIfExists(paths.get(i));
            }
        } catch (IOException e) {
            throw V2Exception.persistFailed("清理目录失败: " + dir.getFileName());
        }
    }

    private static void cleanTmpFiles(Path root) {
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".tmp"))
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        } catch (IOException ignored) {}
    }
}
