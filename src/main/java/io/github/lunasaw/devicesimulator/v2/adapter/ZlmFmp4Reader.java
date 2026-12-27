package io.github.lunasaw.devicesimulator.v2.adapter;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java ISO BMFF (fragmented MP4) clip reader for ZLMediaKit HTTP-fMP4 live streams
 * ({@code http://127.0.0.1:<port>/<app>/<streamId>.live.mp4}).
 *
 * <p>Reads {@code ftyp} + {@code moov} plus a bounded number of complete {@code moof}+{@code mdat} pairs,
 * ensuring at least {@code targetVideoFragments} video fragments are captured and rebasing each track's
 * {@code tfdt.baseMediaDecodeTime} to start from {@code 0} so standalone browser {@code <video src="blob:...">}
 * and {@code ffmpeg} play immediately without initial timestamp offset stalls.
 */
public final class ZlmFmp4Reader {
    private static final int DEFAULT_MAX_BYTES = 2 * 1024 * 1024;
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private ZlmFmp4Reader() {}

    /** Fetches a complete playable fMP4 clip once from {@code liveFmp4Uri}; returns {@code null} if unavailable. */
    public static byte[] readClip(URI liveFmp4Uri, int targetVideoFragments, Duration timeout, int maxBytes) {
        if (liveFmp4Uri == null) return null;
        int safeTargets = Math.max(1, targetVideoFragments);
        int safeMaxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
        Duration safeTimeout = (timeout == null || timeout.isNegative() || timeout.isZero())
                ? Duration.ofSeconds(2) : timeout;
        long deadlineNs = System.nanoTime() + safeTimeout.toNanos();

        HttpRequest request = HttpRequest.newBuilder(liveFmp4Uri)
                .timeout(safeTimeout)
                .GET()
                .build();
        try {
            HttpResponse<InputStream> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200 || body == null) {
                    return null;
                }
                return extractCompleteClip(body, safeTargets, deadlineNs, safeMaxBytes);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    /** Retries briefly on 404/empty while ZLM finishes registering its {@code fmp4} MediaSource. */
    public static byte[] readClipWithRetry(URI liveFmp4Uri, int targetVideoFragments, Duration totalBudget, int maxBytes) {
        if (liveFmp4Uri == null) return null;
        Duration safeBudget = (totalBudget == null || totalBudget.isNegative() || totalBudget.isZero())
                ? Duration.ofSeconds(2) : totalBudget;
        long deadlineNs = System.nanoTime() + safeBudget.toNanos();
        while (System.nanoTime() < deadlineNs && !Thread.currentThread().isInterrupted()) {
            long remainMs = Math.max(200L, TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime()));
            byte[] clip = readClip(liveFmp4Uri, targetVideoFragments, Duration.ofMillis(Math.min(remainMs, 1800L)), maxBytes);
            if (clip != null && clip.length > 0) return clip;
            long afterMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (afterMs <= 80L) break;
            try {
                Thread.sleep(Math.min(80L, afterMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * Reads complete top-level MP4 boxes from {@code in} until {@code ftyp} + {@code moov} + at least
     * {@code targetVideoFragments} complete video {@code moof}+{@code mdat} pairs have been collected.
     */
    static byte[] extractCompleteClip(InputStream in, int targetVideoFragments, long deadlineNs, int maxBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        boolean seenFtyp = false;
        boolean seenMoov = false;
        int videoTrackId = -1;
        Map<Integer, Long> baseDecodeTimeByTrack = new HashMap<>();

        byte[] pendingMoof = null;
        boolean pendingMoofHasVideo = false;
        int videoFragments = 0;
        int totalFragments = 0;
        int maxTotalFragments = Math.max(targetVideoFragments * 8, 24);

        while (out.size() < maxBytes) {
            if (videoFragments >= targetVideoFragments || totalFragments >= maxTotalFragments) break;
            if (videoFragments > 0 && System.nanoTime() >= deadlineNs) break;

            byte[] box = readNextBox(in, maxBytes - out.size());
            if (box == null) break;
            String type = boxType(box, 0);

            if ("ftyp".equals(type)) {
                if (!seenFtyp) {
                    out.write(box);
                    seenFtyp = true;
                }
            } else if ("moov".equals(type)) {
                if (!seenMoov) {
                    videoTrackId = findVideoTrackId(box);
                    out.write(box);
                    seenMoov = true;
                }
            } else if ("moof".equals(type)) {
                if (!seenFtyp || !seenMoov) continue;
                pendingMoofHasVideo = rebaseMoofDecodeTimes(box, videoTrackId, baseDecodeTimeByTrack);
                pendingMoof = box;
            } else if ("mdat".equals(type)) {
                if (pendingMoof != null) {
                    if (out.size() + pendingMoof.length + box.length > maxBytes) {
                        break;
                    }
                    out.write(pendingMoof);
                    out.write(box);
                    totalFragments++;
                    if (pendingMoofHasVideo || videoTrackId < 0) {
                        videoFragments++;
                    }
                    pendingMoof = null;
                    pendingMoofHasVideo = false;
                }
            }
            // Ignore auxiliary top-level boxes (e.g. styp, sidx, free, mfra) between fragments.
        }

        if (!seenFtyp || !seenMoov || videoFragments < 1) {
            return null;
        }
        return out.toByteArray();
    }

    private static byte[] readNextBox(InputStream in, int maxRemaining) throws IOException {
        if (maxRemaining < 8) return null;
        byte[] header = new byte[8];
        int n = readFullyOrEof(in, header, 0, 8);
        if (n == 0) return null;
        if (n < 8) return null;

        long size = readUInt32(header, 0);
        int headerLen = 8;
        byte[] largeHeader = null;
        if (size == 1L) {
            if (maxRemaining < 16) return null;
            largeHeader = new byte[16];
            System.arraycopy(header, 0, largeHeader, 0, 8);
            if (readFullyOrEof(in, largeHeader, 8, 8) < 8) return null;
            size = readUInt64(largeHeader, 8);
            headerLen = 16;
        }
        if (size < headerLen || size > maxRemaining || size > Integer.MAX_VALUE) {
            return null;
        }
        int totalSize = (int) size;
        byte[] box = new byte[totalSize];
        System.arraycopy(largeHeader != null ? largeHeader : header, 0, box, 0, headerLen);
        int payloadLen = totalSize - headerLen;
        if (payloadLen > 0 && readFullyOrEof(in, box, headerLen, payloadLen) < payloadLen) {
            return null;
        }
        return box;
    }

    private static int readFullyOrEof(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = in.read(buf, off + total, len - total);
            if (r < 0) {
                return total;
            }
            total += r;
        }
        return total;
    }

    /** Finds the {@code track_ID} inside {@code moov -> trak} whose {@code mdia -> hdlr} has handler {@code vide}. */
    static int findVideoTrackId(byte[] moovBox) {
        int end = moovBox.length;
        int pos = boxHeaderLen(moovBox, 0);
        if (pos < 0) return -1;
        while (pos + 8 <= end) {
            int size = boxSize(moovBox, pos, end);
            if (size < 8) break;
            if ("trak".equals(boxType(moovBox, pos))) {
                int trackId = parseTrackIdIfVideo(moovBox, pos, pos + size);
                if (trackId > 0) return trackId;
            }
            pos += size;
        }
        return -1;
    }

    private static int parseTrackIdIfVideo(byte[] buf, int trakStart, int trakEnd) {
        int pos = trakStart + boxHeaderLen(buf, trakStart);
        int trackId = -1;
        boolean isVideo = false;
        while (pos + 8 <= trakEnd) {
            int size = boxSize(buf, pos, trakEnd);
            if (size < 8) break;
            String type = boxType(buf, pos);
            if ("tkhd".equals(type)) {
                int body = pos + boxHeaderLen(buf, pos);
                if (body + 24 <= pos + size) {
                    int version = buf[body] & 0xFF;
                    int trackIdOffset = version == 1 ? body + 20 : body + 12;
                    if (trackIdOffset + 4 <= pos + size) {
                        trackId = (int) readUInt32(buf, trackIdOffset);
                    }
                }
            } else if ("mdia".equals(type)) {
                if (mdiaHasVideoHandler(buf, pos, pos + size)) {
                    isVideo = true;
                }
            }
            pos += size;
        }
        return isVideo ? trackId : -1;
    }

    private static boolean mdiaHasVideoHandler(byte[] buf, int mdiaStart, int mdiaEnd) {
        int pos = mdiaStart + boxHeaderLen(buf, mdiaStart);
        while (pos + 8 <= mdiaEnd) {
            int size = boxSize(buf, pos, mdiaEnd);
            if (size < 8) break;
            if ("hdlr".equals(boxType(buf, pos))) {
                int body = pos + boxHeaderLen(buf, pos);
                // FullBox: version(1)+flags(3)+pre_defined(4)+handler_type(4)
                if (body + 12 <= pos + size) {
                    String handler = new String(buf, body + 8, 4, StandardCharsets.US_ASCII);
                    return "vide".equals(handler);
                }
            }
            pos += size;
        }
        return false;
    }

    /**
     * Rebases each {@code traf -> tfdt.baseMediaDecodeTime} inside {@code moofBox} relative to the first
     * fragment seen for that track in this clip. Returns {@code true} if {@code moofBox} contains {@code videoTrackId}.
     */
    static boolean rebaseMoofDecodeTimes(byte[] moofBox, int videoTrackId, Map<Integer, Long> originByTrack) {
        int end = moofBox.length;
        int pos = boxHeaderLen(moofBox, 0);
        if (pos < 0) return false;
        boolean containsVideo = false;
        while (pos + 8 <= end) {
            int size = boxSize(moofBox, pos, end);
            if (size < 8) break;
            if ("traf".equals(boxType(moofBox, pos))) {
                if (rebaseTraf(moofBox, pos, pos + size, videoTrackId, originByTrack)) {
                    containsVideo = true;
                }
            }
            pos += size;
        }
        return containsVideo;
    }

    private static boolean rebaseTraf(byte[] buf, int trafStart, int trafEnd, int videoTrackId,
                                      Map<Integer, Long> originByTrack) {
        int pos = trafStart + boxHeaderLen(buf, trafStart);
        int trackId = -1;
        int tfdtBody = -1;
        int tfdtEnd = -1;
        while (pos + 8 <= trafEnd) {
            int size = boxSize(buf, pos, trafEnd);
            if (size < 8) break;
            String type = boxType(buf, pos);
            int body = pos + boxHeaderLen(buf, pos);
            if ("tfhd".equals(type) && body + 8 <= pos + size) {
                trackId = (int) readUInt32(buf, body + 4);
            } else if ("tfdt".equals(type) && body + 8 <= pos + size) {
                tfdtBody = body;
                tfdtEnd = pos + size;
            }
            pos += size;
        }
        if (trackId > 0 && tfdtBody > 0) {
            int version = buf[tfdtBody] & 0xFF;
            if (version == 0 && tfdtBody + 8 <= tfdtEnd) {
                long raw = readUInt32(buf, tfdtBody + 4);
                long origin = originByTrack.computeIfAbsent(trackId, k -> raw);
                long adjusted = Math.max(0L, raw - origin);
                writeUInt32(buf, tfdtBody + 4, adjusted);
            } else if (version == 1 && tfdtBody + 12 <= tfdtEnd) {
                long raw = readUInt64(buf, tfdtBody + 4);
                long origin = originByTrack.computeIfAbsent(trackId, k -> raw);
                long adjusted = Math.max(0L, raw - origin);
                writeUInt64(buf, tfdtBody + 4, adjusted);
            }
        }
        return videoTrackId < 0 || trackId == videoTrackId;
    }

    private static int boxHeaderLen(byte[] buf, int offset) {
        if (offset + 8 > buf.length) return -1;
        long size = readUInt32(buf, offset);
        if (size == 1L) return offset + 16 <= buf.length ? 16 : -1;
        return 8;
    }

    private static int boxSize(byte[] buf, int offset, int limit) {
        if (offset + 8 > limit) return -1;
        long size = readUInt32(buf, offset);
        if (size == 1L) {
            if (offset + 16 > limit) return -1;
            size = readUInt64(buf, offset + 8);
        } else if (size == 0L) {
            size = limit - offset;
        }
        if (size < 8 || offset + size > limit || size > Integer.MAX_VALUE) return -1;
        return (int) size;
    }

    private static String boxType(byte[] buf, int offset) {
        return new String(buf, offset + 4, 4, StandardCharsets.US_ASCII);
    }

    private static long readUInt32(byte[] buf, int off) {
        return ((buf[off] & 0xFFL) << 24)
                | ((buf[off + 1] & 0xFFL) << 16)
                | ((buf[off + 2] & 0xFFL) << 8)
                | (buf[off + 3] & 0xFFL);
    }

    private static long readUInt64(byte[] buf, int off) {
        return (readUInt32(buf, off) << 32) | readUInt32(buf, off + 4);
    }

    private static void writeUInt32(byte[] buf, int off, long val) {
        buf[off] = (byte) ((val >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }

    private static void writeUInt64(byte[] buf, int off, long val) {
        writeUInt32(buf, off, val >>> 32);
        writeUInt32(buf, off + 4, val & 0xFFFFFFFFL);
    }
}
