package io.github.lunasaw.devicesimulator.gb.media;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class GbPlaybackRuntimeTest {
    @Test void defaultOffDoesNotReadOrUseRtpSettings() {
        assertNull(GbPlaybackRuntime.settings(key -> {
            assertEquals("DS_GB_PLAYBACK_ENABLED",key);
            return null;
        },"15060",null));
        assertNull(GbPlaybackRuntime.settings(Map.of("DS_GB_PLAYBACK_ENABLED","false")::get,"15060",null));
    }

    @Test void explicitlyEnabledRequiresSingleLabSipAndDistinctLoopbackPortSettings() {
        var env=Map.of("DS_GB_PLAYBACK_ENABLED","true","DS_GB_PLAYBACK_RTP_RECEIVER_PORT","21000",
                "DS_GB_PLAYBACK_RTP_SOURCE_PORT","21002");
        var config=GbPlaybackRuntime.settings(env::get,"15060",null);
        assertEquals(15060,config.sip());
        assertEquals(21000,config.rtpReceiver());
        assertEquals(21002,config.rtpSource());
        assertThrows(IllegalArgumentException.class,()->GbPlaybackRuntime.settings(env::get,null,"15060,15061"));
        assertThrows(IllegalArgumentException.class,()->GbPlaybackRuntime.settings(env::get,"21000",null));
        assertThrows(IllegalArgumentException.class,()->GbPlaybackRuntime.settings(env::get,"10.0.0.1:15060",null));
        assertThrows(IllegalArgumentException.class,()->GbPlaybackRuntime.settings(
                Map.of("DS_GB_PLAYBACK_ENABLED","1")::get,"15060",null));
    }
}
