package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static io.github.lunasaw.devicesimulator.media.MediaContracts.*;
import static io.github.lunasaw.devicesimulator.media.MediaFixture.*;

final class MediaRtspContracts {
    private static final String BASE="rtsp://127.0.0.1:25000/";
    private static final String TRANSPORT="RTP/AVP/TCP;unicast;interleaved=0-1";
    private static final class Reader {
        final ByteArrayOutputStream reply=new ByteArrayOutputStream();
        final RtspServer.Client client;
        final String address;
        boolean closed;
        Reader(DeviceMedia device,String role,List<DeviceMedia.Clip> clips) {
            address=BASE+role;
            var routes=Map.of(address,new RtspServer.Route("C1",role,clips,"video-7"));
            var link=new RtspServer.Control(InputStream.nullInputStream(),reply,()->closed=true,25000);
            client=new RtspServer.Client(device,routes,null,0,0,link);
        }
        String request(String name,int status,Map<String,String> args) throws IOException {
            var headers=new HashMap<>(args);
            if(client.destination!=null) headers.putIfAbsent("session",client.token);
            client.seq++;
            reply.reset();
            client.dispatch(name,address+(name.equals("SETUP")?"/trackID=0":""),headers);
            String result=reply.toString(StandardCharsets.US_ASCII);
            check(result.startsWith("RTSP/1.0 "+status+" ") && result.contains("CSeq: "+client.seq+"\r\n"),name+" receipt");
            return result;
        }
        void setup() throws IOException {
            String description=request("DESCRIBE",200,Map.of());
            check(description.contains("a=control:trackID=0") && description.contains("Content-Base: "+address+"/"),"SDP controls");
            if(address.endsWith("replay")) check(description.contains("a=x-onvif-track:video-7"),"track not bound");
            request("SETUP",461,Map.of("transport","RTP/AVP;unicast;client_port=3000-3001"));
            check(request("SETUP",200,Map.of("transport",TRANSPORT)).contains("Session: "+client.token),"SETUP token");
        }
        void teardown() throws IOException {
            request("TEARDOWN",200,Map.of());
            client.stream.finish("rtsp-closed");
            check(closed,"lease did not close reader");
        }
    }

    static void publish() throws Exception {
        try(var m=device()) {
            Reader main=new Reader(m,"main",List.of()),sub=new Reader(m,"sub",List.of());
            main.request("PLAY",455,Map.of());
            main.setup();sub.setup();
            main.request("PLAY",454,Map.of("session",sub.client.token));
            main.request("PLAY",200,Map.of());
            sub.request("PLAY",200,Map.of());
            var a=main.client.stream.frame(0).block();var b=sub.client.stream.frame(0).block();
            check(a.source().ref().equals("synthetic") && b.source().ref().equals("blue")
                    && a.width()==640 && b.width()==320 && a.fps()==15 && b.fps()==10,"RTSP source selection");
            check(main.client.stream.ssrc!=sub.client.stream.ssrc && m.snapshot().path("activeSessions").asInt()==2,
                    "shared output");
            main.teardown();
            check(!sub.closed && !sub.client.stream.closed,"main teardown affected sub");
            sub.teardown();
            check(m.snapshot().path("activeSessions").asInt()==0,"RTSP leases remain");
        }
    }

