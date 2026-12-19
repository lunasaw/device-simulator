package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Pinned, credential-free configured source. Never hand a server URI or redirect to FFmpeg. */
final class RtspPull {
    private final DataInputStream input;
    private final OutputStream output;
    private int sequence;
    private String session;

    RtspPull(InputStream input,OutputStream output) {
        this.input=new DataInputStream(new BufferedInputStream(input));
        this.output=output;
    }

    private String request(String method, URI uri,String extra) throws IOException {
        output.write((method+" "+uri+" RTSP/1.0\r\nCSeq: "+(++sequence)+"\r\n"+extra+
                (session!=null?"Session: "+session+"\r\n":"")+"\r\n").getBytes(StandardCharsets.US_ASCII));
        String head=header(input,input.readUnsignedByte());
        if (!head.startsWith("RTSP/1.0 200 ")) throw new IOException("RTSP source rejected");
        Map<String,String> headers=headers(head);
        if (!Integer.toString(sequence).equals(headers.get("cseq"))) throw new IOException("RTSP CSeq");
        if(headers.containsKey("session")) {
            String id=headers.get("session").split(";",-1)[0];
            if(!id.matches("[A-Za-z0-9_.+-]{1,128}") || session!=null && !session.equals(id))
                throw new IOException("invalid RTSP session");
            session=id;
        }
        int n=Integer.parseInt(headers.getOrDefault("content-length","0"));
        if(n<0 || n>32768) throw new IOException("RTSP body limit");
        byte[] body=new byte[n];
        input.readFully(body);
        return new String(body,StandardCharsets.US_ASCII);
    }

    static String header(InputStream input,int first) throws IOException {
        var bytes=new ByteArrayOutputStream();
        int state=0;
        for(int next=first;next>=0 && bytes.size()<8192;next=input.read()) {
            bytes.write(next);
            state=(state<<8)|next;
            if(state==0x0d0a0d0a) return bytes.toString(StandardCharsets.US_ASCII);
        }
        throw new IOException("invalid RTSP header");
    }

    static Map<String,String> headers(String head) throws IOException {
        String[] lines=head.split("\r\n");
        Map<String,String> headers=new HashMap<>();
        for (int i=1;i<lines.length;i++) {
            int sep=lines[i].indexOf(':');
            if(sep<1 || headers.put(lines[i].substring(0,sep).toLowerCase(Locale.ROOT),
                    lines[i].substring(sep+1).trim())!=null) throw new IOException("invalid header");
        }
        return headers;
    }

    static void read(URI uri,boolean hevc,OutputStream out,boolean continuous) throws IOException {
        try(Socket socket=java.nio.channels.SocketChannel.open().socket()) {
            socket.connect(new InetSocketAddress(uri.getHost(),uri.getPort()),1500);
            socket.setSoTimeout(2500);
            new RtspPull(socket.getInputStream(),socket.getOutputStream()).exchange(uri,hevc,out,continuous);
        }
    }

    void exchange(URI uri,boolean hevc,OutputStream out,boolean continuous) throws IOException {
        String sdp=request("DESCRIBE",uri,"Accept: application/sdp\r\n");
        String track=null;
        boolean video=false, matched=false;
        for(String line:sdp.split("\\r?\\n")) {
            if(line.startsWith("m=")) {
                if (video) break;
                video=line.startsWith("m=video ");
            } else if(video && line.startsWith("a=control:")) track=line.substring(10);
            else if(video && line.startsWith("a=rtpmap:") && line.toUpperCase(Locale.ROOT)
                    .contains(hevc?" H265/90000":" H264/90000")) matched=true;
        }
        if(!matched || track==null) throw new IOException("RTSP codec or track mismatch");
        URI target=URI.create(uri+"/").resolve(track);
        String prefix=uri.getRawPath().replaceFirst("/$","")+"/";
        if(!Objects.equals(uri.getAuthority(),target.getAuthority()) ||
                !uri.getScheme().equals(target.getScheme()) || !target.equals(target.normalize()) ||
                target.getQuery()!=null || target.getFragment()!=null ||
                !target.getRawPath().startsWith(prefix) ||
                !target.getRawPath().matches("/[a-zA-Z0-9._=/+-]{1,384}"))
            throw new IOException("RTSP track outside the configured source");
        request("SETUP",target,"Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
        if(session==null) throw new IOException("missing RTSP session");
        request("PLAY",uri,"");
        capture(hevc,out,continuous);
    }

    private void capture(boolean hevc,OutputStream out,boolean continuous) throws IOException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(7);
        int total=0;
        long base=-1;
        boolean packetWritten=false;
        while(!Thread.currentThread().isInterrupted()) {
            if(System.nanoTime()>=deadline) {
                if(!continuous) break;
                deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(7);
                total=0;
            }
            if(total>=16*1024*1024) break;
            if(input.readUnsignedByte()!='$') throw new IOException("expected interleaved RTP");
            int channel=input.readUnsignedByte();
            byte[] packet=new byte[input.readUnsignedShort()];
            input.readFully(packet);
            total+=packet.length;
            if(channel!=0) continue;
            int p=Packets.payloadOffset(packet,packet.length);
            if(p<0 || p+2>=packet.length) throw new IOException("malformed RTP");
            long stamp=Integer.toUnsignedLong(ByteBuffer.wrap(packet).getInt(4));
            if(base<0) base=stamp;
            if (!continuous && ((stamp-base)&0xffffffffL)>=207000) return;
            int kind=hevc?(packet[p]>>1)&63:packet[p]&31;
            int header=hevc?2:1;
            try {
                if (hevc?kind==49:kind==28) {
                    int fu=packet[p+header]&255;
                    if ((fu&128)!=0) {
                        out.write(new byte[]{0,0,0,1});
                        out.write(hevc?(packet[p]&0x81)|((fu&63)<<1):(packet[p]&0xe0)|(fu&31));
                        if(hevc) out.write(packet[p+1]);
                    }
                    p+=header+1;
                } else if(hevc?kind==48:kind==24) {
                    p+=header;
                    while(p+2<=packet.length) {
                        int size=Short.toUnsignedInt(ByteBuffer.wrap(packet).getShort(p));
                        p+=2;
                        if(p+size>packet.length) throw new IOException("bad aggregate length");
                        out.write(new byte[]{0,0,0,1});
                        out.write(packet,p,size);
                        p+=size;
                    }
                    continue;
                } else out.write(new byte[]{0,0,0,1});
                out.write(packet,p,packet.length-p);
                packetWritten=true;
            } catch (IOException stopped) {
                if (!continuous && packetWritten) return; // Encoder closed its pipe after the requested block.
                throw stopped;
            }
        }
        throw new IOException("RTSP capture limit");
    }
}
