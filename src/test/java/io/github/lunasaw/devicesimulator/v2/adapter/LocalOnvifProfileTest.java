package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.LoopbackProtocolRegistry.OnvifDeviceEndpoint;
import io.github.lunasaw.devicesimulator.v2.engine.OperationEngine;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.CapabilityCatalog;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.onvif.client.OnvifClient;
import io.github.lunasaw.onvif.client.PtzClient;
import io.github.lunasaw.onvif.client.RecordingClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The real local peer and media adapters with the SDK and RTSP transport replaced. */
class LocalOnvifProfileTest {
    private static final URI SOAP = URI.create("http://127.0.0.1:8000/onvif/demo");
    private static final URI MAIN = URI.create("rtsp://127.0.0.1:8800/D1/C1/main");
    private static final URI SUB = URI.create("rtsp://127.0.0.1:8800/D1/C1/sub");
    private static final URI SECOND = URI.create("rtsp://127.0.0.1:8800/D1/C2/main");
    private static final URI SECOND_SUB = URI.create("rtsp://127.0.0.1:8800/D1/C2/sub");
    private final Properties properties = new Properties();
    private final LoopbackProtocolRegistry registry = new LoopbackProtocolRegistry(
            new DeploymentPolicy(properties), properties, null);
    private final LoopbackPeerProtocolGateway gateway = new LoopbackPeerProtocolGateway(registry);
    private final LoopbackMediaSessionGateway media = new LoopbackMediaSessionGateway(registry);
    private final ObjectNode local = obj().put("source", "LOCAL").put("role", "ONVIF_CLIENT");

    @BeforeEach
    void start() {
        registry.registerOnvifDevice(new OnvifDeviceEndpoint("D1", "IPC", "entry", SOAP,
                null, "fixture", "", false, Map.of("C1", MAIN), Map.of(), 1));
        gateway.startPeer("P1", "ONVIF_CLIENT", local, 1);
    }

    @AfterEach
    void close() {
        media.close();
        gateway.close();
        assertThat(registry.openSocketCount()).isZero();
        assertThat(registry.activeSessionBufferCount()).isZero();
    }

    private static OnvifClient.Profile profile(String token, String name) {
        return new OnvifClient.Profile(token, name, "H264", "640", "480", "25");
    }

    private MockedConstruction<OnvifClient> soap(OnvifClient.Profile... profiles) {
        return mockConstruction(OnvifClient.class, (client, context) -> {
            when(client.mediaService(eq(SOAP), any())).thenReturn(SOAP);
            when(client.profiles(eq(SOAP), any())).thenReturn(List.of(profiles));
            when(client.services(eq(SOAP), any())).thenReturn(Map.of(PtzClient.SERVICE, SOAP));
            when(client.streamUri(eq(SOAP), eq("main"), any())).thenReturn(MAIN);
            when(client.streamUri(eq(SOAP), eq("sub"), any())).thenReturn(SUB);
            when(client.streamUri(eq(SOAP), eq("C2_main"), any())).thenReturn(SECOND);
            when(client.streamUri(eq(SOAP), eq("C2_sub"), any())).thenReturn(SECOND_SUB);
        });
    }

    private PeerProtocolGateway.QueryOutcome profiles() {
        return gateway.queryPeerDetailed("S1", "P1", "D1", null, "ONVIF", "PROFILES", obj().put("type", "PROFILES"));
    }

