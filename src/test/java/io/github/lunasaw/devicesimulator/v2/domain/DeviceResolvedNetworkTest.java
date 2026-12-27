package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.ResourceRegistry;
import io.github.lunasaw.devicesimulator.v2.runtime.SettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real device lifecycle and resource ledger with a socket-free gateway boundary. */
class DeviceResolvedNetworkTest {
    private static final String GB = "GB28181";
    private static final String ONVIF = "ONVIF";
    private static final String IP = "127.0.0.1";
    private static final String SCENE = "S1";
    private final DeviceProtocolGateway gateway = mock(DeviceProtocolGateway.class);
    private final List<Start> starts = new ArrayList<>();
    private Consumer<Start> onStart = start -> {};
    private V2Application app;
    private DeviceService devices;
    @TempDir Path dir;

    private record Start(String id, String protocol, JsonNode network) {}

    @BeforeEach
    void setUp() {
        doAnswer(call -> {
            ObjectNode config = call.getArgument(2);
            Start start = new Start(call.getArgument(0), call.getArgument(1), config.path("network").deepCopy());
            starts.add(start);
            onStart.accept(start);
            return null;
        }).when(gateway).startProtocol(anyString(), anyString(), any(), anyLong());
        when(gateway.registerBinding(anyString(), anyString(), any(), anyLong()))
                .thenReturn(new DeviceProtocolGateway.RegistrationResult("REGISTERED", "FRESH", null));
        app = new V2Application(dir, "run", "control", "preview", false, new Properties(),
                gateway, null, null, null, null);
        devices = app.devices();
    }

    @AfterEach
    void close() {
        app.close();
    }

    @ParameterizedTest
    @CsvSource({"GB28181,sipPort,SIP,UDP", "ONVIF,soapPort,ONVIF_SOAP,TCP",
            "ONVIF,rtspPort,RTSP,TCP", "ONVIF,discoveryPort,ONVIF_DISCOVERY,UDP"})
    void nowSwitchFromFixedToAutoSuppliesTheReservedPortToTheGateway(
            String protocol, String field, String purpose, String transport) throws Exception {
        String id = create(fixed().put(field, 8004), protocol);
        assertThat(lastStart(id, protocol).path(field).asInt()).isEqualTo(8004);
        ObjectNode requested = fixed();
        requested.remove(field);
        ObjectNode body = StrictJson.obj().put("apply", "NOW");
        body.putObject("patch").set("network", requested);
        var before = app.ports().listPorts(null, null, null);
        var plan = devices.previewConfigure(SCENE, id, 1L, body, "now");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        assertThat(starts).hasSize(1);
        awaitSuccess(devices.executeConfigure(app.operations(), "cfg", "now", SCENE, id, 1L,
                plan.path("planId").asText(), body));
        assertThat(starts).hasSize(2);
        assertThat(app.ports().listPorts(null, 8004, transport)).isEmpty();
        assertThat(lastStart(id, protocol).path(field).asInt()).as(field)
                .isEqualTo(reserved(id, purpose, transport)).isNotEqualTo(8004);
        assertConfigured(id, requested);
    }

