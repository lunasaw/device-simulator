package io.github.lunasaw.devicesimulator.onvif;

import org.junit.jupiter.api.Test;

final class OnvifEngineTest {
    @Test void twoLoopbackCamerasSpeakDiscoveryAndSoapAndStopIndependently() throws Exception {
        OnvifEngineCheck.main(new String[0]);
    }
}
