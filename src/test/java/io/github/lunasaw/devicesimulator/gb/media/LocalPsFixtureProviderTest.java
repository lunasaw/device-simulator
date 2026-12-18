package io.github.lunasaw.devicesimulator.gb.media;

import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LocalPsFixtureProviderTest {
    private static final HexFormat HEX=HexFormat.of();

    @Test void loopAdvancesScrPtsAndDtsWithoutChangingPayloadOrCachedSource() {
        // SCR=0, PTS=45000, DTS=36000. Video payload deliberately resembles a PES prefix.
        var source=HEX.parseHex("000001ba4400040004018666cff8"
                +"000001e2001180c00a3100035f911100031941000001e2");
        var next=HEX.parseHex("000001ba4401b7ba04018666cff8"
                +"000001e2001180c00a3100714e1111007107c1000001e2");
        byte[] cached=source.clone();
        assertArrayEquals(next,LocalPsFixtureProvider.shiftedPack(source,20*90_000L));
        assertArrayEquals(cached,source);
        assertArrayEquals(next,LocalPsFixtureProvider.shiftedPack(source,(1L<<33)+20*90_000L));
    }

    @Test void meterCountsSentBytesAcrossLoopsAndForgetsOldBitrate() {
        long start=-1_000_000L;
        var meter=new LocalPsFixtureProvider.StreamMeter(start);
        meter.sent(start,1_000);
        meter.sent(start+500_000_000L,2_000);
        assertEquals(new LocalPsFixtureProvider.StreamStats(1000,3_000,24),meter.snapshot(start+1_000_000_000L));
        assertEquals(new LocalPsFixtureProvider.StreamStats(2000,3_000,0),meter.snapshot(start+2_000_000_000L));
        meter.sent(start+20_000_000_000L,4_000);
        assertEquals(new LocalPsFixtureProvider.StreamStats(21000,7_000,32),meter.snapshot(start+21_000_000_000L));
    }

    @Test void lastTickOfEach33BitClockWrapsToZero() {
        var source=HEX.parseHex("000001ba7ffffffffc018666cff8000001e200098080052fffffffff01");
        var next=HEX.parseHex("000001ba4400040004018666cff8000001e20009808005210001000101");
        assertArrayEquals(next,LocalPsFixtureProvider.shiftedPack(source,1));
    }
}