    @Test
    void startReservesAllPortsBeforeEitherProtocolAndHonorsExplicitSiblings() throws Exception {
        ObjectNode requested = auto().put("discoveryPort", 5060).put("rtspPort", 5061);
        onStart = start -> {
            assertThat(app.ports().listPorts(null, null, null)).hasSize(4);
            assertThat(start.network().path("discoveryPort").asInt()).isEqualTo(5060);
            assertThat(start.network().path("rtspPort").asInt()).isEqualTo(5061);
            assertThat(start.network().path("sipPort").asInt()).isEqualTo(reserved(start.id(), "SIP", "UDP"));
            assertThat(start.network().path("soapPort").asInt()).isEqualTo(reserved(start.id(), "ONVIF_SOAP", "TCP"));
        };
        String id = create(requested, GB, ONVIF);
        assertThat(starts).extracting(Start::protocol).containsExactly(GB, ONVIF);
        assertConfigured(id, requested);
        devices.setPowerDirectly(SCENE, id, "STOP");
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @Test
    void deferredApplyChecksAgainAndResolvesOnlyAtExecution() throws Exception {
        String id = create(fixed(), GB, ONVIF);
        var before = app.ports().listPorts(null, null, null);
        devices.patchDeviceDirectly(SCENE, id, networkPatch(auto()), "LATER");
        assertThat(devices.getDevice(SCENE, id).at("/active/network")).isEqualTo(fixed());
        assertThat(devices.getDevice(SCENE, id).at("/saved/network")).isEqualTo(auto());
        ObjectNode apply = StrictJson.obj().put("revision", 2L).put("action", "APPLY");
        var plan = devices.previewApply(SCENE, id, 2L, apply, "later");
        assertThat(starts).hasSize(2);
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        app.ports().reserve(IP, 5060, "UDP", "SIP_PEER", false, null, otherOwner());
        awaitSuccess(devices.executeApply(app.operations(), "apply", "later", SCENE, id, 2L,
                plan.path("planId").asText(), apply));
        assertThat(lastStart(id, GB).path("sipPort").asInt()).isEqualTo(reserved(id, "SIP", "UDP")).isNotEqualTo(5060);
        assertThat(lastStart(id, ONVIF).path("soapPort").asInt()).isEqualTo(reserved(id, "ONVIF_SOAP", "TCP"));
        assertThat(lastStart(id, ONVIF).path("rtspPort").asInt()).isEqualTo(reserved(id, "RTSP", "TCP"));
        assertThat(lastStart(id, ONVIF).path("discoveryPort").asInt()).isEqualTo(reserved(id, "ONVIF_DISCOVERY", "UDP"));
        assertConfigured(id, auto());
    }

    @Test
    void failedSecondProtocolRollsBackToOriginalAutoPortsAndProtectsBothSetsUntilRestored() throws Exception {
        String id = create(auto(), GB, ONVIF);
        int originalSip = reserved(id, "SIP", "UDP");
        var before = app.ports().listPorts(null, null, null);
        onStart = start -> {
            assertThatThrownBy(() -> app.ports().reserve(IP, originalSip, "UDP", "SIP_PEER", false, null, otherOwner()))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
            assertThatThrownBy(() -> app.ports().reserve(IP, 8004, "UDP", "SIP_PEER", false, null, otherOwner()))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
            if (ONVIF.equals(start.protocol()) && start.network().path("soapPort").asInt() == 8005) {
                throw new IllegalStateException("mock listener failure");
            }
        };
        assertThatThrownBy(() -> devices.patchDeviceDirectly(SCENE, id, networkPatch(fixed()), "NOW"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("APPLY_FAILED");
        assertThat(devices.getDevice(SCENE, id).path("applyState").asText()).isEqualTo("ROLLED_BACK");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        assertThat(lastStart(id, GB).path("sipPort").asInt()).isEqualTo(originalSip);
        assertThat(lastStart(id, ONVIF).path("rtspPort").asInt()).isEqualTo(reserved(id, "RTSP", "TCP"));
        assertConfigured(id, auto());
    }

    @Test
    void unrelatedOnvifChangeKeepsSipPortAndPausedUpperWithoutReregistering() throws Exception {
        ObjectNode req = request(auto(), GB, ONVIF);
        req.withObject("/overrides").putArray("uppers").addObject().put("peerId", "P1");
        String id = devices.createDeviceDirectly(SCENE, req, null);
        int sip = reserved(id, "SIP", "UDP");
        String binding = devices.getDevice(SCENE, id).at("/status/bindings/0/bindingId").asText();
        awaitSuccess(devices.registration(app.operations(), "pause", "pause", SCENE, id, binding,
                StrictJson.obj().put("action", "PAUSE_HEARTBEAT")));
        var paused = devices.getDevice(SCENE, id).at("/status/bindings/0");
        assertThat(paused.path("heartbeat").asText()).isEqualTo("PAUSED");
        devices.patchDeviceDirectly(SCENE, id, networkPatch(auto().put("soapPort", 8111)), "NOW");
        devices.patchDeviceDirectly(SCENE, id, StrictJson.obj().put("name", "renamed"), "NOW");
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(sip);
        assertThat(lastStart(id, GB).path("sipPort").asInt()).isEqualTo(sip);
        assertThat(devices.getDevice(SCENE, id).at("/status/bindings/0")).isEqualTo(paused);
        verify(gateway, times(1)).registerBinding(eq(id), eq(binding), any(), anyLong());
    }

    @Test
    void enablingOnvifRetainsGbPortAndDisablingItReleasesOnlyOnvif() {
        String id = create(auto(), GB);
        int sip = reserved(id, "SIP", "UDP");
        ObjectNode patch = StrictJson.obj();
        patch.putArray("protocols").add(GB).add(ONVIF);
        patch.putArray("profiles").add("S");
        devices.patchDeviceDirectly(SCENE, id, patch, "NOW");
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(sip);
        assertThat(lastStart(id, ONVIF).path("discoveryPort").asInt()).isEqualTo(reserved(id, "ONVIF_DISCOVERY", "UDP"));
        patch.putArray("protocols").add(GB);
        devices.patchDeviceDirectly(SCENE, id, patch, "NOW");
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(sip);
    }

    @Test
    void protocolStopAndStartProtectTheSiblingAndReallocateIfTheOldAutoPortWasTaken() throws Exception {
        String id = create(auto(), GB, ONVIF);
        int sip = reserved(id, "SIP", "UDP");
        int soap = reserved(id, "ONVIF_SOAP", "TCP");
        awaitSuccess(devices.protocolPower(app.operations(), "stop", "stop", SCENE, id, ONVIF, "STOP"));
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
        app.ports().reserve(IP, soap, "TCP", "RTSP", false, null, otherOwner());
        devices.patchDeviceDirectly(SCENE, id, StrictJson.obj().put("name", "renamed"), "NOW");
        assertThat(devices.getDevice(SCENE, id).at("/status/onvif").asText()).isEqualTo("STOPPED");
        awaitSuccess(devices.protocolPower(app.operations(), "start", "start", SCENE, id, ONVIF, "START"));
        assertThat(lastStart(id, ONVIF).path("soapPort").asInt())
                .isEqualTo(reserved(id, "ONVIF_SOAP", "TCP")).isNotEqualTo(soap);
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(sip);
        assertConfigured(id, auto());
    }

    @Test
    void manualConflictOnDeferredApplyDoesNotTouchLiveListeners() {
        String id = create(auto(), GB, ONVIF);
        app.ports().reserve(IP, 8123, "TCP", "RTSP", false, null, otherOwner());
        var before = app.ports().listPorts(null, null, null);
        ObjectNode patch = networkPatch(auto().put("rtspPort", 8123));
        devices.patchDeviceDirectly(SCENE, id, patch, "LATER");
        ObjectNode apply = StrictJson.obj().put("revision", 2L).put("action", "APPLY");
        assertThatThrownBy(() -> devices.previewApply(SCENE, id, 2L, apply, "later"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        assertThat(starts).hasSize(2);
        assertThat(devices.getDevice(SCENE, id).at("/active/network")).isEqualTo(auto());
        assertThat(devices.getDevice(SCENE, id).at("/saved/network/rtspPort").asInt()).isEqualTo(8123);
    }

    @Test
    void sharedOnvifUsesOneLoopbackSoapGroupAndIndependentDiscoveryAndRtsp() {
        ObjectNode config = auto().put("mode", "SHARED_LISTENER").put("listenerId", "group");
        String a = create(config, ONVIF);
        String b = create(config, ONVIF);
        int soap = reserved(a, "ONVIF_SOAP", "TCP");
        assertThat(reserved(b, "ONVIF_SOAP", "TCP")).isEqualTo(soap);
        assertThat(lastStart(a, ONVIF).path("soapPort").asInt()).isEqualTo(soap);
        assertThat(lastStart(b, ONVIF).path("soapPort").asInt()).isEqualTo(soap);
        assertThat(reserved(a, "ONVIF_DISCOVERY", "UDP")).isNotEqualTo(reserved(b, "ONVIF_DISCOVERY", "UDP"));
        assertThat(reserved(a, "RTSP", "TCP")).isNotEqualTo(reserved(b, "RTSP", "TCP"));
        devices.setPowerDirectly(SCENE, a, "STOP");
        assertThat(reserved(b, "ONVIF_SOAP", "TCP")).isEqualTo(soap);
        devices.setPowerDirectly(SCENE, b, "STOP");
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @Test
    void restartReusesAvailableAutomaticPorts() throws Exception {
        String id = create(auto(), GB, ONVIF);
        var before = app.ports().listPorts(null, null, null);
        awaitSuccess(devices.protocolPower(app.operations(), "restart", "restart", SCENE, id, ONVIF, "RESTART"));
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        assertThat(lastStart(id, ONVIF)).isEqualTo(starts.get(1).network());
        verify(gateway, never()).stopProtocol(eq(id), eq(GB), anyLong());
    }

    @Test
    void sharedPreviewDoesNotReorderOwnersOrAlterLiveAssignments() {
        ObjectNode config = auto().put("mode", "SHARED_LISTENER").put("listenerId", "group");
        String id = create(config, ONVIF);
        create(config, ONVIF);
        var before = app.ports().listPorts(null, null, null);
        var body = StrictJson.obj().put("apply", "NOW");
        body.set("patch", networkPatch(config.deepCopy().put("rtspPort", 8124)));
        devices.previewConfigure(SCENE, id, 1L, body, "preview");
        assertThat(app.ports().listPorts(null, null, null)).isEqualTo(before);
        assertThat(starts).hasSize(2);
    }

    @Test
    void implicitLoopbackAndAnotherUpperChangeDoNotRenewAnUnchangedBinding() {
        ObjectNode request = request(auto(), GB, ONVIF);
        request.withObject("/overrides").putArray("uppers").addObject().put("peerId", "P1");
        String id = devices.createDeviceDirectly(SCENE, request, null);
        JsonNode original = devices.getDevice(SCENE, id).at("/status/bindings/0");
        ObjectNode patch = networkPatch(StrictJson.obj().put("mode", "SHARED_IP").put("rtspPort", 8007));
        var uppers = patch.putArray("uppers");
        uppers.addObject().put("peerId", "P2");
        uppers.addObject().put("peerId", "P1");
        devices.patchDeviceDirectly(SCENE, id, patch, "NOW");
        verify(gateway, times(1)).registerBinding(eq(id), eq(original.path("bindingId").asText()), any(), anyLong());
        assertThat(devices.getDevice(SCENE, id).at("/status/bindings/0")).isEqualTo(original);
        assertThat(devices.getDevice(SCENE, id).at("/status/bindings/1/state").asText()).isEqualTo("REGISTERED");
    }

    @Test
    void failedSingleProtocolActivationDoesNotLeakPortsOrStopGb() throws Exception {
        String id = create(auto(), GB, ONVIF);
        int sip = reserved(id, "SIP", "UDP");
        awaitSuccess(devices.protocolPower(app.operations(), "stop", "stop", SCENE, id, ONVIF, "STOP"));
        onStart = start -> { throw new IllegalStateException("mock listener failure"); };
        var receipt = devices.protocolPower(app.operations(), "start", "start", SCENE, id, ONVIF, "START");
        var failed = app.operations().awaitTerminal(receipt.path("operationId").asText(), 3000);
        assertThat(failed.path("state").asText()).isEqualTo("FAILED");
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(sip);
        assertThat(devices.getDevice(SCENE, id).at("/status/gb").asText()).isEqualTo("READY");
        assertThat(devices.getDevice(SCENE, id).at("/status/onvif").asText()).isEqualTo("STOPPED");
    }

    @Test
    void allocatingAnAutoPortDoesNotTakeSettingsLockInsideTheRegistryMonitor() {
        SettingsService settings = mock(SettingsService.class);
        ResourceRegistry ports = new ResourceRegistry(settings, new DeploymentPolicy(new Properties()));
        // Applying settings already holds the settings lock when it checks peer port conflicts.
        when(settings.activeSettings()).thenAnswer(call -> {
            assertThat(Thread.holdsLock(ports)).isFalse();
            return StrictJson.obj().put("portFirst", 7000).put("portLast", 7001);
        });
        assertThat(ports.reserve(IP, null, "UDP", "SIP_PEER", false, null, otherOwner())).isBetween(7000, 7001);
    }

    @Test
    void failedChangeOfSipListenerRestoresPausedHeartbeatOnThePreviousPort() throws Exception {
        ObjectNode req = request(auto(), GB, ONVIF);
        req.withObject("/overrides").putArray("uppers").addObject().put("peerId", "P1");
        String id = devices.createDeviceDirectly(SCENE, req, null);
        int sip = reserved(id, "SIP", "UDP");
        String binding = devices.getDevice(SCENE, id).at("/status/bindings/0/bindingId").asText();
        awaitSuccess(devices.registration(app.operations(), "pause", "pause", SCENE, id, binding,
                StrictJson.obj().put("action", "PAUSE_HEARTBEAT")));
        onStart = start -> {
            if (ONVIF.equals(start.protocol()) && start.network().path("sipPort").asInt() == 8004) {
                throw new IllegalStateException("mock listener failure");
            }
        };
        assertThatThrownBy(() -> devices.patchDeviceDirectly(SCENE, id, networkPatch(fixed()), "NOW"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("APPLY_FAILED");
        assertThat(lastStart(id, GB).path("sipPort").asInt()).isEqualTo(sip);
        assertThat(devices.getDevice(SCENE, id).at("/status/bindings/0/heartbeat").asText()).isEqualTo("PAUSED");
        verify(gateway, times(2)).setBindingHeartbeatPaused(eq(id), eq(binding), eq(true), anyLong());
    }

    @Test
    void sharedAutomaticGroupDoesNotInheritAManualPortOutsideTheAllocationRange() {
        ObjectNode config = auto().put("mode", "SHARED_LISTENER").put("listenerId", "group");
        String manual = create(config.deepCopy().put("soapPort", 28000), ONVIF);
        String automatic = create(config, ONVIF);
        assertThat(reserved(manual, "ONVIF_SOAP", "TCP")).isEqualTo(28000);
        assertThat(reserved(automatic, "ONVIF_SOAP", "TCP")).isBetween(5000, 19000);
    }

    @Test
    void failedPowerUpPreservesAnAlreadyRunningStandaloneProtocol() throws Exception {
        String id = devices.createDeviceDirectly(SCENE, request(auto(), GB, ONVIF).put("startNow", false), null);
        awaitSuccess(devices.protocolPower(app.operations(), "gb", "gb", SCENE, id, GB, "START"));
        int sip = reserved(id, "SIP", "UDP");
        onStart = start -> {
            if (ONVIF.equals(start.protocol())) throw new IllegalStateException("mock listener failure");
        };
        assertThatThrownBy(() -> devices.setPowerDirectly(SCENE, id, "START"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
        assertThat(lastStart(id, GB).path("sipPort").asInt()).isEqualTo(sip);
        assertThat(devices.getDevice(SCENE, id).at("/status/gb").asText()).isEqualTo("READY");
        verify(gateway, never()).stopProtocol(eq(id), eq(GB), anyLong());
        devices.setPowerDirectly(SCENE, id, "STOP");
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"SIP,UDP", "ONVIF_SOAP,TCP", "ONVIF_DISCOVERY,UDP", "RTSP,TCP"})
    void automaticRetryMayReuseOnlyTheSameListenerInRange(String purpose, String transport) {
        ResourceRegistry ports = app.ports();
        var owner = StrictJson.obj().put("kind", "DEVICE").put("id", "D1").put("sceneId", SCENE);
        ports.reserve(IP, 8011, transport, purpose, false, null, owner);
        var before = ports.listPorts(null, null, null);
        var auto = new ResourceRegistry.AutoPort(8010, 8011, 8010);
        for (String other : List.of("OTHER", purpose)) {
            try (var change = ports.replace("D1", () -> assertThat(ports.reserve(IP, null, transport, other,
                    false, null, owner, auto)).isEqualTo(8010))) {
                assertThatThrownBy(() -> ports.reserve(IP, 8011, transport, purpose, false, null, otherOwner()))
                        .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
                if (!purpose.equals(other)) {
                    assertThatThrownBy(() -> change.retryAutomatic(IP, 8010, transport))
                            .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("LIMIT_REACHED");
                } else {
                    assertThat(change.retryAutomatic(IP, 8010, transport)).isEqualTo(8011);
                    assertThatThrownBy(() -> change.retryAutomatic(IP, 8011, transport))
                            .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("LIMIT_REACHED");
                }
            }
            assertThat(ports.listPorts(null, null, null)).isEqualTo(before);
        }
        try (var change = ports.replace("D1", () -> ports.reserve(IP, null, transport, purpose, false,
                null, owner, new ResourceRegistry.AutoPort(8010, 8010, null)))) {
            assertThatThrownBy(() -> change.retryAutomatic(IP, 8010, transport))
                    .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("LIMIT_REACHED");
        }
        assertThat(ports.listPorts(null, null, null)).isEqualTo(before);
    }

    @Test
    void aStandaloneListenerAlsoParticipatesInConflictPreview() throws Exception {
        String id = devices.createDeviceDirectly(SCENE, request(auto(), GB).put("startNow", false), null);
        awaitSuccess(devices.protocolPower(app.operations(), "gb", "gb", SCENE, id, GB, "START"));
        app.ports().reserve(IP, 8111, "UDP", "SIP_PEER", false, null, otherOwner());
        ObjectNode change = StrictJson.obj().put("apply", "NOW");
        change.set("patch", networkPatch(auto().put("sipPort", 8111)));
        assertThatThrownBy(() -> devices.previewConfigure(SCENE, id, 1L, change, "busy"))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(starts).hasSize(1);
        assertThat(reserved(id, "SIP", "UDP")).isEqualTo(lastStart(id, GB).path("sipPort").asInt());
    }

    private ObjectNode request(ObjectNode network, String... protocols) {
        ObjectNode request = StrictJson.obj().put("templateId", "fixed").put("startNow", true);
        ObjectNode overrides = request.putObject("overrides");
        overrides.set("network", network);
        var enabled = overrides.putArray("protocols");
        for (String protocol : protocols) enabled.add(protocol);
        return request;
    }

    private String create(ObjectNode network, String... protocols) {
        return devices.createDeviceDirectly(SCENE, request(network, protocols), null);
    }

    private static ObjectNode auto() {
        return StrictJson.obj().put("mode", "SHARED_IP").put("bindIp", IP);
    }

    private static ObjectNode fixed() {
        return auto().put("sipPort", 8004).put("soapPort", 8005).put("rtspPort", 8006).put("discoveryPort", 8007);
    }

    private static ObjectNode networkPatch(ObjectNode network) {
        return StrictJson.obj().set("network", network);
    }

    private static ObjectNode otherOwner() {
        return StrictJson.obj().put("kind", "PEER").put("id", "P2").put("sceneId", SCENE);
    }

    private JsonNode lastStart(String id, String protocol) {
        return starts.stream().filter(s -> s.id().equals(id) && s.protocol().equals(protocol))
                .reduce((a, b) -> b).orElseThrow().network();
    }

    private int reserved(String id, String purpose, String transport) {
        var rows = app.ports().listPorts(IP, null, transport).stream()
                .filter(row -> purpose.equals(row.path("purpose").asText()))
                .filter(row -> row.path("owners").findValuesAsText("id").contains(id)).toList();
        assertThat(rows).as(purpose).hasSize(1);
        return rows.get(0).path("port").asInt();
    }

    private void assertConfigured(String id, ObjectNode network) throws Exception {
        var file = dir.resolve("v2/scenes/S1/devices/" + id + ".json");
        for (JsonNode doc : List.of(devices.getDevice(SCENE, id), StrictJson.MAPPER.readTree(file.toFile()))) {
            assertThat(doc.at("/active/network")).isEqualTo(network);
            assertThat(doc.at("/saved/network")).isEqualTo(network);
        }
    }

    private void awaitSuccess(ObjectNode receipt) throws InterruptedException {
        var result = app.operations().awaitTerminal(receipt.path("operationId").asText(), 3000);
        assertThat(result.path("state").asText()).as(result.toString()).isEqualTo("SUCCEEDED");
    }
}
