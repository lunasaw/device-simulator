package io.github.lunasaw.devicesimulator.v2.domain;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.adapter.DeviceProtocolGateway;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static io.github.lunasaw.devicesimulator.v2.http.StrictJson.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DeviceDetailPhysicalTest {
    private final DeviceService devices = mock(DeviceService.class);
    private final Clock clock = mock(Clock.class);
    private final PhysicalStateService physical = new PhysicalStateService(devices, null, clock);
    private final DeviceService.DeviceRecord rec;
    private final Instant t = Instant.parse("2026-12-23T01:00:00Z");

    DeviceDetailPhysicalTest() {
        ObjectNode config = obj();
        config.putObject("archive").put("enabled", true).put("health", "HEALTHY");
        var channels = config.putArray("channels");
        for (var id : List.of("C1", "C2")) channels.addObject().put("channelId", id).putArray("capabilities").add("PTZ");
        rec = new DeviceService.DeviceRecord("S1", "D1", config);
        rec.channels.get("C1").put("online", true);
        when(devices.requireRecord("S1", "D1")).thenReturn(rec);
        when(clock.instant()).thenReturn(t);
        when(clock.millis()).thenReturn(t.toEpochMilli());
    }

    @Test void recordingStartsOnceEndsOnceAndIsQueryableWithinItsOwnWindow() {
        assertThat(physical.record("S1", "D1", "C2", true)).isFalse();
        assertThat(physical.record("S1", "D1", "C1", true)).isTrue();
        assertThat(rec.channels.get("C1").path("recording").asBoolean()).isTrue();
        when(clock.instant()).thenReturn(t.plusSeconds(20));
        when(clock.millis()).thenReturn(t.plusSeconds(20).toEpochMilli());
        assertThat(physical.record("S1", "D1", "C1", true)).isTrue();
        var end = t.plusSeconds(60).toString();
        assertThat(physical.segments("S1", "D1", "C1", t.toString(), end)).hasSize(1);
        assertThat(physical.record("S1", "D1", "C1", false)).isTrue();
        assertThat(physical.record("S1", "D1", "C1", false)).isTrue();
        assertThat(rec.channels.get("C1").path("recording").asBoolean()).isFalse();
        var clips = physical.segments("S1", "D1", "C1", t.toString(), end);
        assertThat(clips).hasSize(1);
        assertThat(Instant.parse(clips.get(0).at("/window/end").asText())).isEqualTo(t.plusSeconds(20));
        assertThat(physical.segments("S1", "D1", "C2", t.toString(), end)).isEmpty();
        assertThat(physical.segments("S1", "D1", "C1", t.plusSeconds(21).toString(), end)).isEmpty();
    }

    @Test void resetPreservesHistoryAndDoesNotClearUnselectedAlarms() {
        var gateway = mock(DeviceProtocolGateway.class);
        when(devices.deviceGateway()).thenReturn(gateway);
        var triggered = t.minusSeconds(90).toString();
        rec.alarmsByChannel.put("C1", List.of(obj().put("alarmId", "a").put("state", "ACTIVE").put("changedAt", triggered),
                obj().put("alarmId", "b").put("state", "ACTIVE")));
        physical.resetAlarms("S1", "D1", "C1", Set.of("a"));
        assertThat(physical.listAlarms("S1", "D1", "C1")).extracting(a -> a.path("state").asText())
                .containsExactly("CLEARED", "ACTIVE");
        var current = physical.listAlarms("S1", "D1", "C1").get(0);
        assertThat(current.path("changedAt").asText()).isEqualTo(t.toString());
        assertThat(current.has("triggeredAt")).isFalse();
        assertThat(physical.alarmHistory("S1", "D1", "C1").get(0).path("triggeredAt").asText()).isEqualTo(triggered);
        verify(gateway).onPhysicalChange(eq("D1"), eq("alarm"), eq("C1"), any());
    }

    @Test void physicalStateIdentifiesDiagonalTravelAndZoom() {
        var ptz = rec.channels.get("C1").path("ptz");
        physical.applyPtzCommand("S1", "D1", "C1", obj().put("action","MOVE").put("pan", 0.4).put("tilt", -0.6));
        assertThat(ptz.path("direction").asText()).isEqualTo("DOWN_RIGHT");
        physical.applyPtzCommand("S1", "D1", "C1", obj().put("action","MOVE").put("zoom", 0.4));
        assertThat(ptz.path("direction").asText()).isEqualTo("ZOOM_IN");
        assertThat(ptz.path("speed").asDouble()).isEqualTo(0.4);
        physical.applyPtzCommand("S1", "D1", "C1", obj().put("action","STOP"));
        assertThat(ptz.path("moving").asBoolean()).isFalse();
    }
}
