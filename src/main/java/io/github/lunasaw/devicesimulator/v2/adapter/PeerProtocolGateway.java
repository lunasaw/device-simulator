package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.domain.AuthorityChange;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.util.List;

/** Replaceable gateway SPI for local GB_UPPER, GB_LOWER, ONVIF_CLIENT runtime and discovery/queries. */
public interface PeerProtocolGateway {
    /** Structured result for real peer queries so errors/timeouts are never collapsed into empty success lists. */
    record QueryOutcome(List<ObjectNode> entries, boolean complete, ObjectNode issue) {
        public static QueryOutcome ok(List<ObjectNode> entries) {
            return new QueryOutcome(entries == null ? List.of() : entries, true, null);
        }

        public static QueryOutcome failed(String code, String message, boolean retryable, String next) {
            ObjectNode iss = StrictJson.obj()
                    .put("code", code)
                    .put("message", message)
                    .put("phase", "BUSINESS")
                    .put("retryable", retryable)
                    .put("next", next);
            return new QueryOutcome(List.of(), false, iss);
        }
    }

    /**
     * Ephemeral startup material, never a persisted or projected peer configuration.
     * A missing secret is permitted only for an explicitly authorized NONE policy.
     */
    record Launch(String sceneId, String runId, @com.fasterxml.jackson.annotation.JsonIgnore String secret,
                  java.util.Set<String> allowedGbIds) {
        public Launch {
            allowedGbIds = java.util.Set.copyOf(allowedGbIds);
        }
        @Override public String toString() { return "Launch[credentials redacted]"; }
    }

    /** A sanitized protocol observation, including challenges that have no lease. */
    record UpperEvent(String sceneId, String runId, String upperPeerId, long upperGeneration,
                      String deviceGbId, String leaseId, String bindingId, String method,
                      int sipStatus, String observation, String occurredAt, String correlation, String targetId) {
        public UpperEvent(String sceneId, String runId, String upperPeerId, long upperGeneration,
                          String deviceGbId, String leaseId, String bindingId, String method, int sipStatus,
                          String observation, String occurredAt, String correlation) {
            this(sceneId, runId, upperPeerId, upperGeneration, deviceGbId, leaseId, bindingId, method,
                    sipStatus, observation, occurredAt, correlation, null);
        }
    }

    default void startPeer(String peerId, String role, ObjectNode activeConfig, long generation, Launch launch) {
        startPeer(peerId, role, activeConfig, generation);
    }

    /** In-place hot update for LOCAL GB_LOWER uppers/sharedSources without restarting untouched upper registrations. */
    default void updateLowerConfig(String peerId, ObjectNode activeConfig, long generation, Launch launch) {}

    /** Notifies protocol runtimes of a committed revocation (e.g., invalidating upper catalog caches). */
    default void onAuthorityChange(AuthorityChange change) {}

    /** Stops a specific external inbound dialog owned by a local GB_LOWER peer. */
    default boolean stopLowerInboundDialog(String peerId, String dialogKey, long generation) { return false; }

    /** Forwards a source device channel alarm through a local GB_LOWER to its authorized registered uppers. */
    default List<DeviceProtocolGateway.AlarmDeliveryEvidence> deliverLowerAlarm(
            String sceneId, String peerId, String channelId, ObjectNode alarm, List<ObjectNode> registeredBindings) {
        return List.of();
    }

    /** Current and terminal DS2Registration rows for the requested upper generation only. */
    default List<ObjectNode> registrations(String peerId, long generation) { return List.of(); }
    default boolean authoritativeRegistrations() { return false; }
    default boolean matchesLocalRegistration(String id, String role, long generation, ObjectNode registration) {
        return id.equals(registration.at("/target/id").asText())
                && ("GB_DEVICE".equals(role) ? "DEVICE" : "PEER").equals(registration.at("/target/kind").asText());
    }
    default void onUpperEvent(java.util.function.Consumer<UpperEvent> observer) {}

