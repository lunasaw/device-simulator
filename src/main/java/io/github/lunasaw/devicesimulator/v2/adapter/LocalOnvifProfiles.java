package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.OnvifDeviceEndpoint;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.PeerEndpoint;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.OnvifClient;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Confirmed local Media profiles, owned by one running client. Lookup performs no SOAP calls. */
final class LocalOnvifProfiles {
    record Binding(String channel, String stream, URI uri, OnvifClient.Profile profile) {
        String token() { return profile.token(); }

        boolean sameRoute(Binding other) {
            return other != null && channel.equals(other.channel) && token().equals(other.token()) && uri.equals(other.uri);
        }
    }

    private record Key(String scene, String device) {}

    private static final class Snapshot {
        final OnvifDeviceEndpoint endpoint;
        volatile List<Binding> entries = List.of();

        Snapshot(OnvifDeviceEndpoint endpoint) { this.endpoint = endpoint; }
    }

    private final LoopbackProtocolRegistry registry;
    private final PeerEndpoint client;
    private final String scene;
    private final Map<Key, Snapshot> snapshots = new ConcurrentHashMap<>();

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
}
