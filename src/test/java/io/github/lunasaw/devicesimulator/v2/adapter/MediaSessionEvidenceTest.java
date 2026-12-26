package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.GbUpperController;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.SessionMediaBuffer;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.Observation;
import io.github.lunasaw.devicesimulator.v2.adapter.MediaSessionGateway.SessionContext;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.OnvifClient;
import org.junit.jupiter.api.AfterEach;
import org.mockito.MockedConstruction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

/** In-memory media observations. No network listeners, generated streams or external services. */
class MediaSessionEvidenceTest {
    private final Properties properties = new Properties();
    private final LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(
            new DeploymentPolicy(properties), properties, null);
    private final LoopbackMediaSessionGateway gateway = new LoopbackMediaSessionGateway(registry);

    @AfterEach
    void release() {
        gateway.close();
        assertThat(registry.openSocketCount()).isZero();
        assertThat(registry.activeWorkerThreads()).isZero();
        assertThat(registry.activeSessionBufferCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void defaultAdapterCannotReportAnExchangeWithoutMeasurements(boolean receiverObservable) {
        var result = MediaSessionGateway.defaultLocalGateway()
                .observe("M1", "GB28181", media("LIVE"), 1000, receiverObservable);
        assertNoCounters(result);
        assertThat(result.issue().path("code").asText()).isEqualTo("OBSERVATION_MISSING");
        assertStages(result, "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED");
    }

    @Test
    void defaultAdapterSkipsMediaButDoesNotConfirmUnobservedSignalling() {
        var result = MediaSessionGateway.defaultLocalGateway().startSession(gbSignalOnly());
        assertStages(result, "UNCONFIRMED", "SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED");
        assertThat(result.receiverObservation()).isEqualTo("NOT_APPLICABLE");
        assertThat(result.issue().path("code").asText()).isEqualTo("OBSERVATION_MISSING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIVE", "SIGNAL_ONLY"})
    void unobservableReceiverIsNotEvidenceOfASend(String type) {
        var result = gateway.startSession(context("GB28181", "UDP", type, false));
        assertNoCounters(result);
        assertThat(result.sessionState()).isEqualTo("FAILED");
        assertThat(result.issue().path("code").asText()).isEqualTo("UNSUPPORTED");
        assertThat(gateway.activeSessionCount()).isZero();
        assertThat(gateway.drainSessionWireSteps("M1")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIVE", "SIGNAL_ONLY"})
    void missingRouteFailsSignallingWithoutMarkingTheReceiverObserved(String type) {
        var result = gateway.startSession(context("GB28181", "UDP", type, true));
        assertNoCounters(result);
        assertThat(result.sessionState()).isEqualTo("FAILED");
        assertThat(result.issue().path("code").asText()).isEqualTo("UNREACHABLE");
        assertThat(result.stages().get(0).path("state").asText()).isEqualTo("FAILED");
        assertThat(gateway.activeSessionCount()).isZero();
        assertThat(gateway.drainSessionWireSteps("M1")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"GB28181,TCP,LIVE", "GB28181,TCP_PASSIVE,LIVE", "GB28181,TCP_ACTIVE,SIGNAL_ONLY",
            "GB28181,UDP,BROADCAST", "GB28181,UDP,TALK", "ONVIF,UDP,LIVE", "ONVIF,RTSP_TCP,SIGNAL_ONLY",
            "OTHER,UDP,LIVE"})
    void unsupportedCombinationsNeverFallBackToAnotherTransportOrDirection(
            String protocol, String transport, String type) {
        var result = gateway.startSession(context(protocol, transport, type, true));
        assertThat(result.issue()).isNotNull();
        assertThat(result.issue().path("code").asText()).isEqualTo("UNSUPPORTED");
        assertNoCounters(result);
        assertThat(gateway.activeSessionCount()).isZero();
        assertThat(gateway.drainSessionWireSteps("M1")).isEmpty();
    }

    @Test
    void stoppingAnUnknownSessionDoesNotConfirmRemoteReleaseOrDeleteForeignState() {
        var foreign = registry.registerSessionBuffer(
                new LoopbackProtocolRegistry.SessionMediaBuffer("M1", "D2", "C2", "ONVIF"));
        try {
            var cleanup = gateway.stopSession("M1", false);
            assertThat(cleanup.path("remote").asText()).isEqualTo("UNCONFIRMED");
            assertThat(registry.sessionBuffer("M1")).isSameAs(foreign);
            assertThat(foreign.isActive()).isTrue();
        } finally {
            registry.removeSessionBuffer("M1");
        }
    }

    @Test
    void unobservedControlCannotSucceed() {
        assertThatThrownBy(() -> gateway.controlSession("M404", "PAUSE", StrictJson.obj()))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("PRECONDITION");
        assertThatThrownBy(() -> MediaSessionGateway.defaultLocalGateway()
                .controlSession("M1", "PAUSE", StrictJson.obj()))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
    }

    @Test
    void failedOrUnsupportedPlaybackControlCannotFallThroughAsSuccess() {
        gbRoute();
        gateway.startSession(gbSignalOnly());
        assertThatThrownBy(() -> gateway.controlSession("M1", "SEEK", StrictJson.obj()))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
        assertThatThrownBy(() -> gateway.controlSession("M1", "PAUSE", StrictJson.obj()))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("UNSUPPORTED");
    }

    @Test
    void nonBuiltinEngineIsNeverSilentlyDowngraded() {
        properties.setProperty("v2.media.engine", "zlm");
        var upper = gbRoute();
        var result = gateway.startSession(gbSignalOnly());
        assertNoCounters(result);
        assertThat(result.issue().path("code").asText()).isEqualTo("UNSUPPORTED");
        assertThat(upper.invitedChannel).isNull();
    }

    @Test
    void explicitSenderOnlySampleDoesNotInventTimestampsOrStageDurations() {
        var result = Observation.receiverUnobservable(3, 9000);
        assertThat(result.sender().path("bytes").asLong()).isEqualTo(9000);
        assertThat(result.sender().has("firstPacketAt")).isFalse();
        assertThat(result.receiver()).isNull();
        assertThat(result.stages()).noneMatch(stage -> stage.has("elapsedMs"));
        assertStages(result, "SUCCEEDED", "SUCCEEDED", "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED");
    }

    @Test
    void completeEmptyWindowTimesOutOnlyOnTheReceiver() {
        var result = Observation.firstPacketTimeout(0, 0, 750);
        assertThat(result.sender()).isNull();
        assertThat(result.receiver().path("packets").asLong(-1)).isZero();
        assertThat(result.receiver().has("decodedFrames")).isFalse();
        assertThat(result.stages().get(2).path("windowMs").asInt()).isEqualTo(750);
        assertStages(result, "SUCCEEDED", "UNCONFIRMED", "TIMEOUT", "NOT_STARTED", "NOT_STARTED");
    }

    @Test
    void suppliedDecoderMeasurementsAreIndependentOfAnUnobservableSender() {
        var result = Observation.decoded(0, 0, 12, 4500, 2);
        assertThat(result.sender()).isNull();
        assertThat(result.receiver().path("decodedFrames").asLong()).isEqualTo(2);
        assertThat(result.receiver().has("firstFrameAt")).isFalse();
        assertStages(result, "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "SUCCEEDED", "UNCONFIRMED");
    }

    @Test
    void signalOnlyInvitesTheGrantedChannelWithNoMediaLease() {
        var upper = gbRoute();
        var result = gateway.startSession(gbSignalOnly());
        assertThat(upper.invitedChannel).isEqualTo("34020000001320000042");
        assertThat(upper.invitedPort).isZero();
        assertThat(registry.activeSessionBufferCount()).isZero();
        assertThat(result.issue()).isNull();
        assertThat(result.receiverObservation()).isEqualTo("NOT_APPLICABLE");
        assertStages(result, "SUCCEEDED", "SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED");
        assertThat(gateway.stopSession("M1", false).path("remote").asText()).isEqualTo("CONFIRMED");
        assertThat(upper.byeCount).isEqualTo(1);
    }

    @Test
    void expiredRegistrationCannotBeBypassedViaTheLocalDeviceRegistry() {
        var upper = gbRoute();
        upper.registered = false;
        var result = gateway.startSession(gbSignalOnly());
        assertNoCounters(result);
        assertThat(result.issue().path("code").asText()).isEqualTo("UNREACHABLE");
        assertThat(upper.invitedChannel).isNull();
    }

    @Test
    void missingChannelMappingNeverUsesTheDeviceCode() {
        var upper = gbRoute();
        var result = gateway.startSession(new SessionContext("S1", "L1", "M1", "GB28181", "D1", "C9",
                "P1", "UDP", media("LIVE").put("mode", "SIGNAL_ONLY"), 1000, true));
        assertNoCounters(result);
        assertThat(result.issue().path("code").asText()).isEqualTo("PRECONDITION");
        assertThat(upper.invitedChannel).isNull();
    }

    @ParameterizedTest
    @CsvSource({"408,TIMEOUT,TIMEOUT", "486,PEER_REJECTED,FAILED", "403,NOT_SHARED,FAILED",
            "404,UNREACHABLE,FAILED", "100,PEER_REJECTED,FAILED"})
    void failedInviteKeepsItsReasonAndNeverEchoesPeerText(int status, String code, String state) {
        var upper = gbRoute();
        upper.status = status;
        var result = gateway.startSession(gbSignalOnly());
        assertThat(result.issue()).isNotNull();
        assertThat(result.issue().path("code").asText()).isEqualTo(code);
        assertThat(result.toString()).doesNotContain("private-error");
        assertStages(result, state, "SKIPPED", "SKIPPED", "SKIPPED", "SKIPPED");
        assertThat(gateway.activeSessionCount()).isZero();
    }

    @Test
    void onvifReceivedPacketsAreNotSenderOrDecoderMeasurements() {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (rtsp, ctx) ->
                     when(rtsp.receiveInto(any(), anyInt())).thenAnswer(call -> {
                         SessionMediaBuffer buffer = call.getArgument(0);
                         // Legacy RTSP reader mirrors RX counts and calls parsed NALs decoded frames.
                         buffer.recvPackets.set(4);
                         buffer.recvBytes.set(3200);
                         buffer.sentPackets.set(4);
                         buffer.sentBytes.set(3200);
                         buffer.decodedFrames.set(2);
                         return true;
                     }))) {
            var result = gateway.startSession(context("ONVIF", "RTSP_TCP", "LIVE", true));
            assertThat(result.sender()).isNull();
            assertThat(result.receiverObservation()).isEqualTo("OBSERVED");
            assertThat(result.receiver().path("packets").asInt()).isEqualTo(4);
            assertThat(result.receiver().path("bytes").asInt()).isEqualTo(3200);
            assertThat(result.receiver().has("decodedFrames")).isFalse();
            assertThat(result.receiver().has("firstFrameAt")).isFalse();
            assertThat(result.issue().path("code").asText()).isEqualTo("OBSERVATION_MISSING");
            assertStages(result, "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "UNCONFIRMED", "UNCONFIRMED");
            assertThat(gateway.drainSessionWireSteps("M1")).anySatisfy(step -> {
                assertThat(step.protocol()).isEqualTo("RTP");
                assertThat(step.observation()).isEqualTo("RECEIVED");
                assertThat(step.actorSide()).isEqualTo("DEVICE");
                assertThat(step.recipientSide()).isEqualTo("PEER");
            });
            assertThat(gateway.stopSession("M1", false).path("remote").asText()).isEqualTo("UNCONFIRMED");
        }
    }

    @Test
    void earlyEndOfRtspReadIsNotAnObservedZeroPacketWindow() {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            var result = gateway.startSession(context("ONVIF", "RTSP_TCP", "LIVE", true));
            assertThat(result.issue().path("code").asText()).isEqualTo("OBSERVATION_MISSING");
            assertThat(result.sender()).isNull();
            assertThat(result.receiver()).isNull();
            assertThat(result.receiverObservation()).isEqualTo("UNAVAILABLE");
            assertStages(result, "SUCCEEDED", "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED", "UNCONFIRMED");
        }
    }

    @Test
    void unknownProfileCannotSelectTheFirstStreamInstead() {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            var input = context("ONVIF", "RTSP_TCP", "LIVE", true);
            input.mediaInput().put("profileToken", "wrong-token");
            var result = gateway.startSession(input);
            assertThat(result.issue().path("code").asText()).isEqualTo("PRECONDITION");
            assertThat(handles.constructed()).isEmpty();
        }
    }

    @Test
    void suppliedRatesUseTheActualSampleDurationOnEachSide() {
        var result = Observation.decoded(3, 1800, 2, 1000, 1, 250);
        assertThat(result.sender().path("kbps").asLong()).isEqualTo(57);
        assertThat(result.receiver().path("kbps").asLong()).isEqualTo(32);
        assertThat(result.receiver().has("firstPacketAt")).isFalse();
        assertThat(result.issue()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyAnEncodedUnitCanAddADemuxCheckpoint(boolean complete) {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (rtsp, ctx) ->
                     when(rtsp.receiveInto(any(), anyInt())).thenAnswer(call -> {
                         SessionMediaBuffer buffer = call.getArgument(0);
                         buffer.recordReceivedPacket(120, System.nanoTime());
                         return buffer.recordDemuxedVideo(new SyntheticMediaCodec.DecodedFrame(
                                 null, complete ? 3 : 1, complete, complete, true, new byte[]{42}));
                     }))) {
            var result = gateway.startSession(context("ONVIF", "RTSP_TCP", "LIVE", true));
            assertStages(result, "SUCCEEDED", "UNCONFIRMED", "SUCCEEDED", "UNCONFIRMED", "UNCONFIRMED");
            assertThat(result.receiver().has("decodedFrames")).isFalse();
            assertThat(result.stages().get(2).has("elapsedMs")).isTrue();
            var rtp = gateway.drainSessionWireSteps("M1").stream()
                    .filter(step -> "RTP".equals(step.protocol())).toList();
            assertThat(rtp).hasSize(1);
            assertThat(rtp.get(0).checkpoint()).isEqualTo(complete ? "DEMUX" : null);
            assertThat(registry.sessionBuffer("M1").decodedFrames.get()).isZero();
        }
    }

    @Test
    void interruptedRtspReadIsNotAnActiveSessionOrAConfirmedSend() {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (rtsp, ctx) ->
                     when(rtsp.receiveInto(any(), anyInt())).thenThrow(new IllegalStateException("private-error")))) {
            var result = gateway.startSession(context("ONVIF", "RTSP_TCP", "LIVE", true));
            assertThat(result.sessionState()).isEqualTo("INTERRUPTED");
            assertThat(result.sender()).isNull();
            assertThat(result.receiver()).isNull();
            assertThat(result.toString()).doesNotContain("private-error");
            assertThat(gateway.activeSessionCount()).isZero();
            assertThat(registry.openSocketCount()).isZero();
        }
    }

