package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.Ipv4Literal;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Replaceable HTTP boundary wrapper for optional ZLMediaKit (ZLM) GB28181 RTP server APIs.
 * Strictly follows docs/contracts/product-v1/rc4-wire/media.md:
 * - POST application/x-www-form-urlencoded to /index/api/* (secret ONLY in form body, NEVER in URL or logs)
 * - Strict HTTP 2xx + valid JSON + top-level integer code == 0 + required field checks
 * - Per-session stream_id ownership & generation fencing (never closes foreign streams or accepts stale hooks)
 */
public final class ZlmMediaBridge {
    public static final String VHOST = "__defaultVhost__";
    public static final String APP = "rtp";
    public static final String DEFAULT_SCHEMA = "rtsp";

    public static final int TCP_MODE_UDP = 0;
    public static final int TCP_MODE_PASSIVE = 1;
    public static final int TCP_MODE_ACTIVE = 2;

    public enum ErrorKind {
        NONE,
        AUTH_FAILED,
        DUPLICATE_OR_INVALID_ARG,
        EXCEPTION,
        NOT_FOUND,
        BUSINESS_FAILED,
        HTTP_ERROR,
        INVALID_RESPONSE,
        TIMEOUT,
        UNREACHABLE,
        TARGET_DENIED
    }

    public record ZlmConfig(
            URI apiBaseUri,
            @com.fasterxml.jackson.annotation.JsonIgnore String secret,
            String mediaIp,
            int httpTimeoutMs,
            int connectTimeoutMs,
            String mediaServerId
    ) {
        public ZlmConfig {
            Objects.requireNonNull(apiBaseUri, "apiBaseUri");
            Objects.requireNonNull(secret, "secret");
            Objects.requireNonNull(mediaIp, "mediaIp");
            httpTimeoutMs = Math.max(100, Math.min(httpTimeoutMs, 30_000));
            connectTimeoutMs = Math.max(100, Math.min(connectTimeoutMs, 30_000));
            mediaServerId = (mediaServerId == null || mediaServerId.isBlank()) ? null : mediaServerId.strip();
        }

        @Override
        public String toString() {
            return "ZlmConfig[apiBaseUri=" + apiBaseUri + ", mediaIp=" + mediaIp + ", secret=REDACTED]";
        }
    }

    public record OwnedStream(
            String instanceId,
            String runId,
            String sceneId,
            String sessionId,
            long generation,
            String vhost,
            String app,
            String streamId,
            int tcpMode,
            int allocatedPort,
            long ssrc,
            String mediaServerId
    ) {}

    public record OpenResult(
            boolean ok,
            OwnedStream ownedStream,
            int zlmCode,
            ErrorKind errorKind,
            String ds2Code,
            String safeMessage
    ) {}

    public record ConnectResult(
            boolean ok,
            int zlmCode,
            ErrorKind errorKind,
            String ds2Code,
            String safeMessage
    ) {}

    public record CloseResult(
            boolean released,
            int hit,
            boolean verifiedViaList,
            int zlmCode,
            ErrorKind errorKind,
            String ds2Code,
            String safeMessage
    ) {}

    public record RtpInfo(
            boolean ok,
            boolean exist,
            String localIp,
            int localPort,
            String peerIp,
            int peerPort,
            String identifier,
            int zlmCode,
            ErrorKind errorKind,
            String safeMessage
    ) {}

    public record TrackInfo(
            int codecType,
            int codecId,
            String codecName,
            boolean ready,
            long frames,
            long durationMs,
            int width,
            int height,
            long keyFrames,
            double fps
    ) {}

    public record MediaInfo(
            boolean ok,
            String vhost,
            String app,
            String stream,
            String schema,
            int readerCount,
            int totalReaderCount,
            long bytesSpeed,
            long totalBytes,
            String originPeerIp,
            int originPeerPort,
            String originLocalIp,
            int originLocalPort,
            String originIdentifier,
            List<TrackInfo> tracks,
            int zlmCode,
            ErrorKind errorKind,
            String safeMessage
    ) {
        public long totalTrackFrames() {
            long total = 0;
            for (TrackInfo t : tracks) {
                if (t.frames() > 0) total += t.frames();
            }
            return total;
        }

        public boolean hasReadyTrack() {
            for (TrackInfo t : tracks) {
                if (t.ready() && t.frames() > 0) return true;
            }
            return false;
        }

        public String primaryCodecName() {
            for (TrackInfo t : tracks) {
                if (t.codecName() != null && !t.codecName().isBlank()) return t.codecName();
            }
            return "PS";
        }
    }

