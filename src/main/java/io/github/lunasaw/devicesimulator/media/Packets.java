package io.github.lunasaw.devicesimulator.media;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Stateless payload builders. Clocks and transport counters belong to the caller. */
final class Packets {
    private static final int MAX_PAYLOAD=1200;
    @FunctionalInterface interface Sink { void send(byte[] payload,boolean marker) throws IOException; }

    static void video(byte[] frame, boolean hevc, Sink sink) throws IOException {
        var units=Video.units(frame);
        for (int i=0;i<units.size();i++) {
            byte[] unit=units.get(i);
            boolean last=i==units.size()-1;
            if (unit.length<=MAX_PAYLOAD) {
                sink.send(unit,last);
                continue;
            }
            int header=hevc?2:1;
            for(int offset=header;offset<unit.length;) {
                int n=Math.min(MAX_PAYLOAD-header-1,unit.length-offset);
                int flags=(offset==header ? 0x80:0)|(offset+n==unit.length ? 0x40:0);
                ByteBuffer fragment=ByteBuffer.allocate(n+header+1);
                if (hevc) {
                    fragment.put((byte)((unit[0]&0x81)|(49<<1))).put(unit[1])
                            .put((byte)(flags|((unit[0]>>1)&63)));
                } else {
                    fragment.put((byte)((unit[0]&0xe0)|28)).put((byte)(flags|(unit[0]&31)));
                }
                fragment.put(unit,offset,n);
                offset+=n;
                sink.send(fragment.array(), last && offset==unit.length);
            }
        }
    }

    /** MPEG-2 pack, bounded system header, program stream map and PES. PTS has 100 ms lead. */
    static void ps(byte[] frame,boolean hevc,long clock,boolean audio,int index,Sink sink) throws IOException {
        var result=new ByteArrayOutputStream();
        var out=new DataOutputStream(result);
        out.writeInt(0x000001ba);
        out.writeByte(0x44 | ((int)(clock>>>27)&0x38) | ((int)(clock>>>28)&3));
        out.writeByte((int)(clock>>>20));
        out.writeByte(4 | ((int)(clock>>>12)&0xf8) | ((int)(clock>>>13)&3));
        out.writeByte((int)(clock>>>5));
        out.writeByte((int)(clock<<3)|4);
        out.writeByte(1);
        out.write(new byte[]{1,(byte)0x89,(byte)0xc3,(byte)0xf8});
        out.writeInt(0x000001bb);
        out.writeShort(audio?12:9);
        out.write(new byte[]{(byte)0x80,(byte)0xc4,(byte)0xe1,(byte)(audio?4:0),(byte)0xe1,0x7f,
                (byte)0xe0,(byte)0xe2,0});
        if (audio) out.write(new byte[]{(byte)0xc0,(byte)0xc0,32});
        var map=ByteBuffer.allocate(audio?24:20);
        map.putInt(0x000001bc).putShort((short)(map.capacity()-6))
                .put((byte)0xe0).put((byte)0xff).putShort((short)0).putShort((short)(audio?8:4))
                .put((byte)(hevc?0x24:0x1b)).put((byte)0xe0).putShort((short)0);
        if (audio) map.put((byte)0x90).put((byte)0xc0).putShort((short)0);
        int crc=-1;
        for(int i=0;i<map.position();i++) {
            crc^=(map.get(i)&255)<<24;
            for(int bit=0;bit<8;bit++) crc=(crc<<1)^(crc<0?0x04c11db7:0);
        }
        out.write(map.putInt(crc).array());
        pes(out,0xe0,clock+9000,frame);
        if(audio) pes(out,0xc0,clock+9000,tone(index*800L,800));
        byte[] payload=result.toByteArray();
        for (int at=0;at<payload.length;at+=MAX_PAYLOAD) {
            sink.send(Arrays.copyOfRange(payload,at,Math.min(payload.length,at+MAX_PAYLOAD)),false);
        }
    }

    private static void pes(DataOutputStream out,int track,long pts,byte[] bytes) throws IOException {
        for (int offset=0;offset<bytes.length;) {
            int count=Math.min(60000,bytes.length-offset);
            out.writeInt(0x100|track);
            out.writeShort(count+8);
            out.writeByte(0x80);
            out.writeByte(0x80);
            out.writeByte(5);
            out.writeByte(0x21|((int)(pts>>>29)&14));
            out.writeByte((int)(pts>>>22));
            out.writeByte((int)(pts>>>14)|1);
            out.writeByte((int)(pts>>>7));
            out.writeByte((int)(pts<<1)|1);
            out.write(bytes,offset,count);
            offset+=count;
        }
    }

    /** G.711 A-law, 8 kHz. 880 Hz with a one-second amplitude marker. */
    static byte[] tone(long offset,int size) {
        byte[] result=new byte[size];
        for (int i=0;i<size;i++) {
            long sample=offset+i;
            int amplitude=sample%8000<800?18000:5000;
            int pcm=(int)(amplitude*Math.sin(2*Math.PI*880*(sample%8000)/8000));
            int value=pcm<0 ? -pcm-1 : pcm;
            int segment=Math.max(0,24-Integer.numberOfLeadingZeros(value));
            int quantized=(value>>>Math.max(4,segment+3))&15;
            result[i]=(byte)((pcm<0?0x55:0xd5)^(segment<<4)^quantized);
        }
        return result;
    }

    static int decode(byte code) {
        int a=(code&255)^0x55;
        int segment=(a>>>4)&7;
        int pcm=((a&15)<<4)+8;
        if(segment>0) pcm=(pcm+256)<<(segment-1);
        return (a&128)!=0 ? pcm : -pcm;
    }

    static int payloadOffset(byte[] packet,int n) {
        if(n<12 || (packet[0]&0xc0)!=0x80) return -1;
        int offset=12+4*(packet[0]&15);
        if((packet[0]&16)!=0) {
            if(offset+4>n) return -1;
            offset+=4+4*Short.toUnsignedInt(ByteBuffer.wrap(packet).getShort(offset+2));
        }
        return offset<n ? offset:-1;
    }

    static void replayExtension(ByteBuffer packet,long utc,int flags,int cseq) {
        packet.putInt(0xabac0003).putInt((int)(utc/1000+2208988800L))
                .putInt((int)(((utc%1000)<<32)/1000)).put((byte)flags).put((byte)cseq).putShort((short)0);
    }

    static byte[] senderReport(long ssrc,int timestamp,long packets,long bytes,long now,long cname) {
        var sr=ByteBuffer.allocate(56).putInt(0x80c80006).putInt((int)ssrc)
                .putInt((int)(now/1000+2208988800L)).putInt((int)((now%1000<<32)/1000))
                .putInt(timestamp).putInt((int)packets).putInt((int)bytes);
        return withCname(sr,ssrc,cname);
    }

    static byte[] withCname(ByteBuffer report,long ssrc,long cname) {
        String id=java.util.HexFormat.of().toHexDigits(cname);
        return report.putInt(0x81ca0006).putInt((int)ssrc).put((byte)1).put((byte)16)
                .put(id.getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putShort((short)0).array();
    }
}
