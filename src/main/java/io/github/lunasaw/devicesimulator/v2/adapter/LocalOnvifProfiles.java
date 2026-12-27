package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.ExternalOnvif;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.OnvifDeviceEndpoint;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.PeerEndpoint;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Confirmed local and external Media profiles, owned by one running client. Lookup performs no SOAP calls. */
final class LocalOnvifProfiles {
    record Binding(String channel, String stream, URI uri, OnvifClient.Profile profile) {
        String token() { return profile.token(); }

        boolean sameRoute(Binding other) {
            return other != null && channel.equals(other.channel) && token().equals(other.token()) && uri.equals(other.uri);
        }
    }

    /** Confirmed external ONVIF_DEVICE profile binding (scoped to scene + client gen + external peer revision). */
    record ExternalBinding(String channel, String stream, OnvifClient.Profile profile) {
        String token() { return profile.token(); }

        boolean sameToken(ExternalBinding other) {
            return other != null && channel.equals(other.channel) && token().equals(other.token());
        }
    }

    record ClassifiedError(String code, String message, boolean retryable, String next) {}

    private record Key(String scene, String device) {}

    private static final class Snapshot {
        final OnvifDeviceEndpoint endpoint;
        volatile List<Binding> entries = List.of();

        Snapshot(OnvifDeviceEndpoint endpoint) { this.endpoint = endpoint; }
    }

    private static final class ExternalSnapshot {
        final String peerId;
        final long revision;
        final URI soapUri;
        volatile List<ExternalBinding> entries = List.of();

        ExternalSnapshot(String peerId, long revision, URI soapUri) {
            this.peerId = peerId;
            this.revision = revision;
            this.soapUri = soapUri;
        }
    }

    private final LoopbackProtocolRegistry registry;
    private final PeerEndpoint client;
    private final String scene;
    private final Map<Key, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final Map<Key, ExternalSnapshot> externalSnapshots = new ConcurrentHashMap<>();

    LocalOnvifProfiles(LoopbackProtocolRegistry registry, PeerEndpoint client, String scene) {
        this.registry = registry;
        this.client = client;
        this.scene = scene;
    }

    boolean current(String sceneId, OnvifDeviceEndpoint ep) {
        return sceneId != null && (scene == null || scene.equals(sceneId)) && ep != null
                && !registry.isNetworkDown(ep.deviceId()) && allowedEndpoint(registry.policy(), ep)
                && registry.peer(client.peerId()) == client && registry.onvifDevice(ep.deviceId()) == ep;
    }

    void forget(OnvifDeviceEndpoint ep) {
        snapshots.values().removeIf(snapshot -> snapshot.endpoint == ep);
    }

    static boolean allowedEndpoint(DeploymentPolicy policy, OnvifDeviceEndpoint ep) {
        URI soap = ep.soapUri();
        return soap != null && ("http".equals(soap.getScheme()) || "https".equals(soap.getScheme()))
                && policy.isHostAllowed(soap.getHost()) && soap.getUserInfo() == null
                && soap.getRawQuery() == null && soap.getFragment() == null;
    }

    // Shared listeners have a different base path for each device. Keep the SDK's service under that base.
    static boolean sameDevice(OnvifDeviceEndpoint ep, URI service, String serviceName) {
        return ep.soapUri().equals(service) || ep.soapUri().resolve(serviceName).equals(service);
    }

    static boolean recordingServices(OnvifDeviceEndpoint ep, URI recording, URI search, URI replay) {
        return sameDevice(ep, recording, "recording_service") && sameDevice(ep, search, "search_service")
                && sameDevice(ep, replay, "replay_service");
    }

    // V2OnvifBridge appends a positive sequence number to the complete local channel identifier.
    static boolean ownsRecording(String channel, String token) {
        String prefix = channel + "-rec-";
        return token != null && token.startsWith(prefix) && token.substring(prefix.length()).matches("[1-9][0-9]*");
    }

    static boolean sameReplay(OnvifDeviceEndpoint ep, String channel, String token, URI replay) {
        var main = ep.mainRtspByChannel().get(channel);
        return main != null && main.resolve("replay-" + token).equals(replay);
    }

    boolean confirms(String sceneId, OnvifDeviceEndpoint ep, Binding selected) {
        return selected != null && confirmed(sceneId, ep).stream().anyMatch(selected::sameRoute);
    }

    List<Binding> confirmed(String sceneId, OnvifDeviceEndpoint ep) {
        if (!current(sceneId, ep)) return List.of();
        var snapshot = snapshots.get(new Key(sceneId, ep.deviceId()));
        return snapshot != null && snapshot.endpoint == ep ? snapshot.entries : List.of();
    }

