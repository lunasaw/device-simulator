import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.lunasaw.devicesimulator.core.Coordinator;
import io.github.lunasaw.devicesimulator.web.VisionDemo;
import io.github.lunasaw.devicesimulator.v2.V2Application;
import io.github.lunasaw.devicesimulator.v2.adapter.EmbeddedZlmServer;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;
import io.github.lunasaw.devicesimulator.v2.media.SourceCatalog;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Source-file launcher for vision-zlm-smoke.sh. No mock adapters or external peers. */
class VisionZlmSmoke {
    private static final String HOST = "127.0.0.1";
    private static final int WIDTH = 648, HEIGHT = 864;
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(2)).build();
    private final String runId = UUID.randomUUID().toString(), token = UUID.randomUUID().toString();
    private final ObjectNode info = StrictJson.obj();
    private final Path dir;
    private String secret, deviceId;
    private Map<String, String> assets;
    private volatile BufferedImage frame;
    private volatile boolean closing;
    private Process publisher;

    VisionZlmSmoke(Path dir) { this.dir = dir; }

    public static void main(String[] args) throws Exception {
        ImageIO.setUseCache(false);
        Path dir = Path.of(args[1]);
        Files.createDirectory(dir.resolve("instance"));
        var smoke = new VisionZlmSmoke(dir);
        var done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            smoke.closing = true;
            try { done.await(25, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }));
        try {
            smoke.run(args);
            Files.createFile(dir.resolve("stopped"));
        } catch (Exception error) {
            Files.createFile(dir.resolve("failed"));
            throw error;
        } finally {
            done.countDown();
        }
    }

    private void run(String[] args) throws Exception {
        var state = dir.resolve("instance");
        Path ffmpeg = Path.of(args[2]).toRealPath();
        int rtspPort;
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(HOST, 0));
            rtspPort = socket.getLocalPort();
        }
        Path key = dir.resolve("secret");
        var publish = new EmbeddedZlmServer.LoopbackPublish(rtspPort, ffmpeg);
        try (var zlm = EmbeddedZlmServer.startLoopbackPublish(state, publish)) {
            var props = new Properties();
            zlm.applyTo(props);
            // Avoid the simulator's default 5060 pool while other local SIP sessions are active.
            int first = 36000 + Math.floorMod(runId.hashCode(), 10000);
            props.setProperty("v2.listenPortRange", first + "-" + (first + 63));
            secret = props.getProperty("v2.zlm.secret");
            Files.createFile(key, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(key, secret);
            boolean desktop = "desktop".equals(args[0]);
            String page = desktop ? UUID.randomUUID().toString() : null;
            try (var app = V2Application.withLoopbackAdapters(state, runId, token, page, desktop, props);
                 var coordinator = desktop ? new Coordinator(16, null, null) : null;
                 var console = desktop ? VisionDemo.console(app, coordinator, page) : null) {
                if (desktop) {
                    var cameras = VisionDemo.seed(app);
                    deviceId = cameras.get("person");
                    app.sourceCatalog().prepareDemoVideos(id -> stillVideo(ffmpeg, id));
                    info.put("demo", "vision-mac-v1").put("consolePort", console.port()).put("pid", ProcessHandle.current().pid());
                    System.out.println("本机演示机位 " + cameras);
                } else {
                    var body = StrictJson.obj().put("templateId", "fixed").put("startNow", true);
                    body.putObject("overrides").putArray("protocols").add("ONVIF");
                    deviceId = app.devices().createDeviceDirectly("S1", body, null);
                }
                if (!app.devices().getChannel("S1", deviceId, "C1").path("online").asBoolean()) {
                    throw new IOException("device channel did not come online");
                }
                var catalog = app.sourceCatalog();
                assets = Map.of("present", args[3].isBlank() ? SourceCatalog.PERSON_PRESENT : register(catalog, "person-present", args[3]),
                        "absent", args[4].isBlank() ? SourceCatalog.PERSON_ABSENT : register(catalog, "person-absent", args[4]));
                String stream = "vision-" + deviceId + "-C1-" + runId.substring(0, 8);
                String url = "rtsp://" + HOST + ":" + rtspPort + "/live/" + stream;
                var server = HttpServer.create(new InetSocketAddress(HOST, 0), 8);
                int control = server.getAddress().getPort();
                server.createContext("/sim/v2/", exchange -> app.httpHandler().handle(exchange, control));
                server.start();
                try {
                    info.put("host", HOST).put("httpPort", zlm.httpPort()).put("rtspPort", rtspPort)
                            .put("apiUrl", zlm.apiUrl()).put("mediaServerId", zlm.mediaServerId())
                            .put("app", "live").put("stream", stream).put("vhost", "__defaultVhost__")
                            .put("streamUrl", url).put("secretFile", key.toString()).put("controlPort", control)
                            .put("deviceId", deviceId).put("channelId", "C1").put("sceneId", "S1");
                    publisher = new ProcessBuilder(ffmpeg.toString(), "-hide_banner", "-loglevel", "error",
                            "-re", "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", WIDTH + "x" + HEIGHT, "-framerate", "5",
                            "-i", "pipe:0", "-an", "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency",
                            // zerolatency uses slice threads. An RTSP reader can join on the tail of a multi-slice IDR.
                            "-pix_fmt", "yuv420p", "-threads:v", "1", "-g", "5",
                            "-f", "rtsp", "-rtsp_transport", "tcp", url)
                            .directory(dir.toFile()).redirectError(dir.resolve("ffmpeg.log").toFile()).start();
                    change(catalog, "present");
                    if ("smoke".equals(args[0])) {
                        change(catalog, "absent");
                    } else if ("long-smoke".equals(args[0])) {
                        // Model warmup leaves the stream without a reader beyond ZLM's 20 s idle window.
                        long wake = System.nanoTime() + TimeUnit.SECONDS.toNanos(28);
                        while (!closing && System.nanoTime() < wake) Thread.sleep(250);
                        for (String material : new String[]{"absent", "present", "present", "absent", "absent", "present"}) {
                            if (closing) break;
                            change(catalog, material);
                        }
                    } else {
                        var keyboard = !desktop || System.console() == null ? null : System.console().reader();
                        if (desktop) {
                            Path pointer = Files.writeString(dir.resolve("current"), dir.getFileName() + "\n");
                            Files.move(pointer, dir.getParent().resolve("current"), StandardCopyOption.ATOMIC_MOVE);
                            System.out.println("模拟器已就绪 http://127.0.0.1:19090/  现在启动后端。输入 0 切到无人，1 切到有人，回车确认。");
                        }
                        while (!closing && !Files.exists(dir.resolve("stop"))) {
                            if (desktop && keyboard != null && keyboard.ready()) {
                                String input = System.console().readLine();
                                if ("0".equals(input)) change(catalog, "absent");
                                if ("1".equals(input)) change(catalog, "present");
                            }
                            if (!publisher.isAlive() || !zlm.isRunning()) throw new IOException("publisher or ZLM exited");
                            Path request = dir.resolve("switch");
                            if (Files.exists(request)) {
                                change(catalog, Files.readString(request).strip());
                                Files.delete(request);
                            }
                            Thread.sleep(100);
                        }
                    }
                } finally {
                    server.stop(0);
                    closing = true;
                    if (publisher != null) {
                        publisher.destroy();
                        if (!publisher.waitFor(3, TimeUnit.SECONDS)) publisher.destroyForcibly().waitFor();
                    }
                }
            }
        } finally {
            Files.deleteIfExists(dir.resolve("ready.json"));
            Files.deleteIfExists(key);
        }
    }

    private byte[] stillVideo(Path ffmpeg, String id) throws IOException {
        var input = dir.resolve(id + ".jpg");
        var output = dir.resolve(id + ".mp4");
        try (var photo = SourceCatalog.class.getResourceAsStream("/media/vision/" + id + ".jpg")) {
            Files.copy(photo, input);
        }
        var encoder = new ProcessBuilder(ffmpeg.toString(), "-nostdin", "-v", "error", "-loop", "1", "-framerate", "5",
                "-i", input.toString(), "-t", "2", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-pix_fmt", "yuv420p",
                "-c:v", "libx264", "-threads", "1", output.toString()).inheritIO().start();
        try {
            if (!encoder.waitFor(15, TimeUnit.SECONDS) || encoder.exitValue() != 0) throw new IOException("编码失败 " + id);
            return Files.readAllBytes(output);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        } finally {
            if (encoder.isAlive()) encoder.destroyForcibly();
        }
    }

    private static String register(SourceCatalog catalog, String type, String name) throws IOException {
        try (var input = Files.newInputStream(Path.of(name))) {
            return catalog.registerJpeg(type, input.readNBytes(4 * 1024 * 1024 + 1)).id();
        }
    }

    private void feed() {
        try (var input = publisher.getOutputStream()) {
            while (!closing) input.write(((DataBufferByte) frame.getRaster().getDataBuffer()).getData());
        } catch (IOException e) {
            if (!closing) publisher.destroy();
        }
    }

    private void change(SourceCatalog catalog, String material) throws Exception {
        var binding = catalog.bind("S1", deviceId, "C1", "main", assets.get(material));
        String source = "http://" + HOST + ":" + info.path("controlPort").asInt()
                + "/sim/v2/scenes/S1/devices/" + deviceId + "/channels/C1/snapshot?stream=MAIN";
        var file = StrictJson.MAPPER.readTree(send(HttpRequest.newBuilder(URI.create(source))
                .header("X-DS-Run", runId).header("X-DS-Token", token).GET()));
        byte[] bytes = file.required("contentBase64").binaryValue();
        String digest = StrictJson.sha256Hex(bytes);
        if (!digest.equals(file.path("sha256").asText()) || !digest.equals(catalog.get(binding.assetId()).contentSha256())) {
            throw new IOException("snapshot did not match bound asset");
        }
        var image = ImageIO.read(new ByteArrayInputStream(bytes));
        var next = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_3BYTE_BGR);
        var g = next.createGraphics();
        try {
            double scale = Math.min((double) WIDTH / image.getWidth(), (double) HEIGHT / image.getHeight());
            int w = (int) (image.getWidth() * scale), h = (int) (image.getHeight() * scale);
            g.drawImage(image, (WIDTH - w) / 2, (HEIGHT - h) / 2, w, h, null);
        } finally { g.dispose(); }
        var previous = frame;
        if (previous != null && !material.equals(info.path("material").asText()) && difference(previous, next) < 30) {
            throw new IOException("materials are not distinguishable");
        }
        frame = next;
        if (previous == null) {
            var writer = new Thread(this::feed, "vision-frames");
            writer.setDaemon(true);
            writer.start();
        }
        byte[] snap = awaitSnapshot();
        String hash = StrictJson.sha256Hex(snap);
        if (previous != null && !material.equals(info.path("material").asText()) && hash.equals(info.path("sha256").asText())) {
            throw new IOException("getSnap returned the previous frame");
        }
        Files.write(dir.resolve(material + ".jpg"), snap);
        info.put("material", material).put("generation", binding.generation()).put("assetId", binding.assetId())
                .put("sourceSha256", digest).put("sha256", hash);
        Files.writeString(dir.resolve("pending.json"), info + "\n");
        Files.move(dir.resolve("pending.json"), dir.resolve("ready.json"), StandardCopyOption.ATOMIC_MOVE);
        if (info.has("demo")) System.out.println("P0 " + ("present".equals(material) ? "有人" : "无人") + " · ZLM 抓拍已确认");
        else System.out.println(info);
    }

    private byte[] awaitSnapshot() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(16);
        long firstBytes = -1;
        Track track = null;
        while (System.nanoTime() < deadline && !closing) {
            if (!publisher.isAlive()) throw new IOException("FFmpeg exited, see ffmpeg.log");
            Thread.sleep(250);
            track = readyTrack();
            if (track == null) continue;
            // tracks.frames can stop updating without a reader, even as the RTSP publisher keeps sending.
            if (firstBytes < 0) firstBytes = track.totalBytes();
            if (track.totalBytes() <= firstBytes) continue;
            byte[] snap = zlm("getSnap", "url=" + URLEncoder.encode(info.path("streamUrl").asText(), StandardCharsets.UTF_8)
                    + "&timeout_sec=5&expire_sec=0");
            if (snap.length < 4 || snap[0] != -1 || snap[1] != (byte) 0xd8) {
                throw new IOException("getSnap did not return JPEG (" + snap.length + " bytes)");
            }
            var decoded = ImageIO.read(new ByteArrayInputStream(snap));
            if (decoded != null && decoded.getWidth() == WIDTH && decoded.getHeight() == HEIGHT
                    && difference(decoded, frame) < 15) {
                info.put("frames", track.frames()).put("totalBytes", track.totalBytes());
                return snap;
            }
        }
        throw new IOException("no matching getSnap from live H.264, firstBytes=" + firstBytes + ", last=" + track);
    }

    private record Track(long frames, long totalBytes) {}

    private Track readyTrack() throws Exception {
        JsonNode list = StrictJson.MAPPER.readTree(zlm("getMediaList", "schema=rtsp&app=live&stream=" + info.path("stream").asText()));
        if (list.path("code").asInt(-1) != 0) throw new IOException("getMediaList failed");
        for (JsonNode media : list.path("data")) {
            if (!"rtsp".equals(media.path("schema").asText()) || !"live".equals(media.path("app").asText())
                    || !info.path("stream").equals(media.path("stream")) || !info.path("vhost").equals(media.path("vhost"))) continue;
            for (JsonNode track : media.path("tracks")) {
                if (track.path("ready").asBoolean() && "H264".equalsIgnoreCase(track.path("codec_id_name").asText())) {
                    long bytes = media.path("totalBytes").asLong();
                    if (bytes > 0) return new Track(track.path("frames").asLong(), bytes);
                }
            }
        }
        return null;
    }

    // Lossy H.264/JPEG transcoding changes bytes. Compare sampled RGB values against the bound frame.
    private static double difference(BufferedImage left, BufferedImage right) {
        long sum = 0, count = 0;
        for (int y = 0; y < HEIGHT; y += 5) for (int x = 0; x < WIDTH; x += 5) {
            int a = left.getRGB(x, y), b = right.getRGB(x, y);
            for (int shift = 0; shift <= 16; shift += 8) {
                sum += Math.abs(((a >> shift) & 255) - ((b >> shift) & 255));
                count++;
            }
        }
        return (double) sum / count;
    }

    private byte[] zlm(String method, String form) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(info.path("apiUrl").asText() + "/index/api/" + method))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("secret=" + secret + "&" + form)));
    }

    private byte[] send(HttpRequest.Builder request) throws Exception {
        var response = client.send(request.timeout(Duration.ofSeconds(7)).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
        return response.body();
    }
}
