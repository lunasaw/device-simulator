package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/** Replaceable preview media gateway SPI for transient JPEG snapshots and fMP4/WAV preview streams. */
public interface PreviewStreamGateway {
    record StreamPayload(String contentType, String codecHeader, byte[] bytes) {}

    byte[] snapshotJpeg(String sceneId, String deviceId, String channelId);
    StreamPayload openStream(String sceneId, ObjectNode previewInput);

    default void onLeaseReleased(String previewId) {}
    default void close() {}

    static PreviewStreamGateway defaultSyntheticGateway() {
        return new PreviewStreamGateway() {
            private final byte[] MIN_JPEG = new byte[]{
                    (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0,
                    1, 1, 0, 0, 1, 0, 1, 0, 0, (byte) 0xFF, (byte) 0xD9};
            private final byte[] MIN_FMP4 = new byte[]{
                    0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', '5', 0, 0, 0, 1, 'i', 's', 'o', '5', 'a', 'v', 'c', '1'};
            private final byte[] MIN_WAV = "RIFF\u0024\u0000\u0000\u0000WAVEfmt \u0010\u0000\u0000\u0000\u0001\u0000\u0001\u0000\u0040\u001f\u0000\u0000\u0080\u003e\u0000\u0000\u0002\u0000\u0010\u0000data\u0000\u0000\u0000\u0000"
                    .getBytes(StandardCharsets.ISO_8859_1);

            @Override public byte[] snapshotJpeg(String sceneId, String deviceId, String channelId) {
                return MIN_JPEG.clone();
            }
            @Override public StreamPayload openStream(String sceneId, ObjectNode previewInput) {
                if ("AUDIO".equals(previewInput.path("source").asText())) {
                    return new StreamPayload("audio/wav", null, MIN_WAV.clone());
                }
                return new StreamPayload("video/mp4", "avc1.42E01E", MIN_FMP4.clone());
            }
        };
    }
}
