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
import java.net.SocketTimeoutException;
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
    // ZLMediaKit sends the optional RTSP playback mode on SETUP. Never accept a RECORD transport.
    private static final String PLAY_MODE = "(?:;mode=(?:\"PLAY\"|PLAY))?";
    private static final Pattern TCP_TRANSPORT = Pattern.compile(
            "RTP/AVP/TCP;unicast;interleaved=(\\d+)-(\\d+)" + PLAY_MODE, Pattern.CASE_INSENSITIVE);
    private static final Pattern UDP_TRANSPORT = Pattern.compile(
            "RTP/AVP(?:/UDP)?;unicast;client_port=(\\d+)-(\\d+)" + PLAY_MODE, Pattern.CASE_INSENSITIVE);

    private record Route(String deviceId, String channelId, String role) {}

    private final LoopbackProtocolRegistry registry;
    private final ServerSocket listener;
    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final Map<String, Long> deviceGenerations = new ConcurrentHashMap<>();
    private final Map<String, ClientSession> activeReaders = new ConcurrentHashMap<>();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread acceptThread;
    private final String baseUrl;
    private final int readerTimeoutMs;

    private final String advertisedIp;

    public LoopbackRtspServer(LoopbackProtocolRegistry registry) throws IOException {
        this(registry, 0);
    }

    public LoopbackRtspServer(LoopbackProtocolRegistry registry, int port) throws IOException {
        this(registry, "127.0.0.1", "127.0.0.1", port);
    }

    LoopbackRtspServer(LoopbackProtocolRegistry registry, String bindIp, String advertisedIp, int requestedPort) throws IOException {
        this.registry = registry;
        registry.policy().validateBindAddress(bindIp, "/network/bindIp");
        if (!registry.policy().isHostAllowed(advertisedIp)) throw new IOException("RTSP address denied");
        this.advertisedIp = advertisedIp;
        this.readerTimeoutMs = parseReaderTimeoutMs(registry);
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

    public void setDeviceGeneration(String deviceId, long generation) {
        if (deviceId != null) deviceGenerations.put(deviceId, Math.max(1L, generation));
    }

    public boolean stopReader(String deviceId, String rtspSession) {
        if (deviceId == null || rtspSession == null) return false;
        ClientSession reader = activeReaders.get(rtspSession);
        if (reader == null || reader.route == null || !deviceId.equals(reader.route.deviceId())) return false;
        reader.terminate("LOCAL_STOP", false);
        return true;
    }

    public void closeReadersForDevice(String deviceId, String reason) {
        if (deviceId == null) return;
        for (ClientSession reader : List.copyOf(activeReaders.values())) {
            if (reader.route != null && deviceId.equals(reader.route.deviceId())) {
                reader.terminate(reason == null ? "DEVICE_STOPPED" : reason, false);
            }
        }
    }

    private static int parseReaderTimeoutMs(LoopbackProtocolRegistry registry) {
        String raw = registry.deploymentProps().getProperty("v2.rtsp.readerTimeoutMs", "15000");
        try {
            int parsed = Integer.parseInt(raw.strip());
            return Math.max(200, Math.min(parsed, 600_000));
        } catch (NumberFormatException ignored) {
            return 15_000;
        }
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
            socket.setSoTimeout(readerTimeoutMs);
            socket.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            session = new ClientSession(in, out, socket);
            session.run();
        } catch (SocketTimeoutException expired) {
            if (session != null) session.markLeaseExpired();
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
        for (ClientSession reader : List.copyOf(activeReaders.values())) {
            reader.terminate("DEVICE_STOPPED", false);
        }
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
        try {
            scheduler.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private final class ClientSession {
        private final DataInputStream in;
        private final DataOutputStream out;
        private final Socket socket;
        private final String sessionToken = UUID.randomUUID().toString().replace("-", "");
        private final int ssrc = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        private final AtomicInteger rtpSeq = new AtomicInteger(ThreadLocalRandom.current().nextInt(1, 32768));
        private final AtomicLong frameCounter = new AtomicLong();
        private final AtomicLong sentPackets = new AtomicLong();
        private final AtomicLong sentBytes = new AtomicLong();
        private final AtomicBoolean releaseNotified = new AtomicBoolean();
        private volatile Boolean internalClient;
        private volatile Route route;
        private volatile long deviceGen = 1L;
        private String routePath;
        private volatile String transportName;
        private int interleavedChannel = -1;
        private DatagramSocket udpSocket;
        private ScheduledFuture<?> sendTask;
        private volatile boolean paused;
        private volatile boolean playStarted;
        private volatile long playStartNs;
        private volatile String closeReason = "DISCONNECT";
        private final AtomicBoolean udpSocketClosed = new AtomicBoolean();
        private volatile boolean remoteClose = true;

        ClientSession(DataInputStream in, DataOutputStream out, Socket socket) {
            this.in = in;
            this.out = out;
            this.socket = socket;
        }

        private boolean isInternal() {
            Boolean cached = internalClient;
            if (cached == null) {
                cached = registry.isInternalRtspClient(socket.getRemoteSocketAddress());
                internalClient = cached;
            }
            return cached;
        }

        void markLeaseExpired() {
            if ("DISCONNECT".equals(closeReason)) {
                this.closeReason = "LEASE_EXPIRED";
                this.remoteClose = false;
            }
        }

        void terminate(String reason, boolean remoteInitiated) {
            this.closeReason = reason;
            this.remoteClose = remoteInitiated;
            close();
            try { socket.close(); } catch (IOException ignored) {}
        }

        private void emitRtspEvent(Route targetRoute, String method, int status) {
            if (isInternal() || targetRoute == null) return;
            var bridge = registry.stateBridge();
            if (bridge == null) return;
            long gen = deviceGen > 0 ? deviceGen : deviceGenerations.getOrDefault(targetRoute.deviceId(), 1L);
            bridge.onInboundRtspEvent(new DeviceProtocolGateway.InboundRtspEvent(
                    targetRoute.deviceId(), gen, targetRoute.channelId(), targetRoute.role(),
                    sessionToken, method, transportName, status,
                    socket.getInetAddress().getHostAddress(), socket.getPort()));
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

        private boolean checkSessionHeader(Map<String, String> headers) {
            String reqSess = headers.get("session");
            if (reqSess == null || reqSess.isBlank()) return true;
            return sessionToken.equals(reqSess.split(";", 2)[0].trim());
        }

        private boolean dispatch(String method, String target, int cseq, Map<String, String> headers) throws IOException {
            isInternal();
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
                    this.deviceGen = deviceGenerations.getOrDefault(matched.deviceId(), 1L);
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
                    emitRtspEvent(matched, "DESCRIBE", 200);
                    return true;
                }
                case "SETUP" -> {
                    this.route = matched;
                    this.deviceGen = deviceGenerations.getOrDefault(matched.deviceId(), 1L);
                    this.routePath = path;
                    String transport = headers.getOrDefault("transport", "").replace(" ", "");
                    var tcpM = TCP_TRANSPORT.matcher(transport);
                    var udpM = UDP_TRANSPORT.matcher(transport);
                    if (tcpM.matches()) {
                        this.interleavedChannel = Integer.parseInt(tcpM.group(1));
                        this.transportName = "RTSP_TCP";
                        activeReaders.put(sessionToken, this);
                        sendResponse(200, cseq,
                                "Transport: " + transport + "\r\nSession: " + sessionToken + ";timeout=30\r\n", "");
                        emitRtspEvent(matched, "SETUP", 200);
                        return true;
                    } else if (udpM.matches()) {
                        int clientPort = Integer.parseInt(udpM.group(1));
                        if (clientPort < 1 || clientPort > 65535 || udpSocket != null || interleavedChannel >= 0) {
                            sendResponse(461, cseq, "", "");
                            emitRtspEvent(matched, "SETUP", 461);
                            return true;
                        }
                        this.udpSocket = RtpSockets.bind(socket.getLocalAddress(), registry.policy());
                        registry.onSocketOpened();
                        this.udpSocket.connect(new InetSocketAddress(socket.getInetAddress(), clientPort));
                        this.transportName = "RTSP_UDP";
                        activeReaders.put(sessionToken, this);
                        int sp = this.udpSocket.getLocalPort();
                        sendResponse(200, cseq,
                                "Transport: " + transport + ";server_port=" + sp + "-" + (sp + 1)
                                        + "\r\nSession: " + sessionToken + ";timeout=30\r\n", "");
                        emitRtspEvent(matched, "SETUP", 200);
                        return true;
                    }
                    sendResponse(461, cseq, "", "");
                    emitRtspEvent(matched, "SETUP", 461);
                    return true;
                }
                case "PLAY" -> {
                    if (!checkSessionHeader(headers)) {
                        sendResponse(454, cseq, "", "");
                        return true;
                    }
                    if (interleavedChannel < 0 && udpSocket == null) {
                        sendResponse(455, cseq, "", "");
                        return true;
                    }
                    this.paused = false;
                    boolean firstPlay = !this.playStarted;
                    if (firstPlay) {
                        this.playStartNs = System.nanoTime();
                        this.playStarted = true;
                    }
                    String rangeEcho = headers.containsKey("range") ? "Range: " + headers.get("range") + "\r\n" : "";
                    sendResponse(200, cseq,
                            "Session: " + sessionToken + "\r\n" + rangeEcho
                                    + "RTP-Info: url=" + baseUrl + routePath
                                    + "/trackID=0;seq=" + rtpSeq.get() + ";rtptime=0\r\n", "");
                    emitRtspEvent(this.route, "PLAY", 200);
                    if (firstPlay && !isInternal() && this.route != null) {
                        var bridge = registry.stateBridge();
                        if (bridge != null) {
                            bridge.onInboundRtspPlay(new DeviceProtocolGateway.InboundRtspPlayEvent(
                                    this.route.deviceId(), this.deviceGen, this.route.channelId(), this.route.role(),
                                    sessionToken, transportName == null ? "RTSP_TCP" : transportName,
                                    Integer.toUnsignedLong(ssrc),
                                    socket.getInetAddress().getHostAddress(), socket.getPort()));
                        }
                    }
                    startSending();
                    return true;
                }
                case "PAUSE" -> {
                    if (!checkSessionHeader(headers)) {
                        sendResponse(454, cseq, "", "");
                        return true;
                    }
                    this.paused = true;
                    sendResponse(200, cseq, "Session: " + sessionToken + "\r\n", "");
                    emitRtspEvent(this.route, "PAUSE", 200);
                    return true;
                }
                case "GET_PARAMETER" -> {
                    if (!checkSessionHeader(headers)) {
                        sendResponse(454, cseq, "", "");
                        return true;
                    }
                    sendResponse(200, cseq, "Session: " + sessionToken + "\r\n", "");
                    return true;
                }
                case "TEARDOWN" -> {
                    if (!checkSessionHeader(headers)) {
                        sendResponse(454, cseq, "", "");
                        return true;
                    }
                    this.closeReason = "TEARDOWN";
                    this.remoteClose = true;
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
                boolean wasZero = sentPackets.get() == 0;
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
                    } else {
                        return;
                    }
                    sentPackets.incrementAndGet();
                    sentBytes.addAndGet(pkt.length);
                }
                long pkts = sentPackets.get();
                if (!isInternal() && playStarted && pkts > 0 && (wasZero || seq % 4 == 0)) {
                    var bridge = registry.stateBridge();
                    if (bridge != null) {
                        long elapsed = TimeUnit.NANOSECONDS.toMillis(Math.max(1L, System.nanoTime() - playStartNs));
                        bridge.onInboundRtspSenderProgress(new DeviceProtocolGateway.InboundRtspSenderStats(
                                route.deviceId(), deviceGen, sessionToken, pkts, sentBytes.get(), elapsed));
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
                case 454 -> "Session Not Found";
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
            activeReaders.remove(sessionToken, this);
            if (sendTask != null) sendTask.cancel(false);
            DatagramSocket sock = this.udpSocket;
            if (sock != null && udpSocketClosed.compareAndSet(false, true)) {
                if (!sock.isClosed()) sock.close();
                registry.onSocketClosed();
            }
            Route r = this.route;
            if (!isInternal() && r != null && releaseNotified.compareAndSet(false, true)) {
                var bridge = registry.stateBridge();
                if (bridge != null) {
                    String reason = this.closeReason;
                    boolean remote = this.remoteClose;
                    long elapsed = playStartNs > 0
                            ? TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - playStartNs)) : 0L;
                    if ("TEARDOWN".equals(reason) || "DISCONNECT".equals(reason) || "LEASE_EXPIRED".equals(reason)) {
                        bridge.onInboundRtspEvent(new DeviceProtocolGateway.InboundRtspEvent(
                                r.deviceId(), deviceGen, r.channelId(), r.role(),
                                sessionToken, reason, transportName, "TEARDOWN".equals(reason) ? 200 : 0,
                                socket.getInetAddress().getHostAddress(), socket.getPort()));
                    }
                    if (playStarted) {
                        bridge.onInboundRtspRelease(new DeviceProtocolGateway.InboundRtspReleaseEvent(
                                r.deviceId(), deviceGen, r.channelId(), sessionToken,
                                remote, reason, sentPackets.get(), sentBytes.get(), elapsed));
                    }
                }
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
