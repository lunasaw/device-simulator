package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static io.github.lunasaw.devicesimulator.media.DeviceMedia.Clip;

/** Loopback RTSP/1.0 publisher with a separate lease and transport per reader. */
final class RtspServer implements AutoCloseable {
    record Route(String channel,String role,List<Clip> clips,String track) {
        boolean replay() { return !clips.isEmpty(); }
    }
    private static final Pattern TCP=Pattern.compile("RTP/AVP/TCP;unicast;interleaved=(\\d+)-(\\d+)",Pattern.CASE_INSENSITIVE);
    private static final Pattern UDP=Pattern.compile("RTP/AVP(?:/UDP)?;unicast;client_port=(\\d+)-(\\d+)",Pattern.CASE_INSENSITIVE);
    private final Map<String,Route> routes=new ConcurrentHashMap<>();
    private final Set<Socket> clients=ConcurrentHashMap.newKeySet();
    private final ServerSocket listener;
    private final DeviceMedia owner;
    private final String base;
    private final int udpMin,udpMax;
    private final InetAddress local;

    static void validate(Properties config) {
        int udpMin=Integer.parseInt(config.getProperty("media.rtspUdpMin","0"));
        int udpMax=Integer.parseInt(config.getProperty("media.rtspUdpMax","0"));
        if((udpMin!=0 || udpMax!=0) && (udpMin<1024 || udpMax>65535 || udpMin>=udpMax || udpMax-udpMin>=64))
            throw new IllegalArgumentException("invalid RTSP client UDP range");
    }

    RtspServer(DeviceMedia owner,Properties config) {
        this.owner=owner;
        udpMin=Integer.parseInt(config.getProperty("media.rtspUdpMin","0"));
        udpMax=Integer.parseInt(config.getProperty("media.rtspUdpMax","0"));
        try {
            local=InetAddress.getByName("127.0.0.1");
            listener=new ServerSocket(0,8,local);
        } catch(IOException e) { throw new IllegalStateException("cannot bind RTSP"); }
        base="rtsp://127.0.0.1:"+listener.getLocalPort()+"/";
        Video.daemon("rtsp-listener",this::accept).start();
    }

    String publish(String channel,String role,List<Clip> clips) {
        return publish(channel,role,clips,"video");
    }

    String publish(String channel,String role,List<Clip> clips,String track) {
        Route route=new Route(channel,role,clips,track);
        for (var old:routes.entrySet()) if(old.getValue().equals(route)) return old.getKey();
        if(routes.size()>=512) throw new IllegalStateException("RTSP publication limit");
        String uri=base+UUID.randomUUID()+"/"+role;
        routes.put(uri,route);
        return uri;
    }

    private void accept() {
        while(!listener.isClosed()) {
            try {
                Socket client=listener.accept();
                if(clients.size()>=32) { client.close();continue; }
                clients.add(client);
                if(listener.isClosed()) { client.close();clients.remove(client);break; }
                Video.daemon("rtsp-client",()->{
                    try(client) {
                        client.setSoTimeout(30000);
                        client.setTcpNoDelay(true);
                        client.setSendBufferSize(65536);
                        var control=new Control(client.getInputStream(),client.getOutputStream(),client,client.getLocalPort());
                        new Client(owner,routes,local,udpMin,udpMax,control).run();
                    } catch(IOException | RuntimeException ignored) {
                        // Connection and leases close in Client.run.
                    } finally {
                        synchronized(clients) { clients.remove(client);clients.notifyAll(); }
                    }
                }).start();
            } catch(IOException error) { break; }
        }
    }

    int count() { return clients.size(); }
    @Override public void close() {
        try { listener.close(); } catch(IOException ignored) {}
        for(Socket client:clients) try { client.close(); } catch(IOException ignored) {}
        routes.clear();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        synchronized(clients) {
            while(!clients.isEmpty() && System.nanoTime()<deadline) {
                try { clients.wait(25); }
                catch(InterruptedException interrupted) { Thread.currentThread().interrupt();break; }
            }
        }
    }

    record Control(InputStream input,OutputStream output,Closeable connection,int port) {}

    static final class Client {
        private final DeviceMedia owner;
        private final Map<String,Route> routes;
        private final InetAddress local;
        private final int udpMin,udpMax;
        private final Control control;
        final DataInputStream input;
        final DataOutputStream output;
        final String token=UUID.randomUUID().toString().replace("-","");
        volatile Stream stream;
        Output destination;
        Route route;
        String url;
        int seq;
        boolean hevc;
        Client(DeviceMedia owner,Map<String,Route> routes,InetAddress local,int udpMin,int udpMax,Control control) {
            this.owner=owner;
            this.routes=routes;
            this.local=local;
            this.udpMin=udpMin;
            this.udpMax=udpMax;
            this.control=control;
            input=new DataInputStream(new BufferedInputStream(control.input));
            output=new DataOutputStream(control.output);
        }

