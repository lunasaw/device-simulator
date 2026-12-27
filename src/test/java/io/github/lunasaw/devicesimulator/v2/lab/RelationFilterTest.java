package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway.SubscriptionHandle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.HashSet;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.Route.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RelationFilterTest extends PeerLabFixture {
    private final HashSet<String> accepted = new HashSet<>();

    @Override
    SubscriptionHandle acceptSubscription(String scene, String peer, String device, int seconds) {
        if (!SCENE.equals(scene) || !ids.get(CLIENT).equals(peer) || !ids.get(IPC).equals(device) || seconds <= 0) return null;
        String ref = scene + "-" + peer + "-" + device;
        return accepted.add(ref) ? new SubscriptionHandle(ref, null, null, null) : null;
    }

    private JsonNode rows(String action, Map<String, String> filters) throws Exception {
        return request(action, Map.of("sceneId", SCENE), filters, null).required("items");
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    void allValidShapesHaveOneDirectionalRelationWithoutImplicitChannel(Route route) throws Exception {
        String control = ids.get(route.controller);
        String managed = ids.get(route.managed);
        String left = route.onvif() ? control : managed;
        String right = route.onvif() ? managed : control;
        var relations = rows("relations", Map.of("includeCandidates", "true", "protocol", route.protocol(), "peerId", control));
        var relationIds = new HashSet<String>();
        for (JsonNode relation : relations) {
            schema("DS2Relation", (com.fasterxml.jackson.databind.node.ObjectNode) relation);
            assertThat(relation.at("/pair/protocol").asText()).isEqualTo(route.protocol());
            if (!left.equals(relation.at("/pair/initiator/id").asText())
                    || !right.equals(relation.at("/pair/responder/id").asText())) continue;
            assertThat(relation.at("/pair/channelId").isMissingNode()).isTrue();
            assertThat(relationIds.add(relation.path("relationId").asText())).isTrue();
            if (!route.onvif()) {
                assertThat(relation.path("bindingId").asText()).isNotBlank();
                assertThat(relation.path("state").asText()).isEqualTo("READY");
                if (route == C3 || route == C6) {
                    assertThat(relation.path("origin").asText()).isEqualTo("EXTERNAL_PEER");
                    assertThat(relation.path("leaseId").asText()).isNotBlank();
                }
            }
        }
        assertThat(relationIds).as(route.name()).hasSize(1);
        String relationId = relationIds.iterator().next();
        assertThat(rows("relations", Map.of("includeCandidates", "true", "relationId", relationId))).hasSize(1);
        String lab = open(route, true);
        assertThat(labs.getLab(SCENE, lab).path("relationId").asText()).isEqualTo(relationId);
    }

    @Test
    void grantsAndBothEndsFilterRelationsWithoutInventingCandidates() throws Exception {
        assertThat(rows("relations", Map.of("channelId", "missing", "includeCandidates", "true"))).isEmpty();
        assertThat(rows("relations", Map.of("peerId", ids.get(LOWER), "channelId", "L7"))).hasSize(2);
        assertThat(rows("relations", Map.of("peerId", ids.get(EXT_LOWER), "channelId", C6.channel))).hasSize(1);
        assertThat(rows("relations", Map.of("deviceId", ids.get(IPC), "protocol", "ONVIF"))).isEmpty();
        assertThat(rows("relations", Map.of("peerId", ids.get(EXT_DEVICE), "includeCandidates", "true"))).hasSize(1);
    }

    @Test
    void labFiltersIntersectBothParticipantsTimeRangeAndRelation() throws Exception {
        String lab = open(C1, true);
        open(C3, true);
        open(C7a, true);
        String opened = labs.getLab(SCENE, lab).path("openedAt").asText();
        var byDevice = rows("labs", Map.of("deviceId", ids.get(IPC), "protocol", "GB28181", "since", opened));
        assertThat(byDevice).hasSize(1);
        assertThat(rows("labs", Map.of("channelId", C3.channel, "peerId", ids.get(EXT_DEVICE)))).hasSize(1);
        assertThat(rows("labs", Map.of("peerId", ids.get(UPPER), "until", opened))).isEmpty();
        assertThat(rows("labs", Map.of("relationId", "nonexistent"))).isEmpty();
    }

    @Test
    void sessionFiltersDistinguishParticipantsFromChannelsAndRejectFalseActivity() throws Exception {
        String live = open(C1, true);
        success(write("play", live, C1.live(true)));
        success(write("play", open(C3, true), C3.live(true)));
        assertThat(rows("sessions", Map.of("deviceId", C1.channel))).isEmpty();
        assertThat(rows("sessions", Map.of("peerId", ids.get(EXT_DEVICE), "channelId", C3.channel))).hasSize(1);
        assertThat(rows("sessions", Map.of("channelId", C1.channel, "labId", live, "active", "true"))).hasSize(1);
        assertThat(rows("sessions", Map.of("taskId", "T5"))).isEmpty();
        assertThat(rows("sessions", Map.of("active", "false"))).isEmpty();
    }

    @Test
    void unboundQuickPairRequiresExplicitChoiceAndUsesTheContractConflictCode() throws Exception {
        app.peers().createPeerDirectly(SCENE, config("LOCAL", "GB_UPPER").put("gbId", "34020000002000000799"), true);
        var selection = obj().put("viewId", VIEW).put("protocol", "GB28181").put("role", "GB_UPPER");
        selection.set("target", target(SPARE));
        assertThatThrownBy(() -> write("quickPair", null, selection))
                .isInstanceOf(io.github.lunasaw.devicesimulator.v2.http.V2Exception.class)
                .extracting("code").isEqualTo("AMBIGUOUS");
        var result = read("capabilities", Map.of("action", "quickPair", "sceneId", SCENE, "deviceId", ids.get(SPARE),
                "protocol", "GB28181", "role", "GB_UPPER")).at("/items/0");
        assertThat(result.path("available").asBoolean()).isFalse();
        assertThat(result.path("code").asText()).isEqualTo("AMBIGUOUS");
        assertThat(labs.listLabs(SCENE, VIEW, null)).isEmpty();
    }

    @Test
    void subscriptionFiltersApplyBeforePaging() throws Exception {
        String lab = open(C7a, true);
        var sub = success(write("subscribe", lab, obj().put("type", "EVENTS").put("leaseSeconds", 120)));
        assertThat(rows("subscriptions", Map.of("subscriptionId", sub.required("subscriptionId").asText(), "type", "EVENTS"))).hasSize(1);
        assertThat(rows("subscriptions", Map.of("type", "ALARM", "labId", lab))).isEmpty();
        assertThat(rows("subscriptions", Map.of("subscriptionId", "missing"))).isEmpty();
    }
}
