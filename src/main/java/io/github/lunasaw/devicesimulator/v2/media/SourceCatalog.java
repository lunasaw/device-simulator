package io.github.lunasaw.devicesimulator.v2.media;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registry for the small, safe material set used by the simulator.
 *
 * <p>Only built-in sources and explicitly registered in-memory JPEGs are accepted. A binding is immutable from the
 * point of view of an acquired {@link AssetSession}, so changing a channel's material
 * cannot alter a preview/session that already captured the old generation.</p>
 */
public final class SourceCatalog {
    @FunctionalInterface
    public interface ChannelResolver {
        ObjectNode resolve(String sceneId, String deviceId, String channelId);
    }
    public static final String PERSON_PRESENT = "person-present";
    public static final String PERSON_ABSENT = "person-absent";
    public static final String ROLE_MAIN = "main";
    public static final String ROLE_SUB = "sub";
    private static final Set<String> ROLES = Set.of(ROLE_MAIN, ROLE_SUB);
    private static final Set<String> TYPES = Set.of(PERSON_PRESENT, PERSON_ABSENT);

    public record MediaAsset(String id, String displayName, String type, String sourceRef,
                             String contentSha256, boolean available,
                             Set<String> deviceIds, Set<String> channelIds, Set<String> roles) {
        public MediaAsset {
            id = requireToken(id, "id");
            displayName = requireText(displayName, "displayName");
            if (!PLUGIN_FRAME.equals(type)) type = requireType(type);
            sourceRef = requireSourceRef(sourceRef);
            contentSha256 = requireSha(contentSha256, "contentSha256");
            deviceIds = Set.copyOf(deviceIds == null ? Set.of("*") : deviceIds);
            channelIds = Set.copyOf(channelIds == null ? Set.of("*") : channelIds);
            roles = Set.copyOf(roles == null ? ROLES : roles);
            if (!roles.stream().allMatch(ROLES::contains)) throw invalid("roles", "仅支持 main 或 sub");
        }

        public boolean appliesTo(String deviceId, String channelId, String role) {
            return available && roles.contains(role)
                    && (deviceIds.contains("*") || deviceIds.contains(deviceId))
                    && (channelIds.contains("*") || channelIds.contains(channelId));
        }
    }

    public record Binding(String sceneId, String deviceId, String channelId, String role,
                          String assetId, long generation, Instant boundAt) {
        public Binding {
            sceneId = requireToken(sceneId, "sceneId");
            deviceId = requireToken(deviceId, "deviceId");
            channelId = requireToken(channelId, "channelId");
            role = requireRole(role);
            assetId = requireToken(assetId, "assetId");
            if (generation < 1) throw invalid("generation", "必须为正整数");
            boundAt = Objects.requireNonNull(boundAt, "boundAt");
        }
    }

    public record AssetSession(String sceneId, String deviceId, String channelId, String role,
                               String assetId, long generation, Instant openedAt) {
        public AssetSession {
            sceneId = requireToken(sceneId, "sceneId");
            deviceId = requireToken(deviceId, "deviceId");
            channelId = requireToken(channelId, "channelId");
            role = requireRole(role);
            assetId = requireToken(assetId, "assetId");
            if (generation < 1) throw invalid("generation", "必须为正整数");
            openedAt = Objects.requireNonNull(openedAt, "openedAt");
        }
    }

