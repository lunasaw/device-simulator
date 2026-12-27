package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * RFC 3261 SIP-over-TCP streaming framer, connection lifecycle, multi-client server,
 * and reconnect-capable client with strict generation and connection isolation.
 */
final class SipTcpTransport {
    static final int DEFAULT_MAX_FRAME_BYTES = 1024 * 1024; // 1 MiB
    static final int MAX_HEADER_BYTES = 64 * 1024;          // 64 KiB

    private SipTcpTransport() {}

    /** Raised when a TCP byte stream violates RFC 3261 framing or size bounds. */
    static final class FramingException extends IOException {
        FramingException(String message) {
            super(message);
        }
    }

    /**
     * Stateful streaming RFC 3261 SIP-over-TCP framer:
     * - Handles arbitrary partial reads (split headers, split CRLFCRLF, split bodies, byte-by-byte)
     * - Handles coalesced/sticky reads containing multiple SIP messages
     * - Ignores CRLF keepalive lines between messages (RFC 5626 / RFC 3261)
     * - Case-insensitive Content-Length and compact 'l:' header
     * - Strictly rejects missing, duplicate, negative, malformed, or oversized Content-Length before body allocation
     */
    static final class SipTcpFramer {
        private final int maxFrameBytes;
        private final int maxHeaderBytes;
        private byte[] buf = new byte[4096];
        private int size;
        private int headerEnd = -1;
        private int declaredLength = -1;

        SipTcpFramer() {
            this(DEFAULT_MAX_FRAME_BYTES);
        }

        SipTcpFramer(int maxFrameBytes) {
            if (maxFrameBytes <= 0) {
                throw new IllegalArgumentException("maxFrameBytes must be positive");
            }
            this.maxFrameBytes = maxFrameBytes;
            this.maxHeaderBytes = Math.min(MAX_HEADER_BYTES, maxFrameBytes);
        }

        List<byte[]> feed(byte[] chunk) throws FramingException {
            if (chunk == null || chunk.length == 0) return List.of();
            return feed(chunk, 0, chunk.length);
        }

        List<byte[]> feed(byte[] chunk, int offset, int length) throws FramingException {
            if (chunk == null) throw new IllegalArgumentException("chunk must not be null");
            if (offset < 0 || length < 0 || offset > chunk.length - length) {
                throw new IndexOutOfBoundsException("Invalid slice offset/length");
            }
            if (length == 0) return List.of();

            List<byte[]> frames = new ArrayList<>();
            int pos = offset;
            int end = offset + length;

            while (pos < end) {
                if (headerEnd == -1) {
                    // Skip leading CRLF keepalive lines between SIP frames.
                    if (size == 0) {
                        while (pos + 1 < end && chunk[pos] == '\r' && chunk[pos + 1] == '\n') {
                            pos += 2;
                        }
                        if (pos >= end) break;
                        if (chunk[pos] == '\r') {
                            if (pos + 1 == end) {
                                appendByte((byte) '\r');
                                pos++;
                                break;
                            }
                            throw new FramingException("Malformed CR without LF between SIP TCP frames");
                        }
                        if (chunk[pos] == '\n') {
                            throw new FramingException("Unexpected bare LF before SIP TCP frame");
                        }
                    } else if (size == 1 && buf[0] == '\r') {
                        if (chunk[pos] == '\n') {
                            size = 0;
                            pos++;
                            continue;
                        }
                        throw new FramingException("Malformed CR without LF between SIP TCP frames");
                    }

                    // Accumulate header bytes until CRLFCRLF terminator.
                    while (pos < end && headerEnd == -1) {
                        if (size >= maxHeaderBytes) {
                            throw new FramingException("SIP TCP header exceeds maximum size (" + maxHeaderBytes + " bytes)");
                        }
                        appendByte(chunk[pos++]);
                        if (size >= 4
                                && buf[size - 4] == '\r'
                                && buf[size - 3] == '\n'
                                && buf[size - 2] == '\r'
                                && buf[size - 1] == '\n') {
                            headerEnd = size;
                            declaredLength = parseRequiredContentLength(buf, headerEnd - 4, headerEnd, maxFrameBytes);
                        }
                    }
                }

                if (headerEnd != -1) {
                    int totalLen = headerEnd + declaredLength;
                    int need = totalLen - size;
                    if (need > 0 && pos < end) {
                        int take = Math.min(need, end - pos);
                        ensureCapacity(size + take);
                        System.arraycopy(chunk, pos, buf, size, take);
                        size += take;
                        pos += take;
                    }
                    if (size == totalLen) {
                        frames.add(Arrays.copyOf(buf, totalLen));
                        resetFrame();
                    }
                }
            }
            return frames;
        }

