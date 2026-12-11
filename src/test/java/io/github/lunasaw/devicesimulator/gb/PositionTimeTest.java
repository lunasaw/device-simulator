package io.github.lunasaw.devicesimulator.gb;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PositionTimeTest {
    @Test void formatsWallClockAcrossMidnightAtTheStation() {
        Instant instant = Instant.parse("2026-12-11T16:30:01.987Z");
        assertEquals("2026-12-12T00:30:01", GbEngine.positionTime(
                Clock.fixed(instant, SingleGbMain.positionZone("Asia/Shanghai"))));
        assertEquals("2026-12-11T16:30:01", GbEngine.positionTime(
                Clock.fixed(instant, SingleGbMain.positionZone("UTC"))));
    }

    @Test void validatesStationZoneAndLeavesDefaultToTheJvm() {
        assertEquals(ZoneId.systemDefault(), SingleGbMain.positionZone(null));
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.positionZone("invalid/site"));
    }
}
