package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.runtime.DeploymentPolicy;
import io.github.lunasaw.devicesimulator.v2.runtime.LogRingBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Isolated unit tests for SyntheticMediaCodec, LoopbackSipSupport PTZ/XML, Preview isolation, and adapter mode wiring. */
class SyntheticMediaCodecAndAdapterIsolationTest {

    @Test
    void h264PsRtpAndH264RtpRoundTripDemuxAndValidateFrames() {
        byte[] annexB = SyntheticMediaCodec.buildH264AccessUnit("D1:C1", 7L, 1700000000000L);
        SyntheticMediaCodec.DecodedFrame direct = SyntheticMediaCodec.parseH264AccessUnit(annexB);
        assertThat(direct).isNotNull();
        assertThat(direct.validVideoFrame()).isTrue();
        assertThat(direct.hasSps()).isTrue();
        assertThat(direct.hasPps()).isTrue();
        assertThat(direct.hasIdr()).isTrue();
        assertThat(direct.metadata()).startsWith("D1:C1#7@");

        // Reject garbage bytes
        assertThat(SyntheticMediaCodec.parseH264AccessUnit(new byte[]{1, 2, 3, 4, 5, 6, 7, 8})).isNull();

        // MPEG-2 PS over RTP round-trip (must not emit a truncated frame before PES pack completion)
        byte[] psPack = SyntheticMediaCodec.wrapMpeg2Ps(annexB, 90000L, true, 1);
        List<byte[]> psRtp = SyntheticMediaCodec.packetizeRtp(psPack, SyntheticMediaCodec.PS_PAYLOAD_TYPE, 0x123456, 10, 90000, true);
        assertThat(psRtp.size()).isGreaterThan(5);
        var psDemux = new SyntheticMediaCodec.PsRtpDemuxer();
        SyntheticMediaCodec.DecodedFrame psDecoded = null;
        for (int i = 0; i < psRtp.size(); i++) {
            byte[] pkt = psRtp.get(i);
            var hdr = SyntheticMediaCodec.parseRtpHeader(pkt, pkt.length);
            assertThat(hdr).isNotNull();
            assertThat(hdr.ssrc()).isEqualTo(0x123456);
            assertThat(hdr.payloadType()).isEqualTo(SyntheticMediaCodec.PS_PAYLOAD_TYPE);
            var f = psDemux.feed(pkt, hdr.payloadOffset(), pkt.length - hdr.payloadOffset(), hdr.marker());
            if (i < psRtp.size() - 1) assertThat(f).isNull();
            if (f != null) psDecoded = f;
        }
        assertThat(psDecoded).isNotNull();
        assertThat(psDecoded.validVideoFrame()).isTrue();
        assertThat(psDecoded.metadata()).startsWith("D1:C1#7@");
        assertThat(psDecoded.annexB().length).isEqualTo(annexB.length);

        // RFC 6184 H.264 over RTP round-trip
        List<byte[]> h264Rtp = SyntheticMediaCodec.packetizeH264Rtp(annexB, SyntheticMediaCodec.H264_PAYLOAD_TYPE, 0x654321, 1, 4500);
        var depkt = new SyntheticMediaCodec.H264RtpDepacketizer();
        SyntheticMediaCodec.DecodedFrame h264Decoded = null;
        for (byte[] pkt : h264Rtp) {
            var hdr = SyntheticMediaCodec.parseRtpHeader(pkt, pkt.length);
            assertThat(hdr).isNotNull();
            var f = depkt.feed(hdr, pkt, pkt.length);
            if (f != null) h264Decoded = f;
        }
        assertThat(h264Decoded).isNotNull();
        assertThat(h264Decoded.validVideoFrame()).isTrue();
        assertThat(h264Decoded.metadata()).startsWith("D1:C1#7@");
    }

