package io.github.lunasaw.devicesimulator.v2.peer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.junit.jupiter.api.Test;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerLifecycleTest extends PeerConfigFixture {
    @Test
    void listContainsStatesAndDetailsExposeEffectiveListenerOnlyWhileRunning() throws Exception {
        open();
        ObjectNode cfg = upper();
        cfg.remove("gbId");
        cfg.set("network", network("127.0.0.1", 16100).put("advertisedIp", "127.0.0.2"));
        String id = create(cfg);
        ObjectNode stopped = peer(id);
        assertThat(stopped.at("/active/gbId").asText()).matches("[0-9]{20}");
        assertThat(stopped.at("/status/listenAddress").isMissingNode()).isTrue();
        power(id, "START");
        ObjectNode view = checkSchema("DS2Peer", request("peer", id, null));
        assertThat(view.at("/status/generation").asLong()).isOne();
        assertThat(view.at("/status/listenAddress/ip").asText()).isEqualTo("127.0.0.1");
        assertThat(view.at("/status/listenAddress/port").asInt()).isEqualTo(16100);
        assertThat(view.at("/status/advertisedAddress/ip").asText()).isEqualTo("127.0.0.2");
        assertThat(view.at("/status/advertisedAddress/port").asInt()).isEqualTo(16100);
        assertThat(view.at("/status/transport").asText()).isEqualTo("UDP");
        assertThat(gateway.effective.path("gbId")).isEqualTo(view.at("/active/gbId"));
        var page = checkSchema("DS2PeersPage", request("peers", null, null));
        assertThat(page.at("/items/0")).isEqualTo(view.path("status"));
        power(id, "START");
        assertThat(gateway.generations).containsExactly(1L);
        power(id, "RESTART");
        assertThat(peer(id).at("/status/generation").asLong()).isEqualTo(2);
        power(id, "STOP");
        assertThat(app.ports().listPorts(null, null, null)).isEmpty();
        assertThat(peer(id).at("/status/listenAddress").isMissingNode()).isTrue();
    }

    @Test
    void autoPortIsReservedBeforeLaunchAndReusedOnCredentialRotation() throws Exception {
        open();
        String id = create(upper().put("password", SECRET));
        power(id, "START");
        int port = gateway.effective.at("/network/sipPort").asInt();
        assertThat(port).isBetween(5000, 19000);
        assertThat(peer(id).at("/status/listenAddress/port").asInt()).isEqualTo(port);
        assertThat(app.ports().listPorts(null, port, null)).hasSize(1);
        success(change(id, edit(upper().put("password", ROTATED), "NOW")));
        assertThat(gateway.last().secret()).isEqualTo(ROTATED);
        assertThat(gateway.effective.at("/network/sipPort").asInt()).isEqualTo(port);
        assertThat(gateway.generations).containsExactly(1L, 2L);
        assertThat(app.ports().listPorts(null, null, null)).hasSize(1);
    }

    @Test
    void manualConflictDuringPreviewAndAfterPreviewLeavesTheOriginalListener() throws Exception {
        open();
        ObjectNode cfg = upper().set("network", network("127.0.0.1", 16101));
        String id = create(cfg);
        power(id, "START");
        ObjectNode other = upper().put("gbId", "31011500002000000042").set("network", network("127.0.0.1", 16102));
        String second = create(other);
        ObjectNode edit = edit(upper().set("network", network("127.0.0.1", 16102)), "NOW");
        ObjectNode plan = request("configurePeer", id, edit, 1L, null, false);
        assertThat(plan.path("executable").asBoolean()).isTrue();
        assertThat(app.ports().listPorts(null, 16102, null)).isEmpty();
        power(second, "START");
        assertThatThrownBy(() -> request("configurePeer", id, edit, 1L, plan.path("planId").asText(), false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThatThrownBy(() -> request("configurePeer", id, edit, 1L, null, false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("RESOURCE_CONFLICT");
        assertThat(gateway.stops).isEmpty();
        assertThat(peer(id).at("/status/listenAddress/port").asInt()).isEqualTo(16101);
        assertThat(peer(id).path("revision").asLong()).isOne();
        assertThat(app.ports().listPorts(null, null, null)).hasSize(2);
    }

    @Test
    void launchFailureDuringRebindProtectsRollbackReservationAndSanitizesTheFailure() throws Exception {
        open();
        String id = create(upper().set("network", network("127.0.0.1", 16103)));
        power(id, "START");
        gateway.failNext = true;
        gateway.whileStarting = () -> {
            if (app.ports().findConflict("127.0.0.1", 16103, "UDP", false, null, "P2").isEmpty()) {
                throw new AssertionError("rollback port was exposed");
            }
        };
        ObjectNode next = upper().put("responsePolicy", "REJECT_AUTH");
        next.set("network", network("127.0.0.1", 16104));
        ObjectNode failed = change(id, edit(next, "NOW"));
        assertThat(failed.path("state").asText()).isEqualTo("FAILED");
        assertThat(failed.toString()).doesNotContain(ROTATED);
        assertThat(peer(id).at("/status/state").asText()).isEqualTo("READY");
        assertThat(peer(id).at("/active/network/sipPort").asInt()).isEqualTo(16103);
        assertThat(app.ports().listPorts(null, 16103, null)).hasSize(1);
        assertThat(app.ports().listPorts(null, 16104, null)).isEmpty();
    }

    @Test
    void priorGenerationPlanCannotBeAppliedAfterRestart() throws Exception {
        open();
        String id = create(upper());
        power(id, "START");
        var update = edit(upper().put("name", "改名"), "NOW");
        var plan = request("configurePeer", id, update, 1L, null, false);
        power(id, "RESTART");
        assertThatThrownBy(() -> request("configurePeer", id, update, 1L, plan.path("planId").asText(), false))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("STALE_PLAN");
        assertThat(peer(id).path("revision").asLong()).isOne();
    }

    @Test
    void savedAndActiveLowerReferencesBothPreventDeletingAnUpper() throws Exception {
        open();
        String id = create(upper());
        var lower = obj().put("name", "下级").put("source", "LOCAL").put("role", "GB_LOWER");
        lower.putArray("uppers").addObject().put("peerId", id);
        String lowerId = create(lower);
        ObjectNode delete = obj().put("confirm", "DELETE");
        ObjectNode blocked = request("deletePeer", id, delete, 1L, null, false);
        assertThat(blocked.path("executable").asBoolean(true)).isFalse();
        assertThat(blocked.at("/issues/0/target/id").asText()).isEqualTo(lowerId);
        var removed = lower.deepCopy();
        removed.putArray("uppers");
        success(change(lowerId, edit(removed, "LATER")));
        assertThat(request("deletePeer", id, delete, 1L, null, false).path("executable").asBoolean(true)).isFalse();
        success(change(lowerId, obj().put("action", "APPLY").put("revision", 2)));
        var clean = request("deletePeer", id, delete, 1L, null, false);
        assertThat(clean.path("executable").asBoolean()).isTrue();
        success(change(lowerId, edit(lower, "LATER")));
        assertThatThrownBy(() -> request("deletePeer", id, delete, 1L, clean.path("planId").asText(), true))
                .isInstanceOf(V2Exception.class).extracting("code").isEqualTo("STALE_PLAN");
        assertThat(service.countPeers(SCENE)).isEqualTo(2);
    }

    @Test
    void boundDevicesAndLocalLowersAppearAsDistinctAssociations() throws Exception {
        open();
        String id = create(upper());
        ObjectNode req = obj().put("templateId", "ptz").put("startNow", false);
        req.putObject("overrides").putArray("uppers").addObject().put("peerId", id);
        String device = app.devices().createDeviceDirectly(SCENE, req, null);
        ObjectNode lower = obj().put("name", "下级").put("source", "LOCAL").put("role", "GB_LOWER");
        lower.putArray("uppers").addObject().put("peerId", id);
        String lowerId = create(lower);
        var associations = peer(id).at("/status/associations");
        assertThat(associations).hasSize(2);
        assertThat(associations).anySatisfy(ref -> {
            assertThat(ref.path("kind").asText()).isEqualTo("DEVICE");
            assertThat(ref.path("id").asText()).isEqualTo(device);
        });
        assertThat(associations).anySatisfy(ref -> {
            assertThat(ref.path("kind").asText()).isEqualTo("PEER");
            assertThat(ref.path("id").asText()).isEqualTo(lowerId);
        });
    }

    @Test
    void stoppedLowerDoesNotRetainRegisteredStateOrMakeProtocolCalls() throws Exception {
        open();
        String upper = create(upper());
        var lower = obj().put("name", "下级").put("source", "LOCAL").put("role", "GB_LOWER")
                .put("gbId", "31011500002000000042");
        lower.putArray("uppers").addObject().put("peerId", upper);
        String id = create(lower);
        ObjectNode state = peer(id);
        String binding = state.at("/status/bindings/0/bindingId").asText();
        assertThat(state.at("/status/bindings/0/gbId").asText()).isEqualTo("31011500002000000042");
        assertThatThrownBy(() -> service.lowerRegistration(app.operations(), "stopped", "stopped", SCENE, id,
                binding, obj().put("action", "REGISTER"))).isInstanceOf(V2Exception.class)
                .extracting("code").isEqualTo("PRECONDITION");
        power(id, "START");
        success(app.operations().awaitTerminal(service.lowerRegistration(app.operations(), "up", "up", SCENE, id,
                binding, obj().put("action", "REGISTER")).required("operationId").asText(), 3000));
        assertThat(peer(id).at("/status/bindings/0/state").asText()).isEqualTo("REGISTERED");
        power(id, "STOP");
        var stopped = peer(id).at("/status/bindings/0");
        assertThat(stopped.path("state").asText()).isEqualTo("IDLE");
        assertThat(stopped.path("heartbeat").asText()).isEqualTo("NONE");
        power(id, "START");
        var restarted = peer(id).at("/status/bindings/0");
        assertThat(restarted.path("state").asText()).isEqualTo("IDLE");
        assertThat(restarted.path("generation").asLong()).isEqualTo(service.generation(SCENE, id));
        assertThat(restarted.path("bindingId").asText()).isEqualTo(binding);
    }
}
