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
    @Test void requiresExplicitAndBoundedCompatibility() {
        var arguments=new String[]{DEVICE,"15060","13000","13080"};
        var receiver=SingleGbMain.Options.parse(arguments,"true","13063").receiver();
        assertTrue(receiver.allows(13000) && receiver.allows(13063));
        assertFalse(receiver.allows(12999) || receiver.allows(13064));
        assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(arguments,"false","13063"));
        assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(arguments,"true",null));
        assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(arguments,null,"13063"));
        for(String max:java.util.List.of("12999","13064","65536","port"))
            assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(arguments,"true",max));
        assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(
                new String[]{DEVICE,"13001","13000","13080"},"true","13063"));
        assertThrows(IllegalArgumentException.class,()->SingleGbMain.Options.parse(
                new String[]{DEVICE,"15060","13000","13001"},"true","13063"));
    }
}
