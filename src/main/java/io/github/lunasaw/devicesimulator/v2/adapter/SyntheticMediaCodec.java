package io.github.lunasaw.devicesimulator.v2.adapter;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Self-contained media codec/container helper for loopback protocol and preview adapters.
 * Produces RFC-compliant H.264 Annex-B NAL units, MPEG-2 PS packs, RFC 3550/6184 RTP packets,
 * G.711 A-law (PCMA) audio, PCM WAV, ISO BMFF fragmented MP4 (with optional FFmpeg remux),
 * and JPEG snapshots without requiring external binaries during offline tests.
 */
public final class SyntheticMediaCodec {
    public static final int PS_PAYLOAD_TYPE = 96;
    public static final int H264_PAYLOAD_TYPE = 96;
    public static final int PCMA_PAYLOAD_TYPE = 8;
    public static final int MAX_RTP_PAYLOAD = 1200;
    public static final int VIDEO_WIDTH = 160;
    public static final int VIDEO_HEIGHT = 96;
    private static final int MB_W = VIDEO_WIDTH / 16;
    private static final int MB_H = VIDEO_HEIGHT / 16;

    // Spec-compliant Constrained Baseline Level 3.0 160x96 (10x6 MB) SPS & PPS NAL payloads (without start codes).
    private static final byte[] BASELINE_SPS = buildConstrainedBaselineSps(MB_W, MB_H);
    private static final byte[] BASELINE_PPS = buildConstrainedBaselinePps();

    // SMPTE-style 8-bar BT.601 studio-range YCbCr palette (all bytes in [16, 240], zero 0x00 bytes).
    private static final int[][] COLOR_BARS_YCBCR = new int[][]{
            {235, 128, 128}, // white
            {210, 16, 146},  // yellow
            {170, 166, 16},  // cyan
            {145, 54, 34},   // green
            {106, 202, 222}, // magenta
            {81, 90, 240},   // red
            {41, 240, 110},  // blue
            {28, 128, 128},  // dark slate
    };