    @Test
    void pureJavaFragmentedMp4WavAndJpegAreStructurallyValid() {
        byte[] annexB = SyntheticMediaCodec.buildH264AccessUnit("LOCAL:D1:C1", 1L, 1700000000000L);
        byte[] fmp4 = SyntheticMediaCodec.buildPureJavaFragmentedMp4(annexB);
        // Walk top-level ISO BMFF boxes and verify exact sizes + expected box sequence
        int off = 0;
        List<String> boxes = new java.util.ArrayList<>();
        ByteBuffer bb = ByteBuffer.wrap(fmp4);
        while (off + 8 <= fmp4.length) {
            int sz = bb.getInt(off);
            String type = new String(fmp4, off + 4, 4, StandardCharsets.US_ASCII);
            assertThat(sz).isGreaterThanOrEqualTo(8);
            assertThat(off + sz).isLessThanOrEqualTo(fmp4.length);
            boxes.add(type);
            off += sz;
        }
        assertThat(off).isEqualTo(fmp4.length);
        assertThat(boxes).containsExactly("ftyp", "moov", "moof", "mdat");
        assertThat(new String(fmp4, StandardCharsets.ISO_8859_1)).contains("LOCAL:D1:C1#1@");

        // Multi-frame fMP4 carries multiple IDR access units cleanly
        byte[] f2 = SyntheticMediaCodec.buildH264AccessUnit("LOCAL:D1:C1", 2L, 1700000000100L);
        byte[] multiFmp4 = SyntheticMediaCodec.buildPureJavaFragmentedMp4(List.of(annexB, f2), 10);
        String multiStr = new String(multiFmp4, StandardCharsets.ISO_8859_1);
        assertThat(multiStr).contains("LOCAL:D1:C1#1@").contains("LOCAL:D1:C1#2@");
        assertThat(multiFmp4.length).isGreaterThan(fmp4.length + 10000);

        // PCMA -> PCM16 -> WAV
        byte[] pcma = SyntheticMediaCodec.encodePcmaTone(0L, 800);
        assertThat(SyntheticMediaCodec.computeDbfs(pcma)).isGreaterThan(-50.0);
        byte[] wav = SyntheticMediaCodec.buildWavFromPcm16Le(SyntheticMediaCodec.decodePcmaToPcm16Le(pcma), 8000);
        assertThat(new String(wav, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("RIFF");
        assertThat(new String(wav, 8, 4, StandardCharsets.US_ASCII)).isEqualTo("WAVE");
        assertThat(wav.length).isEqualTo(44 + 800 * 2);

        // JPEG snapshot SOI / EOI markers
        byte[] jpg = SyntheticMediaCodec.renderJpeg("D1/C1", "LOCAL S1", 45.0, -10.0, 2.5);
        assertThat(jpg.length).isGreaterThan(20);
        assertThat(jpg[0]).isEqualTo((byte) 0xFF);
        assertThat(jpg[1]).isEqualTo((byte) 0xD8);
        assertThat(jpg[jpg.length - 2]).isEqualTo((byte) 0xFF);
        assertThat(jpg[jpg.length - 1]).isEqualTo((byte) 0xD9);
    }

    @Test
    void gbPtzA3HexCodecRoundTripsAndPreviewStrictlySeparatesLocalFromReceiver() {
        String moveHex = LoopbackSipSupport.encodeGbPtzHex(StrictJson.obj()
                .put("action", "MOVE").put("pan", 0.5).put("tilt", 0.25).put("zoom", 0.0));
        ObjectNode decodedMove = LoopbackSipSupport.decodeGbPtzHex(moveHex);
        assertThat(decodedMove.path("action").asText()).isEqualTo("MOVE");
        assertThat(decodedMove.path("pan").asDouble()).isGreaterThan(0.4);
        assertThat(decodedMove.path("tilt").asDouble()).isGreaterThan(0.2);

        String presetHex = LoopbackSipSupport.encodeGbPtzHex(StrictJson.obj()
                .put("action", "SAVE_PRESET").put("presetId", "P3").put("name", "Gate"));
        ObjectNode decodedPreset = LoopbackSipSupport.decodeGbPtzHex(presetHex);
        assertThat(decodedPreset.path("action").asText()).isEqualTo("SAVE_PRESET");
        assertThat(decodedPreset.path("presetId").asText()).isEqualTo("P3");

        // Preview isolation: RECEIVER without decoded frame MUST throw PRECONDITION (never fall back to LOCAL)
        Properties props = new Properties();
        var reg = new LoopbackProtocolRegistry(new DeploymentPolicy(props), props, new LogRingBuffer(32));
        var previewGw = new LoopbackPreviewStreamGateway(reg, false);

        var localPayload = previewGw.openStream("S1", StrictJson.obj()
                .put("source", "LOCAL").put("deviceId", "D1").put("channelId", "C1"));
        assertThat(localPayload.contentType()).isEqualTo("video/mp4");
        assertThat(localPayload.codecHeader()).isEqualTo("avc1.42C01E");
        assertThat(new String(localPayload.bytes(), StandardCharsets.ISO_8859_1)).contains("LOCAL:D1:C1");

        assertThatThrownBy(() -> previewGw.openStream("S1", StrictJson.obj()
                .put("source", "RECEIVER").put("sessionId", "M-UNDECODED")))
                .isInstanceOf(V2Exception.class)
                .extracting("httpStatus", "code").containsExactly(422, "PRECONDITION");

        // Once receiver decodes an actual frame, RECEIVER returns that exact received frame (not LOCAL)
        var buf = reg.registerSessionBuffer(new LoopbackProtocolRegistry.SessionMediaBuffer("M-OK", "D1", "C1", "GB28181"));
        byte[] rxAnnexB = SyntheticMediaCodec.buildH264AccessUnit("RX-WIRE:D1:C1", 99L, 1700000009999L);
        buf.recordDecodedVideo(SyntheticMediaCodec.parseH264AccessUnit(rxAnnexB));

        var rxPayload = previewGw.openStream("S1", StrictJson.obj()
                .put("source", "RECEIVER").put("sessionId", "M-OK"));
        assertThat(rxPayload.contentType()).isEqualTo("video/mp4");
        assertThat(new String(rxPayload.bytes(), StandardCharsets.ISO_8859_1)).contains("RX-WIRE:D1:C1#99@");
        assertThat(new String(rxPayload.bytes(), StandardCharsets.ISO_8859_1)).doesNotContain("LOCAL:D1:C1");
    }

    @Test
    void v2ApplicationDefaultsToIsolatedMockAndSupportsLoopbackModeSwitch(@TempDir Path dir) {
        try (V2Application mockApp = new V2Application(dir.resolve("m"), "run-m", "tok-m", "pg-m", false, new Properties())) {
            assertThat(mockApp.adapterBundle().mode()).isEqualTo(V2AdapterBundle.Mode.MOCK);
            assertThat(mockApp.adapterBundle().registry()).isNull();
        }
        Properties loopProps = new Properties();
        loopProps.setProperty("v2.adapters", "loopback");
        try (V2Application loopApp = new V2Application(dir.resolve("l"), "run-l", "tok-l", "pg-l", false, loopProps)) {
            assertThat(loopApp.adapterBundle().mode()).isEqualTo(V2AdapterBundle.Mode.LOOPBACK);
            assertThat(loopApp.adapterBundle().registry()).isNotNull();
            assertThat(loopApp.adapterBundle().registry().openSocketCount()).isZero();
        }
    }
}
