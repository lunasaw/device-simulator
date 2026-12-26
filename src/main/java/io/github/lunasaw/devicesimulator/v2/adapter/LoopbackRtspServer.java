package io.github.lunasaw.devicesimulator.v2.adapter;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Deployment-scoped RTSP/1.0 server backing V2 ONVIF devices and NVR ONVIF_RTSP probes.
 * Supports OPTIONS, DESCRIBE, SETUP (RTP/AVP/TCP interleaved and UDP), PLAY, PAUSE, TEARDOWN,
 * and emits real RFC 6184 H.264-over-RTP frames unless the channel has an active STREAM_LOSS fault.
 */
public final class LoopbackRtspServer implements AutoCloseable {
    private static final Pattern TCP_TRANSPORT = Pattern.compile(
            "RTP/AVP/TCP;unicast;interleaved=(\\d+)-(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern UDP_TRANSPORT = Pattern.compile(
            "RTP/AVP(?:/UDP)?;unicast;client_port=(\\d+)-(\\d+)", Pattern.CASE_INSENSITIVE);

    private record Route(String deviceId, String channelId, String role) {}

    private final LoopbackProtocolRegistry registry;
    private final ServerSocket listener;
    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread acceptThread;
    private final String baseUrl;

    private final String advertisedIp;

    public LoopbackRtspServer(LoopbackProtocolRegistry registry) throws IOException {
        this(registry, "127.0.0.1", "127.0.0.1", 0);
    }

