package io.github.lunasaw.devicesimulator.v2.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Instance-wide unique allocator for serial, locally administered MAC, 20-digit GB IDs, and ONVIF UUIDs. */
public final class IdentityAllocator {
    private static final long INITIAL_COUNTER = 100L;
    private static final long MAX_SEQUENCE = 9_999_999L;
    private static final int MAX_AUTO_ATTEMPTS = 10_000;
    private static final Pattern AUTO_SERIAL = Pattern.compile("^DS-(?:IPC|NVR)-([0-9]+)$");
    private static final Pattern AUTO_MAC = Pattern.compile("^02:00:00:([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2})$");
    private static final Pattern AUTO_GB_DEV = Pattern.compile("^3402000000(?:132|118)([0-9]{7})$");
    private static final Pattern AUTO_GB_CH = Pattern.compile("^3402000000131([0-9]{7})$");

    private final Map<String, String> serialOwners = new HashMap<>();
    private final Map<String, String> macOwners = new HashMap<>();
    private final Map<String, String> gbOwners = new HashMap<>();
    private final Map<String, String> onvifOwners = new HashMap<>();
    private final AtomicLong counter = new AtomicLong(INITIAL_COUNTER);

    public synchronized ObjectNode allocate(String kind, boolean enableGb, boolean enableOnvif,
                                            JsonNode overrides, String ownerId) {
        boolean explicitSerial = hasNonBlank(overrides, "serial");
        boolean explicitMac = hasNonBlank(overrides, "mac");
        boolean explicitGb = enableGb && hasNonBlank(overrides, "gbId");
        boolean explicitOnvif = enableOnvif && hasNonBlank(overrides, "onvifUuid");

        // Validate and conflict-check explicit overrides strictly: never silently reassign a caller-specified ID.
        String fixedSerial = explicitSerial ? overrides.get("serial").asText() : null;
        String fixedMac = explicitMac ? overrides.get("mac").asText() : null;
        String fixedGb = explicitGb ? overrides.get("gbId").asText() : null;
        String fixedOnvif = explicitOnvif ? overrides.get("onvifUuid").asText() : null;

        if (fixedSerial != null) {
            checkConflict(serialOwners, fixedSerial, ownerId, "/overrides/identity/serial", "序列号已被占用");
        }
        if (fixedMac != null) {
            checkConflict(macOwners, fixedMac, ownerId, "/overrides/identity/mac", "MAC 地址已被占用");
        }
        if (fixedGb != null) {
            if (!fixedGb.matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("国标设备编码必须为 20 位数字", "/overrides/identity/gbId");
            }
            checkConflict(gbOwners, fixedGb, ownerId, "/overrides/identity/gbId", "国标编码已被占用");
        }
        if (fixedOnvif != null) {
            checkConflict(onvifOwners, fixedOnvif, ownerId, "/overrides/identity/onvifUuid", "ONVIF UUID 已被占用");
        }

        // Advance auto-generated fields past any already-claimed identities (e.g. after restart or manual overrides).
        String serial = fixedSerial;
        String mac = fixedMac;
        String gbId = fixedGb;
        String onvifUuid = fixedOnvif;
        boolean autoFound = explicitSerial && explicitMac && (!enableGb || explicitGb) && (!enableOnvif || explicitOnvif);
        for (int attempt = 0; !autoFound && attempt < MAX_AUTO_ATTEMPTS; attempt++) {
            long n = counter.incrementAndGet();
            String candSerial = explicitSerial ? fixedSerial : "DS-" + kind + "-" + String.format(Locale.ROOT, "%06d", n);
            String candMac = explicitMac ? fixedMac : formatMac(n);
            String candGb = !enableGb ? null : (explicitGb ? fixedGb : formatGbId(kind, n));
            String candOnvif = !enableOnvif ? null : (explicitOnvif ? fixedOnvif : "urn:uuid:" + UUID.randomUUID());

            boolean conflict = (!explicitSerial && isOwnedByOther(serialOwners, candSerial, ownerId))
                    || (!explicitMac && isOwnedByOther(macOwners, candMac, ownerId))
                    || (enableGb && !explicitGb && isOwnedByOther(gbOwners, candGb, ownerId))
                    || (enableOnvif && !explicitOnvif && isOwnedByOther(onvifOwners, candOnvif, ownerId));
            if (!conflict) {
                serial = candSerial;
                mac = candMac;
                gbId = candGb;
                onvifUuid = candOnvif;
                autoFound = true;
            }
        }
        if (!autoFound) {
            throw V2Exception.resourceConflict("无法分配唯一设备身份：自动序列空间已耗尽或持续冲突", "/overrides/identity", null);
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
        if (explicitGbId != null && !explicitGbId.isEmpty()) {
            if (!explicitGbId.matches("[0-9]{20}")) {
                throw V2Exception.invalidInput("通道国标编码必须为 20 位数字", "/channels");
            }
            checkConflict(gbOwners, explicitGbId, ownerId, "/channels", "通道国标编码已被占用");
            gbOwners.put(explicitGbId, ownerId);
            return explicitGbId;
        }
        for (int attempt = 0; attempt < MAX_AUTO_ATTEMPTS; attempt++) {
            long n = counter.incrementAndGet();
            String code = String.format(Locale.ROOT, "3402000000131%07d", Math.floorMod(n, 10_000_000L));
            if (!isOwnedByOther(gbOwners, code, ownerId)) {
                gbOwners.put(code, ownerId);
                return code;
            }
        }
        throw V2Exception.resourceConflict("无法分配唯一通道国标编码：自动序列空间已耗尽或持续冲突", "/channels", null);
    }

    public synchronized void claimExisting(JsonNode identity, List<String> channelGbIds, String ownerId) {
        claimExisting(identity, channelGbIds, ownerId, Set.of());
    }

    public synchronized void claimExisting(JsonNode identity, List<String> channelGbIds, String ownerId,
                                           Set<String> skipFields) {
        // First-owner-wins: never overwrite an existing owner (e.g. a PRESERVE copy loaded alongside its source).
        // Auto-allocation counters still advance past every persisted value so new devices never collide.
        Set<String> skip = skipFields == null ? Set.of() : skipFields;
        if (identity != null && identity.isObject()) {
            String serial = identity.path("serial").asText(null);
            String mac = identity.path("mac").asText(null);
            String gbId = identity.path("gbId").asText(null);
            String onvifUuid = identity.path("onvifUuid").asText(null);
            if (serial != null && !serial.isEmpty()) {
                if (!skip.contains("serial")) serialOwners.putIfAbsent(serial, ownerId);
                advanceCounterIfMatches(AUTO_SERIAL, serial);
            }
            if (mac != null && !mac.isEmpty()) {
                if (!skip.contains("mac")) macOwners.putIfAbsent(mac, ownerId);
                advanceCounterFromMac(mac);
            }
            if (gbId != null && !gbId.isEmpty()) {
                if (!skip.contains("gbId")) gbOwners.putIfAbsent(gbId, ownerId);
                advanceCounterIfMatches(AUTO_GB_DEV, gbId);
            }
            if (onvifUuid != null && !onvifUuid.isEmpty() && !skip.contains("onvifUuid")) {
                onvifOwners.putIfAbsent(onvifUuid, ownerId);
            }
        }
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                if (ch != null && !ch.isEmpty()) {
                    if (!skip.contains("channel:" + ch)) gbOwners.putIfAbsent(ch, ownerId);
                    advanceCounterIfMatches(AUTO_GB_CH, ch);
                }
            }
        }
    }

    /**
     * Claims every non-conflicting identity/channel field for ownerId and returns canonical keys
     * of fields that could not be claimed because another owner already holds them (or duplicates within the same call).
     */
    public synchronized Set<String> claimAvailable(JsonNode identity, List<String> channelGbIds, String ownerId) {
        return claimAvailable(identity, channelGbIds, ownerId, Set.of());
    }

    /**
     * Like {@link #claimAvailable(JsonNode, List, String)}, additionally skipping any field keys in skipFields
     * (and returning them in the unclaimed set so callers can persist resolved ownership across restarts).
     */
    public synchronized Set<String> claimAvailable(JsonNode identity, List<String> channelGbIds, String ownerId,
                                                 Set<String> skipFields) {
        Set<String> skip = skipFields == null ? Set.of() : skipFields;
        Set<String> unclaimed = new LinkedHashSet<>();
        Set<String> seenGbInCall = new HashSet<>();
        if (identity != null && identity.isObject()) {
            claimFieldOrRecord(serialOwners, identity.path("serial").asText(null), "serial", ownerId, skip, unclaimed);
            advanceIfPresent(AUTO_SERIAL, identity.path("serial").asText(null));
            claimFieldOrRecord(macOwners, identity.path("mac").asText(null), "mac", ownerId, skip, unclaimed);
            String mac = identity.path("mac").asText(null);
            if (mac != null && !mac.isEmpty()) advanceCounterFromMac(mac);
            String devGb = identity.path("gbId").asText(null);
            claimFieldOrRecord(gbOwners, devGb, "gbId", ownerId, skip, unclaimed);
            if (devGb != null && !devGb.isEmpty()) seenGbInCall.add(devGb);
            advanceIfPresent(AUTO_GB_DEV, devGb);
            claimFieldOrRecord(onvifOwners, identity.path("onvifUuid").asText(null), "onvifUuid", ownerId, skip, unclaimed);
        }
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                if (ch == null || ch.isEmpty()) continue;
                String key = "channel:" + ch;
                if (!seenGbInCall.add(ch)) {
                    unclaimed.add(key);
                } else {
                    claimFieldOrRecord(gbOwners, ch, key, ownerId, skip, unclaimed);
                }
                advanceCounterIfMatches(AUTO_GB_CH, ch);
            }
        }
        return unclaimed;
    }

    /**
     * Claims any fields of identity/channelGbIds not yet owned by ownerId (assuming no conflicts).
     * Returns the list of newly claimed canonical keys so callers can roll back only new claims on failure.
     */
    public synchronized List<String> claimMissing(JsonNode identity, List<String> channelGbIds, String ownerId) {
        List<String> claimed = new ArrayList<>();
        if (identity != null && identity.isObject()) {
            claimIfAbsent(serialOwners, identity.path("serial").asText(null), "serial", ownerId, claimed);
            advanceIfPresent(AUTO_SERIAL, identity.path("serial").asText(null));
            claimIfAbsent(macOwners, identity.path("mac").asText(null), "mac", ownerId, claimed);
            String mac = identity.path("mac").asText(null);
            if (mac != null && !mac.isEmpty()) advanceCounterFromMac(mac);
            claimIfAbsent(gbOwners, identity.path("gbId").asText(null), "gbId", ownerId, claimed);
            advanceIfPresent(AUTO_GB_DEV, identity.path("gbId").asText(null));
            claimIfAbsent(onvifOwners, identity.path("onvifUuid").asText(null), "onvifUuid", ownerId, claimed);
        }
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                if (ch == null || ch.isEmpty()) continue;
                claimIfAbsent(gbOwners, ch, "channel:" + ch, ownerId, claimed);
                advanceCounterIfMatches(AUTO_GB_CH, ch);
            }
        }
        return claimed;
    }

    /** Releases only the specified canonical field keys if currently owned by ownerId. */
    public synchronized void releaseFields(Collection<String> keys, String ownerId, JsonNode identity) {
        if (keys == null || keys.isEmpty()) return;
        for (String key : keys) {
            if ("serial".equals(key) && identity != null) {
                serialOwners.remove(identity.path("serial").asText(""), ownerId);
            } else if ("mac".equals(key) && identity != null) {
                macOwners.remove(identity.path("mac").asText(""), ownerId);
            } else if ("gbId".equals(key) && identity != null) {
                gbOwners.remove(identity.path("gbId").asText(""), ownerId);
            } else if ("onvifUuid".equals(key) && identity != null) {
                onvifOwners.remove(identity.path("onvifUuid").asText(""), ownerId);
            } else if (key.startsWith("channel:")) {
                gbOwners.remove(key.substring("channel:".length()), ownerId);
            }
        }
    }

    /** Releases channel GB IDs owned by ownerId that are not present in keepChannelGbIds or deviceGbId. */
    public synchronized void releaseUnreferencedChannelGbIds(String ownerId, String deviceGbId, Set<String> keepChannelGbIds) {
        gbOwners.entrySet().removeIf(e -> ownerId.equals(e.getValue())
                && !e.getKey().equals(deviceGbId)
                && (keepChannelGbIds == null || !keepChannelGbIds.contains(e.getKey())));
    }

    private static void claimFieldOrRecord(Map<String, String> map, String value, String fieldKey,
                                           String ownerId, Set<String> skip, Set<String> unclaimed) {
        if (value == null || value.isEmpty()) return;
        if (skip.contains(fieldKey)) {
            unclaimed.add(fieldKey);
            return;
        }
        String existing = map.get(value);
        if (existing == null || existing.equals(ownerId)) {
            map.put(value, ownerId);
        } else {
            unclaimed.add(fieldKey);
        }
    }

    private static void claimIfAbsent(Map<String, String> map, String value, String fieldKey,
                                      String ownerId, List<String> claimed) {
        if (value == null || value.isEmpty()) return;
        String existing = map.putIfAbsent(value, ownerId);
        if (existing == null) claimed.add(fieldKey);
    }

    private void advanceIfPresent(Pattern pattern, String value) {
        if (value != null && !value.isEmpty()) advanceCounterIfMatches(pattern, value);
    }

    public record ConflictEntry(String field, String value, String ownerId) {}

    public synchronized List<ConflictEntry> findConflictEntries(JsonNode identity, List<String> channelGbIds, String ignoreOwnerId) {
        List<ConflictEntry> conflicts = new ArrayList<>();
        if (identity != null && identity.isObject()) {
            addConflictEntry(serialOwners, identity.path("serial").asText(null), ignoreOwnerId, "serial", conflicts);
            addConflictEntry(macOwners, identity.path("mac").asText(null), ignoreOwnerId, "mac", conflicts);
            addConflictEntry(gbOwners, identity.path("gbId").asText(null), ignoreOwnerId, "gbId", conflicts);
            addConflictEntry(onvifOwners, identity.path("onvifUuid").asText(null), ignoreOwnerId, "onvifUuid", conflicts);
        }
        if (channelGbIds != null) {
            for (String ch : channelGbIds) {
                addConflictEntry(gbOwners, ch, ignoreOwnerId, "channel.gbId", conflicts);
            }
        }
        return conflicts;
    }

    public synchronized List<String> findConflicts(JsonNode identity, List<String> channelGbIds, String ignoreOwnerId) {
        List<String> conflicts = new ArrayList<>();
        for (ConflictEntry entry : findConflictEntries(identity, channelGbIds, ignoreOwnerId)) {
            conflicts.add(entry.field() + "=" + entry.value() + " (owner=" + entry.ownerId() + ")");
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
        counter.set(INITIAL_COUNTER);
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

    private static void addConflictEntry(Map<String, String> map, String key, String ignoreOwner,
                                         String label, List<ConflictEntry> out) {
        if (key == null || key.isEmpty()) return;
        String existing = map.get(key);
        if (existing != null && !existing.equals(ignoreOwner)) {
            out.add(new ConflictEntry(label, key, existing));
        }
    }

    private static boolean hasNonBlank(JsonNode node, String key) {
        return node != null && node.has(key) && !node.get(key).asText().isBlank();
    }

    private static boolean isOwnedByOther(Map<String, String> map, String key, String ownerId) {
        String existing = map.get(key);
        return existing != null && !existing.equals(ownerId);
    }

    private void advanceCounterIfMatches(Pattern pattern, String value) {
        Matcher m = pattern.matcher(value);
        if (!m.matches()) return;
        try {
            long used = Long.parseLong(m.group(1));
            if (used >= 0 && used < MAX_SEQUENCE) {
                counter.accumulateAndGet(used, Math::max);
            }
        } catch (NumberFormatException ignored) {}
    }

    private void advanceCounterFromMac(String mac) {
        Matcher m = AUTO_MAC.matcher(mac);
        if (!m.matches()) return;
        long used = (Long.parseLong(m.group(1), 16) << 16)
                | (Long.parseLong(m.group(2), 16) << 8)
                | Long.parseLong(m.group(3), 16);
        if (used >= 0 && used < MAX_SEQUENCE) {
            counter.accumulateAndGet(used, Math::max);
        }
    }

    private static String textOr(JsonNode node, String key, String fallback) {
        if (node != null && node.has(key) && !node.get(key).asText().isBlank()) return node.get(key).asText();
        return fallback;
    }

    private static String formatMac(long n) {
        return String.format(Locale.ROOT, "02:%02X:%02X:%02X:%02X:%02X",
                (n >> 32) & 0xff, (n >> 24) & 0xff, (n >> 16) & 0xff, (n >> 8) & 0xff, n & 0xff);
    }

    private static String formatGbId(String kind, long n) {
        String typeCode = "NVR".equals(kind) ? "118" : "132";
        return String.format(Locale.ROOT, "3402000000%s%07d", typeCode, n % 10_000_000L);
    }
}