    @Test
    void failedGbReaderReleasesItsResourcesWithoutClaimingATimeout() {
        var upper = gbRoute();
        upper.remoteRtpPort = 12340;
        try (var sockets = mockConstruction(DatagramSocket.class, (socket, ctx) -> {
            when(socket.getLocalPort()).thenReturn(12341);
            doThrow(new IOException("private-error")).when(socket)
                    .receive(any(DatagramPacket.class));
        })) {
            var result = gateway.startSession(context("GB28181", "UDP", "LIVE", true));
            assertThat(result.sessionState()).isEqualTo("INTERRUPTED");
            assertThat(result.sender()).isNull();
            assertThat(result.receiver()).isNull();
            assertThat(result.toString()).doesNotContain("private-error");
            assertThat(result.stages().get(2).path("state").asText()).isEqualTo("UNCONFIRMED");
            assertThat(gateway.activeSessionCount()).isZero();
            assertThat(registry.openSocketCount()).isZero();
            assertThat(upper.byeCount).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"SPEED,UNSUPPORTED", "SEEK,UNSUPPORTED", "PAUSE,OBSERVATION_MISSING", "RESUME,OBSERVATION_MISSING"})
    void replayControlReportsOnlyImplementedAndAcknowledgedActions(String action, String expected) {
        var upper = gbRoute();
        upper.remoteRtpPort = 12340;
        var failure = new AtomicReference<String>();
        try (var sockets = mockConstruction(DatagramSocket.class, (socket, ctx) -> {
            when(socket.getLocalPort()).thenReturn(12341);
            doAnswer(call -> {
                // The reader runs after the dialog is installed and before any media has been received.
                try {
                    gateway.controlSession("M1", action, StrictJson.obj().put("rate", 2));
                } catch (V2Exception ex) {
                    failure.set(ex.code);
                }
                throw new IOException("reader ended");
            }).when(socket).receive(any(DatagramPacket.class));
        })) {
            var replay = context("GB28181", "UDP", "REPLAY", true);
            replay.mediaInput().putObject("window").put("start", "2026-12-24T01:00:00Z").put("end", "2026-12-24T01:01:00Z");
            gateway.startSession(replay);
            assertThat(failure.get()).isEqualTo(expected);
            assertThat(upper.controlCount).isEqualTo("UNSUPPORTED".equals(expected) ? 0 : 1);
        }
    }