    LoopbackRtspServer(LoopbackProtocolRegistry registry, String bindIp, String advertisedIp, int requestedPort) throws IOException {
        this.registry = registry;
        registry.policy().validateBindAddress(bindIp, "/network/bindIp");
        if (!registry.policy().isHostAllowed(advertisedIp)) throw new IOException("RTSP address denied");
        this.advertisedIp = advertisedIp;
        this.listener = new ServerSocket(requestedPort, 16, InetAddress.getByName(bindIp));
        registry.onSocketOpened();
        this.baseUrl = "rtsp://" + advertisedIp + ":" + listener.getLocalPort();
        this.scheduler = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "v2-rtsp-sender");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.setRemoveOnCancelPolicy(true);
        this.acceptThread = new Thread(this::acceptLoop, "v2-rtsp-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    String advertisedIp() { return advertisedIp; }

    public int port() { return listener.getLocalPort(); }

    URI uri(String deviceId, String channelId, String role) {
        return URI.create(baseUrl + "/" + deviceId + "/" + channelId + "/" + role);
    }

    public URI publish(String deviceId, String channelId, String role) {
        URI uri = uri(deviceId, channelId, role);
        routes.put(uri.getRawPath(), new Route(deviceId, channelId, role));
        return uri;
    }

    public void unpublishDevice(String deviceId) {
        routes.entrySet().removeIf(e -> deviceId.equals(e.getValue().deviceId()));
    }

    public int activeClients() { return clients.size(); }

    private void acceptLoop() {
        registry.onWorkerStarted();
        try {
            while (!closed.get() && !listener.isClosed()) {
                Socket client = listener.accept();
                if (closed.get() || clients.size() >= 64 || !registry.policy().isHostAllowed(client.getInetAddress().getHostAddress())) {
                    client.close();
                    continue;
                }
                clients.add(client);
                registry.onSocketOpened();
                Thread worker = new Thread(() -> serveClient(client), "v2-rtsp-client");
                worker.setDaemon(true);
                worker.start();
            }
        } catch (IOException ignored) {
            // Closed cleanly.
        } finally {
            registry.onWorkerStopped();
        }
    }

    private void serveClient(Socket socket) {
        registry.onWorkerStarted();
        ClientSession session = null;
        try (socket) {
            socket.setSoTimeout(15_000);
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            session = new ClientSession(in, out, socket);
            session.run();
        } catch (IOException ignored) {
            // Client disconnected or server closed.
        } finally {
            if (session != null) session.close();
            if (clients.remove(socket)) registry.onSocketClosed();
            registry.onWorkerStopped();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        routes.clear();
        try {
            listener.close();
        } catch (IOException ignored) {} finally {
            registry.onSocketClosed();
        }
        for (Socket c : List.copyOf(clients)) {
            try { c.close(); } catch (IOException ignored) {}
        }
        scheduler.shutdownNow();
    }

    private final class ClientSession {
        private final DataInputStream in;
        private final DataOutputStream out;
        private final Socket socket;
        private final String sessionToken = UUID.randomUUID().toString().replace("-", "");
        private final int ssrc = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        private final AtomicInteger rtpSeq = new AtomicInteger(ThreadLocalRandom.current().nextInt(1, 32768));
        private final AtomicLong frameCounter = new AtomicLong();
        private Route route;
        private String routePath;
        private int interleavedChannel = -1;
        private DatagramSocket udpSocket;
        private ScheduledFuture<?> sendTask;
        private volatile boolean paused;

        ClientSession(DataInputStream in, DataOutputStream out, Socket socket) {
            this.in = in;
            this.out = out;
            this.socket = socket;
        }

        void run() throws IOException {
            while (!closed.get() && !socket.isClosed()) {
                int first = in.read();
                if (first < 0) return;
                if (first == '$') {
                    in.readUnsignedByte();
                    int len = in.readUnsignedShort();
                    in.skipNBytes(len);
                    continue;
                }
                String head = readHeader(in, first);
                String[] lines = head.split("\r\n");
                String[] reqLine = lines[0].split(" ");
                if (reqLine.length != 3) {
                    sendResponse(400, 0, "", "");
                    return;
                }
                Map<String, String> headers = parseHeaders(lines);
                int cseq = Integer.parseInt(headers.getOrDefault("cseq", "0"));
                if (!dispatch(reqLine[0], reqLine[1], cseq, headers)) return;
            }
        }

        private boolean dispatch(String method, String target, int cseq, Map<String, String> headers) throws IOException {
            if ("OPTIONS".equals(method)) {
                sendResponse(200, cseq, "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, GET_PARAMETER, TEARDOWN\r\n", "");
                return true;
            }
            String path = extractPath(target);
            Route matched = routes.get(path);
            if (matched == null) {
                sendResponse(404, cseq, "", "");
                return true;
            }
            switch (method) {
                case "DESCRIBE" -> {
                    this.route = matched;
                    this.routePath = path;
                    String sdp = "v=0\r\n"
                            + "o=- 1 1 IN IP4 " + advertisedIp + "\r\n"
                            + "s=DeviceSimulator-V2\r\n"
                            + "t=0 0\r\n"
                            + "a=control:*\r\n"
                            + "m=video 0 RTP/AVP " + SyntheticMediaCodec.H264_PAYLOAD_TYPE + "\r\n"
                            + "c=IN IP4 " + advertisedIp + "\r\n"
                            + "a=rtpmap:" + SyntheticMediaCodec.H264_PAYLOAD_TYPE + " H264/90000\r\n"
                            + "a=fmtp:" + SyntheticMediaCodec.H264_PAYLOAD_TYPE + " packetization-mode=1\r\n"
                            + "a=control:trackID=0\r\n"
                            + "a=sendonly\r\n";
                    sendResponse(200, cseq,
                            "Content-Type: application/sdp\r\nContent-Base: " + baseUrl + path + "/\r\n", sdp);
                    return true;
                }
                case "SETUP" -> {
                    this.route = matched;
                    this.routePath = path;
                    String transport = headers.getOrDefault("transport", "").replace(" ", "");
                    var tcpM = TCP_TRANSPORT.matcher(transport);
                    var udpM = UDP_TRANSPORT.matcher(transport);
                    if (tcpM.matches()) {
                        this.interleavedChannel = Integer.parseInt(tcpM.group(1));
                        sendResponse(200, cseq,
                                "Transport: " + transport + "\r\nSession: " + sessionToken + ";timeout=30\r\n", "");
                        return true;
                    } else if (udpM.matches()) {
                        int clientPort = Integer.parseInt(udpM.group(1));
                        if (clientPort < 1 || clientPort > 65535 || udpSocket != null || interleavedChannel >= 0) {
                            sendResponse(461, cseq, "", "");
                            return true;
                        }
                        this.udpSocket = new DatagramSocket(new InetSocketAddress(socket.getLocalAddress(), 0));
                        registry.onSocketOpened();
                        this.udpSocket.connect(new InetSocketAddress(socket.getInetAddress(), clientPort));
                        int sp = this.udpSocket.getLocalPort();
                        sendResponse(200, cseq,
                                "Transport: " + transport + ";server_port=" + sp + "-" + (sp + 1)
                                        + "\r\nSession: " + sessionToken + ";timeout=30\r\n", "");
                        return true;
                    }
                    sendResponse(461, cseq, "", "");
                    return true;
                }
                case "PLAY" -> {
                    if (interleavedChannel < 0 && udpSocket == null) {
                        sendResponse(455, cseq, "", "");
                        return true;
                    }
                    this.paused = false;
                    String rangeEcho = headers.containsKey("range") ? "Range: " + headers.get("range") + "\r\n" : "";
                    sendResponse(200, cseq,
                            "Session: " + sessionToken + "\r\n" + rangeEcho
                                    + "RTP-Info: url=" + baseUrl + routePath
                                    + "/trackID=0;seq=" + rtpSeq.get() + ";rtptime=0\r\n", "");
                    startSending();
                    return true;
                }
                case "PAUSE" -> {
                    this.paused = true;
                    sendResponse(200, cseq, "Session: " + sessionToken + "\r\n", "");
                    return true;
                }
                case "GET_PARAMETER" -> {
                    sendResponse(200, cseq, "Session: " + sessionToken + "\r\n", "");
                    return true;
                }
                case "TEARDOWN" -> {
                    sendResponse(200, cseq, "Session: " + sessionToken + "\r\n", "");
                    return false;
                }
                default -> {
                    sendResponse(405, cseq, "", "");
                    return true;
                }
            }
        }

        private void startSending() {
            if (sendTask != null && !sendTask.isCancelled()) return;
            sendTask = scheduler.scheduleAtFixedRate(this::emitFrame, 0, 50, TimeUnit.MILLISECONDS);
        }

        private void emitFrame() {
            if (closed.get() || paused || socket.isClosed() || route == null) return;
            if (registry.isStreamLossActive(route.deviceId(), route.channelId())) return;
            try {
                long seq = frameCounter.incrementAndGet();
                byte[] annexB = SyntheticMediaCodec.buildH264AccessUnit(
                        route.deviceId() + ":" + route.channelId() + ":" + route.role(), seq, System.currentTimeMillis());
                int ts = (int) ((seq * 4500L) & 0xFFFF_FFFFL);
                List<byte[]> rtpPackets = SyntheticMediaCodec.packetizeH264Rtp(
                        annexB, SyntheticMediaCodec.H264_PAYLOAD_TYPE, ssrc, rtpSeq.get(), ts);
                rtpSeq.addAndGet(rtpPackets.size());
                for (byte[] pkt : rtpPackets) {
                    if (interleavedChannel >= 0) {
                        synchronized (out) {
                            out.writeByte('$');
                            out.writeByte(interleavedChannel);
                            out.writeShort(pkt.length);
                            out.write(pkt);
                            out.flush();
                        }
                    } else if (udpSocket != null && !udpSocket.isClosed()) {
                        udpSocket.send(new DatagramPacket(pkt, pkt.length));
                    }
                }
            } catch (IOException e) {
                close();
            }
        }

        private void sendResponse(int code, int cseq, String extra, String body) throws IOException {
            String reason = switch (code) {
                case 200 -> "OK";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 455 -> "Method Not Valid in This State";
                case 461 -> "Unsupported Transport";
                default -> "Bad Request";
            };
            String msg = "RTSP/1.0 " + code + " " + reason + "\r\n"
                    + "CSeq: " + cseq + "\r\n"
                    + extra
                    + "Content-Length: " + body.length() + "\r\n\r\n"
                    + body;
            synchronized (out) {
                out.write(msg.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        }

        void close() {
            if (sendTask != null) sendTask.cancel(false);
            if (udpSocket != null && !udpSocket.isClosed()) {
                udpSocket.close();
                registry.onSocketClosed();
            }
        }
    }

    private static String extractPath(String target) {
        String p = target;
        if (p.startsWith("rtsp://")) {
            p = URI.create(p).getRawPath();
        }
        p = p.replaceFirst("/trackID=0$", "").replaceFirst("/$", "");
        return p;
    }

    private static String readHeader(InputStream in, int first) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        for (int b = first; b >= 0 && buf.size() < 8192; b = in.read()) {
            buf.write(b);
            state = (state << 8) | (b & 0xFF);
            if (state == 0x0D0A0D0A) return buf.toString(StandardCharsets.US_ASCII);
        }
        throw new IOException("Truncated RTSP header");
    }

    private static Map<String, String> parseHeaders(String[] lines) {
        Map<String, String> map = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx > 0) {
                map.put(lines[i].substring(0, idx).toLowerCase(Locale.ROOT).trim(),
                        lines[i].substring(idx + 1).trim());
            }
        }
        return map;
    }
}
