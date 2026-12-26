package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.DeviceService;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Test-only GB catalog responder. Resolve the application device service after adapter wiring. */
public class InProcessCatalogGateway implements PeerProtocolGateway {
    private final Supplier<DeviceService> devices;
    private final Map<String, Long> started = new ConcurrentHashMap<>();

    public InProcessCatalogGateway(Supplier<DeviceService> devices) {
        this.devices = devices;
    }

    @Override public void startPeer(String id, String role, ObjectNode config, long generation) {
        if ("GB_UPPER".equals(role)) started.put(id, generation);
    }
    @Override public void stopPeer(String id, String role, long generation) { started.remove(id, generation); }
    @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String id, String binding,
            ObjectNode upper, long generation) { throw new AssertionError("unexpected lower registration"); }
    @Override public void unregisterLowerBinding(String id, String binding, long generation) {}
    @Override public List<ObjectNode> discoverOnvif(String id, String targetRef, int timeoutMs) {
        throw new AssertionError("unexpected discovery");
    }

    protected boolean started(String id) { return started.containsKey(id); }

    @Override public QueryOutcome queryPeerDetailed(String scene, String upper, String id, String channel,
                                                    String protocol, String query, ObjectNode body) {
        if (!started(upper) || !"CATALOG".equals(query) || !"GB28181".equals(protocol)) return null;
        DeviceService service = devices.get();
        if (!service.hasRegisteredUpper(scene, id, upper)) return null;
        var entries = service.grantedChannelsForPeer(scene, id, upper).stream().map(row -> {
            String key = row.path("channelId").asText();
            ObjectNode entry = StrictJson.obj().put("name", key).put("sharedCode", row.path("gbId").asText());
            entry.putObject("target").put("kind", "CHANNEL").put("sceneId", scene).put("deviceId", id).put("id", key);
            return entry;
        }).toList();
        return QueryOutcome.ok(entries);
    }
}
