package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import io.github.lunasaw.devicesimulator.v2.http.V2Router;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZlmDecodeAndPreviewTest {

    @Test
    void fmp4ReaderSlicesCompleteFragmentsAndRebasesTfdtPerTrack() throws Exception {
        byte[] ftyp = box("ftyp", new byte[]{'i', 's', 'o', '5', 0, 0, 0, 1});
        byte[] audioTrak = trakBox(1, "soun");
        byte[] videoTrak = trakBox(2, "vide");
        byte[] moov = box("moov", concat(audioTrak, videoTrak));

        byte[] audioMoof1 = moofBox(1, 0, 90_000L);
        byte[] audioMdat1 = box("mdat", new byte[]{1, 2, 3, 4});
        byte[] videoMoof1 = moofBox(2, 1, 500_000L);
        byte[] videoMdat1 = box("mdat", new byte[]{5, 6, 7, 8});
        byte[] videoMoof2 = moofBox(2, 1, 503_600L);
        byte[] videoMdat2 = box("mdat", new byte[]{9, 10, 11, 12});
        byte[] truncatedTail = new byte[]{0, 0, 0, 40, 'm', 'o', 'o', 'f', 1, 2}; // incomplete trailing box

        byte[] stream = concat(ftyp, moov, audioMoof1, audioMdat1, videoMoof1, videoMdat1, videoMoof2, videoMdat2, truncatedTail);

        assertThat(ZlmFmp4Reader.findVideoTrackId(moov)).isEqualTo(2);

        byte[] clip = ZlmFmp4Reader.extractCompleteClip(
                new ByteArrayInputStream(stream), 2, System.nanoTime() + Duration.ofSeconds(5).toNanos(), 1024 * 1024);
        assertThat(clip).isNotNull();
        // Output should include ftyp + moov + 1 audio frag + 2 video frags, and exclude truncatedTail
        assertThat(clip.length).isEqualTo(stream.length - truncatedTail.length);
        assertThat(new String(clip, 4, 4, StandardCharsets.US_ASCII)).isEqualTo("ftyp");

        // Verify tfdt values were rebased per track: video #1 -> 0, video #2 -> 3600
        Map<Integer, Long> origins = new HashMap<>();
        byte[] copy1 = videoMoof1.clone();
        byte[] copy2 = videoMoof2.clone();
        assertThat(ZlmFmp4Reader.rebaseMoofDecodeTimes(copy1, 2, origins)).isTrue();
        assertThat(ZlmFmp4Reader.rebaseMoofDecodeTimes(copy2, 2, origins)).isTrue();
        assertThat(readTfdtV1(copy1)).isEqualTo(0L);
        assertThat(readTfdtV1(copy2)).isEqualTo(3_600L);
    }

    @Test
    void ffmpegDecoderDetectsFormatsCountsFramesAndRespectsPropertyDefaults() {
        assertThat(FfmpegDecoderObserver.detectInputFormat(new byte[]{0, 0, 0, 1, 0x67, 0x42, 0, 0x1e})).isEqualTo("h264");
        assertThat(FfmpegDecoderObserver.detectInputFormat(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'})).isEqualTo("mp4");
        assertThat(FfmpegDecoderObserver.detectInputFormat(new byte[]{1, 2, 3, 4, 5, 6, 7, 8})).isNull();

        String sampleFrameCrc = """
                #tb 0: 1/25
                #media_type 0: video
                0,          0,          0,        1,    23040, 0x12345678
                0,          1,          1,        1,    23040, 0x23456789
                """;
        assertThat(FfmpegDecoderObserver.countDecodedFrames(sampleFrameCrc)).isEqualTo(2L);
        assertThat(FfmpegDecoderObserver.countDecodedFrames("# comment only\n")).isEqualTo(0L);

        assertThat(FfmpegDecoderObserver.createFromProperties(new Properties())).isNull();
        Properties disabled = new Properties();
        disabled.setProperty(FfmpegDecoderObserver.PROP_MEDIA_DECODER, "none");
        assertThat(FfmpegDecoderObserver.createFromProperties(disabled)).isNull();

        Properties invalid = new Properties();
        invalid.setProperty(FfmpegDecoderObserver.PROP_MEDIA_DECODER, "bogus");
        assertThatThrownBy(() -> FfmpegDecoderObserver.createFromProperties(invalid))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ffmpegDecoderDecodesRealH264AndFmp4AndRejectsCorruptData() {
        Assumptions.assumeTrue(FfmpegDecoderObserver.isExecutable("ffmpeg"), "host ffmpeg unavailable");
        FfmpegDecoderObserver decoder = new FfmpegDecoderObserver();

        byte[] annexB = SyntheticMediaCodec.buildH264AccessUnit("TEST", 1L, System.currentTimeMillis());
        var h264Res = decoder.decode("M1", "C1", annexB);
        assertThat(h264Res).isNotNull();
        assertThat(h264Res.ok()).as("h264 decode: %s", h264Res.errorMessage()).isTrue();
        assertThat(h264Res.decodedFrames()).isGreaterThanOrEqualTo(1L);
        assertThat(h264Res.decoderName()).isEqualTo("ffmpeg");

        byte[] fmp4 = SyntheticMediaCodec.buildFragmentedMp4(List.of(annexB), 10, false);
        var mp4Res = decoder.decode("M1", "C1", fmp4);
        assertThat(mp4Res).isNotNull();
        assertThat(mp4Res.ok()).as("fmp4 decode: %s", mp4Res.errorMessage()).isTrue();
        assertThat(mp4Res.decodedFrames()).isGreaterThanOrEqualTo(1L);

        var corruptRes = decoder.decode("M1", "C1", new byte[]{0, 0, 0, 1, 0x65, (byte) 0xff, (byte) 0xee, (byte) 0xdd, 0x11, 0x22});
        assertThat(corruptRes).isNotNull();
        assertThat(corruptRes.ok()).isFalse();

        assertThat(decoder.decode("M1", "C1", null)).isNull();
        assertThat(decoder.decode("M1", "C1", new byte[0])).isNull();
    }

    @Test
    void embeddedZlmClosedLoopDecodesAndServesPlayableReceiverFmp4(@TempDir Path dir) throws Exception {
        var current = EmbeddedZlmServer.Platform.detect();
        boolean hasBundledBinary = current.resourceCandidates().stream()
                .anyMatch(p -> getClass().getClassLoader().getResource(p) != null);
        Assumptions.assumeTrue(hasBundledBinary, "No bundled MediaServer binary for " + current.id());
        Assumptions.assumeTrue(FfmpegDecoderObserver.isExecutable("ffmpeg"), "host ffmpeg unavailable");

        try (var zlm = EmbeddedZlmServer.start(dir.resolve("zlm"), EmbeddedZlmServer.Options.defaults(EmbeddedZlmServer.Mode.REQUIRED))) {
            Properties props = new Properties();
            props.setProperty("v2.adapters", "loopback");
            props.setProperty(FfmpegDecoderObserver.PROP_MEDIA_DECODER, "ffmpeg");
            zlm.applyTo(props);

            try (var app = V2Application.withLoopbackAdapters(
                    dir.resolve("v2"), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    UUID.randomUUID().toString(), true, props)) {

                // 1. Provision quick GB28181 demo (scene + local GB_UPPER + GB IPC + registered + lab tab)
                ObjectNode demoOp = awaitOp(app, app.scenes().startDemo(
                        app.operations(), "demo-zlm-1", "fp-demo-zlm-1", "GB28181", "V-ZLM"));
                assertThat(demoOp.path("state").asText()).as("startDemo: %s", demoOp).isEqualTo("SUCCEEDED");
                String sceneId = demoOp.path("sceneId").asText();
                String labId = demoOp.path("labId").asText();

                // 2. Play live video through embedded ZLM + real FfmpegDecoderObserver
                ObjectNode playBody = StrictJson.obj().put("observationMs", 4000).put("transport", "UDP");
                playBody.set("media", StrictJson.obj().put("type", "LIVE").put("stream", "MAIN"));
                ObjectNode playOp = awaitOp(app, app.labs().play(
                        app.operations(), "zlm-play-1", "fp-zlm-play-1", sceneId, labId, playBody));
                assertThat(playOp.path("state").asText()).as("playOp: %s", playOp).isEqualTo("SUCCEEDED");
                String sessionId = playOp.path("sessionId").asText();

                ObjectNode session = app.labs().getSession(sceneId, sessionId);
                assertThat(session.path("state").asText()).isEqualTo("ACTIVE");
                assertThat(session.has("issue")).as("session should have no OBSERVATION_MISSING issue: %s", session).isFalse();
                assertThat(stageState(session, "SIGNAL")).isEqualTo("SUCCEEDED");
                assertThat(stageState(session, "FIRST_PACKET")).isEqualTo("SUCCEEDED");
                assertThat(stageState(session, "DECODE")).isEqualTo("SUCCEEDED");
                assertThat(session.at("/receiver/decodedFrames").asLong()).isGreaterThanOrEqualTo(1L);

                // 3. Open RECEIVER preview via V2Router and read live ZLM fMP4 bytes
                ObjectNode pvBody = StrictJson.obj().put("viewId", "V-ZLM").put("labId", labId);
                pvBody.set("source", StrictJson.obj().put("source", "RECEIVER").put("sessionId", sessionId));
                var openResp = dispatch(app, "openPreview", "POST", "/sim/v2/scenes/" + sceneId + "/previews",
                        Map.of("sceneId", sceneId), Map.of(), pvBody);
                assertThat(openResp.status()).isIn(200, 202);
                ObjectNode pvOp = awaitOp(app, (ObjectNode) StrictJson.MAPPER.readTree(openResp.body()));
                assertThat(pvOp.path("state").asText()).as("openPreview: %s", pvOp).isEqualTo("SUCCEEDED");
                String previewId = pvOp.path("previewId").asText();
                assertThat(previewId).isNotBlank();

                var contentResp = dispatch(app, "previewContent", "GET",
                        "/sim/v2/scenes/" + sceneId + "/previews/" + previewId + "/content",
                        Map.of("sceneId", sceneId, "previewId", previewId), Map.of("viewId", "V-ZLM"), null);
                assertThat(contentResp.status()).isEqualTo(200);
                assertThat(contentResp.contentType()).isEqualTo("video/mp4");
                assertThat(contentResp.body().length).isGreaterThan(512);
                assertThat(new String(contentResp.body(), 4, 4, StandardCharsets.US_ASCII)).isEqualTo("ftyp");

                // Prove the exact bytes delivered to PreviewPlayer <video> decode into real frames via ffmpeg
                var browserDecode = new FfmpegDecoderObserver().decode(sessionId, "C1", contentResp.body());
                assertThat(browserDecode).isNotNull();
                assertThat(browserDecode.ok()).as("browser fMP4 decode: %s", browserDecode.errorMessage()).isTrue();
                assertThat(browserDecode.decodedFrames()).isGreaterThanOrEqualTo(1L);

                // 4. Stop session and confirm ZLM stream registration is removed (preview refuses fallback)
                ObjectNode stopOp = awaitOp(app, app.labs().stopSession(
                        app.operations(), "zlm-stop-1", "fp-zlm-stop-1", sceneId, sessionId));
                assertThat(stopOp.path("state").asText()).isEqualTo("SUCCEEDED");
                assertThat(app.adapterBundle().registry().zlmStream(sessionId)).isNull();
                assertThatThrownBy(() -> dispatch(app, "previewContent", "GET",
                        "/sim/v2/scenes/" + sceneId + "/previews/" + previewId + "/content",
                        Map.of("sceneId", sceneId, "previewId", previewId), Map.of("viewId", "V-ZLM"), null))
                        .isInstanceOf(V2Exception.class);
            }
        }
    }

    private static ObjectNode awaitOp(V2Application app, ObjectNode receipt) throws InterruptedException {
        return app.operations().awaitTerminal(receipt.path("operationId").asText(), 10_000);
    }

    private static V2Router.Response dispatch(V2Application app, String opId, String method, String path,
                                              Map<String, String> pathParams, Map<String, String> queryParams,
                                              ObjectNode body) {
        var op = app.catalog().operation(opId);
        var ctx = new V2Router.RequestContext(
                op, method, path, path, pathParams, queryParams, Map.of(), body,
                app.runtime().runId(), UUID.randomUUID().toString(), null, "EXECUTE", null, true);
        return app.router().handler(opId).handle(ctx);
    }

    private static String stageState(ObjectNode session, String phase) {
        for (JsonNode st : session.path("stages")) {
            if (phase.equals(st.path("phase").asText())) return st.path("state").asText();
        }
        return null;
    }

    private static byte[] trakBox(int trackId, String handlerType) {
        byte[] tkhdBody = new byte[24];
        tkhdBody[0] = 0; // version 0
        writeU32(tkhdBody, 12, trackId);
        byte[] tkhd = box("tkhd", tkhdBody);

        byte[] hdlrBody = new byte[12];
        byte[] h = handlerType.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(h, 0, hdlrBody, 8, 4);
        byte[] hdlr = box("hdlr", hdlrBody);
        byte[] mdia = box("mdia", hdlr);
        return box("trak", concat(tkhd, mdia));
    }

    private static byte[] moofBox(int trackId, int tfdtVersion, long baseTime) {
        byte[] tfhdBody = new byte[8];
        writeU32(tfhdBody, 4, trackId);
        byte[] tfhd = box("tfhd", tfhdBody);

        byte[] tfdtBody = tfdtVersion == 1 ? new byte[12] : new byte[8];
        tfdtBody[0] = (byte) tfdtVersion;
        if (tfdtVersion == 1) {
            writeU32(tfdtBody, 4, (int) (baseTime >>> 32));
            writeU32(tfdtBody, 8, (int) baseTime);
        } else {
            writeU32(tfdtBody, 4, (int) baseTime);
        }
        byte[] tfdt = box("tfdt", tfdtBody);
        return box("moof", box("traf", concat(tfhd, tfdt)));
    }

    private static long readTfdtV1(byte[] moof) {
        int off = 44;
        long hi = ((moof[off] & 0xFFL) << 24) | ((moof[off + 1] & 0xFFL) << 16)
                | ((moof[off + 2] & 0xFFL) << 8) | (moof[off + 3] & 0xFFL);
        long lo = ((moof[off + 4] & 0xFFL) << 24) | ((moof[off + 5] & 0xFFL) << 16)
                | ((moof[off + 6] & 0xFFL) << 8) | (moof[off + 7] & 0xFFL);
        return (hi << 32) | lo;
    }

    private static byte[] box(String type, byte[] payload) {
        int size = 8 + payload.length;
        byte[] out = new byte[size];
        writeU32(out, 0, size);
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, out, 4, 4);
        System.arraycopy(payload, 0, out, 8, payload.length);
        return out;
    }

    private static void writeU32(byte[] buf, int off, int val) {
        buf[off] = (byte) ((val >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }
}
