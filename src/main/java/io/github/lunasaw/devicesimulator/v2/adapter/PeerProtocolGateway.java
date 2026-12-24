package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.List;

/** Replaceable gateway SPI for local GB_UPPER, GB_LOWER, ONVIF_CLIENT runtime and discovery/queries. */
public interface PeerProtocolGateway {
    void startPeer(String peerId, String role, ObjectNode activeConfig, long generation);
    void stopPeer(String peerId, String role, long generation);
    DeviceProtocolGateway.RegistrationResult registerLowerBinding(String peerId, String bindingId, ObjectNode upper, long generation);
    void unregisterLowerBinding(String peerId, String bindingId, long generation);
    List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs);

    static PeerProtocolGateway defaultLocalGateway() {
        return new PeerProtocolGateway() {
            @Override public void startPeer(String peerId, String role, ObjectNode activeConfig, long generation) {}
            @Override public void stopPeer(String peerId, String role, long generation) {}
            @Override public DeviceProtocolGateway.RegistrationResult registerLowerBinding(String peerId, String bindingId, ObjectNode upper, long generation) {
                return new DeviceProtocolGateway.RegistrationResult("REGISTERED", "FRESH", null);
            }
            @Override public void unregisterLowerBinding(String peerId, String bindingId, long generation) {}
            @Override public List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs) {
                ObjectNode ep = StrictJson.obj()
                        .put("targetRef", "disc-" + targetRef)
                        .put("alias", "发现设备 (" + targetRef + ")")
                        .put("role", "ONVIF_DEVICE")
                        .put("address", "http://127.0.0.1:8080/onvif/device_service")
                        .put("reachable", true)
                        .put("authenticated", false)
                        .put("credentialReady", true)
                        .put("discoveredAt", StrictJson.nowUtc());
                ep.putArray("detectedProfiles").add("S");
                return List.of(ep);
            }
        };
    }
}