        void run() throws IOException {
            try {
                while(true) {
                    int lead=input.read();
                    if(lead<0) return;
                    if(lead=='$') {
                        int channel=input.readUnsignedByte();
                        byte[] packet=new byte[input.readUnsignedShort()];
                        input.readFully(packet);
                        if(destination!=null && destination.channel+1==channel && stream!=null) stream.feedback(packet);
                        continue;
                    }
                    String header=RtspPull.header(input,lead);
                    String[] request=header.substring(0,header.indexOf("\r\n")).split(" ");
                    var args=RtspPull.headers(header);
                    int current=Integer.parseInt(args.getOrDefault("cseq","0"));
                    if(current<=seq || request.length!=3 || !request[2].equals("RTSP/1.0") ||
                            !args.getOrDefault("content-length","0").equals("0")) {
                        response(400,"","");
                        return;
                    }
                    seq=current;
                    try { if(!dispatch(request[0],request[1],args)) return; }
                    catch(IllegalArgumentException malformed) { response(400,"","");return; }
                    catch(IllegalStateException unavailable) { response(503,"","");return; }
                }
            } finally {
                if(stream!=null) stream.finish("rtsp-closed");
                if(destination!=null) destination.close();
            }
        }

        boolean dispatch(String method,String target,Map<String,String> headers) throws IOException {
            if(method.equals("OPTIONS")) return response(200,
                    "Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, GET_PARAMETER, TEARDOWN\r\n","");
            String key=target.replaceFirst("/trackID=0$","").replaceFirst("/$","");
            var item=routes.get(key);
            if(item==null || route!=null && !key.equals(url)) return response(404,"","");
            if(destination!=null && !headers.getOrDefault("session","").split(";")[0].equals(token))
                return response(454,"","");
            String require=headers.get("require");
            if(require!=null && (!item.replay() || !require.equalsIgnoreCase("onvif-replay")))
                return response(551,"","");
            if (!item.replay() && !owner.available(item.channel)) return response(454,"","");
            switch(method) {
                case "DESCRIBE" -> {
                    if(destination!=null) return response(455,"","");
                    route=item;
                    url=key;
                    hevc=codec();
                    String body="v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=Device Simulator\r\nt=0 0\r\n"+
                            "a=control:*\r\nm=video 0 RTP/AVP 96\r\nc=IN IP4 127.0.0.1\r\n"+
                            "a=rtpmap:96 "+(hevc?"H265":"H264")+"/90000\r\n"+
                            (hevc?"":"a=fmtp:96 packetization-mode=1\r\n")+
                            (route.replay()?"a=x-onvif-track:"+route.track+"\r\n":"")+
                            "a=control:trackID=0\r\na=sendonly\r\n";
                    return response(200,"Content-Type: application/sdp\r\nContent-Base: "+key+"/\r\n",body);
                }
                case "SETUP" -> {
                    if(destination!=null || route==null || !target.equals(url+"/trackID=0"))
                        return response(455,"","");
                    String offer=headers.getOrDefault("transport","").replace(" ","");
                    var tcp=TCP.matcher(offer);
                    var udp=UDP.matcher(offer);
                    if(tcp.matches()) {
                        int ch=Integer.parseInt(tcp.group(1));
                        if(ch>254 || ch+1!=Integer.parseInt(tcp.group(2))) return response(461,"","");
                        destination=new Output(ch,-1);
                    } else if(udp.matches()) {
                        int port=Integer.parseInt(udp.group(1));
                        if(udpMin==0 || port<udpMin || port>=udpMax || port+1!=Integer.parseInt(udp.group(2)))
                            return response(461,"","");
                        destination=new Output(-1,port);
                        offer+=";server_port="+destination.port()+"-"+(destination.port()+1);
                    } else return response(461,"","");
                    return response(200,"Transport: "+offer+"\r\n","");
                }
                case "PLAY" -> {
                    if(destination==null) return response(455,"","");
                    boolean existing=stream!=null;
                    try { synchronized(destination) { return play(headers); } }
                    catch(IllegalArgumentException badRange) { response(457,"","");return existing; }
                    catch(IllegalStateException unavailable) { response(503,"","");return false; }
                }
                case "PAUSE" -> {
                    if(stream==null || !route.replay()) return response(455,"","");
                    synchronized(destination) {
                        stream.control("pause",0);
                        return response(200,"","");
                    }
                }
                case "TEARDOWN" -> { response(200,"","");return false; }
                case "GET_PARAMETER" -> { return response(200,"",""); }
                default -> { return response(405,"",""); }
            }
        }

