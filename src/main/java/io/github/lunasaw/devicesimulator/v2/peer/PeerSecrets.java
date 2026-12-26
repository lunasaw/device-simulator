package io.github.lunasaw.devicesimulator.v2.peer;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Local-only, immutable password versions. Backups include only the opaque version ids.
 * The instance key and authenticated ciphertext live outside the v2 backup/restore tree.
 * PeerService serializes changes, publishes the config atomically, then retires unused ids.
 */
final class PeerSecrets {
    private static final int IV_BYTES = 12;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path directory;

    PeerSecrets(Path stateDir) {
        directory = stateDir.resolve(".ds2-peer-secrets");
    }

    String save(String sceneId, String peerId, String value) {
        String ref = UUID.randomUUID().toString();
        byte[] clear = value.getBytes(StandardCharsets.UTF_8);
        try {
            verifyDirectory(true);
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, iv, sceneId, peerId, ref);
            byte[] encrypted = cipher.doFinal(clear);
            writePrivate(file(ref), ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).flip());
            return ref;
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw V2Exception.persistFailed("测试端凭据无法安全写入本机私有目录");
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    String load(String sceneId, String peerId, String ref) {
        if (ref == null) return null;
        try {
            verifyDirectory(false);
            byte[] bytes = readPrivate(file(ref), 4096);
            if (bytes.length <= IV_BYTES + 16) throw new IOException();
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(bytes, IV_BYTES), sceneId, peerId, ref);
            byte[] clear = cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES);
            try {
                return new String(clear, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(clear, (byte) 0);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw V2Exception.unprocessable("MISSING_REFERENCE", "本机保存的测试端凭据不可用", "重新设置口令或显式清除并指定有效别名");
        }
    }

    void retire(String ref) {
        if (ref == null) return;
        try {
            if (Files.notExists(directory, NOFOLLOW_LINKS)) return;
            verifyDirectory(false);
            Files.deleteIfExists(file(ref));
        } catch (IOException | RuntimeException failure) {
            throw V2Exception.persistFailed("无法安全移除已失效的测试端凭据");
        }
    }

    private Path file(String ref) throws IOException {
        if (!UUID.fromString(ref).toString().equals(ref)) throw new IOException();
        return directory.resolve(ref + ".sealed");
    }

    private void verifyDirectory(boolean create) throws IOException {
        if (Files.isSymbolicLink(directory.getParent())) throw new IOException();
        if (create && Files.notExists(directory, NOFOLLOW_LINKS)) {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
                || !Files.getOwner(directory, NOFOLLOW_LINKS).equals(Files.getOwner(directory.getParent(), NOFOLLOW_LINKS))) {
            throw new IOException();
        }
    }

    private byte[] readPrivate(Path path, int limit) throws IOException {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------"))
                || !Files.getOwner(path, NOFOLLOW_LINKS).equals(Files.getOwner(directory, NOFOLLOW_LINKS))
                || !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS))) throw new IOException();
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException();
            return bytes;
        }
    }

    private static void writePrivate(Path path, ByteBuffer data) throws IOException {
        boolean created = false;
        try (var channel = FileChannel.open(path, Set.of(WRITE, CREATE_NEW, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            created = true;
            while (data.hasRemaining()) channel.write(data);
            channel.force(true);
        } catch (IOException | RuntimeException failure) {
            if (created) Files.deleteIfExists(path);
            throw failure;
        }
    }

    private Cipher cipher(int mode, byte[] iv, String sceneId, String peerId, String ref)
            throws IOException, GeneralSecurityException {
        Path file = directory.resolve("key");
        byte[] material;
        if (mode == Cipher.ENCRYPT_MODE && Files.notExists(file, NOFOLLOW_LINKS)) {
            material = new byte[KEY_BYTES];
            RANDOM.nextBytes(material);
            writePrivate(file, ByteBuffer.wrap(material));
        } else {
            material = readPrivate(file, KEY_BYTES);
        }
        try {
            if (material.length != KEY_BYTES) throw new IOException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(material, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD((sceneId + "/" + peerId + "/" + ref).getBytes(StandardCharsets.UTF_8));
            return cipher;
        } finally {
            Arrays.fill(material, (byte) 0);
        }
    }
}