    public record RtpServerEntry(
            String vhost,
            String app,
            String streamId,
            int port,
            long ssrc,
            int tcpMode,
            int onlyTrack
    ) {}

    public record ListResult(
            boolean ok,
            List<RtpServerEntry> entries,
            int zlmCode,
            ErrorKind errorKind,
            String safeMessage
    ) {}

    public record HookResult(
            boolean matched,
            String sessionId,
            String streamId,
            String reason
    ) {}

    public record HookEvent(
            String type,
            String mediaServerId,
            long hookIndex,
            boolean regist,
            String streamKey,
            long bytesSpeed,
            long totalBytes,
            List<TrackInfo> tracks
    ) {}

    private final DeploymentPolicy policy;
    private final Map<String, OwnedStream> ownedByStreamId = new ConcurrentHashMap<>();
    private final Map<String, OwnedStream> ownedBySessionId = new ConcurrentHashMap<>();
    private final Map<String, BiConsumer<OwnedStream, HookEvent>> hookListeners = new ConcurrentHashMap<>();
    private final HttpClient httpClient;

    public ZlmMediaBridge(DeploymentPolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public static ZlmConfig resolveConfig(DeploymentPolicy policy, Properties props) {
        Objects.requireNonNull(policy, "policy");
        Properties safe = props == null ? new Properties() : props;
        String apiUrl = safe.getProperty("v2.zlm.apiUrl");
        String secret = safe.getProperty("v2.zlm.secret");
        String mediaIp = safe.getProperty("v2.zlm.mediaIp");
        URI validated = policy.validateZlmDeployment(apiUrl, secret, mediaIp);
        int httpTimeout = parsePositiveInt(safe.getProperty("v2.zlm.httpTimeoutMs"), 2000);
        int connectTimeout = parsePositiveInt(safe.getProperty("v2.zlm.connectTimeoutMs"), httpTimeout);
        String nodeId = safe.getProperty("v2.zlm.mediaServerId", safe.getProperty("v2.zlm.nodeId"));
        return new ZlmConfig(validated, secret, mediaIp.strip(), httpTimeout, connectTimeout, nodeId);
    }

    /** Unique deterministic stream_id bound to (instanceId, runId, sceneId, sessionId, generation), <= 96 chars. */
    public static String buildStreamId(String instanceId, String runId, String sceneId, String sessionId, long generation) {
        String inst = sanitizeIdPart(instanceId, "i1");
        String run = sanitizeIdPart(runId, "r1");
        String scene = sanitizeIdPart(sceneId, "s1");
        String sess = sanitizeIdPart(sessionId, "m1");
        long gen = Math.max(1L, generation);
        String candidate = inst + "-" + run + "-" + scene + "-" + sess + "-g" + gen;
        if (candidate.length() <= 96 && candidate.matches("^[A-Za-z0-9][A-Za-z0-9_.:-]*$")) {
            return candidate;
        }
        String suffix = "-" + StrictJson.sha256Hex(instanceId + "|" + runId + "|" + sceneId + "|" + sessionId + "|" + gen).substring(0, 16)
                + "-g" + gen;
        int maxPrefix = Math.max(1, 96 - suffix.length());
        String prefix = candidate.substring(0, Math.min(candidate.length(), maxPrefix));
        while (prefix.endsWith("-")) prefix = prefix.substring(0, prefix.length() - 1);
        if (prefix.isEmpty() || !Character.isLetterOrDigit(prefix.charAt(0))) prefix = "z" + prefix;
        return prefix + suffix;
    }

    public int ownedStreamCount() {
        return ownedByStreamId.size();
    }

    public OwnedStream ownedStreamForSession(String sessionId) {
        return sessionId == null ? null : ownedBySessionId.get(sessionId);
    }

    public void registerHookListener(OwnedStream owned, BiConsumer<OwnedStream, HookEvent> listener) {
        if (owned != null && listener != null) {
            hookListeners.put(owned.streamId(), listener);
        }
    }

    public void unregisterHookListener(OwnedStream owned) {
        if (owned != null) {
            hookListeners.remove(owned.streamId());
        }
    }

    public OpenResult openRtpServer(ZlmConfig config, String instanceId, String runId, String sceneId,
                                    String sessionId, long generation, String streamId,
                                    int tcpMode, String localIp, long ssrc) {
        if (tcpMode < TCP_MODE_UDP || tcpMode > TCP_MODE_ACTIVE) {
            return new OpenResult(false, null, -300, ErrorKind.DUPLICATE_OR_INVALID_ARG,
                    "UNSUPPORTED", "不支持的 ZLM tcp_mode=" + tcpMode);
        }
        if (localIp == null || "0.0.0.0".equals(localIp) || !Ipv4Literal.matches(localIp) || !policy.isHostAllowed(localIp)) {
            return new OpenResult(false, null, 0, ErrorKind.TARGET_DENIED,
                    "TARGET_DENIED", "ZLM 本地绑定媒体地址未获部署授权");
        }
        if (ownedByStreamId.containsKey(streamId)) {
            // Never overwrite or close an existing stream on key collision.
            return new OpenResult(false, null, -300, ErrorKind.DUPLICATE_OR_INVALID_ARG,
                    "RESOURCE_CONFLICT", "ZLM stream_id 已被本实例其他会话占用");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());
        form.put("vhost", VHOST);
        form.put("app", APP);
        form.put("stream_id", streamId);
        form.put("port", "0");
        form.put("tcp_mode", Integer.toString(tcpMode));
        form.put("local_ip", localIp);
        if (ssrc > 0) form.put("ssrc", Long.toString(ssrc));

        RawCall call = postForm(config, "/index/api/openRtpServer", form, config.httpTimeoutMs());
        if (!call.ok()) {
            String ds2Code = call.zlmCode() == -300 ? "RESOURCE_CONFLICT" : mapDs2Code(call.errorKind());
            return new OpenResult(false, null, call.zlmCode(), call.errorKind(), ds2Code, call.safeMessage());
        }
        JsonNode portNode = call.body().get("port");
        if (portNode == null || !portNode.isIntegralNumber()) {
            return new OpenResult(false, null, 0, ErrorKind.INVALID_RESPONSE,
                    "PEER_REJECTED", "ZLM openRtpServer 缺少有效整数端口 port");
        }
        int port = portNode.asInt(-1);
        if (port < 1 || port > 65535) {
            return new OpenResult(false, null, 0, ErrorKind.INVALID_RESPONSE,
                    "PEER_REJECTED", "ZLM openRtpServer 返回非法端口");
        }
        OwnedStream owned = new OwnedStream(instanceId, runId, sceneId, sessionId, generation,
                VHOST, APP, streamId, tcpMode, port, ssrc, config.mediaServerId());
        ownedByStreamId.put(streamId, owned);
        ownedBySessionId.put(sessionId, owned);
        return new OpenResult(true, owned, 0, ErrorKind.NONE, null, "ZLM openRtpServer 成功 (port=" + port + ")");
    }

    /** Active TCP connect. Strictly restricted to tcpMode == 2 and re-authorized dstUrl/dstPort. */
    public ConnectResult connectRtpServer(ZlmConfig config, OwnedStream owned, String dstUrl, int dstPort) {
        if (owned == null || owned.tcpMode() != TCP_MODE_ACTIVE) {
            return new ConnectResult(false, -300, ErrorKind.DUPLICATE_OR_INVALID_ARG,
                    "UNSUPPORTED", "仅 TCP_ACTIVE (tcp_mode=2) 模式允许调用 connectRtpServer");
        }
        if (ownedByStreamId.get(owned.streamId()) != owned) {
            return new ConnectResult(false, -1, ErrorKind.BUSINESS_FAILED,
                    "PRECONDITION", "connectRtpServer 目标流不属于当前活跃会话");
        }
        if (dstUrl == null || dstUrl.isBlank() || "0.0.0.0".equals(dstUrl.strip())
                || !Ipv4Literal.matches(dstUrl.strip()) || !policy.isHostAllowed(dstUrl.strip())) {
            return new ConnectResult(false, 0, ErrorKind.TARGET_DENIED,
                    "TARGET_DENIED", "主动连接目标地址未获部署授权");
        }
        if (dstPort < 1 || dstPort > 65535) {
            return new ConnectResult(false, -300, ErrorKind.DUPLICATE_OR_INVALID_ARG,
                    "PEER_REJECTED", "主动连接目标端口无效");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());
        form.put("vhost", owned.vhost());
        form.put("app", owned.app());
        form.put("stream_id", owned.streamId());
        form.put("dst_url", dstUrl.strip());
        form.put("dst_port", Integer.toString(dstPort));

        RawCall call = postForm(config, "/index/api/connectRtpServer", form, config.connectTimeoutMs());
        if (!call.ok()) {
            return new ConnectResult(false, call.zlmCode(), call.errorKind(), mapDs2Code(call.errorKind()), call.safeMessage());
        }
        return new ConnectResult(true, 0, ErrorKind.NONE, null, "ZLM connectRtpServer 成功");
    }

    /** Closes ONLY the caller's owned stream. When hit==0, verifies release via listRtpServer before confirming. */
    public CloseResult closeRtpServer(ZlmConfig config, OwnedStream owned) {
        if (owned == null) {
            return new CloseResult(true, 0, false, 0, ErrorKind.NONE, null, "无 ZLM 流租约");
        }
        if (ownedByStreamId.get(owned.streamId()) != owned) {
            return new CloseResult(false, 0, false, -1, ErrorKind.BUSINESS_FAILED,
                    "RELEASE_PENDING", "流归属不匹配，拒绝误关其他会话流");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());
        form.put("vhost", owned.vhost());
        form.put("app", owned.app());
        form.put("stream_id", owned.streamId());

        RawCall call = postForm(config, "/index/api/closeRtpServer", form, config.httpTimeoutMs());
        if (!call.ok()) {
            return new CloseResult(false, 0, false, call.zlmCode(), call.errorKind(),
                    "RELEASE_PENDING", call.safeMessage());
        }
        JsonNode hitNode = call.body().get("hit");
        if (hitNode == null || !hitNode.isIntegralNumber()) {
            return new CloseResult(false, 0, false, 0, ErrorKind.INVALID_RESPONSE,
                    "RELEASE_PENDING", "ZLM closeRtpServer 缺少有效整数 hit");
        }
        int hit = hitNode.asInt(-1);
        if (hit == 1) {
            releaseOwnership(owned);
            return new CloseResult(true, 1, false, 0, ErrorKind.NONE, null, "ZLM closeRtpServer 命中并释放");
        }
        if (hit == 0) {
            ListResult listed = listRtpServer(config);
            if (!listed.ok()) {
                return new CloseResult(false, 0, true, listed.zlmCode(), listed.errorKind(),
                        "RELEASE_PENDING", "closeRtpServer 未命中且 listRtpServer 对账失败，留待重试");
            }
            boolean stillPresent = listed.entries().stream().anyMatch(e ->
                    owned.vhost().equals(e.vhost()) && owned.app().equals(e.app())
                            && (owned.streamId().equals(e.streamId())
                            || (owned.allocatedPort() > 0 && e.port() == owned.allocatedPort())));
            if (stillPresent) {
                return new CloseResult(false, 0, true, 0, ErrorKind.BUSINESS_FAILED,
                        "RELEASE_PENDING", "listRtpServer 显示该流或端口仍未释放，留待重试");
            }
            releaseOwnership(owned);
            return new CloseResult(true, 0, true, 0, ErrorKind.NONE, null, "closeRtpServer 未命中，经 listRtpServer 核实已释放");
        }
        return new CloseResult(false, hit, false, 0, ErrorKind.INVALID_RESPONSE,
                "RELEASE_PENDING", "ZLM closeRtpServer 返回非法 hit 值");
    }

    public RtpInfo getRtpInfo(ZlmConfig config, String streamId) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());
        form.put("vhost", VHOST);
        form.put("app", APP);
        form.put("stream_id", streamId);

