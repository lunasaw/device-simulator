package io.github.lunasaw.devicesimulator.gb;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;

/** One pinned TCP connection per binding. Discard partial frames and old queued writes on disconnect. */
final class GbTcp implements AutoCloseable {
    final Socket socket = new Socket();
    private final BufferedInputStream in;
    private final ArrayBlockingQueue<byte[]> writes = new ArrayBlockingQueue<>(128);
    private final Thread sender;

    GbTcp(InetSocketAddress remote) throws IOException {
        try {
            socket.connect(remote,1500);
            socket.setKeepAlive(true);
            socket.setTcpNoDelay(true);
            in = new BufferedInputStream(socket.getInputStream());
            sender = new Thread(this::sendLoop,"gb-tcp-sender");
            sender.setDaemon(true);
            sender.start();
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private void sendLoop() {
        try {
            while (!socket.isClosed()) socket.getOutputStream().write(writes.take());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // Closing the socket also wakes the receiver, which fails pending transactions.
        } finally {
            close();
        }
    }

    void send(byte[] wire) throws IOException {
        if (socket.isClosed() || !writes.offer(wire)) throw new IOException("GB TCP unavailable");
    }

    byte[] read() throws IOException { return readFrame(in); }

    static byte[] readFrame(java.io.InputStream in) throws IOException {
        byte[] header = new byte[8192];
        int length = 0;
        while (true) {
            int b = in.read();
            if (b < 0 || length == header.length) throw new EOFException();
            header[length++] = (byte)b;
            if (length == 2 && header[0] == 13 && header[1] == 10) length = 0;
            if (length >= 4 && header[length-4]==13 && header[length-3]==10 && header[length-2]==13 && b==10) break;
        }
        int content = -1;
        for (String line : new String(header,0,length,StandardCharsets.US_ASCII).split("\\r\\n")) {
            int i = line.indexOf(':');
            if (i <= 0) continue;
            String key = line.substring(0,i).strip();
            if (!"Content-Length".equalsIgnoreCase(key) && !"l".equalsIgnoreCase(key)) continue;
            String value = line.substring(i+1).strip();
            if (content>=0 || !value.matches("[0-9]{1,5}")) throw new IOException("Bad frame");
            content = Integer.parseInt(value);
        }
        if (content<0 || content>16384) throw new IOException("Bad frame size");
        byte[] result = Arrays.copyOf(header,length+content);
        if (in.readNBytes(result,length,content)!=content) throw new EOFException();
        return result;
    }

    @Override public void close() {
        try { socket.close(); } catch (IOException ignored) {}
        writes.clear();
        sender.interrupt();
    }
}