        boolean codec() {
            if(!route.replay()) return owner.source(route.channel,route.role).hevc();
            var clip=route.clips.get(0);
            var entries=owner.archive.retain(route.channel,clip.startMillis(),clip.endMillis());
            try { return entries.get(0).source.hevc(); }
            finally { owner.archive.release(entries); }
        }

        boolean play(Map<String,String> args) throws IOException {
            if(codec()!=hevc) throw new IllegalStateException("renegotiate format");
            var request=ReplayRequest.parse(route.clips,args,stream==null,destination.channel>=0);
            var selected=request.selected();
            boolean initial=stream==null;
            if(initial) {
                long first=selected.isEmpty()?0:selected.get(0).startMillis();
                long last=selected.isEmpty()?0:selected.get(selected.size()-1).endMillis();
                long ssrc=ThreadLocalRandom.current().nextLong(1,0x100000000L);
                stream=owner.open(route.channel,route.replay()?"main":route.role,route.replay()?"playback":"live",
                        ssrc,96,first,last,"sendonly",null,destination,true);
                if(route.replay() && (!selected.equals(stream.range.stream().map(row->row.clip).toList())
                        || stream.range.get(0).source.hevc()!=hevc))
                    throw new IllegalArgumentException("stale recording route");
            }
            if(route.replay()) stream.replayWindow(request,seq);
            if(initial) stream.prepare();
            response(200,request.reply(route.replay()),"");
            stream.start();
            return true;
        }

        boolean response(int code,String extra,String body) throws IOException {
            String status=switch(code) {
                case 200 -> "OK"; case 404 -> "Not Found"; case 405 -> "Method Not Allowed";
                case 454 -> "Session Not Found"; case 455 -> "Method Not Valid in This State";
                case 457 -> "Invalid Range"; case 461 -> "Unsupported Transport";
                case 503 -> "Service Unavailable"; case 551 -> "Option Not Supported"; default -> "Bad Request";
            };
            String head="RTSP/1.0 "+code+" "+status+"\r\nCSeq: "+seq+"\r\n"+extra+
                    (destination==null?"":"Session: "+token+";timeout=30\r\n")+
                    "Content-Length: "+body.length()+"\r\n\r\n";
            synchronized(output) { output.write((head+body).getBytes(StandardCharsets.US_ASCII)); }
            return true;
        }

        final class Output extends Transport {
            final int channel;
            DatagramSocket data,rtcp;
            Output(int channel,int port) throws IOException {
                super(channel<0?"rtsp-udp":"rtsp-tcp");
                this.channel=channel;
                if(channel>=0) return;
                for(int n=0;n<32;n++) {
                    data=new DatagramSocket(new InetSocketAddress(local,0));
                    if(data.getLocalPort()%2!=0) { data.close();continue; }
                    try {
                        rtcp=new DatagramSocket(new InetSocketAddress(local,data.getLocalPort()+1));
                        data.connect(local,port);
                        rtcp.connect(local,port+1);
                        return;
                    } catch(SocketException conflict) { data.close(); }
                }
                throw new IOException("RTSP UDP pair unavailable");
            }
            @Override int port() { return data==null?control.port:data.getLocalPort(); }
            @Override void start() {
                if(rtcp==null) return;
                Video.daemon("rtsp-rr",()->receiveReports(rtcp,stream)).start();
            }
            private void write(int ch,byte[] packet) throws IOException {
                synchronized(output) {
                    output.writeByte('$');
                    output.writeByte(ch);
                    output.writeShort(packet.length);
                    output.write(packet);
                }
            }
            @Override void send(byte[] packet) throws IOException {
                if(data==null) write(channel,packet);
                else data.send(new DatagramPacket(packet,packet.length));
            }
            @Override void report(byte[] packet) throws IOException {
                if(rtcp==null) write(channel+1,packet);
                else rtcp.send(new DatagramPacket(packet,packet.length));
            }
            @Override public void close() {
                if(data!=null) data.close();
                if(rtcp!=null) rtcp.close();
                try { control.connection.close(); } catch(IOException ignored) {}
            }
        }
    }
}
