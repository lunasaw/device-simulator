package io.github.lunasaw.devicesimulator.gb;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class SingleGbOptionsTest {
    private static final String DEVICE = "34020000001320000001";

    @Test void acceptsExactlyOneType132DeviceAndThreeUnprivilegedPorts() {
        assertEquals(new SingleGbMain.Options(DEVICE, 15060, 13000, 13001),
                SingleGbMain.Options.parse(new String[]{DEVICE, "15060", "13000", "13001"}));
    }

    @Test void rejectsOtherDeviceTypesAndTargetsAndInvalidPorts() {
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.Options.parse(
                new String[]{"34020000001310000001", "15060", "13000", "13001"}));
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.Options.parse(
                new String[]{DEVICE, "192.168.1.7", "13000", "13001"}));
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.Options.parse(
                new String[]{DEVICE, "15060", "13000", "13000"}));
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.Options.parse(
                new String[]{DEVICE, "506", "13000", "13001"}));
        assertThrows(IllegalArgumentException.class, () -> SingleGbMain.Options.parse(
                new String[]{DEVICE, "15060", "13000", "65536"}));
    }
}
