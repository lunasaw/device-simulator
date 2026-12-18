package io.github.lunasaw.devicesimulator.gb;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class SingleGbMonitorTest {
    @Test void logsAndHeartbeatSamplesHaveIndependentBoundsAndOrder() {
        var journal = new SingleGbMonitor();
        for (long i=0; i<120; i++)
            journal.record("MESSAGE","Keepalive","out",200,i);
        var old = journal.events();
        journal.record("MESSAGE","Keepalive","out",null,2300L);
        journal.record("ACK","media","in",null,null);
        var events = journal.events();
        assertEquals(100,events.size());
        assertEquals("ACK",events.get(0).method());
        assertEquals(22L,events.get(99).elapsedMs());
        assertEquals(119L,old.get(0).elapsedMs());
        var samples = journal.heartbeats();
        assertEquals(30,samples.size());
        assertEquals(91L,samples.get(0).elapsedMs());
        assertTrue(samples.get(0).ok());
        assertFalse(samples.get(29).ok());
    }
}