    void startPeer(String peerId, String role, ObjectNode activeConfig, long generation);
    void stopPeer(String peerId, String role, long generation);
    DeviceProtocolGateway.RegistrationResult registerLowerBinding(String peerId, String bindingId, ObjectNode upper, long generation);
    void unregisterLowerBinding(String peerId, String bindingId, long generation);

    default DeviceProtocolGateway.RegistrationResult releaseLowerBinding(String peerId, String bindingId, long generation) {
        unregisterLowerBinding(peerId, bindingId, generation);
        return null;
    }

    default DeviceProtocolGateway.BindingTraffic lowerTraffic(String peerId, String bindingId, long generation) {
        return new DeviceProtocolGateway.BindingTraffic(false, 0, 0);
    }

    default Integer sendLowerReport(String peerId, String bindingId, long generation, String action, String channelId) {
        return null;
    }

    default boolean lowerBusy(String peerId, String bindingId, long generation) { return false; }
    List<ObjectNode> discoverOnvif(String peerId, String targetRef, int timeoutMs);

    default void setLowerHeartbeatPaused(String peerId, String bindingId, boolean paused, long generation) {}
    default Integer boundSipPort(String peerId) { return null; }
    default List<ObjectNode> queryPeer(String sceneId, String peerId, String deviceId, String channelId,
                                       String protocol, String queryType, ObjectNode queryBody) {
        return null;
    }
    default QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                           String protocol, String queryType, ObjectNode queryBody) {
        List<ObjectNode> entries = queryPeer(sceneId, peerId, deviceId, channelId, protocol, queryType, queryBody);
        return entries == null ? null : QueryOutcome.ok(entries);
    }

    /** A device channel and its wire code must be unique within the same upper binding. */
    record ChannelGrant(String channelId, String sharedCode) {
        public static ChannelGrant resolve(List<ObjectNode> grants, String deviceGbId, String channelId, String sharedCode) {
            for (ObjectNode row : grants) {
                String id = row.path("channelId").asText("");
                String code = row.path("gbId").asText("");
                boolean selected = channelId != null ? channelId.equals(id) : code.equals(sharedCode);
                if (!selected) continue;
                if (id.isBlank() || !code.matches("[0-9]{20}") || code.equals(deviceGbId)
                        || (sharedCode != null && !code.equals(sharedCode))) return null;
                long matches = grants.stream().filter(other -> id.equals(other.path("channelId").asText())
                        || code.equals(other.path("gbId").asText())).count();
                return matches == 1 ? new ChannelGrant(id, code) : null;
            }
            return null;
        }
    }

    /** Pass the authorized channel alias separately from the local ID and the client request. */
    default QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                           String sharedCode, String protocol, String queryType, ObjectNode queryBody) {
        return queryPeerDetailed(sceneId, peerId, deviceId, channelId, protocol, queryType, queryBody);
    }

    /** Lease-aware query entry supporting C3/C6 external registered endpoints without breaking existing mocks. */
    default QueryOutcome queryPeerDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                           String sharedCode, String leaseId, String protocol,
                                           String queryType, ObjectNode queryBody) {
        return queryPeerDetailed(sceneId, peerId, deviceId, channelId, sharedCode, protocol, queryType, queryBody);
    }

    /** Actions representable by a single GB PTZCmd on the local device path. */
    static boolean supportsGbPtz(JsonNode command) {
        return switch (command.path("action").asText()) {
            case "STOP" -> true;
            case "MOVE" -> command.path("pan").asDouble() != 0 || command.path("tilt").asDouble() != 0
                    || command.path("zoom").asDouble() != 0;
            case "SAVE_PRESET", "CALL_PRESET", "DELETE_PRESET" -> gbPresetSlot(command) > 0;
            default -> false;
        };
    }

    static int gbPresetSlot(JsonNode command) {
        String id = command.path("presetId").asText();
        if (!id.matches("[Pp]?[1-9][0-9]{0,2}")) return -1;
        int slot = Integer.parseInt(id.replaceFirst("^[Pp]", ""));
        return slot <= 255 ? slot : -1;
    }

    record ControlOutcome(boolean confirmed, ObjectNode issue) {
        public static ControlOutcome ok() {
            return new ControlOutcome(true, null);
        }

        public static ControlOutcome failed(String code, String message, boolean retryable, String next) {
            return new ControlOutcome(false, StrictJson.obj()
                    .put("code", code)
                    .put("message", message)
                    .put("phase", "APPLY")
                    .put("retryable", retryable)
                    .put("next", next));
        }
    }

    default boolean sendRemotePtz(String sceneId, String peerId, String deviceId, String channelId,
                                  String protocol, ObjectNode command) {
        return false;
    }

    /** Lease-aware PTZ entry supporting C3/C6 external endpoints using confirmed catalog shared codes. */
    default boolean sendRemotePtz(String sceneId, String peerId, String deviceId, String channelId,
                                  String sharedCode, String leaseId, String protocol, ObjectNode command) {
        return sendRemotePtz(sceneId, peerId, deviceId, channelId, protocol, command);
    }

    /** Detailed PTZ control outcome preserving exact AUTH_FAILED / TARGET_DENIED / PEER_REJECTED attribution. */
    default ControlOutcome sendRemotePtzDetailed(String sceneId, String peerId, String deviceId, String channelId,
                                                 String sharedCode, String leaseId, String protocol, ObjectNode command) {
        boolean ok = sendRemotePtz(sceneId, peerId, deviceId, channelId, sharedCode, leaseId, protocol, command);
        return ok ? ControlOutcome.ok()
                : ControlOutcome.failed("UNREACHABLE", "控制请求未取得确认", true, "核对协议连接并回读目标状态");
    }
    record EventNotificationRecord(
            String topic,
            String utc,
            String propertyOperation,
            java.util.Map<String, String> source,
            java.util.Map<String, String> data
    ) {}

    record SubscriptionHandle(
            String subscriptionRef,
            String terminationTime,
            String issueCode,
            String issueMessage
    ) {
        public boolean ok() { return issueCode == null && subscriptionRef != null && !subscriptionRef.isBlank(); }
    }

    default boolean sendRemoteDevice(String sceneId, String peerId, String deviceId,
                                     String protocol, ObjectNode body) {
        return false;
    }
    /** Current, authorized Profile mappings. This lookup must never issue network I/O. */
    default List<ObjectNode> onvifProfiles(String sceneId, String clientId, String managedId) {
        return List.of();
    }

    default SubscriptionHandle subscribeGb(String sceneId, String upperPeerId, String managedId, String type,
                                            int leaseSeconds) { return null; }
    default SubscriptionHandle subscribeGb(String sceneId, String upperPeerId, String managedId,
                                            String channelId, String sharedCode, String leaseId,
                                            String type, int leaseSeconds) {
        return subscribeGb(sceneId, upperPeerId, managedId, type, leaseSeconds);
    }
    default SubscriptionHandle renewGb(String upperPeerId, String managedId, String subscriptionRef,
                                        int leaseSeconds) { return null; }
    default boolean unsubscribeGb(String upperPeerId, String managedId, String subscriptionRef) { return false; }

    default SubscriptionHandle subscribeOnvifEvents(String sceneId, String peerId, String deviceId, int leaseSeconds) {
        return null;
    }
    default List<EventNotificationRecord> pullOnvifEvents(String peerId, String deviceId, String subscriptionRef, int timeoutMs) {
        return List.of();
    }
    default SubscriptionHandle renewOnvifEvents(String peerId, String deviceId, String subscriptionRef, int leaseSeconds) {
        return null;
    }
    default boolean unsubscribeOnvifEvents(String peerId, String deviceId, String subscriptionRef) {
        return false;
    }
    default void close() {}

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
