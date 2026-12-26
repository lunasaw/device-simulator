package io.github.lunasaw.devicesimulator.v2.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.PeerProtocolGateway.UpperEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static io.github.lunasaw.devicesimulator.v2.lab.PeerLabFixture.End.*;
import static org.assertj.core.api.Assertions.assertThat;

class RegistrationProjectionTest extends PeerLabFixture {
    private JsonNode registrations(Map<String, String> query) throws Exception {
        return request("registrations", Map.of("sceneId", SCENE, "peerId", ids.get(UPPER)), query, null).path("items");
    }

    @Test
    void mergeTwoLocalBindingsAndTwoReportedExternalLeasesAndFilterBeforePagination() throws Exception {
        JsonNode rows = registrations(Map.of());
        assertThat(rows).hasSize(4);
        for (JsonNode row : rows) schema("DS2Registration", (ObjectNode) row);
        assertThat(rows).extracting(r -> r.path("origin").asText())
                .containsExactlyInAnyOrder("LOCAL_DEVICE", "LOCAL_LOWER", "EXTERNAL_PEER", "EXTERNAL_PEER");
        assertThat(rows).extracting(r -> r.at("/target/id").asText())
                .containsExactlyInAnyOrder(ids.get(IPC), ids.get(LOWER), ids.get(EXT_DEVICE), ids.get(EXT_LOWER));
        assertThat(registrations(Map.of("bindingId", "binding-C3", "limit", "1"))).hasSize(1);
        assertThat(registrations(Map.of("bindingId", "binding-C3", "limit", "1")).at("/0/leaseId").asText())
                .isEqualTo("lease-C3");
        assertThat(registrations(Map.of("gbId", "34020000002000000703")).at("/0/leaseId").asText()).isEqualTo("lease-C6");
        assertThat(registrations(Map.of("bindingId", "binding-C3", "gbId", "34020000002000000703"))).isEmpty();
        assertThat(registrations(Map.of("bindingId", "missing"))).isEmpty();
        var peer = schema("DS2Peer", app.peers().getPeer(SCENE, ids.get(UPPER)));
        assertThat(peer.at("/status/registeredCount").asInt()).isEqualTo(4);
        assertThat(peer.at("/status/channelCount").asInt()).isEqualTo(4);
        assertThat(outbound).isEmpty();
    }

    private void emit(String method, int status, String id, long generation, String run) {
        upperEvents.accept(new UpperEvent(SCENE, run, ids.get(UPPER), generation, "34020000001320000702",
                id != null ? "lease-C3" : null, id, method, status, status == 0 ? "LOCAL" : "SENT",
                "2026-12-26T01:02:03Z", "signal-" + method));
    }

    @ParameterizedTest
    @CsvSource({"REGISTER,401,REGISTER", "REGISTER,403,REGISTER", "REGISTER,486,REGISTER",
            "REGISTER,200,REGISTER", "UNREGISTER,200,REGISTER", "KEEPALIVE,200,HEARTBEAT",
            "ALARM,200,NOTIFY", "EXPIRED,0,REGISTER"})
    void inboundCasesPreserveObservedTimePhaseAndStatusWithoutAnyOpenView(String method, int status, String phase) throws Exception {
        emit(method, status, status == 200 || status == 0 ? "binding-C3" : null, 1, app.runtime().runId());
        JsonNode page = read("timeline", Map.of("peerId", ids.get(UPPER), "includeHeartbeat", "true", "waitMs", "100"));
        assertThat(page.path("items")).isNotEmpty();
        assertThat(page.path("items")).anySatisfy(event -> {
            schema("DS2Evidence", (ObjectNode) event);
            assertThat(event.at("/actor/id").asText()).isEqualTo(ids.get(UPPER));
            assertThat(event.path("observation").asText()).isEqualTo(status == 0 ? "LOCAL" : "SENT");
            assertThat(event.path("protocol").asText()).isEqualTo("SIP");
            assertThat(event.path("phase").asText()).isEqualTo(phase);
            assertThat(event.path("upperGeneration").asLong()).isOne();
            assertThat(event.path("at").asText()).isEqualTo("2026-12-26T01:02:03Z");
            assertThat(event.path("correlation").asText()).isEqualTo("signal-" + method);
            assertThat(event.path("message").asText()).contains(method);
            if (status > 0) assertThat(event.path("message").asText()).contains(Integer.toString(status));
            if (status >= 400) assertThat(event.has("leaseId")).isFalse();
            else assertThat(event.path("leaseId").asText()).isEqualTo("lease-C3");
        });
        assertThat(labs.listLabs(SCENE, null, null)).isEmpty();
        assertThat(labs.listAllSessions(null)).isEmpty();
    }

    @Test
    void ignoreWrongRunOrGenerationAndCombinePeerBindingCorrelationAndHeartbeatFilters() throws Exception {
        emit("REGISTER", 200, "binding-C3", 1, "other-run");
        emit("REGISTER", 200, "binding-C3", 9, app.runtime().runId());
        emit("KEEPALIVE", 200, "binding-C3", 1, app.runtime().runId());
        emit("ALARM", 200, "binding-C3", 1, app.runtime().runId());
        var page = read("timeline", Map.of("peerId", ids.get(UPPER), "bindingId", "binding-C3", "includeHeartbeat", "false"));
        assertThat(page.path("items")).isNotEmpty().allSatisfy(e -> assertThat(e.path("message").asText()).contains("ALARM"));
        assertThat(read("timeline", Map.of("peerId", ids.get(LOWER))).path("items")).isEmpty();
        assertThat(read("timeline", Map.of("bindingId", "wrong")).path("items")).isEmpty();
        assertThat(read("timeline", Map.of("correlation", "wrong")).path("items")).isEmpty();
        assertThat(read("timeline", Map.of("since", "2026-12-26T02:00:00Z")).path("items")).isEmpty();
        assertThat(read("timeline", Map.of("until", "2026-12-26T00:59:59Z")).path("items")).isEmpty();
        assertThat(read("timeline", Map.of("after", page.path("nextAfter").asText())).path("items")).isEmpty();
    }

    @Test
    void registrationFilterNeverReturnsAnUnrelatedLocalBinding() throws Exception {
        assertThat(registrations(Map.of("bindingId", "not-found"))).isEmpty();
        assertThat(registrations(Map.of("gbId", "34020000001320009999"))).isEmpty();
    }

    @Test
    void profileIdentifiersSurviveRecordingWhileNoWireSendIsInferred() throws Exception {
        String id = open(Route.C7a, true);
        var op = success(write("play", id, Route.C7a.live(true)));
        var timeline = read("timeline", Map.of("labId", id, "operationId", op.path("operationId").asText()));
        assertThat(timeline.path("items")).isNotEmpty().allSatisfy(item ->
                assertThat(item.path("observation").asText()).isEqualTo("LOCAL"));
        assertThat(labs.extract(SCENE, id, obj().put("scope", "ALL")).toString()).contains("prof-C1");
    }
}
