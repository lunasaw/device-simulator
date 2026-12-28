package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.net.BindException;
import java.util.List;
import java.util.function.BooleanSupplier;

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

    /** Inbound SIP INVITE accepted into NEGOTIATING (pre-ACK). */
    record InboundInviteEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String dialogKey,
            String callId,
            String fromTag,
            String toTag,
            String channelId,
            String channelGbId,
            String mediaType,
            String stream,
            String transport,
            boolean signalOnly,
            long ssrc,
            String remoteHost,
            int remotePort,
            String mediaHost,
            int mediaPort,
            boolean reverse,
            String rawRedacted
    ) {}

    /** Inbound SIP ACK confirming dialog -> ACTIVE and starting real media sending. */
    record InboundAckEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String dialogKey,
            String callId,
            String fromTag,
            String toTag,
            String channelId,
            String rawRedacted
    ) {}

    /** Real sender packet/byte counters measured on outbound RTP sends of an inbound dialog. */
    record InboundSenderStats(
            String deviceId,
            String dialogKey,
            long deviceGeneration,
            long sentPackets,
            long sentBytes,
            long elapsedMs
    ) {}

    /** PCMA decoded at the simulated device. No audio samples are retained. */
    record InboundAudioStats(String deviceId, String dialogKey, long deviceGeneration,
                             long packets, long bytes, long elapsedMs, double levelDbfs) {}

    /** Inbound SIP CANCEL (early in NEGOTIATING) or ACK timeout ending reservation. */
    record InboundCancelEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String dialogKey,
            String callId,
            String reason,
            String rawRedacted
    ) {}

    /** Inbound SIP BYE or local teardown (UNREGISTER / DEVICE_STOPPED / REVOKED / TEARDOWN) ending dialog. */
    record InboundByeEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String dialogKey,
            String callId,
            boolean remoteInitiated,
            String reason,
            long sentPackets,
            long sentBytes,
            long elapsedMs,
            String rawRedacted
    ) {}

    /** Verified inbound SIP MESSAGE (Query / Control) from an authorized registered binding. */
    record InboundMessageEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String root,
            String cmdType,
            String sn,
            String targetGbId,
            String channelId,
            int sipStatus,
            String remoteHost,
            int remotePort,
            String rawRedacted
    ) {}

    /** Verified inbound SIP SUBSCRIBE from an authorized registered binding. */
    record InboundSubscribeEvent(
            String deviceId,
            String bindingId,
            String peerId,
            long deviceGeneration,
            boolean externalUpper,
            String callId,
            String eventType,
            int expiresSeconds,
            int sipStatus,
            String remoteHost,
            int remotePort,
            String rawRedacted
    ) {}

    /** Real inbound ONVIF SOAP / Discovery request observed at a local ONVIF device runtime (C8). */
    record InboundOnvifSoapEvent(
            String deviceId,
            long deviceGeneration,
            String service,
            String operation,
            boolean success,
            int httpStatus,
            String channelId
    ) {}

    /** Real inbound RTSP signaling event observed at a local ONVIF device RTSP server (C8). */
    record InboundRtspEvent(
            String deviceId,
            long deviceGeneration,
            String channelId,
            String role,
            String rtspSession,
            String method,
            String transport,
            int rtspStatus,
            String remoteHost,
            int remotePort
    ) {}

    /** Inbound RTSP PLAY started real outbound RTP media sending to an external reader (C8). */
    record InboundRtspPlayEvent(
            String deviceId,
            long deviceGeneration,
            String channelId,
            String role,
            String rtspSession,
            String transport,
            long ssrc,
            String remoteHost,
            int remotePort
    ) {}

    /** Real outbound RTP sender counters for an active external RTSP reader (C8). */
    record InboundRtspSenderStats(
            String deviceId,
            long deviceGeneration,
            String rtspSession,
            long sentPackets,
            long sentBytes,
            long elapsedMs
    ) {}

    /** External RTSP reader released via TEARDOWN, disconnect, lease expiry, or device/local stop (C8). */
    record InboundRtspReleaseEvent(
            String deviceId,
            long deviceGeneration,
            String channelId,
            String rtspSession,
            boolean remoteInitiated,
            String reason,
            long sentPackets,
            long sentBytes,
            long elapsedMs
    ) {}

    /** Read/write bridge back to V2 DeviceService and PhysicalStateService so both protocols share one physical state. */
    interface DeviceStateBridge {
        ObjectNode deviceView(String deviceId);
        void applyProtocolPtz(String deviceId, String channelId, ObjectNode command);
        void applyProtocolReboot(String deviceId);
        void applyProtocolClock(String deviceId, String isoUtc);
        default boolean applyProtocolRecording(String deviceId, String channelId, boolean start) { return false; }
        default List<ObjectNode> channelAlarms(String deviceId, String channelId) { return List.of(); }
        default boolean resetAlarms(String deviceId, String channelId, java.util.Set<String> ids) { return false; }
        List<ObjectNode> grantedChannels(String deviceId, String peerId);
        boolean isChannelGranted(String deviceId, String peerId, String channelId);
        List<ObjectNode> archiveSegments(String deviceId, String channelId, String fromIso, String toIso);
        boolean isFaultActive(String deviceId, String channelId, String faultType);

        /** Re-check the pending retry under the device lifecycle lock, after any manual operations. */
        default void retryRegistration(String deviceId, String peerId, long generation, BooleanSupplier pending) {}
        default void onInboundInvite(InboundInviteEvent event) {}
        default void onInboundAck(InboundAckEvent event) {}
        default void onInboundSenderProgress(InboundSenderStats stats) {}
        default void onInboundAudio(InboundAudioStats stats) {}
        default void onInboundCancel(InboundCancelEvent event) {}
        default void onInboundBye(InboundByeEvent event) {}
        default void onInboundMessage(InboundMessageEvent event) {}
        default void onInboundSubscribe(InboundSubscribeEvent event) {}
        default void onInboundOnvifSoap(InboundOnvifSoapEvent event) {}
        default void onInboundRtspEvent(InboundRtspEvent event) {}
        default void onInboundRtspPlay(InboundRtspPlayEvent event) {}
        default void onInboundRtspSenderProgress(InboundRtspSenderStats stats) {}
        default void onInboundRtspRelease(InboundRtspReleaseEvent event) {}
    }

    default boolean stopInboundDialog(String deviceId, String dialogKey, long generation) {
        return false;
    }

    default boolean stopInboundRtspReader(String deviceId, String rtspSession, long generation) {
        return false;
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

    /** Counters refer to one live binding, never to a device startup or an in-memory state transition. */
    record BindingTraffic(boolean registered, long heartbeatAcks, long heartbeatFailures) {}
    default BindingTraffic bindingTraffic(String deviceId, String bindingId, long generation) {
        return new BindingTraffic(false, 0, 0);
    }
    default Integer sendDeviceReport(String deviceId, String bindingId, long generation, String action) {
        return null;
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
                return List.of("DISCOVERY", "AUTH", "PROFILE", "STREAM_URI", "SETUP", "FIRST_PACKET", "DECODE")
                        .stream().map(phase -> StrictJson.obj().put("phase", phase).put("state", "UNCONFIRMED"))
                        .toList();
            }
        };
    }
}