    List<Binding> refresh(String sceneId, OnvifDeviceEndpoint ep, OnvifClient soap, OnvifClient.Credentials creds)
            throws IOException, InterruptedException {
        var key = new Key(sceneId, ep.deviceId());
        var snapshot = new Snapshot(ep);
        if (snapshots.compute(key, (ignored, previous) ->
                registry.onvifDevice(ep.deviceId()) == ep ? snapshot : previous) != snapshot) return List.of();
        URI service = soap.mediaService(ep.soapUri(), creds);
        if (!current(sceneId, ep) || !sameDevice(ep, service, "media_service")) return List.of();
        var entries = bind(registry.policy(), ep, soap.profiles(service, creds));
        // A failed refresh revokes the old mapping. A late reply only ever modifies its own snapshot.
        if (!current(sceneId, ep) || snapshots.get(key) != snapshot) return List.of();
        snapshot.entries = entries;
        return entries;
    }

    /** The local provider uses bare main/sub for its configured primary channel, never a map iteration order. */
    static List<Binding> bind(DeploymentPolicy policy, OnvifDeviceEndpoint ep, List<OnvifClient.Profile> profiles) {
        var bindings = new ArrayList<Binding>();
        var tokens = new HashSet<String>();
        for (var profile : profiles) {
            String token = profile.token();
            if (token == null || token.isBlank() || !tokens.add(token)) return List.of();
            int separator = Math.max(token.lastIndexOf('_'), token.lastIndexOf('-'));
            String channel = separator < 0 ? ep.primaryChannel() : token.substring(0, separator);
            if (channel == null || channel.isBlank()) return List.of();
            String suffix = token.substring(separator + 1);
            URI uri = switch (suffix) {
                case "main" -> ep.mainRtspByChannel().get(channel);
                case "sub" -> ep.subRtspByChannel().get(channel);
                default -> null;
            };
            if (uri == null || !"rtsp".equals(uri.getScheme()) || uri.getUserInfo() != null
                    || uri.getRawQuery() != null || uri.getFragment() != null || !policy.isHostAllowed(uri.getHost())) {
                return List.of();
            }
            bindings.add(new Binding(channel, "sub".equals(suffix) ? "SUB" : "MAIN", uri, profile));
        }
        return List.copyOf(bindings);
    }

    static Binding select(List<Binding> entries, String channel, JsonNode request) {
        if (channel == null || channel.isBlank()) return null;
        Binding found = null;
        for (var entry : entries) {
            if (!entry.channel().equals(channel)) continue;
            if (request != null && request.has("profileToken") && !entry.token().equals(request.get("profileToken").textValue())) continue;
            if (request != null && request.has("stream") && !entry.stream().equals(request.get("stream").textValue())) continue;
            if (found != null) return null;
            found = entry;
        }
        return found;
    }

    // ==================== External ONVIF_DEVICE (C7b) Per-Hop Policy & Profile Binding ====================

    PeerEndpoint client() { return client; }

    static boolean allowedExternalUri(DeploymentPolicy policy, URI uri) {
        if (uri == null || policy == null) return false;
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
        String host = uri.getHost();
        if (host == null || !policy.isHostAllowed(host)) return false;
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
        int port = uri.getPort();
        if (port == 0 || port > 65535) return false;
        String path = uri.getRawPath();
        return path == null || !path.contains("..");
    }

    static boolean allowedServiceUri(DeploymentPolicy policy, URI deviceSoapUri, URI serviceUri) {
        if (!allowedExternalUri(policy, deviceSoapUri) || !allowedExternalUri(policy, serviceUri)) return false;
        if (!deviceSoapUri.getHost().equalsIgnoreCase(serviceUri.getHost())) return false;
        if ("https".equalsIgnoreCase(deviceSoapUri.getScheme()) && !"https".equalsIgnoreCase(serviceUri.getScheme())) {
            return false;
        }
        return true;
    }

    static boolean allowedRtspUri(DeploymentPolicy policy, URI deviceSoapUri, URI rtspUri) {
        if (rtspUri == null || policy == null || deviceSoapUri == null) return false;
        if (!"rtsp".equalsIgnoreCase(rtspUri.getScheme())) return false;
        String host = rtspUri.getHost();
        if (host == null || !policy.isHostAllowed(host)) return false;
        if (!deviceSoapUri.getHost().equalsIgnoreCase(host)) return false;
        if (rtspUri.getRawUserInfo() != null || rtspUri.getRawFragment() != null) return false;
        int port = rtspUri.getPort();
        return port != 0 && port <= 65535;
    }

    boolean currentExternal(String sceneId, ExternalOnvif ep) {
        if (sceneId == null || (scene != null && !scene.equals(sceneId)) || ep == null) return false;
        if (!allowedExternalUri(registry.policy(), ep.soapUri())) return false;
        if (registry.peer(client.peerId()) != client) return false;
        ExternalOnvif live;
        try {
            live = registry.resolveExternalOnvif(sceneId, ep.peerId());
        } catch (RuntimeException denied) {
            return false;
        }
        return live != null && live.revision() == ep.revision() && ep.soapUri().equals(live.soapUri());
    }