    @Test
    void localProfileIsAvailableAfterSuccessfulProfilesQuery() {
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
            var result = profiles();
            assertThat(result.complete()).isTrue();
            assertThat(result.entries()).hasSize(1);
            var entry = result.entries().get(0);
            assertThat(entry.path("profileToken").asText()).isEqualTo("main");
            assertThat(entry.path("target")).isEqualTo(obj().put("kind", "CHANNEL").put("sceneId", "S1")
                    .put("deviceId", "D1").put("id", "C1"));
            var rows = gateway.onvifProfiles("S1", "P1", "D1");
            assertThat(rows).containsExactly(entry);
            rows.get(0).put("profileToken", "other");
            entry.withObject("/target").put("id", "wrong");
            var fresh = gateway.onvifProfiles("S1", "P1", "D1").get(0);
            assertThat(fresh.at("/target/id").asText()).isEqualTo("C1");
            assertThat(fresh.path("profileToken").asText()).isEqualTo("main");
            assertThat(clients.constructed()).hasSize(1);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "C9_main", "sub", "other"})
    void invalidOrUnpublishedTokensCannotLeaveAnEarlierGrantInPlace(String token) {
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isTrue();
        }
        try (var clients = soap(profile(token, "C1"))) {
            var failed = profiles();
            assertThat(failed.complete()).isFalse();
            assertThat(failed.entries()).isEmpty();
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
            assertThat(gateway.sendRemotePtz("S1", "P1", "D1", "C1", "ONVIF",
                    obj().put("action", "STOP").put("profileToken", "main"))).isFalse();
        }
    }

    @Test
    void duplicateTokensAreNotDistinctAuthorizedProfiles() {
        try (var clients = soap(profile("main", "C1"), profile("main", "C2"))) {
            assertThat(profiles().complete()).isFalse();
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    @Test
    void lateProfileReplyCannotAuthorizeAReplacementDevice() {
        try (var clients = mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(SOAP), any())).thenReturn(SOAP);
            when(client.profiles(eq(SOAP), any())).thenAnswer(call -> {
                registry.registerOnvifDevice(new OnvifDeviceEndpoint("D1", "IPC", "other", SOAP,
                        null, "fixture", "", false, Map.of("C1", MAIN), Map.of(), 2));
                return List.of(profile("main", "C1"));
            });
        })) {
            assertThat(profiles().complete()).isFalse();
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    @Test
    void scopeIncludesSceneClientDeviceAndBothRuntimeGenerations() {
        gateway.startPeer("P2", "ONVIF_CLIENT", local, 1);
        registry.registerOnvifDevice(new OnvifDeviceEndpoint("D2", "IPC", "other", SOAP, null,
                "fixture", "", false, Map.of("C1", URI.create("rtsp://127.0.0.1:8800/D2/C1/main")), Map.of(), 1));
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isTrue();
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).hasSize(1);
            assertThat(gateway.onvifProfiles("S1", "P1", "D2")).isEmpty();
            assertThat(gateway.onvifProfiles("S1", "P2", "D1")).isEmpty();
            assertThat(gateway.onvifProfiles("S2", "P1", "D1")).isEmpty();
            assertThat(gateway.sendRemotePtz("S1", "P1", "D2", "C1", "ONVIF",
                    obj().put("action", "STOP").put("profileToken", "main"))).isFalse();
            assertThat(clients.constructed()).hasSize(1);
            gateway.startPeer("P1", "ONVIF_CLIENT", local, 2);
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
            assertThat(profiles().complete()).isTrue();
            gateway.stopPeer("P1", "ONVIF_CLIENT", 1);
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).hasSize(1);
            registry.registerOnvifDevice(new OnvifDeviceEndpoint("D1", "IPC", "other", SOAP, null,
                    "fixture", "", false, Map.of("C1", MAIN), Map.of(), 2));
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    private void registerNvr() {
        registry.registerOnvifDevice(new OnvifDeviceEndpoint("D1", "NVR", "entry", SOAP, null,
                "fixture", "", false, Map.of("C1", MAIN, "C2", SECOND), Map.of("C1", SUB, "C2", SECOND_SUB), 2));
    }

    private PeerProtocolGateway.QueryOutcome query(String channel, String type, String token) {
        ObjectNode body = obj().put("type", type);
        if (token != null) body.put("profileToken", token);
        return gateway.queryPeerDetailed("S1", "P1", "D1", channel, "ONVIF", type, body);
    }

    private MediaSessionGateway.Observation play(String channel, ObjectNode input) {
        return media.startSession(new MediaSessionGateway.SessionContext(
                "S1", "L1", "M1", "ONVIF", "D1", channel, "P1", "RTSP_TCP", input, 500, true));
    }

    @Test
    void profileQueryUsesActualChannelsEvenWhenALabChannelAndDisplayNamesDisagree() {
        registerNvr();
        try (var clients = soap(profile("C2_sub", "C1"), profile("C1_main", "C2"))) {
            var result = query("C1", "PROFILES", null);
            assertThat(result.complete()).isTrue();
            assertThat(result.entries()).extracting(e -> e.at("/target/id").asText()).containsExactly("C2", "C1");
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).containsExactlyElementsOf(result.entries());
        }
    }

    @Test
    void ptzStreamAndMediaUseTheSameExplicitSecondaryChannelSubstream() throws Exception {
        registerNvr();
        var position = new PtzClient.Vector(0.5, 0.5, 0.0);
        try (var clients = soap(profile("C2_main", "C2"), profile("C2_sub", "C2"));
             var ptz = mockConstruction(PtzClient.class, (stub, context) -> {
                 when(stub.status(eq("C2_sub"), any())).thenReturn(new PtzClient.Status(position, "IDLE", "IDLE", ""));
                 when(stub.presets(eq("C2_sub"), any())).thenReturn(List.of(new PtzClient.Preset("9", "gate", position)));
             });
             var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            assertThat(profiles().complete()).isTrue();
            assertThat(gateway.sendRemotePtz("S1", "P1", "D1", "C2", "ONVIF",
                    obj().put("action", "STOP").put("profileToken", "C2_sub"))).isTrue();
            verify(ptz.constructed().get(0)).stop(eq("C2_sub"), eq(true), eq(true), any());
            for (String type : List.of("PTZ_STATUS", "PRESETS", "STREAM_URI")) {
                var response = query("C2", type, "C2_sub");
                assertThat(response.complete()).as(type).isTrue();
                assertThat(response.entries()).singleElement().satisfies(row -> {
                    assertThat(row.at("/target/id").asText()).isEqualTo("C2");
                    assertThat(row.path("profileToken").asText()).isEqualTo("C2_sub");
                    if ("STREAM_URI".equals(type)) assertThat(row.path("uri").asText()).isEqualTo(SECOND_SUB.toString());
                });
            }
            var observation = play("C2", obj().put("type", "LIVE").put("profileToken", "C2_sub"));
            assertThat(observation.stages().get(0).path("state").asText()).isEqualTo("SUCCEEDED");
            verify(rtsp.constructed().get(0)).setupAndPlay();
            assertThat(registry.sessionBuffer("M1").channelId).isEqualTo("C2");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "wrong", "C2_sub"})
    void channelAndProfileMustMatchBeforeControlOrReadingAStream(String token) throws Exception {
        registerNvr();
        try (var clients = soap(profile("C1_main", "C1"), profile("C2_sub", "C2"));
             var ptz = mockConstruction(PtzClient.class);
             var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            assertThat(profiles().complete()).isTrue();
            assertThat(gateway.sendRemotePtz("S1", "P1", "D1", "C1", "ONVIF",
                    obj().put("action", "STOP").put("profileToken", token))).isFalse();
            assertThat(query("C1", "STREAM_URI", token).complete()).isFalse();
            assertThat(play("C1", obj().put("type", "LIVE").put("profileToken", token)).sessionState()).isEqualTo("FAILED");
            assertThat(ptz.constructed()).isEmpty();
            assertThat(rtsp.constructed()).isEmpty();
            for (var client : clients.constructed()) verify(client, never()).streamUri(any(), any(), any());
        }
    }

    @Test
    void deniedSceneOrNetworkNeverStartsProfileDiscovery() {
        gateway.startPeer("P1", "ONVIF_CLIENT", local, 2, new PeerProtocolGateway.Launch("S2", "run", null, Set.of()));
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isFalse();
            var bridge = mock(DeviceProtocolGateway.DeviceStateBridge.class);
            registry.attachStateBridge(bridge);
            when(bridge.isFaultActive("D1", null, "NETWORK_LOSS")).thenReturn(true);
            assertThat(gateway.queryPeerDetailed("S2", "P1", "D1", null, "ONVIF", "PROFILES", obj()).complete()).isFalse();
            assertThat(clients.constructed()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://192.0.2.5/media", "http://127.0.0.1:8000/other/onvif/media_service"})
    void unauthorizedMediaServiceIsNeverAskedForProfiles(String address) throws Exception {
        try (var clients = mockConstruction(OnvifClient.class, (client, ctx) ->
                when(client.mediaService(eq(SOAP), any())).thenReturn(URI.create(address)))) {
            assertThat(profiles().complete()).isFalse();
            verify(clients.constructed().get(0), never()).profiles(any(), any());
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    @Test
    void wrongStreamAddressCannotBeReturnedOrPlayed() {
        try (var clients = mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(SOAP), any())).thenReturn(SOAP);
            when(client.profiles(eq(SOAP), any())).thenReturn(List.of(profile("main", "C1")));
            when(client.streamUri(eq(SOAP), eq("main"), any())).thenReturn(SECOND);
        }); var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            assertThat(profiles().complete()).isTrue();
            var result = query("C1", "STREAM_URI", "main");
            assertThat(result.complete()).isFalse();
            assertThat(result.entries()).isEmpty();
            assertThat(play("C1", obj().put("type", "LIVE").put("profileToken", "main")).sessionState()).isEqualTo("FAILED");
            assertThat(rtsp.constructed()).isEmpty();
        }
    }

    @Test
    void capabilityAndDispatchUseTheLabSelectionWithoutChangingTheRequest(@TempDir Path dir) throws Exception {
        gateway.stopPeer("P1", "ONVIF_CLIENT", 1);
        try (var app = new V2Application(dir, "run", "fixture", "page", false, properties,
                DeviceProtocolGateway.defaultLocalGateway(), gateway, PreviewStreamGateway.defaultSyntheticGateway(),
                media, Clock.systemUTC());
             var clients = soap(profile("main", "C1"), profile("sub", "C1"));
             var ptz = mockConstruction(PtzClient.class)) {
            var client = app.peers().createPeerDirectly("S1", local.put("name", "Client"), true);
            var create = obj().put("templateId", "ptz").put("startNow", true);
            create.putObject("overrides").putArray("protocols").add("ONVIF");
            var device = app.devices().createDeviceDirectly("S1", create, null);
            registry.registerOnvifDevice(new OnvifDeviceEndpoint(device, "IPC", "entry", SOAP, null, "fixture", "", false,
                    Map.of("C1", MAIN), Map.of("C1", SUB), 1));
            var pair = obj().put("protocol", "ONVIF").put("channelId", "C1").put("profileToken", "sub");
            pair.putObject("initiator").put("kind", "PEER").put("sceneId", "S1").put("id", client);
            pair.putObject("responder").put("kind", "DEVICE").put("sceneId", "S1").put("id", device);
            String lab = app.labs().openLabDirectly("S1", "view", pair);
            var caps = new CapabilityCatalog(app.catalog(), app.labs()::checkCapability);
            var filters = Map.of("sceneId", "S1", "labId", lab, "action", "play");
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isFalse();
            var rows = gateway.queryPeerDetailed("S1", client, device, null, "ONVIF", "PROFILES", obj());
            var validator = new OpenApiSchemaValidator(app.catalog());
            for (var row : rows.entries()) assertThat(validator.validate(app.catalog().schema("DS2QueryEntry"), row)).isEmpty();
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isTrue();
            assertThat(caps.query(Map.of("sceneId", "S1", "labId", lab, "action", "remotePtz"))
                    .get(0).path("available").asBoolean()).isTrue();
            assertThat(caps.query(Map.of("sceneId", "S1", "deviceId", device, "peerId", client, "channelId", "C1",
                    "action", "play")).get(0).path("available").asBoolean()).isFalse();
            assertThat(clients.constructed()).hasSize(1);

            // Constructor mocks are thread-local. Execute the real LabService work in this thread.
            var ops = mock(OperationEngine.class);
            when(ops.submit(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
                Runnable validate = call.getArgument(4);
                validate.run();
                var handle = mock(OperationEngine.OpHandle.class);
                when(handle.operationId()).thenReturn(call.getArgument(0, String.class));
                Function<OperationEngine.OpHandle, OperationEngine.Outcome> work = call.getArgument(5);
                return obj().put("state", work.apply(handle).state());
            });
            var uri = obj().put("type", "STREAM_URI");
            var stop = obj().put("action", "STOP");
            assertThat(app.labs().query(ops, "op-1", "uri", "S1", lab, uri).path("state").asText()).isEqualTo("SUCCEEDED");
            verify(clients.constructed().get(1)).streamUri(eq(SOAP), eq("sub"), any());
            assertThat(app.labs().remotePtz(ops, "op-2", "stop", "S1", lab, stop).path("state").asText()).isEqualTo("SUCCEEDED");
            verify(ptz.constructed().get(0)).stop(eq("sub"), eq(true), eq(true), any());
            assertThat(uri.has("profileToken")).isFalse();
            assertThat(stop.has("profileToken")).isFalse();
            gateway.stopPeer(client, "ONVIF_CLIENT", 1);
            assertThat(caps.query(filters).get(0).path("available").asBoolean()).isFalse();
        }
    }

    @Test
    void bareTokensUseThePublishedPrimaryChannelWithoutAssumingC1OrQueryOrder() {
        registry.registerOnvifDevice(new OnvifDeviceEndpoint("D1", "NVR", "entry", SOAP, null,
                "fixture", "", false, Map.of("C1", MAIN, "C2", SECOND), Map.of("C1", SUB, "C2", SECOND_SUB), 2, "C2"));
        try (var clients = soap(profile("C1_sub", "NVR"), profile("main", "NVR"),
                profile("C1_main", "NVR"), profile("sub", "NVR"))) {
            var result = profiles();
            assertThat(result.entries()).extracting(row -> row.at("/target/id").asText())
                    .containsExactly("C1", "C2", "C1", "C2");
            assertThat(query("C1", "STREAM_URI", "main").complete()).isFalse();
            assertThat(query("C2", "STREAM_URI", null).complete()).isFalse();
            assertThat(clients.constructed()).hasSize(1);
        }
    }

    @Test
    void unregisteringADeviceDiscardsProfilesEvenWhenTheEndpointIsReused() {
        var device = registry.onvifDevice("D1");
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isTrue();
            registry.unregisterOnvifDevice("D1");
            registry.registerOnvifDevice(device);
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    @Test
    void lateStatusCannotReadPresetsFromANewDevice() throws Exception {
        try (var clients = soap(profile("main", "C1"));
             var ptz = mockConstruction(PtzClient.class, (stub, ctx) ->
                     when(stub.status(eq("main"), any())).thenAnswer(call -> {
                         registerNvr();
                         return new PtzClient.Status(new PtzClient.Vector(0, 0, 0), "IDLE", "IDLE", "");
                     }))) {
            assertThat(profiles().complete()).isTrue();
            var status = query("C1", "PTZ_STATUS", "main");
            assertThat(status.complete()).isFalse();
            assertThat(status.entries()).isEmpty();
            verify(ptz.constructed().get(0), never()).presets(any(), any());
        }
    }

    @Test
    void staleSetupReleasesOnlyItsReaderBeforePublishingMedia() throws Exception {
        try (var clients = soap(profile("main", "C1"));
             var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class, (stub, ctx) ->
                     doAnswer(call -> {
                         gateway.startPeer("P1", "ONVIF_CLIENT", local, 2);
                         return null;
                     }).when(stub).setupAndPlay())) {
            assertThat(profiles().complete()).isTrue();
            var observation = play("C1", obj().put("type", "LIVE").put("profileToken", "main"));
            assertThat(observation.sessionState()).isEqualTo("FAILED");
            assertThat(media.activeSessionCount()).isZero();
            assertThat(registry.activeSessionBufferCount()).isZero();
            verify(rtsp.constructed().get(0)).teardown();
        }
    }

    @Test
    void displayNameChangesDoNotChangeTheSelectedStream() {
        try (var clients = soap(profile("main", "before"))) {
            assertThat(profiles().complete()).isTrue();
        }
        try (var clients = soap(profile("main", "after"));
             var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            var observation = play("C1", obj().put("type", "LIVE").put("profileToken", "main"));
            assertThat(observation.stages().get(0).path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(rtsp.constructed()).hasSize(1);
        }
    }

    @Test
    void stoppedClientCannotPlayByDroppingItsProfileToken() {
        try (var clients = soap(profile("main", "C1"));
             var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            assertThat(profiles().complete()).isTrue();
            gateway.stopPeer("P1", "ONVIF_CLIENT", 1);
            assertThat(play("C1", obj().put("type", "LIVE")).sessionState()).isEqualTo("FAILED");
            assertThat(clients.constructed()).hasSize(1);
            assertThat(rtsp.constructed()).isEmpty();
        }
    }

    @Test
    void deniedRestartCannotDisplaceLocalClient() {
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isTrue();
            var external = local.deepCopy().put("source", "EXTERNAL");
            assertThatThrownBy(() -> gateway.startPeer("P1", "ONVIF_CLIENT", external, 2))
                    .isInstanceOfSatisfying(V2Exception.class, error -> assertThat(error.code).isEqualTo("TARGET_DENIED"));
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).hasSize(1);
            assertThat(clients.constructed()).hasSize(1);
        }
    }

    @Test
    void failedSoapRefreshCannotLeakCredentialsOrReuseAnEarlierGrant() {
        try (var clients = soap(profile("main", "C1"))) {
            assertThat(profiles().complete()).isTrue();
        }
        try (var clients = mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(SOAP), any())).thenReturn(SOAP.resolve("media_service"));
            when(client.profiles(eq(SOAP.resolve("media_service")), any()))
                    .thenThrow(new IOException("fixture-private-message"));
        })) {
            var result = profiles();
            assertThat(result.complete()).isFalse();
            assertThat(result.issue().path("code").asText()).isEqualTo("UNREACHABLE");
            assertThat(result.issue().toString()).doesNotContain("fixture-private-message");
            assertThat(gateway.onvifProfiles("S1", "P1", "D1")).isEmpty();
        }
    }

    private ObjectNode recordingRequest(String type) {
        var body = obj().put("type", type).put("profileToken", "C2_sub");
        body.putObject("window").put("start", "2026-12-26T08:00:00Z").put("end", "2026-12-26T08:10:00Z");
        return body;
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "wrongService", "wrongReplay"})
    void recordingQueryAndReplayOnlyUseTheSelectedProfilesChannel(String scenario) throws Exception {
        registerNvr();
        Instant start = Instant.parse("2026-12-26T08:00:00Z");
        Instant end = start.plusSeconds(600);
        URI search = "wrongService".equals(scenario) ? SOAP.resolve("/other/onvif/search_service") : SOAP.resolve("search_service");
        URI replay = ("wrongReplay".equals(scenario) ? MAIN : SECOND_SUB).resolve("replay-C2-rec-1");
        try (var clients = mockConstruction(OnvifClient.class, (client, ctx) -> {
            when(client.mediaService(eq(SOAP), any())).thenReturn(SOAP);
            when(client.profiles(eq(SOAP), any())).thenReturn(List.of(profile("C1_main", "C1"), profile("C2_sub", "C2")));
            when(client.services(eq(SOAP), any())).thenReturn(Map.of(
                    RecordingClient.RECORDING_SERVICE, SOAP.resolve("recording_service"),
                    RecordingClient.SEARCH_SERVICE, search, RecordingClient.REPLAY_SERVICE, SOAP.resolve("replay_service")));
        }); var recordings = mockConstruction(RecordingClient.class, (stub, ctx) -> {
            when(stub.search(eq(search), eq(start), eq(end), any())).thenReturn(List.of(
                    new RecordingClient.Coverage("C1-rec-1", "", start, end, "Active"),
                    new RecordingClient.Coverage("C2-rec-2-rec-1", "", start, end, "Active"),
                    new RecordingClient.Coverage("C2-rec-1", "", start, end, "Active")));
            when(stub.replayUri(any(), any())).thenReturn(replay);
        }); var rtsp = mockConstruction(LoopbackSipSupport.RtspClientHandle.class)) {
            assertThat(profiles().complete()).isTrue();
            var result = gateway.queryPeerDetailed("S1", "P1", "D1", "C2", "ONVIF", "RECORDINGS",
                    recordingRequest("RECORDINGS"));
            var played = play("C2", recordingRequest("REPLAY"));
            if ("local".equals(scenario)) {
                assertThat(result.complete()).isTrue();
                assertThat(result.entries()).singleElement().satisfies(row -> {
                    assertThat(row.path("profileToken").asText()).isEqualTo("C2_sub");
                    assertThat(row.at("/target/id").asText()).isEqualTo("C2");
                    assertThat(row.at("/segment/segmentId").asText()).isEqualTo("C2-rec-1");
                });
                assertThat(played.stages().get(0).path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(rtsp.constructed()).hasSize(1);
            } else {
                assertThat(result.complete()).isFalse();
                assertThat(played.sessionState()).isEqualTo("FAILED");
                assertThat(rtsp.constructed()).isEmpty();
                if ("wrongService".equals(scenario)) assertThat(recordings.constructed()).isEmpty();
            }
            for (var stub : recordings.constructed()) {
                verify(stub, never()).replayUri(eq("C1-rec-1"), any());
                verify(stub, never()).replayUri(eq("C2-rec-2-rec-1"), any());
                verify(stub).replayUri(eq("C2-rec-1"), any());
            }
        }
    }
}