    private static final byte[] FALLBACK_MIN_JPEG = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F', 0,
            1, 1, 0, 0, 1, 0, 1, 0, 0, (byte) 0xFF, (byte) 0xD9
    };

    private static final AtomicReference<Boolean> FFMPEG_CACHE = new AtomicReference<>();

    private SyntheticMediaCodec() {}

    public static boolean isFfmpegAvailable() {
        Boolean cached = FFMPEG_CACHE.get();
        if (cached != null) return cached;
        boolean ok = false;
        Process proc = null;
        try {
            proc = new ProcessBuilder("ffmpeg", "-version")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            ok = proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0;
        } catch (Exception ignored) {
            ok = false;
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
        }
        FFMPEG_CACHE.compareAndSet(null, ok);
        return FFMPEG_CACHE.get();
    }

    public record DecodedFrame(
            String metadata,
            int nalCount,
            boolean hasSps,
            boolean hasPps,
            boolean hasIdr,
            byte[] annexB
    ) {
        public boolean validVideoFrame() {
            return hasSps && hasPps && hasIdr && nalCount >= 3 && annexB != null && annexB.length > 0;
        }
    }

    /** Builds a deterministic, spec-decodable H.264 Constrained Baseline 160x96 access unit (SPS + PPS + SEI + IDR I_PCM). */
    public static byte[] buildH264AccessUnit(String tag, long frameSeq, long utcMillis) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(24576);
        writeStartCode(out);
        out.writeBytes(BASELINE_SPS);
        writeStartCode(out);
        out.writeBytes(BASELINE_PPS);

        // SEI NAL (type 6) carrying sanitized ASCII provenance tag (no secrets)
        byte[] meta = ((tag == null ? "DS2" : tag) + "#" + frameSeq + "@" + utcMillis).getBytes(StandardCharsets.UTF_8);
        int metaLen = Math.min(meta.length, 180);
        writeStartCode(out);
        out.write(0x06); // SEI NAL header
        out.write(0x05); // user_data_unregistered
        out.write(metaLen & 0xFF);
        out.write(meta, 0, metaLen);
        out.write(0x80); // rbsp_trailing_bits

        // Real decodable IDR slice using I_PCM macroblocks so browsers & ffmpeg decode actual pixels without external encoders.
        writeStartCode(out);
        out.writeBytes(buildIdrIpcmNal(tag == null ? "DS2" : tag, frameSeq));
        return out.toByteArray();
    }

    private static byte[] buildConstrainedBaselineSps(int mbW, int mbH) {
        BitWriter bw = new BitWriter();
        bw.writeBits(66, 8);       // profile_idc: Baseline
        bw.writeBits(0xC0, 8);     // constraint_set0_flag=1, constraint_set1_flag=1 (Constrained Baseline)
        bw.writeBits(30, 8);       // level_idc: 3.0
        bw.writeUE(0);             // seq_parameter_set_id
        bw.writeUE(0);             // log2_max_frame_num_minus4 (frame_num = 4 bits)
        bw.writeUE(2);             // pic_order_cnt_type = 2
        bw.writeUE(1);             // max_num_ref_frames
        bw.writeBit(0);            // gaps_in_frame_num_value_allowed_flag
        bw.writeUE(mbW - 1);       // pic_width_in_mbs_minus1
        bw.writeUE(mbH - 1);       // pic_height_in_map_units_minus1
        bw.writeBit(1);            // frame_mbs_only_flag
        bw.writeBit(1);            // direct_8x8_inference_flag
        bw.writeBit(0);            // frame_cropping_flag
        bw.writeBit(0);            // vui_parameters_present_flag
        bw.writeRbspTrailingBits();
        return rbspToEbsp((byte) 0x67, bw.toByteArray());
    }

    private static byte[] buildConstrainedBaselinePps() {
        BitWriter bw = new BitWriter();
        bw.writeUE(0);             // pic_parameter_set_id
        bw.writeUE(0);             // seq_parameter_set_id
        bw.writeBit(0);            // entropy_coding_mode_flag (CAVLC)
        bw.writeBit(0);            // bottom_field_pic_order_in_frame_present_flag
        bw.writeUE(0);             // num_slice_groups_minus1
        bw.writeUE(0);             // num_ref_idx_l0_default_active_minus1
        bw.writeUE(0);             // num_ref_idx_l1_default_active_minus1
        bw.writeBit(0);            // weighted_pred_flag
        bw.writeBits(0, 2);        // weighted_bipred_idc
        bw.writeSE(0);             // pic_init_qp_minus26
        bw.writeSE(0);             // pic_init_qs_minus26
        bw.writeSE(0);             // chroma_qp_index_offset
        bw.writeBit(1);            // deblocking_filter_control_present_flag
        bw.writeBit(0);            // constrained_intra_pred_flag
        bw.writeBit(0);            // redundant_pic_cnt_present_flag
        bw.writeRbspTrailingBits();
        return rbspToEbsp((byte) 0x68, bw.toByteArray());
    }

    private static byte[] buildIdrIpcmNal(String tag, long frameSeq) {
        boolean isLocal = tag.startsWith("LOCAL:");
        boolean isOnvif = tag.contains("main") || tag.contains("sub") || tag.contains("ONVIF");
        // Lower status band accent color distinguishes LOCAL preview vs GB/ONVIF received stream
        int[] accent = isLocal ? new int[]{140, 185, 65} : (isOnvif ? new int[]{135, 195, 190} : new int[]{145, 70, 50});
        int[] darkBg = new int[]{30, 134, 124};
        int[] brightBar = new int[]{232, 128, 128};
        int[] scanAccent = isLocal ? new int[]{190, 200, 90} : new int[]{205, 80, 175};

        // Smooth moving indicator x position driven by frameSeq
        int scanX = (int) (((Math.abs(frameSeq) * 6L) % (VIDEO_WIDTH - 24)));
        int pulsePhase = (int) (Math.abs(frameSeq) % 8L);

        // Pre-render studio-range YUV 4:2:0 plane (all values clamped to [16, 240] so zero 0x00 emulation bytes occur)
        byte[] yPlane = new byte[VIDEO_WIDTH * VIDEO_HEIGHT];
        byte[] cbPlane = new byte[(VIDEO_WIDTH / 2) * (VIDEO_HEIGHT / 2)];
        byte[] crPlane = new byte[(VIDEO_WIDTH / 2) * (VIDEO_HEIGHT / 2)];
        int barW = VIDEO_WIDTH / COLOR_BARS_YCBCR.length;

        for (int y = 0; y < VIDEO_HEIGHT; y++) {
            for (int x = 0; x < VIDEO_WIDTH; x++) {
                int[] color;
                if (y < 52) {
                    int barIdx = Math.min(COLOR_BARS_YCBCR.length - 1, x / barW);
                    color = COLOR_BARS_YCBCR[barIdx];
                } else if (y < 58) {
                    color = accent;
                } else if (y >= 64 && y < 78) {
                    color = (x >= scanX && x < scanX + 24) ? brightBar : darkBg;
                } else if (y >= 82 && y < 90) {
                    int step = x / 20;
                    color = (step == pulsePhase) ? scanAccent : darkBg;
                } else {
                    color = darkBg;
                }
                yPlane[y * VIDEO_WIDTH + x] = (byte) color[0];
                if ((y & 1) == 0 && (x & 1) == 0) {
                    int cIdx = (y >> 1) * (VIDEO_WIDTH >> 1) + (x >> 1);
                    cbPlane[cIdx] = (byte) color[1];
                    crPlane[cIdx] = (byte) color[2];
                }
            }
        }

        BitWriter bw = new BitWriter(MB_W * MB_H * 390 + 64);
        bw.writeUE(0);                              // first_mb_in_slice
        bw.writeUE(7);                              // slice_type: I-slice (all MBs intra)
        bw.writeUE(0);                              // pic_parameter_set_id
        bw.writeBits(0, 4);                         // frame_num (IDR must be 0)
        bw.writeUE((int) (Math.abs(frameSeq) & 0x7FFF)); // idr_pic_id
        // dec_ref_pic_marking() for IdrPicFlag == 1
        bw.writeBit(0);                             // no_output_of_prior_pics_flag
        bw.writeBit(0);                             // long_term_reference_flag
        bw.writeSE(0);                              // slice_qp_delta
        bw.writeUE(1);                              // disable_deblocking_filter_idc = 1 (off)

        for (int mbY = 0; mbY < MB_H; mbY++) {
            for (int mbX = 0; mbX < MB_W; mbX++) {
                bw.writeUE(25);                     // mb_type = I_PCM
                bw.alignZero();                     // pcm_alignment_zero_bit
                for (int dy = 0; dy < 16; dy++) {
                    int rowOff = (mbY * 16 + dy) * VIDEO_WIDTH + mbX * 16;
                    bw.writeBytes(yPlane, rowOff, 16);
                }
                int cStride = VIDEO_WIDTH >> 1;
                for (int dy = 0; dy < 8; dy++) {
                    int rowOff = (mbY * 8 + dy) * cStride + mbX * 8;
                    bw.writeBytes(cbPlane, rowOff, 8);
                }
                for (int dy = 0; dy < 8; dy++) {
                    int rowOff = (mbY * 8 + dy) * cStride + mbX * 8;
                    bw.writeBytes(crPlane, rowOff, 8);
                }
            }
        }
        bw.writeRbspTrailingBits();
        return rbspToEbsp((byte) 0x65, bw.toByteArray());
    }

    private static byte[] rbspToEbsp(byte nalHeader, byte[] rbsp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(rbsp.length + 16);
        out.write(nalHeader);
        int zeroCount = 0;
        for (byte raw : rbsp) {
            int b = raw & 0xFF;
            if (zeroCount == 2 && (b & 0xFC) == 0) {
                out.write(0x03);
                zeroCount = 0;
            }
            out.write(b);
            zeroCount = (b == 0) ? zeroCount + 1 : 0;
        }
        return out.toByteArray();
    }

    private static final class BitWriter {
        private final ByteArrayOutputStream out;
        private int curByte;
        private int bitCount;

        BitWriter() { this(64); }
        BitWriter(int initialCapacity) { this.out = new ByteArrayOutputStream(initialCapacity); }

        void writeBit(int bit) {
            curByte = (curByte << 1) | (bit & 1);
            if (++bitCount == 8) {
                out.write(curByte);
                curByte = 0;
                bitCount = 0;
            }
        }

        void writeBits(int value, int count) {
            for (int i = count - 1; i >= 0; i--) {
                writeBit((value >>> i) & 1);
            }
        }

        void writeUE(int value) {
            int codeNum = value + 1;
            int bits = 32 - Integer.numberOfLeadingZeros(codeNum);
            for (int i = 0; i < bits - 1; i++) writeBit(0);
            writeBits(codeNum, bits);
        }

        void writeSE(int value) {
            int mapped = value <= 0 ? (-2 * value) : (2 * value - 1);
            writeUE(mapped);
        }

        void alignZero() {
            while (bitCount != 0) writeBit(0);
        }

        void writeBytes(byte[] src, int off, int len) {
            out.write(src, off, len);
        }

        void writeRbspTrailingBits() {
            writeBit(1);
            alignZero();
        }

        byte[] toByteArray() {
            if (bitCount != 0) alignZero();
            return out.toByteArray();
        }
    }

    /** Parses Annex-B NAL units and verifies real SPS/PPS/IDR presence (non-IDR slices are never treated as keyframes). */
    public static DecodedFrame parseH264AccessUnit(byte[] annexB) {
        if (annexB == null || annexB.length < 8) return null;
        List<byte[]> nals = extractAnnexBNals(annexB);
        if (nals.isEmpty()) return null;
        boolean sps = false, pps = false, idr = false;
        String meta = null;
        for (byte[] nal : nals) {
            if (nal.length < 2) continue;
            int type = nal[0] & 0x1F;
            if (type == 7) sps = true;
            else if (type == 8) pps = true;
            else if (type == 5) idr = true;
            else if (type == 6 && nal.length > 3 && nal[1] == 0x05) {
                int len = Byte.toUnsignedInt(nal[2]);
                if (3 + len <= nal.length) {
                    meta = new String(nal, 3, len, StandardCharsets.UTF_8);
                }
            }
        }
        if (!sps || !pps || !idr) return null;
        return new DecodedFrame(meta, nals.size(), sps, pps, idr, annexB.clone());
    }

    public static List<byte[]> extractAnnexBNals(byte[] bytes) {
        List<byte[]> units = new ArrayList<>();
        int first = -1;
        for (int i = 2; i < bytes.length; i++) {
            if (bytes[i] != 1 || bytes[i - 1] != 0 || bytes[i - 2] != 0) continue;
            int end = (i >= 3 && bytes[i - 3] == 0) ? i - 3 : i - 2;
            if (first >= 0 && end > first) units.add(Arrays.copyOfRange(bytes, first, end));
            first = i + 1;
        }
        if (first >= 0 && first < bytes.length) units.add(Arrays.copyOfRange(bytes, first, bytes.length));
        return units;
    }

    /** Wraps an H.264 Annex-B access unit into an MPEG-2 PS pack with system header, PSM (AVC 0x1B) and PES. */
    public static byte[] wrapMpeg2Ps(byte[] annexB, long clock90k, boolean includeAudio, int frameIndex) {
        try {
            ByteArrayOutputStream result = new ByteArrayOutputStream(annexB.length + 128);
            DataOutputStream out = new DataOutputStream(result);
            // Pack start code 0x000001BA + SCR
            out.writeInt(0x000001BA);
            out.writeByte(0x44 | ((int) (clock90k >>> 27) & 0x38) | ((int) (clock90k >>> 28) & 3));
            out.writeByte((int) (clock90k >>> 20));
            out.writeByte(4 | ((int) (clock90k >>> 12) & 0xF8) | ((int) (clock90k >>> 13) & 3));
            out.writeByte((int) (clock90k >>> 5));
            out.writeByte(((int) (clock90k << 3)) | 4);
            out.writeByte(1);
            out.write(new byte[]{1, (byte) 0x89, (byte) 0xC3, (byte) 0xF8});
            // System header 0x000001BB
            out.writeInt(0x000001BB);
            out.writeShort(includeAudio ? 12 : 9);
            out.write(new byte[]{(byte) 0x80, (byte) 0xC4, (byte) 0xE1, (byte) (includeAudio ? 4 : 0),
                    (byte) 0xE1, 0x7F, (byte) 0xE0, (byte) 0xE2, 0});
            if (includeAudio) out.write(new byte[]{(byte) 0xC0, (byte) 0xC0, 32});
            // Program Stream Map 0x000001BC
            ByteBuffer psm = ByteBuffer.allocate(includeAudio ? 24 : 20);
            psm.putInt(0x000001BC).putShort((short) (psm.capacity() - 6))
                    .put((byte) 0xE0).put((byte) 0xFF).putShort((short) 0)
                    .putShort((short) (includeAudio ? 8 : 4))
                    .put((byte) 0x1B).put((byte) 0xE0).putShort((short) 0);
            if (includeAudio) psm.put((byte) 0x90).put((byte) 0xC0).putShort((short) 0);
            psm.putInt(crc32Mpeg2(psm.array(), psm.position()));
            out.write(psm.array());
            // Video PES 0x000001E0
            writePes(out, 0xE0, clock90k + 9000, annexB);
            if (includeAudio) {
                writePes(out, 0xC0, clock90k + 9000, encodePcmaTone(frameIndex * 800L, 800));
            }
            return result.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to build MPEG-2 PS pack", ex);
        }
    }

    /** Extracts Annex-B H.264 video bytes from an MPEG-2 PS pack byte array. */
    public static byte[] demuxMpeg2PsVideo(byte[] psPack) {
        if (psPack == null || psPack.length < 20) return null;
        if (psPack[0] != 0 || psPack[1] != 0 || psPack[2] != 1 || (psPack[3] & 0xFF) != 0xBA) return null;
        ByteArrayOutputStream video = new ByteArrayOutputStream();
        int at = 14 + (psPack[13] & 0x07);
        while (at + 6 <= psPack.length) {
            if (psPack[at] != 0 || psPack[at + 1] != 0 || psPack[at + 2] != 1) break;
            int streamId = psPack[at + 3] & 0xFF;
            int len = ((psPack[at + 4] & 0xFF) << 8) | (psPack[at + 5] & 0xFF);
            int end = at + 6 + len;
            if (end > psPack.length) break;
            if ((streamId & 0xF0) == 0xE0 && at + 9 <= end) {
                int hdrLen = psPack[at + 8] & 0xFF;
                int payloadStart = at + 9 + hdrLen;
                if (payloadStart < end) {
                    video.write(psPack, payloadStart, end - payloadStart);
                }
            }
            at = end;
        }
        return video.size() > 0 ? video.toByteArray() : null;
    }

    /** Packetizes arbitrary payload bytes into RFC 3550 RTP packets (PS or PCMA). */
    public static List<byte[]> packetizeRtp(byte[] payload, int payloadType, int ssrc,
                                            int startSeq, int timestamp, boolean markLast) {
        List<byte[]> packets = new ArrayList<>();
        int seq = startSeq;
        for (int off = 0; off < payload.length; off += MAX_RTP_PAYLOAD) {
            int len = Math.min(MAX_RTP_PAYLOAD, payload.length - off);
            boolean last = markLast && (off + len >= payload.length);
            ByteBuffer pkt = ByteBuffer.allocate(12 + len);
            pkt.put((byte) 0x80)
                    .put((byte) ((last ? 0x80 : 0) | (payloadType & 0x7F)))
                    .putShort((short) (seq++ & 0xFFFF))
                    .putInt(timestamp)
                    .putInt(ssrc)
                    .put(payload, off, len);
            packets.add(pkt.array());
        }
        return packets;
    }

    /** Packetizes H.264 Annex-B into RFC 6184 H.264-over-RTP packets (for RTSP). */
    public static List<byte[]> packetizeH264Rtp(byte[] annexB, int payloadType, int ssrc,
                                                int startSeq, int timestamp) {
        List<byte[]> nals = extractAnnexBNals(annexB);
        List<byte[]> packets = new ArrayList<>();
        int seq = startSeq;
        for (int i = 0; i < nals.size(); i++) {
            byte[] nal = nals.get(i);
            boolean lastNal = (i == nals.size() - 1);
            if (nal.length <= MAX_RTP_PAYLOAD) {
                ByteBuffer pkt = ByteBuffer.allocate(12 + nal.length);
                pkt.put((byte) 0x80)
                        .put((byte) ((lastNal ? 0x80 : 0) | (payloadType & 0x7F)))
                        .putShort((short) (seq++ & 0xFFFF))
                        .putInt(timestamp)
                        .putInt(ssrc)
                        .put(nal);
                packets.add(pkt.array());
            } else {
                for (int off = 1; off < nal.length; ) {
                    int n = Math.min(MAX_RTP_PAYLOAD - 2, nal.length - off);
                    int flags = (off == 1 ? 0x80 : 0) | (off + n == nal.length ? 0x40 : 0);
                    boolean mark = lastNal && (off + n == nal.length);
                    ByteBuffer pkt = ByteBuffer.allocate(12 + 2 + n);
                    pkt.put((byte) 0x80)
                            .put((byte) ((mark ? 0x80 : 0) | (payloadType & 0x7F)))
                            .putShort((short) (seq++ & 0xFFFF))
                            .putInt(timestamp)
                            .putInt(ssrc)
                            .put((byte) ((nal[0] & 0xE0) | 28))
                            .put((byte) (flags | (nal[0] & 0x1F)))
                            .put(nal, off, n);
                    packets.add(pkt.array());
                    off += n;
                }
            }
        }
        return packets;
    }

    public record RtpHeader(int payloadType, boolean marker, int seq, int timestamp, int ssrc, int payloadOffset) {}

    public static RtpHeader parseRtpHeader(byte[] packet, int length) {
        if (packet == null || length < 12 || (packet[0] & 0xC0) != 0x80) return null;
        int csrcCount = packet[0] & 0x0F;
        int off = 12 + csrcCount * 4;
        if ((packet[0] & 0x10) != 0) {
            if (off + 4 > length) return null;
            int extWords = ((packet[off + 2] & 0xFF) << 8) | (packet[off + 3] & 0xFF);
            off += 4 + extWords * 4;
        }
        if (off >= length) return null;
        boolean marker = (packet[1] & 0x80) != 0;
        int pt = packet[1] & 0x7F;
        int seq = ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
        ByteBuffer bb = ByteBuffer.wrap(packet, 0, length);
        int ts = bb.getInt(4);
        int ssrc = bb.getInt(8);
        return new RtpHeader(pt, marker, seq, ts, ssrc, off);
    }

    /** Stateful MPEG-2 PS over RTP reassembler + H.264 Annex-B validator that waits for full PES pack boundaries. */
    public static final class PsRtpDemuxer {
        private final ByteArrayOutputStream currentPack = new ByteArrayOutputStream();
        private boolean started;

        public DecodedFrame feed(byte[] rtpPayload, int offset, int length) {
            return feed(rtpPayload, offset, length, false);
        }

        public DecodedFrame feed(byte[] rtpPayload, int offset, int length, boolean marker) {
            if (length <= 0) return null;
            DecodedFrame completed = null;
            boolean startsNewPack = length >= 4
                    && rtpPayload[offset] == 0 && rtpPayload[offset + 1] == 0
                    && rtpPayload[offset + 2] == 1 && (rtpPayload[offset + 3] & 0xFF) == 0xBA;
            if (startsNewPack) {
                if (started && currentPack.size() > 0) {
                    byte[] video = demuxMpeg2PsVideo(currentPack.toByteArray());
                    DecodedFrame candidate = parseH264AccessUnit(video);
                    if (candidate != null && candidate.validVideoFrame()) completed = candidate;
                    currentPack.reset();
                }
                started = true;
            }
            if (started) {
                currentPack.write(rtpPayload, offset, length);
                if (completed == null && (marker || isCompletePsPack(currentPack.toByteArray()))) {
                    byte[] video = demuxMpeg2PsVideo(currentPack.toByteArray());
                    DecodedFrame parsed = parseH264AccessUnit(video);
                    if (parsed != null && parsed.validVideoFrame()) {
                        completed = parsed;
                        currentPack.reset();
                        started = false;
                    } else if (marker) {
                        currentPack.reset();
                        started = false;
                    }
                }
            }
            return completed;
        }

        private static boolean isCompletePsPack(byte[] psPack) {
            if (psPack.length < 20) return false;
            if (psPack[0] != 0 || psPack[1] != 0 || psPack[2] != 1 || (psPack[3] & 0xFF) != 0xBA) return false;
            int at = 14 + (psPack[13] & 0x07);
            boolean sawVideoPes = false;
            while (at + 6 <= psPack.length) {
                if (psPack[at] != 0 || psPack[at + 1] != 0 || psPack[at + 2] != 1) return false;
                int streamId = psPack[at + 3] & 0xFF;
                int len = ((psPack[at + 4] & 0xFF) << 8) | (psPack[at + 5] & 0xFF);
                int end = at + 6 + len;
                if (end > psPack.length) return false;
                if ((streamId & 0xF0) == 0xE0) sawVideoPes = true;
                at = end;
            }
            return sawVideoPes && at == psPack.length;
        }
    }

    /** Stateful RFC 6184 H.264-over-RTP depacketizer + Annex-B validator. */
    public static final class H264RtpDepacketizer {
        private final ByteArrayOutputStream frameBuf = new ByteArrayOutputStream();

        public DecodedFrame feed(RtpHeader header, byte[] packet, int length) {
            int off = header.payloadOffset();
            int len = length - off;
            if (len < 1) return null;
            int nalType = packet[off] & 0x1F;
            if (nalType == 28 && len >= 2) {
                int fu = packet[off + 1] & 0xFF;
                if ((fu & 0x80) != 0) {
                    writeStartCode(frameBuf);
                    frameBuf.write((packet[off] & 0xE0) | (fu & 0x1F));
                }
                frameBuf.write(packet, off + 2, len - 2);
            } else {
                writeStartCode(frameBuf);
                frameBuf.write(packet, off, len);
            }
            if (header.marker()) {
                byte[] candidate = frameBuf.toByteArray();
                frameBuf.reset();
                DecodedFrame parsed = parseH264AccessUnit(candidate);
                if (parsed != null && parsed.validVideoFrame()) return parsed;
            }
            return null;
        }
    }

    /** G.711 A-law (PCMA), 8 kHz, 880 Hz tone. */
    public static byte[] encodePcmaTone(long sampleOffset, int count) {
        byte[] result = new byte[count];
        for (int i = 0; i < count; i++) {
            long sample = sampleOffset + i;
            int amp = (sample % 8000) < 800 ? 18000 : 6000;
            int pcm = (int) (amp * Math.sin(2.0 * Math.PI * 880.0 * (sample % 8000) / 8000.0));
            int value = pcm < 0 ? -pcm - 1 : pcm;
            int segment = Math.max(0, 24 - Integer.numberOfLeadingZeros(value));
            int quantized = (value >>> Math.max(4, segment + 3)) & 15;
            result[i] = (byte) ((pcm < 0 ? 0x55 : 0xD5) ^ (segment << 4) ^ quantized);
        }
        return result;
    }

    public static byte[] decodePcmaToPcm16Le(byte[] pcma) {
        byte[] pcm = new byte[pcma.length * 2];
        for (int i = 0; i < pcma.length; i++) {
            int a = (pcma[i] & 0xFF) ^ 0x55;
            int seg = (a >>> 4) & 7;
            int val = ((a & 15) << 4) + 8;
            if (seg > 0) val = (val + 256) << (seg - 1);
            int sample = (a & 128) != 0 ? val : -val;
            pcm[i * 2] = (byte) (sample & 0xFF);
            pcm[i * 2 + 1] = (byte) ((sample >>> 8) & 0xFF);
        }
        return pcm;
    }

    public static double computeDbfs(byte[] pcma) {
        if (pcma == null || pcma.length == 0) return -96.0;
        byte[] pcm = decodePcmaToPcm16Le(pcma);
        double sumSq = 0;
        int samples = pcm.length / 2;
        for (int i = 0; i < samples; i++) {
            short s = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            sumSq += (double) s * s;
        }
        double rms = Math.sqrt(sumSq / Math.max(1, samples)) / 32768.0;
        if (rms <= 1e-6) return -96.0;
        return Math.max(-96.0, Math.round(20.0 * Math.log10(rms) * 10.0) / 10.0);
    }

    public static byte[] buildWavFromPcm16Le(byte[] pcm16Le, int sampleRate) {
        int dataLen = pcm16Le.length;
        int byteRate = sampleRate * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataLen);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        putLeInt(buf, 36 + dataLen);
        buf.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        putLeInt(buf, 16);
        putLeShort(buf, 1); // PCM
        putLeShort(buf, 1); // mono
        putLeInt(buf, sampleRate);
        putLeInt(buf, byteRate);
        putLeShort(buf, 2); // block align
        putLeShort(buf, 16); // bits per sample
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        putLeInt(buf, dataLen);
        buf.put(pcm16Le);
        return buf.array();
    }

    /**
     * Produces a fragmented MP4 (ftyp + moov + moof + mdat) for browser/MSE playback.
     * Uses pure-Java ISO BMFF fMP4 muxing with spec-valid Constrained Baseline H.264 samples by default,
     * keeping optional FFmpeg remux available only when explicitly requested.
     */
    public static byte[] buildFragmentedMp4(byte[] annexB, boolean allowFfmpeg) {
        byte[] safeAnnexB = (annexB == null || annexB.length < 8)
                ? buildH264AccessUnit("local", 1L, System.currentTimeMillis())
                : annexB;
        return buildFragmentedMp4(List.of(safeAnnexB), 10, allowFfmpeg);
    }

    public static byte[] buildFragmentedMp4(List<byte[]> annexBFrames, int fps, boolean allowFfmpeg) {
        List<byte[]> safeFrames = (annexBFrames == null || annexBFrames.isEmpty())
                ? List.of(buildH264AccessUnit("local", 1L, System.currentTimeMillis()))
                : annexBFrames;
        if (allowFfmpeg && safeFrames.size() == 1 && isFfmpegAvailable()) {
            byte[] remuxed = tryFfmpegRemuxFmp4(safeFrames.get(0));
            if (remuxed != null && remuxed.length > 32) return remuxed;
        }
        return buildPureJavaFragmentedMp4(safeFrames, fps);
    }

    private static byte[] tryFfmpegRemuxFmp4(byte[] annexB) {
        Process proc = null;
        var pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "v2-ffmpeg-fmp4");
            t.setDaemon(true);
            return t;
        });
        try {
            proc = new ProcessBuilder(
                    "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-f", "h264", "-i", "pipe:0", "-an", "-c:v", "copy",
                    "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
                    "-f", "mp4", "pipe:1"
            ).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            final Process p = proc;
            var writer = pool.submit(() -> {
                try (var os = p.getOutputStream()) { os.write(annexB); }
                return null;
            });
            var reader = pool.submit(() -> {
                try (var is = p.getInputStream()) { return is.readNBytes(2 * 1024 * 1024); }
            });
            if (!proc.waitFor(5, TimeUnit.SECONDS) || proc.exitValue() != 0) return null;
            writer.get(1, TimeUnit.SECONDS);
            return reader.get(1, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
            pool.shutdownNow();
        }
    }

    /** Pure-Java ISO BMFF fMP4 container carrying a single AVCC H.264 access unit. */
    public static byte[] buildPureJavaFragmentedMp4(byte[] annexB) {
        return buildPureJavaFragmentedMp4(List.of(annexB), 10);
    }

    /** Pure-Java ISO BMFF fMP4 container carrying one or more real AVCC-converted H.264 IDR access units. */
    public static byte[] buildPureJavaFragmentedMp4(List<byte[]> annexBFrames, int fps) {
        int safeFps = Math.max(1, Math.min(30, fps));
        int sampleDuration = 90000 / safeFps;
        byte[] sps = BASELINE_SPS;
        byte[] pps = BASELINE_PPS;
        List<byte[]> samples = new ArrayList<>(annexBFrames.size());
        ByteArrayOutputStream mdatBody = new ByteArrayOutputStream();

        for (byte[] annexB : annexBFrames) {
            if (annexB == null || annexB.length == 0) continue;
            List<byte[]> nals = extractAnnexBNals(annexB);
            ByteArrayOutputStream avccSample = new ByteArrayOutputStream();
            for (byte[] nal : nals) {
                if (nal.length == 0) continue;
                int type = nal[0] & 0x1F;
                if (type == 7) {
                    sps = nal;
                    continue;
                }
                if (type == 8) {
                    pps = nal;
                    continue;
                }
                avccSample.write((nal.length >>> 24) & 0xFF);
                avccSample.write((nal.length >>> 16) & 0xFF);
                avccSample.write((nal.length >>> 8) & 0xFF);
                avccSample.write(nal.length & 0xFF);
                avccSample.writeBytes(nal);
            }
            byte[] sampleBytes = avccSample.toByteArray();
            if (sampleBytes.length == 0) sampleBytes = annexB;
            samples.add(sampleBytes);
            mdatBody.writeBytes(sampleBytes);
        }
        if (samples.isEmpty()) {
            return buildPureJavaFragmentedMp4(List.of(buildH264AccessUnit("local", 1L, System.currentTimeMillis())), safeFps);
        }

        byte[] ftyp = box("ftyp", concat(
                ascii("iso5"), int32(1), ascii("iso5"), ascii("iso6"), ascii("mp41"), ascii("avc1")));

        byte[] mvhd = fullBox("mvhd", 0, 0, concat(
                int32(0), int32(0), int32(90000), int32(0),
                int32(0x00010000), int16(0x0100), new byte[10],
                int32(0x00010000), int32(0), int32(0),
                int32(0), int32(0x00010000), int32(0),
                int32(0), int32(0), int32(0x40000000),
                new byte[24], int32(2)));

        byte[] tkhd = fullBox("tkhd", 0, 3, concat(
                int32(0), int32(0), int32(1), int32(0), int32(0),
                new byte[8], int16(0), int16(0), int16(0), int16(0),
                int32(0x00010000), int32(0), int32(0),
                int32(0), int32(0x00010000), int32(0),
                int32(0), int32(0), int32(0x40000000),
                int32(VIDEO_WIDTH << 16), int32(VIDEO_HEIGHT << 16)));

        byte[] mdhd = fullBox("mdhd", 0, 0, concat(
                int32(0), int32(0), int32(90000), int32(0), int16(0x55C4), int16(0)));
        byte[] hdlr = fullBox("hdlr", 0, 0, concat(
                int32(0), ascii("vide"), new byte[12], ascii("VideoHandler\0")));
        byte[] vmhd = fullBox("vmhd", 0, 1, new byte[8]);
        byte[] dref = fullBox("dref", 0, 0, concat(int32(1), fullBox("url ", 0, 1, new byte[0])));
        byte[] dinf = box("dinf", dref);

        ByteArrayOutputStream avcCBody = new ByteArrayOutputStream();
        avcCBody.write(1); // configurationVersion
        avcCBody.write(sps.length > 1 ? sps[1] : 0x42);
        avcCBody.write(sps.length > 2 ? sps[2] : (byte) 0xC0);
        avcCBody.write(sps.length > 3 ? sps[3] : 0x1E);
        avcCBody.write(0xFF); // 4-byte NAL length
        avcCBody.write(0xE1); // 1 SPS
        avcCBody.write((sps.length >>> 8) & 0xFF);
        avcCBody.write(sps.length & 0xFF);
        avcCBody.writeBytes(sps);
        avcCBody.write(1); // 1 PPS
        avcCBody.write((pps.length >>> 8) & 0xFF);
        avcCBody.write(pps.length & 0xFF);
        avcCBody.writeBytes(pps);

        byte[] avc1 = box("avc1", concat(
                new byte[6], int16(1), new byte[16],
                int16(VIDEO_WIDTH), int16(VIDEO_HEIGHT), int32(0x00480000), int32(0x00480000),
                int32(0), int16(1), new byte[32], int16(0x0018), int16(0xFFFF),
                box("avcC", avcCBody.toByteArray())));
        byte[] stsd = fullBox("stsd", 0, 0, concat(int32(1), avc1));
        byte[] emptyFull = fullBox("stts", 0, 0, int32(0));
        byte[] stsc = fullBox("stsc", 0, 0, int32(0));
        byte[] stsz = fullBox("stsz", 0, 0, concat(int32(0), int32(0)));
        byte[] stco = fullBox("stco", 0, 0, int32(0));
        byte[] stbl = box("stbl", concat(stsd, emptyFull, stsc, stsz, stco));
        byte[] minf = box("minf", concat(vmhd, dinf, stbl));
        byte[] mdia = box("mdia", concat(mdhd, hdlr, minf));
        byte[] trak = box("trak", concat(tkhd, mdia));
        // default_sample_flags = 0x02000000 marks every I_PCM sample as an independent IDR sync frame
        byte[] trex = fullBox("trex", 0, 0, concat(int32(1), int32(1), int32(sampleDuration), int32(0), int32(0x02000000)));
        byte[] mvex = box("mvex", trex);
        byte[] moov = box("moov", concat(mvhd, trak, mvex));

        byte[] mfhd = fullBox("mfhd", 0, 0, int32(1));
        byte[] tfhd = fullBox("tfhd", 0, 0x020028, concat(int32(1), int32(sampleDuration), int32(0x02000000)));
        byte[] tfdt = fullBox("tfdt", 1, 0, new byte[8]);

        ByteArrayOutputStream trunBody = new ByteArrayOutputStream(8 + samples.size() * 4);
        trunBody.writeBytes(int32(samples.size()));
        trunBody.writeBytes(int32(0)); // data_offset placeholder
        for (byte[] sample : samples) {
            trunBody.writeBytes(int32(sample.length));
        }
        byte[] trunPlaceholder = fullBox("trun", 0, 0x000201, trunBody.toByteArray());
        int moofSize = 8 + mfhd.length + (8 + tfhd.length + tfdt.length + trunPlaceholder.length);
        ByteArrayOutputStream trunFinal = new ByteArrayOutputStream(8 + samples.size() * 4);
        trunFinal.writeBytes(int32(samples.size()));
        trunFinal.writeBytes(int32(moofSize + 8));
        for (byte[] sample : samples) {
            trunFinal.writeBytes(int32(sample.length));
        }
        byte[] trun = fullBox("trun", 0, 0x000201, trunFinal.toByteArray());
        byte[] traf = box("traf", concat(tfhd, tfdt, trun));
        byte[] moof = box("moof", concat(mfhd, traf));
        byte[] mdat = box("mdat", mdatBody.toByteArray());

        return concat(ftyp, moov, moof, mdat);
    }

    /** Renders a valid JPEG snapshot displaying device/channel metadata and current PTZ pose. */
    public static byte[] renderJpeg(String title, String subtitle, double panDeg, double tiltDeg, double zoom) {
        try {
            int w = 320, h = 180;
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            try {
                g.setColor(new Color(22, 34, 52));
                g.fillRect(0, 0, w, h);
                for (int i = 0; i < 8; i++) {
                    g.setColor(Color.getHSBColor(i / 8f, 0.72f, 0.85f));
                    g.fillRect(i * (w / 8), 16, w / 8, 28);
                }
                g.setColor(new Color(0, 0, 0, 180));
                g.fillRect(16, 62, w - 32, 92);
                g.setColor(Color.WHITE);
                g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 12));
                g.drawString(title == null ? "DS2" : title, 24, 84);
                g.drawString(subtitle == null ? Instant.now().toString() : subtitle, 24, 106);
                g.drawString(String.format("PTZ pan=%.1f tilt=%.1f zoom=%.1f", panDeg, tiltDeg, zoom), 24, 128);
                g.drawString(Instant.now().toString(), 24, 146);
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            if (ImageIO.write(img, "jpg", out) && out.size() > 32) {
                return out.toByteArray();
            }
        } catch (Throwable ignored) {
            // Headless AWT unavailable; return minimal valid JFIF JPEG.
        }
        return FALLBACK_MIN_JPEG.clone();
    }

    private static void writeStartCode(ByteArrayOutputStream out) {
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(1);
    }

    private static void writePes(DataOutputStream out, int streamId, long pts, byte[] payload) throws IOException {
        for (int off = 0; off < payload.length; ) {
            int count = Math.min(60000, payload.length - off);
            out.writeInt(0x00000100 | streamId);
            out.writeShort(count + 8);
            out.writeByte(0x80);
            out.writeByte(0x80);
            out.writeByte(5);
            out.writeByte(0x21 | ((int) (pts >>> 29) & 14));
            out.writeByte((int) (pts >>> 22));
            out.writeByte(((int) (pts >>> 14)) | 1);
            out.writeByte((int) (pts >>> 7));
            out.writeByte(((int) (pts << 1)) | 1);
            out.write(payload, off, count);
            off += count;
        }
    }

    private static int crc32Mpeg2(byte[] data, int len) {
        int crc = 0xFFFF_FFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[i] & 0xFF) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc << 1) ^ (crc < 0 ? 0x04C11DB7 : 0);
            }
        }
        return crc;
    }

    private static byte[] box(String type, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(8 + payload.length);
        b.putInt(8 + payload.length).put(ascii(type)).put(payload);
        return b.array();
    }

    private static byte[] fullBox(String type, int version, int flags, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(12 + payload.length);
        b.putInt(12 + payload.length).put(ascii(type)).putInt(((version & 0xFF) << 24) | (flags & 0xFFFFFF)).put(payload);
        return b.array();
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
    private static byte[] int32(int v) { return ByteBuffer.allocate(4).putInt(v).array(); }
    private static byte[] int16(int v) { return ByteBuffer.allocate(2).putShort((short) v).array(); }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(total);
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    private static void putLeInt(ByteBuffer b, int v) {
        b.put((byte) (v & 0xFF)).put((byte) ((v >>> 8) & 0xFF))
                .put((byte) ((v >>> 16) & 0xFF)).put((byte) ((v >>> 24) & 0xFF));
    }

    private static void putLeShort(ByteBuffer b, int v) {
        b.put((byte) (v & 0xFF)).put((byte) ((v >>> 8) & 0xFF));
    }
}