        RawCall call = postForm(config, "/index/api/getRtpInfo", form, config.httpTimeoutMs());
        if (!call.ok()) {
            return new RtpInfo(false, false, null, 0, null, 0, null, call.zlmCode(), call.errorKind(), call.safeMessage());
        }
        JsonNode existNode = call.body().get("exist");
        if (existNode == null || !existNode.isBoolean()) {
            return new RtpInfo(false, false, null, 0, null, 0, null, 0, ErrorKind.INVALID_RESPONSE,
                    "ZLM getRtpInfo 缺少有效布尔字段 exist");
        }
        boolean exist = existNode.asBoolean();
        if (!exist) {
            return new RtpInfo(true, false, null, 0, null, 0, null, 0, ErrorKind.NONE, "exist=false");
        }
        ObjectNode root = call.body();
        return new RtpInfo(true, true,
                safeText(root.path("local_ip").asText(null), config.secret()),
                root.path("local_port").asInt(0),
                safeText(root.path("peer_ip").asText(null), config.secret()),
                root.path("peer_port").asInt(0),
                safeText(root.path("identifier").asText(null), config.secret()),
                0, ErrorKind.NONE, "exist=true");
    }

    public MediaInfo getMediaInfo(ZlmConfig config, String vhost, String app, String streamId, String schema) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());
        form.put("vhost", vhost == null || vhost.isBlank() ? VHOST : vhost);
        form.put("app", app == null || app.isBlank() ? APP : app);
        form.put("stream", streamId);
        form.put("schema", schema == null || schema.isBlank() ? DEFAULT_SCHEMA : schema);

        RawCall call = postForm(config, "/index/api/getMediaInfo", form, config.httpTimeoutMs());
        if (!call.ok()) {
            return new MediaInfo(false, VHOST, APP, streamId, DEFAULT_SCHEMA, 0, 0, 0, 0,
                    null, 0, null, 0, null, List.of(), call.zlmCode(), call.errorKind(), call.safeMessage());
        }
        ObjectNode root = call.body();
        JsonNode originSock = root.path("originSock");
        List<TrackInfo> tracks = parseTracks(root.path("tracks"), config.secret());
        return new MediaInfo(true,
                safeText(root.path("vhost").asText(VHOST), config.secret()),
                safeText(root.path("app").asText(APP), config.secret()),
                safeText(root.path("stream").asText(streamId), config.secret()),
                safeText(root.path("schema").asText(DEFAULT_SCHEMA), config.secret()),
                root.path("readerCount").asInt(0),
                root.path("totalReaderCount").asInt(0),
                Math.max(0L, root.path("bytesSpeed").asLong(0L)),
                Math.max(0L, root.path("totalBytes").asLong(0L)),
                originSock.isObject() ? safeText(originSock.path("peer_ip").asText(null), config.secret()) : null,
                originSock.isObject() ? originSock.path("peer_port").asInt(0) : 0,
                originSock.isObject() ? safeText(originSock.path("local_ip").asText(null), config.secret()) : null,
                originSock.isObject() ? originSock.path("local_port").asInt(0) : 0,
                originSock.isObject() ? safeText(originSock.path("identifier").asText(null), config.secret()) : null,
                tracks, 0, ErrorKind.NONE, "ok");
    }

    public ListResult listRtpServer(ZlmConfig config) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("secret", config.secret());

        RawCall call = postForm(config, "/index/api/listRtpServer", form, config.httpTimeoutMs());
        if (!call.ok()) {
            return new ListResult(false, List.of(), call.zlmCode(), call.errorKind(), call.safeMessage());
        }
        JsonNode data = call.body().get("data");
        if (data == null || data.isNull()) {
            return new ListResult(true, List.of(), 0, ErrorKind.NONE, "empty");
        }
        if (!data.isArray()) {
            return new ListResult(false, List.of(), 0, ErrorKind.INVALID_RESPONSE, "ZLM listRtpServer data 字段非数组");
        }
        List<RtpServerEntry> entries = new ArrayList<>();
        for (JsonNode item : data) {
            if (!item.isObject()) continue;
            entries.add(new RtpServerEntry(
                    item.path("vhost").asText(VHOST),
                    item.path("app").asText(APP),
                    item.path("stream_id").asText(""),
                    item.path("port").asInt(0),
                    item.path("ssrc").asLong(0L),
                    item.path("tcp_mode").asInt(0),
                    item.path("only_track").asInt(0)));
        }
        return new ListResult(true, List.copyOf(entries), 0, ErrorKind.NONE, "ok");
    }

    /**
     * Validates and dispatches ZLM hooks (on_stream_changed / on_rtp_server_timeout).
     * Strictly verifies node (mediaServerId), tuple (vhost, app, stream/stream_id), and active generation ownership.
     * Late hooks from prior generations (e.g. g6 when g7 is active) are ignored and NEVER close or mutate current sessions.
     */
    public HookResult handleHook(String type, ObjectNode payload) {
        if (type == null || payload == null) {
            return new HookResult(false, null, null, "INVALID_HOOK");
        }
        boolean streamChanged = "on_stream_changed".equals(type);
        boolean rtpTimeout = "on_rtp_server_timeout".equals(type);
        if (!streamChanged && !rtpTimeout) {
            return new HookResult(false, null, null, "UNSUPPORTED_HOOK_TYPE");
        }
        String vhost = payload.path("vhost").asText("");
        String app = payload.path("app").asText("");
        String mediaServerId = payload.path("mediaServerId").asText("");
        if (!VHOST.equals(vhost) || !APP.equals(app) || mediaServerId.isBlank()) {
            return new HookResult(false, null, null, "UNAPPROVED_TUPLE_OR_NODE");
        }
        String streamKey = streamChanged ? payload.path("stream").asText("") : payload.path("stream_id").asText("");
        if (streamKey.isBlank()) {
            return new HookResult(false, null, null, "MISSING_STREAM_KEY");
        }
        OwnedStream owned = ownedByStreamId.get(streamKey);
        if (owned == null || ownedBySessionId.get(owned.sessionId()) != owned) {
            return new HookResult(false, null, streamKey, "STALE_OR_UNKNOWN_STREAM");
        }
        if (owned.mediaServerId() != null && !owned.mediaServerId().equals(mediaServerId)) {
            return new HookResult(false, null, streamKey, "MEDIA_SERVER_MISMATCH");
        }
        if (rtpTimeout) {
            if (payload.has("local_port") && payload.path("local_port").asInt(-1) != owned.allocatedPort()) {
                return new HookResult(false, null, streamKey, "PORT_MISMATCH");
            }
            if (payload.has("tcp_mode") && payload.path("tcp_mode").asInt(-1) != owned.tcpMode()) {
                return new HookResult(false, null, streamKey, "TCP_MODE_MISMATCH");
            }
        }
        boolean regist = streamChanged && payload.path("regist").asBoolean(false);
        long hookIndex = payload.path("hook_index").asLong(0L);
        long bytesSpeed = streamChanged ? Math.max(0L, payload.path("bytesSpeed").asLong(0L)) : 0L;
        long totalBytes = streamChanged ? Math.max(0L, payload.path("totalBytes").asLong(0L)) : 0L;
        List<TrackInfo> tracks = streamChanged ? parseTracks(payload.path("tracks"), null) : List.of();
        HookEvent event = new HookEvent(type, mediaServerId, hookIndex, regist, streamKey, bytesSpeed, totalBytes, tracks);
        var listener = hookListeners.get(streamKey);
        if (listener != null) {
            listener.accept(owned, event);
        }
        return new HookResult(true, owned.sessionId(), streamKey, "ACCEPTED");
    }

    private void releaseOwnership(OwnedStream owned) {
        ownedByStreamId.remove(owned.streamId(), owned);
        ownedBySessionId.remove(owned.sessionId(), owned);
        hookListeners.remove(owned.streamId());
    }

    private record RawCall(boolean ok, ObjectNode body, int zlmCode, ErrorKind errorKind, String safeMessage) {}

    private RawCall postForm(ZlmConfig config, String apiPath, Map<String, String> form, int timeoutMs) {
        String base = config.apiBaseUri().toASCIIString().replaceFirst("/+$", "");
        URI endpoint = URI.create(base + apiPath);
        String encodedBody = encodeForm(form);
        HttpRequest req = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMillis(Math.max(100, timeoutMs)))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encodedBody, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp;
        try {
            resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException ex) {
            return new RawCall(false, null, 0, ErrorKind.TIMEOUT, "ZLM API 请求超时 (" + apiPath + ")");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new RawCall(false, null, 0, ErrorKind.UNREACHABLE, "ZLM API 请求被中断 (" + apiPath + ")");
        } catch (IOException | RuntimeException ex) {
            return new RawCall(false, null, 0, ErrorKind.UNREACHABLE, "ZLM API 不可达 (" + apiPath + ")");
        }

        int status = resp.statusCode();
        if (status < 200 || status >= 300) {
            ErrorKind kind = (status == 401 || status == 403) ? ErrorKind.AUTH_FAILED : ErrorKind.HTTP_ERROR;
            return new RawCall(false, null, 0, kind, "ZLM API 返回非 2xx HTTP 状态 (" + status + ")");
        }
        String rawBody = resp.body();
        if (rawBody == null || rawBody.isBlank()) {
            return new RawCall(false, null, 0, ErrorKind.INVALID_RESPONSE, "ZLM API 返回空响应体");
        }
        JsonNode parsed;
        try {
            parsed = StrictJson.MAPPER.readTree(rawBody);
        } catch (Exception ex) {
            return new RawCall(false, null, 0, ErrorKind.INVALID_RESPONSE, "ZLM API 返回非法 JSON");
        }
        if (!(parsed instanceof ObjectNode obj)) {
            return new RawCall(false, null, 0, ErrorKind.INVALID_RESPONSE, "ZLM API 响应体不是 JSON 对象");
        }
        JsonNode codeNode = obj.get("code");
        if (codeNode == null || !codeNode.isIntegralNumber()) {
            return new RawCall(false, null, 0, ErrorKind.INVALID_RESPONSE, "ZLM API 响应缺少有效整数 code");
        }
        int code = codeNode.asInt();
        if (code == 0) {
            return new RawCall(true, obj, 0, ErrorKind.NONE, "ok");
        }
        return switch (code) {
            case -100 -> new RawCall(false, obj, code, ErrorKind.AUTH_FAILED, "ZLM API 认证失败 (code=-100)");
            case -300 -> new RawCall(false, obj, code, ErrorKind.DUPLICATE_OR_INVALID_ARG, "ZLM API 参数无效或流标识重复 (code=-300)");
            case -400 -> new RawCall(false, obj, code, ErrorKind.EXCEPTION, "ZLM API 服务异常 (code=-400)");
            case -500 -> new RawCall(false, obj, code, ErrorKind.NOT_FOUND, "ZLM 查无媒体流 (code=-500)");
            default -> new RawCall(false, obj, code, ErrorKind.BUSINESS_FAILED, "ZLM API 业务失败 (code=" + code + ")");
        };
    }

    private static List<TrackInfo> parseTracks(JsonNode tracksNode, String secret) {
        if (tracksNode == null || !tracksNode.isArray()) return List.of();
        List<TrackInfo> out = new ArrayList<>();
        for (JsonNode t : tracksNode) {
            if (!t.isObject()) continue;
            out.add(new TrackInfo(
                    t.path("codec_type").asInt(-1),
                    t.path("codec_id").asInt(-1),
                    safeText(t.path("codec_id_name").asText(""), secret),
                    t.path("ready").asBoolean(false),
                    Math.max(0L, t.path("frames").asLong(0L)),
                    Math.max(0L, t.path("duration").asLong(0L)),
                    Math.max(0, t.path("width").asInt(0)),
                    Math.max(0, t.path("height").asInt(0)),
                    Math.max(0L, t.path("key_frames").asLong(0L)),
                    Math.max(0.0, t.path("fps").asDouble(0.0))));
        }
        return List.copyOf(out);
    }

    public static String mapDs2Code(ErrorKind kind) {
        return switch (kind) {
            case AUTH_FAILED -> "AUTH_FAILED";
            case TARGET_DENIED -> "TARGET_DENIED";
            case TIMEOUT -> "TIMEOUT";
            case UNREACHABLE -> "UNREACHABLE";
            case NOT_FOUND -> "NOT_FOUND";
            case DUPLICATE_OR_INVALID_ARG -> "INVALID_INPUT";
            default -> "PEER_REJECTED";
        };
    }

    private static String encodeForm(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (var entry : params.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(entry.getValue() == null ? "" : entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    public static String sanitize(String raw, String secret) {
        if (raw == null) return null;
        String s = raw;
        if (secret != null && !secret.isEmpty()) {
            s = s.replace(secret, "REDACTED");
            String enc = URLEncoder.encode(secret, StandardCharsets.UTF_8);
            if (!enc.equals(secret)) s = s.replace(enc, "REDACTED");
        }
        return Redaction.text(s);
    }

    private static String safeText(String raw, String secret) {
        if (raw == null) return null;
        String clean = sanitize(raw, secret);
        return clean.length() > 256 ? clean.substring(0, 256) : clean;
    }

    private static String sanitizeIdPart(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String cleaned = raw.strip().replaceAll("[^A-Za-z0-9_.:-]", "");
        if (cleaned.isEmpty() || !Character.isLetterOrDigit(cleaned.charAt(0))) {
            return fallback;
        }
        return cleaned;
    }

    private static int parsePositiveInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int val = Integer.parseInt(raw.strip());
            return val > 0 ? val : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
