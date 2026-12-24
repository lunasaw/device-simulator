package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Instance-wide unique allocator for serial, locally administered MAC, 20-digit GB IDs, and ONVIF UUIDs. */
public final class IdentityAllocator {
    private final Map<String, String> serialOwners = new HashMap<>();
    private final Map<String, String> macOwners = new HashMap<>();
    private final Map<String, String> gbOwners = new HashMap<>();
    private final Map<String, String> onvifOwners = new HashMap<>();
    private final AtomicLong counter = new AtomicLong(100);

    public synchronized ObjectNode allocate(String kind, boolean enableGb, boolean enableOnvif,
                                            JsonNode overrides, String ownerId) {
        long n = counter.incrementAndGet();
        String serial = textOr(overrides, "serial", "DS-" + kind + "-" + String.format(Locale.ROOT, "%06d", n));
        String mac = textOr(overrides, "mac", formatMac(n));
        String gbId = enableGb ? textOr(overrides, "gbId", formatGbId(kind, n)) : null;
        String onvifUuid = enableOnvif ? textOr(overrides, "onvifUuid", "urn:uuid:" + UUID.randomUUID()) : null;

        checkConflict(serialOwners, serial, ownerId, "/overrides/identity/serial", "序列号已被占用");
        checkConflict(macOwners, mac, ownerId, "/overrides/identity/mac", "MAC 地址已被占用");
        if (gbId != null) {
            if (!gbId.matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("国标设备编码必须为 20 位数字", "/overrides/identity/gbId");
            }
            checkConflict(gbOwners, gbId, ownerId, "/overrides/identity/gbId", "国标编码已被占用");
        }
        if (onvifUuid != null) {
            checkConflict(onvifOwners, onvifUuid, ownerId, "/overrides/identity/onvifUuid", "ONVIF UUID 已被占用");
        }

        serialOwners.put(serial, ownerId);
        macOwners.put(mac, ownerId);
        if (gbId != null) gbOwners.put(gbId, ownerId);
        if (onvifUuid != null) onvifOwners.put(onvifUuid, ownerId);

        ObjectNode id = StrictJson.obj()
                .put("manufacturer", textOr(overrides, "manufacturer", "DeviceSimulator"))
                .put("model", textOr(overrides, "model", "NVR".equals(kind) ? "DS-NVR" : "DS-IPC"))
                .put("serial", serial)
                .put("mac", mac)
                .put("hardware", textOr(overrides, "hardware", "V2"))
                .put("firmware", textOr(overrides, "firmware", "2.0.0"));
        if (gbId != null) id.put("gbId", gbId);
        if (onvifUuid != null) id.put("onvifUuid", onvifUuid);
        return id;
    }

    public synchronized String allocateChannelGbId(String explicitGbId, String ownerId) {
        String code = (explicitGbId != null && !explicitGbId.isEmpty())
                ? explicitGbId
                : String.format(Locale.ROOT, "3402000000131%07d", counter.incrementAndGet());
        if (!code.matches("[0-9]{20}")) {
            throw V2Exception.invalidInput("通道国标编码必须为 20 位数字", "/channels");
        }
        checkConflict(gbOwners, code, ownerId, "/channels", "通道国标编码已被占用");
        gbOwners.put(code, ownerId);
        return code;
    }