    List<ExternalBinding> confirmedExternal(String sceneId, ExternalOnvif ep) {
        if (!currentExternal(sceneId, ep)) return List.of();
        var snapshot = externalSnapshots.get(new Key(sceneId, ep.peerId()));
        if (snapshot == null || snapshot.revision != ep.revision() || !snapshot.soapUri.equals(ep.soapUri())) {
            return List.of();
        }
        return snapshot.entries;
    }

    boolean confirmsExternal(String sceneId, ExternalOnvif ep, ExternalBinding selected) {
        return selected != null && confirmedExternal(sceneId, ep).stream().anyMatch(selected::sameToken);
    }

    List<ExternalBinding> refreshExternal(String sceneId, ExternalOnvif ep, OnvifClient soap, OnvifClient.Credentials creds)
            throws IOException, InterruptedException {
        if (!allowedExternalUri(registry.policy(), ep.soapUri())) {
            throw V2Exception.targetDenied("外部 ONVIF 设备地址未获部署授权");
        }
        var key = new Key(sceneId, ep.peerId());
        var snapshot = new ExternalSnapshot(ep.peerId(), ep.revision(), ep.soapUri());
        externalSnapshots.put(key, snapshot);
        URI mediaUri = soap.mediaService(ep.soapUri(), creds);
        if (!allowedServiceUri(registry.policy(), ep.soapUri(), mediaUri)) {
            throw V2Exception.targetDenied("ONVIF 媒体服务地址未获部署授权或发生跨主机跳转");
        }
        if (!currentExternal(sceneId, ep)) return List.of();
        var entries = bindExternal(soap.profiles(mediaUri, creds));
        if (!currentExternal(sceneId, ep) || externalSnapshots.get(key) != snapshot) return List.of();
        snapshot.entries = entries;
        return entries;
    }

    static List<ExternalBinding> bindExternal(List<OnvifClient.Profile> profiles) {
        if (profiles == null || profiles.isEmpty()) return List.of();
        var bindings = new ArrayList<ExternalBinding>();
        var tokens = new HashSet<String>();
        for (var profile : profiles) {
            String token = profile.token();
            if (token == null || token.isBlank() || !token.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}")
                    || !tokens.add(token)) {
                return List.of();
            }
            String lower = token.toLowerCase(java.util.Locale.ROOT);
            String stream = (lower.equals("sub") || lower.endsWith("_sub") || lower.endsWith("-sub")) ? "SUB" : "MAIN";
            bindings.add(new ExternalBinding(token, stream, profile));
        }
        return List.copyOf(bindings);
    }

    static ExternalBinding selectExternal(List<ExternalBinding> entries, String channel, JsonNode request) {
        if (channel == null || channel.isBlank()) return null;
        String requestedToken = request != null && request.has("profileToken")
                ? request.path("profileToken").asText(null) : null;
        ExternalBinding found = null;
        for (var entry : entries) {
            if (!entry.channel().equals(channel)) continue;
            if (requestedToken != null && !entry.token().equals(requestedToken)) continue;
            if (found != null) return null;
            found = entry;
        }
        return found;
    }

    /** Classifies ONVIF SOAP/HTTP/SDK failures without ever echoing raw credentials or private messages. */
    static ClassifiedError classifyOnvifError(Throwable ex, String action) {
        if (ex instanceof V2Exception v2) {
            return new ClassifiedError(v2.code, v2.getMessage(), v2.retryable, v2.next);
        }
        if (ex instanceof OnvifClient.OnvifException oe) {
            int status = oe.status();
            String msg = oe.getMessage() == null ? "" : oe.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (status == 401 || status == 403 || msg.contains("authentication denied")) {
                return new ClassifiedError("AUTH_FAILED", "ONVIF " + action + " 认证失败",
                        false, "核对 ONVIF 凭据与设备认证设置");
            }
            if ((status >= 300 && status < 400) || msg.contains("redirect")
                    || msg.contains("different host") || msg.contains("cross-host") || msg.contains("downgrade")) {
                return new ClassifiedError("TARGET_DENIED", "ONVIF " + action + " 返回未获授权的目标地址或非法重定向",
                        false, "核对设备服务地址与部署允许访问范围");
            }
            if (status == 400 || status == 500 || status >= 400) {
                return new ClassifiedError("PEER_REJECTED", "ONVIF " + action + " 返回 SOAP Fault 或被对端拒绝",
                        false, "核对设备 ONVIF 服务能力、Profile token 与请求参数");
            }
            return new ClassifiedError("PEER_REJECTED", "ONVIF " + action + " 响应异常或被对端拒绝",
                    false, "核对设备 ONVIF 服务响应与命名空间");
        }
        if (ex instanceof HttpTimeoutException || ex instanceof SocketTimeoutException) {
            return new ClassifiedError("TIMEOUT", "ONVIF " + action + " 请求超时",
                    true, "检查设备网络连通性与响应超时设置");
        }
        return new ClassifiedError("UNREACHABLE", "ONVIF " + action + " 失败",
                true, "检查 ONVIF 服务状态与认证凭据后重试");
    }
}