    @Test
    void invitationExceptionNeverLeaksOrLeavesAMediaLease() {
        var upper = gbRoute();
        upper.failInvite = true;
        try (var sockets = mockConstruction(DatagramSocket.class,
                (socket, ctx) -> when(socket.getLocalPort()).thenReturn(12341))) {
            var result = gateway.startSession(context("GB28181", "UDP", "LIVE", true));
            assertNoCounters(result);
            assertThat(result.issue().path("code").asText()).isEqualTo("UNREACHABLE");
            assertThat(result.toString()).doesNotContain("private-error");
            assertThat(gateway.activeSessionCount()).isZero();
            assertThat(registry.openSocketCount()).isZero();
            assertThat(registry.activeSessionBufferCount()).isZero();
        }
    }

    @Test
    void closingAReaderMustNotRemoveAReplacementBuffer() {
        try (var ignored = onvifRoute();
             var handles = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (rtsp, ctx) ->
                     when(rtsp.receiveInto(any(), anyInt())).thenAnswer(call -> {
                         SessionMediaBuffer buffer = call.getArgument(0);
                         buffer.recordReceivedPacket(640, System.nanoTime());
                         return true;
                     }))) {
            gateway.startSession(context("ONVIF", "RTSP_TCP", "LIVE", true));
            var replacement = registry.registerSessionBuffer(new SessionMediaBuffer("M1", "D2", "C8", "GB28181"));
            try {
                gateway.stopSession("M1", false);
                assertThat(registry.sessionBuffer("M1")).isSameAs(replacement);
                assertThat(replacement.isActive()).isTrue();
            } finally {
                registry.removeSessionBuffer("M1");
            }
        }
    }

    private MockedConstruction<OnvifClient> onvifRoute() {
        URI soap = URI.create("http://127.0.0.1:9080/onvif/device_service");
        URI stream = URI.create("rtsp://127.0.0.1:8554/D1/C2/main");
        registry.registerOnvifDevice(new LoopbackProtocolRegistry.OnvifDeviceEndpoint(
                "D1", "IPC", "entry", soap, null, "test", "", false, Map.of("C2", stream), Map.of(), 1));
        return mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(soap), any())).thenReturn(soap);
            when(client.profiles(eq(soap), any())).thenReturn(List.of(
                    new OnvifClient.Profile("C2_main", "C2", "H264", "640", "480", "25")));
            when(client.streamUri(eq(soap), eq("C2_main"), any())).thenReturn(stream);
        });
    }

    private Upper gbRoute() {
        var upper = new Upper();
        registry.registerPeer(new LoopbackProtocolRegistry.PeerEndpoint("P1", "GB_UPPER",
                "127.0.0.1", 5060, "34020000002000000001", null, 1), upper);
        registry.registerGbDevice(new LoopbackProtocolRegistry.GbDeviceEndpoint(
                "D1", "34020000001320000001", "127.0.0.1", 5080, 1));
        var bridge = mock(DeviceProtocolGateway.DeviceStateBridge.class);
        when(bridge.grantedChannels("D1", "P1")).thenReturn(List.of(
                StrictJson.obj().put("channelId", "C2").put("gbId", "34020000001320000042").put("online", true)));
        registry.attachStateBridge(bridge);
        return upper;
    }

    private static final class Upper implements GbUpperController {
        boolean registered = true;
        String invitedChannel;
        int invitedPort = -1;
        int status = 200;
        int remoteRtpPort;
        boolean failInvite;
        int byeCount;
        int controlCount;

        @Override public boolean isDeviceRegistered(String deviceGbId) { return registered; }

        @Override
        public InviteHandle inviteLive(String deviceGbId, String channelGbId, int port, long ssrc,
                                       String transport, String mediaType, int timeoutMs) {
            invitedChannel = channelGbId;
            invitedPort = port;
            if (failInvite) throw new IllegalStateException("private-error");
            return new InviteHandle(status < 300 ? "dialog" : null, "call", "127.0.0.1", remoteRtpPort, 96, ssrc,
                    status, status == 200 ? null : "private-error");
        }

        @Override public boolean sendBye(String dialogId, int timeoutMs) { byeCount++; return true; }
        @Override public boolean sendManSrtsp(String id, String method, String extra, int timeoutMs) {
            controlCount++;
            return false;
        }
    }

    private static ObjectNode media(String type) {
        return StrictJson.obj().put("type", type);
    }

    private static SessionContext gbSignalOnly() {
        return context("GB28181", "UDP", "SIGNAL_ONLY", true);
    }

    private static SessionContext context(String protocol, String transport, String type, boolean receiverObservable) {
        return new SessionContext("S1", "L1", "M1", protocol, "D1", "C2", "P1", transport,
                media(type), 1000, receiverObservable);
    }

    private static void assertNoCounters(Observation observation) {
        assertThat(observation.sender()).isNull();
        assertThat(observation.receiver()).isNull();
        assertThat(observation.receiverObservation()).isIn("UNAVAILABLE", "NOT_APPLICABLE");
        assertThat(observation.stages()).noneMatch(stage -> "SUCCEEDED".equals(stage.path("state").asText()));
    }

    private static void assertStages(Observation observation, String... expectedStates) {
        assertThat(observation.stages()).extracting(stage -> stage.path("phase").asText())
                .containsExactly("SIGNAL", "SEND", "FIRST_PACKET", "DECODE", "PRESENT");
        assertThat(observation.stages()).extracting(stage -> stage.path("state").asText())
                .containsExactly(expectedStates);
    }
}
