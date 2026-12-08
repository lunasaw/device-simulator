package io.github.lunasaw.devicesimulator.onvif;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class PairedOnvifEngineTest {
    @Test void validatesExplicitScaleWithoutOpeningDevices() {
        assertEquals(2, PairedOnvifEngine.validateCapacity(2));
        assertEquals(1000, PairedOnvifEngine.validateCapacity(1000));
        assertThrows(IllegalArgumentException.class, () -> PairedOnvifEngine.validateCapacity(0));
        assertThrows(IllegalArgumentException.class, () -> PairedOnvifEngine.validateCapacity(1001));
        assertEquals(2, PairedOnvifEngine.workerCount(2));
        assertEquals(32, PairedOnvifEngine.workerCount(1000));
        assertEquals(1160, PairedOnvifEngine.requiredFreeDescriptors(1000, 32));
    }
    @Test void verifiesSharedTransportAndStableWireIdentitiesThroughCoordinator() throws Exception {
        PairedOnvifEngineCheck.main(new String[0]);
    }
}
