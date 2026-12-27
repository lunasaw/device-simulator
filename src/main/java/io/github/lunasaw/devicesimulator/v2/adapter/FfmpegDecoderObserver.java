package io.github.lunasaw.devicesimulator.v2.adapter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Genuine receiver-side {@link MediaSessionGateway.DecoderObserver} backed by host {@code ffmpeg}.
 *
 * <p>Never fabricates decoded frames: pipes the actual received media bytes (Annex-B H.264 from builtin
 * UDP/RTSP receivers, or fragmented MP4 from ZLM {@code .live.mp4}) into {@code ffmpeg -f framecrc -}
 * and counts real decoded video frames. Returns {@code null} when no media bytes are available, and
 * {@link DecodeResult#failed(String, String)} when {@code ffmpeg} cannot decode the stream.
 */
public final class FfmpegDecoderObserver implements MediaSessionGateway.DecoderObserver {
    public static final String PROP_MEDIA_DECODER = "v2.media.decoder";
    private static final int MAX_DECODED_FRAMES = 8;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final String ffmpegBin;
    private final Duration timeout;

    public FfmpegDecoderObserver() {
        this("ffmpeg", DEFAULT_TIMEOUT);
    }

    public FfmpegDecoderObserver(String ffmpegBin, Duration timeout) {
        this.ffmpegBin = (ffmpegBin == null || ffmpegBin.isBlank()) ? "ffmpeg" : ffmpegBin.strip();
        this.timeout = (timeout == null || timeout.isNegative() || timeout.isZero()) ? DEFAULT_TIMEOUT : timeout;
    }

    /**
     * Resolves the optional decoder observer from deployment properties.
     *
     * <p>Defaults to {@code none} when {@code v2.media.decoder} is unset so unit/contract tests instantiating
     * {@code V2Application} directly keep honest {@code DECODE=UNCONFIRMED} unless explicitly configured.
     * Runtime launchers ({@code Main}, {@code SimulatorCli}) default {@code v2.media.decoder=auto}.
     */
    public static MediaSessionGateway.DecoderObserver createFromProperties(Properties props) {
        if (props == null) return null;
        String raw = props.getProperty(PROP_MEDIA_DECODER, "none");
        if (raw == null || raw.isBlank()) return null;
        String mode = raw.strip().toLowerCase(Locale.ROOT);
        String bin = props.getProperty("v2.media.ffmpegBin", "ffmpeg");
        return switch (mode) {
            case "none", "off", "false", "0" -> null;
            case "auto" -> isExecutable(bin) ? new FfmpegDecoderObserver(bin, DEFAULT_TIMEOUT) : null;
            case "ffmpeg", "required", "true", "1" -> {
                if (!isExecutable(bin)) {
                    throw new IllegalArgumentException("v2.media.decoder=" + mode
                            + " requires an executable ffmpeg binary (checked: " + bin + ")");
                }
                yield new FfmpegDecoderObserver(bin, DEFAULT_TIMEOUT);
            }
            default -> throw new IllegalArgumentException("Unsupported " + PROP_MEDIA_DECODER + ": " + raw);
        };
    }

    public static boolean isExecutable(String ffmpegBin) {
        String bin = (ffmpegBin == null || ffmpegBin.isBlank()) ? "ffmpeg" : ffmpegBin.strip();
        Process proc = null;
        try {
            proc = new ProcessBuilder(bin, "-version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return proc.waitFor(3, TimeUnit.SECONDS) && proc.exitValue() == 0;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
        }
    }

    @Override
    public boolean requiresMediaBytes() {
        return true;
    }

    @Override
    public DecodeResult decode(String sessionId, String channelId, byte[] mediaBytes) {
        if (mediaBytes == null || mediaBytes.length < 8) {
            return null;
        }
        List<String> cmd = buildCommand(ffmpegBin, detectInputFormat(mediaBytes));
        Process proc = null;
        var pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "v2-ffmpeg-decode");
            t.setDaemon(true);
            return t;
        });
        try {
            proc = new ProcessBuilder(cmd).start();
            final Process p = proc;
            var writer = pool.submit(() -> {
                try (var os = p.getOutputStream()) {
                    os.write(mediaBytes);
                    os.flush();
                } catch (IOException ignored) {
                    // ffmpeg may close stdin early once -frames:v limit is reached.
                }
                return null;
            });
            var stdoutFuture = pool.submit(() -> {
                try (var is = p.getInputStream()) {
                    return new String(is.readNBytes(64 * 1024), StandardCharsets.UTF_8);
                }
            });
            var stderrFuture = pool.submit(() -> {
                try (var es = p.getErrorStream()) {
                    return new String(es.readNBytes(16 * 1024), StandardCharsets.UTF_8);
                }
            });

            if (!proc.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                return DecodeResult.failed("ffmpeg", "ffmpeg 解码超时 (" + timeout.toMillis() + "ms)");
            }
            try { writer.get(500, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
            String stdout = stdoutFuture.get(1, TimeUnit.SECONDS);
            String stderr = stderrFuture.get(1, TimeUnit.SECONDS);
            long frames = countDecodedFrames(stdout);
            if (proc.exitValue() == 0 && frames > 0) {
                return DecodeResult.decoded(frames, "ffmpeg");
            }
            String errMsg = sanitizeError(stderr);
            return DecodeResult.failed("ffmpeg",
                    errMsg.isBlank() ? "ffmpeg 未解码出有效视频帧 (exit=" + proc.exitValue() + ")" : "ffmpeg 解码失败: " + errMsg);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return DecodeResult.failed("ffmpeg", "ffmpeg 解码被中断");
        } catch (Exception e) {
            return DecodeResult.failed("ffmpeg", "ffmpeg 调用异常: " + sanitizeError(e.getMessage()));
        } finally {
            if (proc != null && proc.isAlive()) proc.destroyForcibly();
            pool.shutdownNow();
        }
    }

    static String detectInputFormat(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length >= 8 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            return "mp4";
        }
        if ((bytes.length >= 4 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 1)
                || (bytes.length >= 3 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 1)) {
            return "h264";
        }
        return null;
    }

    static List<String> buildCommand(String bin, String inputFormat) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        cmd.add("-nostdin");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        if (inputFormat != null) {
            cmd.add("-f");
            cmd.add(inputFormat);
        }
        cmd.add("-i");
        cmd.add("pipe:0");
        cmd.add("-map");
        cmd.add("0:v:0");
        cmd.add("-frames:v");
        cmd.add(Integer.toString(MAX_DECODED_FRAMES));
        cmd.add("-f");
        cmd.add("framecrc");
        cmd.add("-");
        return cmd;
    }

    static long countDecodedFrames(String frameCrcOutput) {
        if (frameCrcOutput == null || frameCrcOutput.isBlank()) return 0L;
        long count = 0L;
        for (String line : frameCrcOutput.lines().toList()) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (trimmed.contains(",")) count++;
        }
        return count;
    }

    private static String sanitizeError(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String oneLine = raw.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        oneLine = oneLine.replaceAll("(?i)(secret|password|token)=[^&\\s\"']+", "$1=REDACTED");
        return oneLine.length() > 180 ? oneLine.substring(0, 180) + "..." : oneLine;
    }
}
