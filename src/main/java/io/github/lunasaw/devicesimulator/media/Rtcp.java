package io.github.lunasaw.devicesimulator.media;

import java.nio.ByteBuffer;

/** Only the peer and transport authorized for this lease can submit feedback. */
final class Rtcp {
    private Rtcp() {}
    record Feedback(int lost,int jitter,int count) {}

    static Feedback parse(byte[] data,long ssrc,Reception rx) {
        ByteBuffer b=ByteBuffer.wrap(data);
        int lost=0,jitter=0,matches=0,lsr=0;
        long remote=-1;
        for(int p=0;p<data.length;) {
            if(data.length-p<4 || (data[p]&0xc0)!=0x80) return null;
            int len=(Short.toUnsignedInt(b.getShort(p+2))+1)*4;
            if(len>data.length-p) return null;
            int padding=(data[p]&32)==0?0:Byte.toUnsignedInt(data[p+len-1]);
            if((data[p]&32)!=0 && (p+len!=data.length || padding==0 || padding>len-4)) return null;
            int type=Byte.toUnsignedInt(data[p+1]), count=data[p]&31;
            if(type==200 || type==201) {
                int header=type==200?28:8;
                if(len-padding<header+count*24) return null;
                if(type==200) {
                    remote=Integer.toUnsignedLong(b.getInt(p+4));
                    lsr=b.getInt(p+10);
                }
                for(int i=0;i<count;i++) {
                    int start=p+header+i*24;
                    if(Integer.toUnsignedLong(b.getInt(start))==ssrc) {
                        lost=(b.getInt(start+4)<<8)>>8;
                        jitter=b.getInt(start+12);
                        matches++;
                    }
                }
            }
            p+=len;
        }
        if(remote!=-1) rx.sender(remote,lsr);
        return matches==0?null:new Feedback(lost,jitter,matches);
    }

    /** RFC 3550 receipt statistics for one PCMA peer. Preserve wrap and reordering. */
    static final class Reception {
        private long source=-1,first,highest,seen,previousExpected,previousSeen,window;
        private int priorTransit,lsr;
        private long at;
        private double jitter;
        synchronized void sender(long id,int stamp) {
            if(id==source) { lsr=stamp; at=System.nanoTime(); }
        }
        synchronized void observe(int seq,int stamp,long sender,long now) {
            int transit=(int)(now/125000)-stamp;
            if(source<0) {
                source=sender;
                first=highest=seq;
                window=1;
            } else {
                int diff=(short)(seq-(int)highest);
                if(diff>0) {
                    highest+=diff;
                    window=diff>=64?1:(window<<diff)|1;
                } else {
                    if(diff<=-64 || highest+diff<first || (window & (1L<<-diff))!=0) return;
                    window|=1L<<-diff;
                }
                jitter+=(Math.abs((long)(transit-priorTransit))-jitter)/16;
            }
            seen++;
            priorTransit=transit;
        }
        synchronized byte[] report(long ssrc,byte[] sr,long cname) {
            if(source<0) return sr;
            long expected=highest-first+1,interval=expected-previousExpected;
            long missed=interval-(seen-previousSeen);
            int fraction=interval<=0 || missed<=0?0:(int)Math.min(255,missed*256/interval);
            previousExpected=expected;
            previousSeen=seen;
            int delay=at==0?0:(int)((System.nanoTime()-at)/1_000_000.0*65.536);
            ByteBuffer b=ByteBuffer.allocate(sr==null?60:80);
            if(sr==null) b.putInt(0x81c90007).putInt((int)ssrc);
            else b.putInt(0x81c8000c).put(sr,4,24);
            b.putInt((int)source).putInt((fraction<<24)|(int)Math.min(0x7fffff,expected-seen))
                    .putInt((int)highest).putInt((int)jitter).putInt(lsr).putInt(delay);
            return Packets.withCname(b,ssrc,cname);
        }
    }
}
