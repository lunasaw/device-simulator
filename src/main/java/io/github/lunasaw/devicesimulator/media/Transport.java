package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.*;
import java.util.Arrays;

/** One socket reservation per lease. The SDP adapter authorizes the IPv4 tuple before gb(). */
abstract class Transport implements AutoCloseable {
    final String kind;
    Transport(String kind) { this.kind=kind; }
    abstract int port();
    abstract void send(byte[] packet) throws IOException;
    int rtcp(int remotePort,Stream stream) { throw new IllegalStateException("unavailable RTCP transport"); }
    void report(byte[] packet) throws IOException {}
    void peer(int port) { throw new IllegalStateException("media peer already pinned"); }
    void start() throws IOException {}
    int receive(byte[] packet) throws IOException { throw new IOException("no audio input"); }
    @Override public abstract void close();

    static Transport gb(String host,int port,String kind) {
        try {
            if(host==null || !host.matches("[0-9]+(\\.[0-9]+){3}") || port<0 || port>65535 ||
                    port!=0 && port<1024) throw new IllegalArgumentException("invalid RTP destination");
            InetAddress remote=InetAddress.getByName(host);
            if(!(remote.isLoopbackAddress() || remote.isSiteLocalAddress()))
                throw new IllegalArgumentException("unapproved RTP network");
            InetAddress local;
            try(DatagramSocket route=new DatagramSocket()) {
                route.connect(remote,port==0?1024:port);
                local=route.getLocalAddress();
            }
            return switch(kind) {
                case "udp" -> new Udp(local,remote,port);
                case "active","passive" -> new Tcp(local,remote,port,kind);
                default -> throw new IllegalArgumentException("unsupported media transport");
            };
        } catch(IOException failure) { throw new IllegalStateException("cannot reserve RTP endpoint"); }
    }

    static final class Udp extends Transport {
        private final DatagramSocket socket;
        private final InetAddress remote;
        private volatile DatagramSocket control;
        Udp(InetAddress local,InetAddress remote,int port) throws IOException {
            super("udp");
            this.remote=remote;
            socket=new DatagramSocket(new InetSocketAddress(local,0));
            try {
                socket.setSoTimeout(20);
                if(port!=0) peer(port);
            } catch(IOException|RuntimeException e) { socket.close(); throw e; }
        }
        @Override void peer(int port) {
            if(socket.isConnected() || port<1024 || port>65535)
                throw new IllegalArgumentException("invalid audio peer");
            socket.connect(remote,port);
        }
        @Override int port() { return socket.getLocalPort(); }
        @Override void start() throws IOException {
            if(!socket.isConnected()) throw new IOException("unbound audio peer");
        }
        @Override void send(byte[] data) throws IOException { socket.send(new DatagramPacket(data,data.length)); }
        @Override int receive(byte[] data) throws IOException {
            var packet=new DatagramPacket(data,data.length);
            try { socket.receive(packet); return packet.getLength(); }
            catch(SocketTimeoutException noData) { return 0; }
        }
        @Override synchronized int rtcp(int remotePort,Stream stream) {
            if(socket.isClosed() || control!=null || remotePort==socket.getPort() || remotePort<1024 || remotePort>65535)
                throw new IllegalArgumentException("invalid RTCP request");
            try {
                control=new DatagramSocket(new InetSocketAddress(socket.getLocalAddress(),0));
                control.connect(remote,remotePort);
            } catch(IOException failure) { throw new IllegalStateException("cannot bind RTCP"); }
            Video.daemon("gb-rtcp",()->receiveReports(control,stream)).start();
            return control.getLocalPort();
        }
        @Override void report(byte[] data) throws IOException {
            if(control!=null) control.send(new DatagramPacket(data,data.length));
        }
        @Override public synchronized void close() {
            socket.close();
            if(control!=null) control.close();
        }
    }