    static void replay() throws Exception {
        try(var m=device()) {
            var clips=m.continuous("C1").get(0).clips();
            var a=new Reader(m,"replay",clips);var b=new Reader(m,"replay",clips);
            a.setup();b.setup();
            String first="clock=20261201T235959Z-20261202T000000Z";
            String second="clock=20261202T000000Z-20261202T000000.5Z";
            var receipt=a.request("PLAY",200,Map.of("require","onvif-replay","range",first));
            b.request("PLAY",200,Map.of("require","onvif-replay","range",second));
            check(receipt.contains("Range: "+first+"\r\n") && a.client.stream.frame(0).contentMs()==ZERO
                    && b.client.stream.frame(0).contentMs()==ZERO+1000,"independent replay starts");
            a.request("PAUSE",200,Map.of());
            String range="clock=20261202T000000.1Z-20261202T000000.3Z";
            a.request("PLAY",200,Map.of("range",range,"immediate","yes","scale","2"));
            int cseq=a.client.seq;
            a.request("PLAY",457,Map.of("range","clock=20261202T000001Z-"));
            check(a.client.stream.frame(0).contentMs()==ZERO+1100 && a.client.stream.frame(2)==null
                    && b.client.stream.frame(0).contentMs()==ZERO+1000,"failed seek changed range");
            a.reply.reset();
            io(m).runNext();
            var packet=new DataInputStream(new ByteArrayInputStream(a.reply.toByteArray()));
            check(packet.readUnsignedByte()=='$' && packet.readUnsignedByte()==0,"interleaved transport");
            var buf=ByteBuffer.wrap(packet.readNBytes(packet.readUnsignedShort()));
            check((buf.get(0)&16)!=0 && buf.getInt(12)==0xabac0003 && buf.get(25)==(byte)cseq
                    && Integer.toUnsignedLong(buf.getInt(16))==(ZERO+1100)/1000+2208988800L
                    && Integer.toUnsignedLong(buf.getInt(20))==(1L<<32)/10,"replay extension");
            check(a.closed && !b.closed && a.client.stream.snapshot().path("contentMs").asLong()==ZERO+1200,"EOF isolation");
            b.teardown();
            check(m.snapshot().path("recordings").get(0).path("readers").asInt()==0,"replay references remain");
        }
    }

    private static byte[] responses(String track,boolean complete) throws IOException {
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);
        String sdp="m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:"+track+"\r\n";
        out.writeBytes("RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: "+sdp.length()+"\r\n\r\n"+sdp);
        for(int seq=2;seq<=3;seq++) out.writeBytes("RTSP/1.0 200 OK\r\nCSeq: "+seq+"\r\nSession: fixture\r\n\r\n");
        int seq=0;
        for(int stamp:complete?new int[]{0,207000}:new int[]{0}) {
            out.writeByte('$');out.writeByte(0);out.writeShort(15);out.writeShort(0x8060);
            out.writeShort(seq++);out.writeInt(stamp);out.writeInt(12);out.write(new byte[]{101,42,9});
        }
        return bytes.toByteArray();
    }
    static void pull() throws Exception {
        var config=new Properties();
        config.setProperty("source.camera",BASE+"fixture");
        URI source=Video.Source.resolve(config,"camera").remote();
        var requests=new ByteArrayOutputStream();
        var output=new ByteArrayOutputStream();
        var dropped=new RtspPull(new ByteArrayInputStream(responses("trackID=0",false)),requests);
        reject(EOFException.class,()->dropped.exchange(source,false,output,false));
        requests.reset();output.reset();
        new RtspPull(new ByteArrayInputStream(responses("trackID=0",true)),requests).exchange(source,false,output,false);
        String control=requests.toString(StandardCharsets.US_ASCII);
        check(control.contains("SETUP "+source+"/trackID=0 RTSP/1.0") && control.contains("PLAY "+source+" RTSP/1.0")
                && control.contains("Session: fixture") && Arrays.equals(output.toByteArray(),new byte[]{0,0,0,1,101,42,9}),
                "pinned track recovery");
        for(String bad:List.of("../other","rtsp://127.0.0.2:25000/fixture/trackID=0")) {
            requests.reset();
            reject(IOException.class,()->new RtspPull(new ByteArrayInputStream(responses(bad,true)),requests)
                    .exchange(source,false,output,false));
            check(!requests.toString(StandardCharsets.US_ASCII).contains("SETUP"),"off-source SETUP");
        }
        reject(IOException.class,()->new RtspPull(new ByteArrayInputStream(responses("trackID=0",true)),requests)
                .exchange(source,true,output,false));
        config.setProperty("source.camera","rtsp://192.168.12.1:554/other");
        reject(IllegalArgumentException.class,()->Video.Source.resolve(config,"camera"));
    }
}