    public record Snapshot(String assetId, String contentSha256, byte[] bytes,
                           String sceneId, String deviceId, String channelId, String role,
                           long generation, Instant capturedAt) {
        public Snapshot {
            bytes = bytes == null ? new byte[0] : bytes.clone();
            capturedAt = Objects.requireNonNull(capturedAt, "capturedAt");
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    private final Clock clock;
    private final ChannelResolver channelResolver;
    private final boolean defaultSnapshotEnabled;
    private final Map<String, MediaAsset> assets = new ConcurrentHashMap<>();
    private final Map<BindingKey, Binding> bindings = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong(1);
    private final Map<String, byte[]> content = new ConcurrentHashMap<>();

    public SourceCatalog() { this(Clock.systemUTC(), null, true); }

    public SourceCatalog(Clock clock) { this(clock, null, true); }

    public SourceCatalog(Clock clock, ChannelResolver channelResolver) {
        this(clock, channelResolver, true);
    }

    public SourceCatalog(Clock clock, ChannelResolver channelResolver, boolean defaultSnapshotEnabled) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.channelResolver = channelResolver;
        this.defaultSnapshotEnabled = defaultSnapshotEnabled;
        loadBuiltins();
    }

    private static final String PLUGIN_FRAME = "plugin-frame";

    private static java.io.InputStream resource(String name) throws IOException {
        var input = SourceCatalog.class.getResourceAsStream("/media/vision/" + name);
        if (input == null) throw new IOException("Missing simulator material: " + name);
        return input;
    }

    @FunctionalInterface
    public interface StillVideo {
        byte[] encode(String id) throws IOException;
    }

    private volatile Map<String, byte[]> demoVideos = Map.of();

    /** Enable playback only for the isolated demo, using JAR resources, never user paths. */
    public void prepareDemoVideos(StillVideo stills) throws IOException {
        var videos = new java.util.HashMap<String, byte[]>();
        try (var reader = new BufferedReader(new InputStreamReader(resource("index.tsv"), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                var fields = line.split("\t", -1);
                String id = get(fields[0]).id();
                if ("-".equals(fields[3])) {
                    videos.put(id, stills.encode(id));
                } else {
                    try (var input = resource(id + ".mp4")) {
                        byte[] clip = input.readAllBytes();
                        if (!StrictJson.sha256Hex(clip).equals(fields[3])) throw new IOException("Invalid video: " + id);
                        videos.put(id, clip);
                    }
                }
            }
        }
        demoVideos = Map.copyOf(videos);
    }

    public byte[] demoPreview(String scene, ObjectNode input) {
        if (demoVideos.isEmpty() || !"LOCAL".equals(input.path("source").asText())) return null;
        String role = "SUB".equals(input.path("stream").asText()) ? ROLE_SUB : ROLE_MAIN;
        String device = input.path("deviceId").asText(), channel = input.path("channelId").asText();
        if (!hasBinding(scene, device, channel, role)) return null;
        var video = demoVideos.get(currentBinding(scene, device, channel, role).assetId());
        return video == null ? null : video.clone();
    }

    private void loadBuiltins() {
        try (var reader = new BufferedReader(new InputStreamReader(resource("index.tsv"), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                var fields = line.split("\t", -1);
                if (fields.length != 4 || !fields[0].matches("[a-z0-9-]+") || assets.containsKey(fields[0])) {
                    throw new IOException("Invalid simulator material index");
                }
                String id = fields[0];
                byte[] bytes;
                try (var input = resource(id + ".jpg")) {
                    bytes = input.readNBytes(4 * 1024 * 1024 + 1);
                }
                if (bytes.length > 4 * 1024 * 1024 || !StrictJson.sha256Hex(bytes).equals(fields[2])) {
                    throw new IOException("Invalid simulator JPEG: " + id);
                }
                String ref = "jpeg:" + fields[2];
                content.put(ref, bytes);
                assets.put(id, new MediaAsset(id, fields[1], TYPES.contains(id) ? id : PLUGIN_FRAME,
                        ref, fields[2], true, Set.of("*"), Set.of("*"), ROLES));
            }
            if (!assets.keySet().containsAll(TYPES)) throw new IOException("Missing default person images");
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load built-in simulator materials", e);
        }
    }

    /** Register local bytes only. Neither a path nor a URL can enter the binding or the descriptor. */
    public MediaAsset registerJpeg(String type, byte[] jpeg) {
        type = requireType(type);
        if (jpeg == null || jpeg.length < 4 || jpeg.length > 4 * 1024 * 1024) {
            throw invalid("jpeg", "请提供不超过 4 MiB 的 JPEG");
        }
        byte[] bytes = jpeg.clone();
        var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            if ((long) reader.getWidth(0) * reader.getHeight(0) > 8_000_000
                    || bytes[bytes.length - 2] != (byte) 0xff || bytes[bytes.length - 1] != (byte) 0xd9) {
                throw invalid("jpeg", "JPEG 不完整或超过 800 万像素");
            }
            reader.read(0);
        } catch (IOException e) {
            throw invalid("jpeg", "无法解码 JPEG");
        } finally {
            reader.dispose();
        }
        String digest = StrictJson.sha256Hex(bytes);
        String ref = "jpeg:" + digest;
        MediaAsset asset = new MediaAsset(type + "-" + digest, type, type, ref, digest, true,
                Set.of("*"), Set.of("*"), ROLES);
        content.putIfAbsent(ref, bytes);
        assets.putIfAbsent(asset.id(), asset);
        return asset;
    }

    /** Returns built-in and registered assets in stable id order. */
    public List<MediaAsset> list() {
        return assets.values().stream().sorted(Comparator.comparing(MediaAsset::id)).toList();
    }

    public MediaAsset get(String assetId) {
        MediaAsset asset = assets.get(requireToken(assetId, "assetId"));
        if (asset == null) throw V2Exception.notFound("未找到素材: " + assetId);
        return asset;
    }

    /** Validates a material reference and returns its immutable descriptor. */
    public MediaAsset validate(String assetId, String deviceId, String channelId, String role) {
        return validate(null, assetId, deviceId, channelId, role);
    }

    public MediaAsset validate(String sceneId, String assetId, String deviceId, String channelId, String role) {
        String did = requireToken(deviceId, "deviceId");
        String cid = requireToken(channelId, "channelId");
        String r = requireRole(role);
        MediaAsset asset = get(assetId);
        validateChannel(sceneId, did, cid);
        if (!asset.appliesTo(did, cid, r)) {
            throw V2Exception.unprocessable("MATERIAL_NOT_APPLICABLE", "素材不适用于指定设备、通道或码流角色",
                    "选择适用的素材或调整设备通道范围");
        }
        if (!content.containsKey(asset.sourceRef())) {
            throw V2Exception.unprocessable("MATERIAL_UNAVAILABLE", "素材内容不可用",
                    "重新准备已登记的素材");
        }
        return asset;
    }

    /** Binds a registered source. Failed validation leaves the old binding unchanged. */
    public Binding bind(String sceneId, String deviceId, String channelId, String role, String assetId) {
        String sid = requireToken(sceneId, "sceneId");
        String did = requireToken(deviceId, "deviceId");
        String cid = requireToken(channelId, "channelId");
        String r = requireRole(role);
        MediaAsset asset = validate(sid, assetId, did, cid, r);
        BindingKey key = new BindingKey(sid, did, cid, r);
        long next = generation.incrementAndGet();
        Binding replacement = new Binding(sid, did, cid, r, asset.id(), next, clock.instant());
        bindings.put(key, replacement);
        return replacement;
    }

    /** Returns the current explicit binding, or the deterministic absent default if none was set. */
    public Binding currentBinding(String sceneId, String deviceId, String channelId, String role) {
        String sid = requireToken(sceneId, "sceneId");
        String did = requireToken(deviceId, "deviceId");
        String cid = requireToken(channelId, "channelId");
        String r = requireRole(role);
        validateChannel(sid, did, cid);
        Binding found = bindings.get(new BindingKey(sid, did, cid, r));
        if (found != null) return found;
        return new Binding(sid, did, cid, r, PERSON_ABSENT, 0L + 1, clock.instant());
    }

    /** Captures the current generation for a session. */
    public AssetSession openSession(String sceneId, String deviceId, String channelId, String role) {
        Binding b = currentBinding(sceneId, deviceId, channelId, role);
        return new AssetSession(b.sceneId(), b.deviceId(), b.channelId(), b.role(), b.assetId(), b.generation(), clock.instant());
    }

    /** Captures a deterministic snapshot from the session's asset, even after a rebind. */
    public Snapshot snapshot(AssetSession session) {
        Objects.requireNonNull(session, "session");
        MediaAsset asset = get(session.assetId());
        byte[] bytes = content.get(asset.sourceRef());
        if (!asset.available() || bytes == null) {
            throw V2Exception.unprocessable("MATERIAL_UNAVAILABLE", "素材内容不可用", "重新准备素材");
        }
        return new Snapshot(asset.id(), asset.contentSha256(), bytes,
                session.sceneId(), session.deviceId(), session.channelId(), session.role(),
                session.generation(), clock.instant());
    }

    /** Resolves and captures the current binding in one operation. */
    public Snapshot snapshot(String sceneId, String deviceId, String channelId, String role) {
        return snapshot(openSession(sceneId, deviceId, channelId, role));
    }

    /** Stable JSON-friendly descriptor for control-plane responses. */
    public Map<String, Object> describe(MediaAsset asset) {
        return Map.of("id", asset.id(), "displayName", asset.displayName(), "type", asset.type(),
                "sourceRef", asset.sourceRef(), "contentSha256", asset.contentSha256(),
                "available", asset.available(), "deviceIds", asset.deviceIds(),
                "channelIds", asset.channelIds(), "roles", asset.roles());
    }

    /** Whether an explicit binding exists for this channel and stream role. */
    public boolean hasBinding(String sceneId, String deviceId, String channelId, String role) {
        String sid = requireToken(sceneId, "sceneId");
        String did = requireToken(deviceId, "deviceId");
        String cid = requireToken(channelId, "channelId");
        String r = requireRole(role);
        return bindings.containsKey(new BindingKey(sid, did, cid, r));
    }

    /** Default catalog snapshots are enabled only for normal application wiring. */
    public boolean usesDefaultSnapshot(String sceneId, String deviceId, String channelId, String role) {
        return defaultSnapshotEnabled && !hasBinding(sceneId, deviceId, channelId, role);
    }

    private void validateChannel(String sceneId, String deviceId, String channelId) {
        if (channelResolver == null || sceneId == null) return;
        ObjectNode channel = channelResolver.resolve(sceneId, deviceId, channelId);
        if (channel == null) throw V2Exception.notFound("未找到设备通道: " + deviceId + "/" + channelId);
        String sourceType = channel.path("source").path("type").asText("BUILTIN");
        if (!"BUILTIN".equals(sourceType)) {
            throw V2Exception.unprocessable("PRECONDITION", "仅支持设备自有 BUILTIN 通道素材", "切换到未关联 IPC 的本地通道后重试");
        }
    }

    private record BindingKey(String sceneId, String deviceId, String channelId, String role) {}

    private static String requireType(String value) {
        String type = requireToken(value, "type");
        if (!TYPES.contains(type)) throw invalid("type", "仅支持 person-present 或 person-absent");
        return type;
    }

    private static String requireRole(String value) {
        String role = requireToken(value, "role").toLowerCase();
        if (!ROLES.contains(role)) throw invalid("role", "仅支持 main 或 sub");
        return role;
    }

    private static String requireSourceRef(String value) {
        String ref = requireText(value, "sourceRef");
        if (!ref.matches("synthetic:(person-present|person-absent)|jpeg:[0-9a-f]{64}")) {
            throw invalid("sourceRef", "只允许合成素材引用或 JPEG 摘要");
        }
        return ref;
    }

    private static String requireSha(String value, String field) {
        String sha = requireText(value, field);
        if (!sha.matches("[0-9a-fA-F]{64}")) throw invalid(field, "必须为 SHA-256 摘要");
        return sha.toLowerCase();
    }

    private static String requireToken(String value, String field) {
        String v = requireText(value, field);
        if (!v.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")) throw invalid(field, "标识格式无效");
        return v;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw invalid(field, "不能为空");
        return value.strip();
    }

    private static V2Exception invalid(String field, String message) {
        return V2Exception.invalidInput(message, "/" + field);
    }
}