    static void receiveReports(DatagramSocket socket,Stream stream) {
        byte[] buf=new byte[4096];
        while(!socket.isClosed()) {
            try {
                var packet=new DatagramPacket(buf,buf.length);
                socket.receive(packet);
                stream.feedback(Arrays.copyOf(buf,packet.getLength()));
            } catch(IOException ignored) { break; }
        }
    }

    @FunctionalInterface
    interface Dial { InetAddress open(int timeoutMillis) throws IOException; }
    static void establish(String mode, InetAddress approved, Dial connect, Dial accept) throws IOException {
        InetAddress actual=switch(mode) {
            case "active" -> connect.open(3000);
            case "passive" -> accept.open(3000);
            default -> throw new IOException("unsupported TCP mode");
        };
        if(!approved.equals(actual)) throw new IOException("unknown TCP peer");
    }
    static void framed(DataOutputStream writer,byte[] packet) throws IOException {
        if(packet.length>65535) throw new IOException("RFC4571 frame too large");
        writer.writeShort(packet.length);
        writer.write(packet);
    }

    private static final class Tcp extends Transport {
        private final InetSocketAddress remote;
        private final ServerSocket server;
        private volatile Socket socket;
        private volatile boolean closed;
        private DataOutputStream writer;
        private volatile Tcp feedback;
        private Stream stream;
        @Override synchronized int rtcp(int remotePort,Stream owner) {
            if(closed || feedback!=null || remotePort==remote.getPort() || remotePort<1024 || remotePort>65535)
                throw new IllegalArgumentException("invalid RTCP endpoint");
            try {
                var local=server==null?socket.getLocalAddress():server.getInetAddress();
                feedback=new Tcp(local,remote.getAddress(),remotePort,kind);
                stream=owner;
                return feedback.port();
            } catch(IOException e) { throw new IllegalStateException("cannot bind RTCP"); }
        }
        @Override void report(byte[] data) throws IOException {
            if(feedback!=null) feedback.send(data);
        }
        private void readReports() {
            try {
                DataInputStream input=new DataInputStream(feedback.socket.getInputStream());
                while(!closed) {
                    int length=input.readUnsignedShort();
                    if(length==0) continue;
                    if(length>4096) return;
                    byte[] message=new byte[length];
                    input.readFully(message);
                    stream.feedback(message);
                }
            } catch(IOException end) { /* The stream also closes its feedback socket. */ }
        }
        Tcp(InetAddress local,InetAddress target,int port,String kind) throws IOException {
            super(kind);
            remote=new InetSocketAddress(target,port);
            if (kind.equals("active")) {
                server=null;
                socket=new Socket();
                try { socket.bind(new InetSocketAddress(local,0)); }
                catch(IOException e) { socket.close(); throw e; }
            } else server=new ServerSocket(0,1,local);
        }
        @Override int port() { return server==null?socket.getLocalPort():server.getLocalPort(); }
        @Override void start() throws IOException {
            try {
                establish(kind,remote.getAddress(),timeout->{
                    socket.connect(remote,timeout);
                    return socket.getInetAddress();
                },timeout->{
                    server.setSoTimeout(timeout);
                    socket=server.accept();
                    server.close();
                    return socket.getInetAddress();
                });
                if(closed) throw new IOException("closed TCP lease");
            } catch(IOException failure) {
                close();
                throw failure;
            }
            socket.setSendBufferSize(65536);
            socket.setTcpNoDelay(true);
            writer=new DataOutputStream(socket.getOutputStream());
            if(feedback!=null) {
                feedback.start();
                Video.daemon("gb-tcp-rtcp",this::readReports).start();
            }
        }
        @Override void send(byte[] data) throws IOException {
            framed(writer,data);
        }
        @Override public synchronized void close() {
            closed=true;
            if(feedback!=null) feedback.close();
            try { if(server!=null) server.close(); } catch(IOException ignored) {}
            try { if(socket!=null) socket.close(); } catch(IOException ignored) {}
        }
    }
}