    public synchronized void claimExisting(JsonNode identity, List<String> channelGbIds, String ownerId) {
        if (identity == null || !identity.isObject()) return;
        String serial = identity.path("serial").asText(null);
        String mac = identity.path("mac").asText(null);
        String gbId = identity.path("gbId").asText(null);
        String onvifUuid = identity.path("onvifUuid").asText(null);
        if (serial != null) serialOwners.put(serial, ownerId);
        if (mac != null) macOwners.put(mac, ownerId);
        if (gbId != null) gbOwners.put(gbId, ownerId);
        if (onvifUuid != null) onvifOwners.put(onvifUuid, ownerId);
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                if (ch != null && !ch.isEmpty()) gbOwners.put(ch, ownerId);
            }
        }
    }

    public synchronized List<String> findConflicts(JsonNode identity, List<String> channelGbIds, String ignoreOwnerId) {
        List<String> conflicts = new ArrayList<>();
        if (identity != null && identity.isObject()) {
            addIfConflict(serialOwners, identity.path("serial").asText(null), ignoreOwnerId, "serial", conflicts);
            addIfConflict(macOwners, identity.path("mac").asText(null), ignoreOwnerId, "mac", conflicts);
            addIfConflict(gbOwners, identity.path("gbId").asText(null), ignoreOwnerId, "gbId", conflicts);
            addIfConflict(onvifOwners, identity.path("onvifUuid").asText(null), ignoreOwnerId, "onvifUuid", conflicts);
        }
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                addIfConflict(gbOwners, ch, ignoreOwnerId, "channel.gbId", conflicts);
            }
        }
        return conflicts;
    }

    public synchronized void releaseOwner(String ownerId) {
        serialOwners.values().removeIf(ownerId::equals);
        macOwners.values().removeIf(ownerId::equals);
        gbOwners.values().removeIf(ownerId::equals);
        onvifOwners.values().removeIf(ownerId::equals);
    }

    public synchronized void clearAll() {
        serialOwners.clear();
        macOwners.clear();
        gbOwners.clear();
        onvifOwners.clear();
    }

    /** Deterministic 20-digit GB ID arithmetic: start + (ordinal - 1) * increment. */
    public static String computeGbSequence(String startGbId, int ordinal, int increment) {
        if (startGbId == null || !startGbId.matches("[0-9]{20}")) {
            throw V2Exception.invalidInput("startGbId 必须为 20 位数字", "/generation/rule/startGbId");
        }
        BigInteger val = new BigInteger(startGbId).add(BigInteger.valueOf((long) (ordinal - 1) * increment));
        String formatted = String.format(Locale.ROOT, "%020d", val);
        if (formatted.length() != 20) {
            throw V2Exception.invalidInput("国标编码序列溢出 20 位范围", "/generation/rule/startGbId");
        }
        return formatted;
    }

    public static ObjectNode deterministicIdentity(String seed, String kind, int ordinal,
                                                   boolean enableGb, boolean enableOnvif, String gbId) {
        UUID uuid = UUID.nameUUIDFromBytes((seed + ":" + kind + ":" + ordinal).getBytes(StandardCharsets.UTF_8));
        long bits = Math.abs(uuid.getMostSignificantBits()) % 100_000_000L;
        ObjectNode id = StrictJson.obj()
                .put("manufacturer", "DeviceSimulator")
                .put("model", "NVR".equals(kind) ? "DS-NVR" : "DS-IPC")
                .put("serial", "SN-" + seed + "-" + String.format(Locale.ROOT, "%05d", ordinal))
                .put("mac", formatMac(bits + ordinal))
                .put("hardware", "V2")
                .put("firmware", "2.0.0");
        if (enableGb && gbId != null) id.put("gbId", gbId);
        if (enableOnvif) id.put("onvifUuid", "urn:uuid:" + uuid);
        return id;
    }

    private static void checkConflict(Map<String, String> map, String key, String ownerId, String field, String msg) {
        String existing = map.get(key);
        if (existing != null && !existing.equals(ownerId)) {
            ObjectNode target = StrictJson.obj().put("kind", "DEVICE").put("id", existing);
            throw V2Exception.resourceConflict(msg + ": " + key + " (归属 " + existing + ")", field, target);
        }
    }

    private static void addIfConflict(Map<String, String> map, String key, String ignoreOwner, String label, List<String> out) {
        if (key == null || key.isEmpty()) return;
        String existing = map.get(key);
        if (existing != null && !existing.equals(ignoreOwner)) {
            out.add(label + "=" + key + " (owner=" + existing + ")");
        }
    }

    private static String textOr(JsonNode node, String key, String fallback) {
        if (node != null && node.has(key) && !node.get(key).asText().isBlank()) return node.get(key).asText();
        return fallback;
    }

    private static String formatMac(long n) {
        return String.format(Locale.ROOT, "02:%02x:%02x:%02x:%02x:%02x",
                (n >> 32) & 0xff, (n >> 24) & 0xff, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff);
    }

    private static String formatGbId(String kind, long n) {
        String typeCode = "NVR".equals(kind) ? "118" : "132";
        return String.format(Locale.ROOT, "3402000000%s%07d", typeCode, n % 10_000_000L);
    }
}