        private void appendByte(byte b) {
            ensureCapacity(size + 1);
            buf[size++] = b;
        }

        private void ensureCapacity(int required) {
            if (required <= buf.length) return;
            int next = buf.length;
            while (next < required) {
                next = Math.min(maxFrameBytes, Math.max(next * 2, required));
            }
            buf = Arrays.copyOf(buf, next);
        }

        private void resetFrame() {
            size = 0;
            headerEnd = -1;
            declaredLength = -1;
            // Shrink buffer back after an unusually large message to keep steady-state memory bounded.
            if (buf.length > 65536) {
                buf = new byte[4096];
            }
        }

        private static int parseRequiredContentLength(byte[] data, int headerBodyEnd, int headerTotalLen,
                                                      int maxFrameBytes) throws FramingException {
            String headerBlock = new String(data, 0, headerBodyEnd, StandardCharsets.ISO_8859_1);
            String[] lines = headerBlock.split("\r\n", -1);
            if (lines.length == 0 || lines[0].isBlank()) {
                throw new FramingException("Empty SIP start line");
            }
            if (lines[0].indexOf('\r') >= 0 || lines[0].indexOf('\n') >= 0) {
                throw new FramingException("Invalid bare CR/LF in SIP start line");
            }
            int declared = -1;
            boolean inContentLength = false;
            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty() || line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0) {
                    throw new FramingException("Malformed SIP header line");
                }
                char first = line.charAt(0);
                if (first == ' ' || first == '\t') {
                    if (inContentLength) {
                        throw new FramingException("Folded Content-Length header is not allowed");
                    }
                    continue;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    throw new FramingException("SIP header missing colon");
                }
                String name = line.substring(0, colon).strip();
                inContentLength = "Content-Length".equalsIgnoreCase(name) || "l".equalsIgnoreCase(name);
                if (inContentLength) {
                    if (declared != -1) {
                        throw new FramingException("Duplicate Content-Length header on SIP TCP");
                    }
                    String val = line.substring(colon + 1).strip();
                    if (val.isEmpty() || !val.matches("[0-9]+")) {
                        throw new FramingException("Invalid Content-Length value: " + val);
                    }
                    if (val.length() > 9) {
                        throw new FramingException("SIP TCP Content-Length exceeds maximum frame size");
                    }
                    long parsed = Long.parseLong(val);
                    if (parsed < 0 || headerTotalLen + parsed > maxFrameBytes) {
                        throw new FramingException("SIP TCP frame exceeds maximum size (" + maxFrameBytes + " bytes)");
                    }
                    declared = (int) parsed;
                }
            }
            if (declared == -1) {
                throw new FramingException("Missing required Content-Length header on SIP TCP");
            }
            return declared;
        }
    }

    /** Single bidirectional SIP TCP connection with serialized writes, generation tag, and leak-free socket accounting. */
    static final class TcpConnection implements AutoCloseable {
        private final String connectionId;
        private final long generation;
        private final long epoch;
        private final Socket socket;
        private final InetSocketAddress localAddress;
        private final InetSocketAddress remoteAddress;
        private final LoopbackProtocolRegistry registry;
        private final OutputStream out;
        private final Object writeLock = new Object();
        private final Object closeLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean readerStarted = new AtomicBoolean();

        TcpConnection(String connectionId, long generation, long epoch, Socket socket,
                      LoopbackProtocolRegistry registry) throws IOException {
            this.connectionId = Objects.requireNonNull(connectionId);
            this.generation = generation;
            this.epoch = epoch;
            this.socket = Objects.requireNonNull(socket);
            this.registry = Objects.requireNonNull(registry);
            this.localAddress = (InetSocketAddress) socket.getLocalSocketAddress();
            this.remoteAddress = (InetSocketAddress) socket.getRemoteSocketAddress();
            this.out = socket.getOutputStream();
            this.registry.onSocketOpened();
        }

        String connectionId() { return connectionId; }
        long generation() { return generation; }
        long epoch() { return epoch; }
        InetSocketAddress localAddress() { return localAddress; }
        InetSocketAddress remoteAddress() { return remoteAddress; }

        boolean isOpen() {
            return !closed.get() && !socket.isClosed() && socket.isConnected();
        }

        void startReading(int maxFrameBytes, BooleanSupplier activeGuard,
                          BiConsumer<TcpConnection, byte[]> onFrame,
                          Consumer<TcpConnection> onClosed, String threadName) {
            if (!readerStarted.compareAndSet(false, true)) return;
            Thread reader = new Thread(() -> readLoop(maxFrameBytes, activeGuard, onFrame, onClosed), threadName);
            reader.setDaemon(true);
            reader.start();
        }

        private void readLoop(int maxFrameBytes, BooleanSupplier activeGuard,
                              BiConsumer<TcpConnection, byte[]> onFrame,
                              Consumer<TcpConnection> onClosed) {
            registry.onWorkerStarted();
            SipTcpFramer framer = new SipTcpFramer(maxFrameBytes);
            byte[] buf = new byte[8192];
            try {
                InputStream in = socket.getInputStream();
                while (!closed.get() && activeGuard.getAsBoolean()) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    List<byte[]> frames = framer.feed(buf, 0, n);
                    for (byte[] frame : frames) {
                        if (closed.get() || !activeGuard.getAsBoolean()) break;
                        onFrame.accept(this, frame);
                    }
                }
            } catch (FramingException malformed) {
                // Close illegal stream immediately; never pass malformed data upstream.
                close();
            } catch (IOException ignored) {
                // Socket closed or reset by peer.
            } finally {
                close();
                if (onClosed != null) {
                    try {
                        onClosed.accept(this);
                    } catch (RuntimeException ignored) {}
                }
                registry.onWorkerStopped();
            }
        }

        void send(byte[] wire) throws IOException {
            if (wire == null || wire.length == 0) return;
            if (closed.get() || socket.isClosed()) {
                throw new IOException("SIP TCP connection closed: " + connectionId);
            }
            synchronized (writeLock) {
                if (closed.get() || socket.isClosed()) {
                    throw new IOException("SIP TCP connection closed: " + connectionId);
                }
                try {
                    out.write(wire);
                    out.flush();
                } catch (IOException ex) {
                    close();
                    throw ex;
                }
            }
        }

        @Override
        public void close() {
            synchronized (closeLock) {
                if (!closed.compareAndSet(false, true)) return;
                try {
                    socket.close();
                } catch (IOException ignored) {}
                registry.onSocketClosed();
            }
        }
    }

    /** Multi-client SIP TCP listener bound to an approved bindIp:port with strict generation & same-connection routing. */
    static final class SipTcpServer implements AutoCloseable {
        private final String ownerId;
        private final String bindIp;
        private final int localPort;
        private final long generation;
        private final ServerSocket serverSocket;
        private final LoopbackProtocolRegistry registry;
        private final int maxFrameBytes;
        private final BiConsumer<TcpConnection, byte[]> onFrame;
        private final Consumer<TcpConnection> onDisconnect;
        private final Map<String, TcpConnection> connections = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean started = new AtomicBoolean();
        private final AtomicLong connSeq = new AtomicLong();

        SipTcpServer(String ownerId, String bindIp, int requestedPort, long generation,
                     LoopbackProtocolRegistry registry, int maxFrameBytes,
                     BiConsumer<TcpConnection, byte[]> onFrame,
                     Consumer<TcpConnection> onDisconnect) {
            this.ownerId = Objects.requireNonNull(ownerId);
            this.bindIp = (bindIp == null || bindIp.isBlank()) ? "127.0.0.1" : bindIp.strip();
            this.generation = generation;
            this.registry = Objects.requireNonNull(registry);
            this.maxFrameBytes = maxFrameBytes > 0 ? maxFrameBytes : DEFAULT_MAX_FRAME_BYTES;
            this.onFrame = Objects.requireNonNull(onFrame);
            this.onDisconnect = onDisconnect;
            registry.policy().validateBindAddress(this.bindIp, "/network/bindIp");

            ServerSocket candidate = null;
            try {
                candidate = new ServerSocket();
                candidate.setReuseAddress(true);
                candidate.bind(new InetSocketAddress(InetAddress.getByName(this.bindIp), requestedPort));
                this.serverSocket = candidate;
                this.localPort = serverSocket.getLocalPort();
                registry.onSocketOpened();
            } catch (IOException | RuntimeException ex) {
                if (candidate != null) {
                    try { candidate.close(); } catch (IOException ignored) {}
                }
                if (ex instanceof BindException busy && requestedPort > 0
                        && ("0.0.0.0".equals(this.bindIp) || registry.policy().isLocalInterfaceIp(this.bindIp))) {
                    throw new DeviceProtocolGateway.ListenerPortInUse("sipPort", requestedPort, busy);
                }
                throw new IllegalStateException("SIP TCP bind failed on " + this.bindIp + ":" + requestedPort, ex);
            }
        }

        int localPort() { return localPort; }
        long generation() { return generation; }
        boolean isClosed() { return closed.get(); }
        int activeConnectionCount() { return connections.size(); }
        Set<String> activeConnectionIds() { return Set.copyOf(connections.keySet()); }

        void start() {
            if (!started.compareAndSet(false, true)) return;
            Thread acceptor = new Thread(this::acceptLoop, "v2-sip-tcp-srv-" + ownerId + "-g" + generation);
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private void acceptLoop() {
            registry.onWorkerStarted();
            try {
                while (!closed.get() && !serverSocket.isClosed()) {
                    Socket sock = serverSocket.accept();
                    if (closed.get()) {
                        closeQuietly(sock);
                        break;
                    }
                    InetAddress remote = sock.getInetAddress();
                    if (remote == null || !registry.policy().isHostAllowed(remote.getHostAddress())) {
                        closeQuietly(sock);
                        continue;
                    }
                    try {
                        sock.setTcpNoDelay(true);
                        sock.setKeepAlive(true);
                        String cid = "tcp-srv-" + ownerId + "-g" + generation + "-" + connSeq.incrementAndGet();
                        TcpConnection conn = new TcpConnection(cid, generation, 1L, sock, registry);
                        connections.put(cid, conn);
                        if (closed.get()) {
                            connections.remove(cid, conn);
                            conn.close();
                            break;
                        }
                        conn.startReading(maxFrameBytes,
                                () -> !closed.get() && connections.get(cid) == conn,
                                (c, frame) -> {
                                    if (!closed.get() && c.generation() == generation && connections.get(cid) == c) {
                                        onFrame.accept(c, frame);
                                    }
                                },
                                this::handleConnectionClosed,
                                "v2-sip-tcp-rx-" + cid);
                    } catch (IOException ex) {
                        closeQuietly(sock);
                    }
                }
            } catch (IOException ignored) {
                // Server socket closed.
            } finally {
                registry.onWorkerStopped();
            }
        }

        private void handleConnectionClosed(TcpConnection conn) {
            boolean removed = connections.remove(conn.connectionId(), conn);
            if (removed && !closed.get() && conn.generation() == generation && onDisconnect != null) {
                onDisconnect.accept(conn);
            }
        }

        /** Replies strictly on the originating active TCP connection. */
        void sendOn(TcpConnection conn, byte[] wire) throws IOException {
            if (closed.get() || conn == null || conn.generation() != generation
                    || connections.get(conn.connectionId()) != conn || !conn.isOpen()) {
                throw new IOException("Originating SIP TCP connection is no longer active");
            }
            try {
                conn.send(wire);
            } catch (IOException ex) {
                handleConnectionClosed(conn);
                throw ex;
            }
        }

        /** Sends a server-initiated SIP request over a registered client's active TCP connection. */
        void sendTo(String connectionId, byte[] wire) throws IOException {
            TcpConnection conn = connectionId == null ? null : connections.get(connectionId);
            if (closed.get() || conn == null || conn.generation() != generation || !conn.isOpen()) {
                throw new IOException("Registered SIP TCP connection is unavailable: " + connectionId);
            }
            try {
                conn.send(wire);
            } catch (IOException ex) {
                handleConnectionClosed(conn);
                throw ex;
            }
        }

        boolean isConnectionOpen(String connectionId) {
            TcpConnection conn = connectionId == null ? null : connections.get(connectionId);
            return !closed.get() && conn != null && conn.generation() == generation && conn.isOpen();
        }

        void closeConnection(String connectionId) {
            TcpConnection conn = connectionId == null ? null : connections.remove(connectionId);
            if (conn != null) {
                conn.close();
                if (!closed.get() && conn.generation() == generation && onDisconnect != null) {
                    onDisconnect.accept(conn);
                }
            }
        }

        void closeAllConnections() {
            for (String cid : List.copyOf(connections.keySet())) {
                closeConnection(cid);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
            registry.onSocketClosed();
            for (TcpConnection conn : List.copyOf(connections.values())) {
                connections.remove(conn.connectionId(), conn);
                conn.close();
            }
            connections.clear();
        }
    }

    /**
     * Reconnect-capable SIP TCP client with DeploymentPolicy host enforcement and strict old-connection isolation:
     * a stale disconnect or late frame from an earlier connection can never disturb a newer connection or session.
     */
    static final class SipTcpClient implements AutoCloseable {
        private final String ownerId;
        private final String bindIp;
        private final int sourcePort;
        private final String remoteHost;
        private final int remotePort;
        private final long ownerGeneration;
        private final LoopbackProtocolRegistry registry;
        private final int maxFrameBytes;
        private final int connectTimeoutMs;
        private final BiConsumer<TcpConnection, byte[]> onFrame;
        private final Consumer<TcpConnection> onDisconnect;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicLong epochSeq = new AtomicLong();
        private final AtomicReference<TcpConnection> currentRef = new AtomicReference<>();
        private final Set<TcpConnection> tracked = ConcurrentHashMap.newKeySet();
        private final Object connectLock = new Object();

        SipTcpClient(String ownerId, String bindIp, String remoteHost, int remotePort, long ownerGeneration,
                     LoopbackProtocolRegistry registry, int maxFrameBytes, int connectTimeoutMs,
                     BiConsumer<TcpConnection, byte[]> onFrame,
                     Consumer<TcpConnection> onDisconnect) {
            this(ownerId, bindIp, 0, remoteHost, remotePort, ownerGeneration, registry, maxFrameBytes,
                    connectTimeoutMs, onFrame, onDisconnect);
        }

        SipTcpClient(String ownerId, String bindIp, int sourcePort, String remoteHost, int remotePort, long ownerGeneration,
                     LoopbackProtocolRegistry registry, int maxFrameBytes, int connectTimeoutMs,
                     BiConsumer<TcpConnection, byte[]> onFrame,
                     Consumer<TcpConnection> onDisconnect) {
            this.ownerId = Objects.requireNonNull(ownerId);
            this.sourcePort = sourcePort;
            this.bindIp = (bindIp == null || bindIp.isBlank()) ? "127.0.0.1" : bindIp.strip();
            this.remoteHost = Objects.requireNonNull(remoteHost).strip();
            this.remotePort = remotePort;
            this.ownerGeneration = ownerGeneration;
            this.registry = Objects.requireNonNull(registry);
            this.maxFrameBytes = maxFrameBytes > 0 ? maxFrameBytes : DEFAULT_MAX_FRAME_BYTES;
            this.connectTimeoutMs = Math.max(200, connectTimeoutMs);
            this.onFrame = Objects.requireNonNull(onFrame);
            this.onDisconnect = onDisconnect;
        }

        TcpConnection currentConnection() {
            TcpConnection conn = currentRef.get();
            return (!closed.get() && conn != null && conn.isOpen()) ? conn : null;
        }

        boolean isConnected() {
            return currentConnection() != null;
        }

        TcpConnection ensureConnected() throws IOException {
            TcpConnection existing = currentConnection();
            if (existing != null) return existing;

            synchronized (connectLock) {
                if (closed.get()) throw new IOException("SIP TCP client is closed");
                existing = currentConnection();
                if (existing != null) return existing;

                Socket sock = connectSocket(Socket::new);
                long epoch = epochSeq.incrementAndGet();
                String cid = "tcp-cli-" + ownerId + "-g" + ownerGeneration + "-e" + epoch;
                TcpConnection conn = new TcpConnection(cid, ownerGeneration, epoch, sock, registry);
                tracked.add(conn);
                TcpConnection previous = currentRef.getAndSet(conn);
                if (previous != null) {
                    previous.close();
                    tracked.remove(previous);
                }
                if (closed.get()) {
                    currentRef.compareAndSet(conn, null);
                    conn.close();
                    tracked.remove(conn);
                    throw new IOException("SIP TCP client is closed");
                }

                conn.startReading(maxFrameBytes,
                        () -> !closed.get() && currentRef.get() == conn,
                        (c, frame) -> {
                            if (!closed.get() && currentRef.get() == c && c.generation() == ownerGeneration) {
                                onFrame.accept(c, frame);
                            }
                        },
                        this::handleConnectionClosed,
                        "v2-sip-tcp-rx-" + cid);
                return conn;
            }
        }

        Socket connectSocket(Supplier<Socket> factory) throws IOException {
            if (!registry.policy().isHostAllowed(remoteHost) || remotePort < 1 || remotePort > 65535) {
                throw V2Exception.targetDenied("SIP TCP 目标地址未获部署授权");
            }

            boolean fixed = sourcePort > 0;
            boolean bindLocal = shouldBindLocal(bindIp, remoteHost);
            var local = new InetSocketAddress(bindLocal ? InetAddress.getByName(bindIp) : null, Math.max(0, sourcePort));
            var peer = new InetSocketAddress(InetAddress.getByName(remoteHost), remotePort);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs);
            for (int delayMs = 2; ; delayMs *= 2) {
                Socket sock = factory.get();
                boolean connected = false;
                try {
                    if (fixed) {
                        sock.setReuseAddress(true);
                        sock.setSoLinger(true, 0);
                    }
                    if (fixed || bindLocal) sock.bind(local);
                    sock.setTcpNoDelay(true);
                    sock.setKeepAlive(true);
                    try {
                        int remainingMs = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                        sock.connect(peer, Math.max(1, remainingMs));
                        connected = true;
                        return sock;
                    } catch (BindException retiring) {
                        // After a successful bind, Linux can still reject connect while the old
                        // reader releases the same four-tuple. Never retry a failed bind or change ports.
                        if (!fixed || delayMs > 32 || deadline - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(delayMs)) {
                            throw retiring;
                        }
                    }
                } catch (RuntimeException ex) {
                    throw new IOException("SIP TCP connect failed", ex);
                } finally {
                    if (!connected) closeQuietly(sock);
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("SIP TCP reconnect interrupted");
                }
            }
        }

        TcpConnection reconnect() throws IOException {
            synchronized (connectLock) {
                TcpConnection prev = currentRef.getAndSet(null);
                if (prev != null) {
                    prev.close();
                    tracked.remove(prev);
                }
                return ensureConnected();
            }
        }

        void disconnectCurrent() {
            TcpConnection prev = currentRef.getAndSet(null);
            if (prev != null) {
                prev.close();
                tracked.remove(prev);
            }
        }

        void sendOnCurrent(byte[] wire) throws IOException {
            TcpConnection conn = currentRef.get();
            if (closed.get() || conn == null || !conn.isOpen()) {
                throw new IOException("SIP TCP client is not connected");
            }
            try {
                conn.send(wire);
            } catch (IOException ex) {
                handleConnectionClosed(conn);
                throw ex;
            }
        }

        void sendOn(TcpConnection conn, byte[] wire) throws IOException {
            if (closed.get() || conn == null || currentRef.get() != conn || !conn.isOpen()) {
                throw new IOException("SIP TCP connection is no longer current");
            }
            try {
                conn.send(wire);
            } catch (IOException ex) {
                handleConnectionClosed(conn);
                throw ex;
            }
        }

        private void handleConnectionClosed(TcpConnection conn) {
            boolean wasCurrent = currentRef.compareAndSet(conn, null);
            conn.close();
            tracked.remove(conn);
            if (wasCurrent && !closed.get() && conn.generation() == ownerGeneration
                    && onDisconnect != null) {
                onDisconnect.accept(conn);
            }
        }

        @Override
        public void close() {
            synchronized (connectLock) {
                closed.set(true);
                TcpConnection prev = currentRef.getAndSet(null);
                if (prev != null) {
                    prev.close();
                    tracked.remove(prev);
                }
                for (TcpConnection c : List.copyOf(tracked)) {
                    c.close();
                    tracked.remove(c);
                }
            }
        }
    }

    private static boolean shouldBindLocal(String bindIp, String remoteHost) {
        if (bindIp == null || bindIp.isBlank() || "0.0.0.0".equals(bindIp)) return false;
        boolean bindLoopback = bindIp.startsWith("127.");
        boolean remoteLoopback = remoteHost.startsWith("127.");
        return bindLoopback == remoteLoopback;
    }

    private static void closeQuietly(Socket sock) {
        if (sock == null) return;
        try {
            sock.close();
        } catch (IOException ignored) {}
    }
}
