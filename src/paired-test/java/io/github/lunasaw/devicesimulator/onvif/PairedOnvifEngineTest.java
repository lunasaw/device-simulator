package io.github.lunasaw.devicesimulator.onvif;

import org.junit.jupiter.api.Test;

final class PairedOnvifEngineTest {
    @Test void verifiesSharedTransportAndStableWireIdentitiesThroughCoordinator() throws Exception {
        PairedOnvifEngineCheck.main(new String[0]);
    }
}
