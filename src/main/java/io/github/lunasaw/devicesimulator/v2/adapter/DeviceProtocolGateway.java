package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.List;

/** Replaceable protocol gateway SPI isolating real GB28181/ONVIF sockets during in-process contract tests. */
public interface DeviceProtocolGateway {
    record RegistrationResult(String state, String heartbeat, ObjectNode issue) {}

    void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long generation);
    void stopProtocol(String deviceId, String protocol, long generation);
    RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long generation);
    void unregisterBinding(String deviceId, String bindingId, long generation);
    List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long generation);

    static DeviceProtocolGateway defaultLocalGateway() {
        return new DeviceProtocolGateway() {
            @Override public void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long generation) {}
            @Override public void stopProtocol(String deviceId, String protocol, long generation) {}
            @Override public RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long generation) {
                return new RegistrationResult("REGISTERED", "FRESH", null);
            }
            @Override public void unregisterBinding(String deviceId, String bindingId, long generation) {}
            @Override public List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long generation) {
                return List.of(
                        StrictJson.obj().put("phase", "DISCOVERY").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "AUTH").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "PROFILE").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "STREAM_URI").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "SETUP").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "FIRST_PACKET").put("state", "SUCCEEDED"),
                        StrictJson.obj().put("phase", "DECODE").put("state", "SUCCEEDED"));
            }
        };
    }
}
