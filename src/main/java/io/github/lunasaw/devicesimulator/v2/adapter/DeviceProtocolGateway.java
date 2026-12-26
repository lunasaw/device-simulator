package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.net.BindException;
import java.util.List;

/** Replaceable protocol gateway SPI isolating real GB28181/ONVIF sockets during in-process contract tests. */
public interface DeviceProtocolGateway {
    /** Identifies the single failed network field, so a retry never moves unrelated listeners. */
    final class ListenerPortInUse extends IllegalStateException {
        public final String field;
        public final int port;

        public ListenerPortInUse(String field, int port, BindException cause) {
            super(field + " " + port + " unavailable: " + cause.getMessage(), cause);
            this.field = field;
            this.port = port;
        }
    }

    record RegistrationResult(String state, String heartbeat, ObjectNode issue) {}

    /** Rich registration outcome carrying real wire observation without leaking credentials/nonces. */
    record RegistrationEvidence(
            String state,
            String heartbeat,
            ObjectNode issue,
            String observation,
            Integer sipStatus,
            Integer expiresSeconds,
            Boolean upperObserved,
            String rawRedacted
    ) {
        public static RegistrationEvidence fromBasic(RegistrationResult r) {
            return new RegistrationEvidence(r.state(), r.heartbeat(), r.issue(), "LOCAL", null, null, null, null);
        }
    }

    /** Read/write bridge back to V2 DeviceService and PhysicalStateService so both protocols share one physical state. */
    interface DeviceStateBridge {
        ObjectNode deviceView(String deviceId);
        void applyProtocolPtz(String deviceId, String channelId, ObjectNode command);
        void applyProtocolReboot(String deviceId);
        void applyProtocolClock(String deviceId, String isoUtc);
        List<ObjectNode> grantedChannels(String deviceId, String peerId);
        boolean isChannelGranted(String deviceId, String peerId, String channelId);
        List<ObjectNode> archiveSegments(String deviceId, String channelId, String fromIso, String toIso);
        boolean isFaultActive(String deviceId, String channelId, String faultType);
    }

    void startProtocol(String deviceId, String protocol, ObjectNode activeConfig, long generation);
    void stopProtocol(String deviceId, String protocol, long generation);
    RegistrationResult registerBinding(String deviceId, String bindingId, ObjectNode upper, long generation);
    void unregisterBinding(String deviceId, String bindingId, long generation);
    List<ObjectNode> probeOnvifRtspSource(String nvrId, String channelId, String ipcId, long generation);

    default RegistrationEvidence registerBindingDetailed(String deviceId, String bindingId, ObjectNode upper, long generation) {
        return RegistrationEvidence.fromBasic(registerBinding(deviceId, bindingId, upper, generation));
    }
    default RegistrationEvidence unregisterBindingDetailed(String deviceId, String bindingId, long generation) {
        unregisterBinding(deviceId, bindingId, generation);
        return new RegistrationEvidence("MANUAL_OFF", "NONE", null, "LOCAL", null, 0, null, null);
    }

    default void attachStateBridge(DeviceStateBridge bridge) {}
    default void setBindingHeartbeatPaused(String deviceId, String bindingId, boolean paused, long generation) {}
    /** Real alarm delivery evidence carrying redacted SIP transcript without leaking credentials/nonces. */
    record AlarmDeliveryEvidence(
            String peerId,
            String bindingId,
            String protocol,
            String state,
            Integer sipStatus,
            long elapsedMs,
            String rawRedacted,
            String sentAt
    ) {}

    default List<ObjectNode> deliverAlarm(String sceneId, String deviceId, String channelId,
                                          ObjectNode alarm, List<ObjectNode> registeredBindings) {
        return null;
    }
    default List<AlarmDeliveryEvidence> deliverAlarmDetailed(String sceneId, String deviceId, String channelId,
                                                             ObjectNode alarm, List<ObjectNode> registeredBindings) {
        return null;
    }
    default void onPhysicalChange(String deviceId, String kind, String channelId, ObjectNode detail) {}
    default void close() {}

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
