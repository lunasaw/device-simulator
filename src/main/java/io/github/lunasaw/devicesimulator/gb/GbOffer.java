package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.gb28181.common.sdp.*;
import io.github.lunasaw.sip.common.sdp.Rfc4566SdpParser;
import javax.sip.header.ContentTypeHeader;
import javax.sip.message.Message;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import static io.github.lunasaw.devicesimulator.gb.GbXml.invalid;

/** Single media section. Select only a PS or PCMA payload and reconstruct all destinations from policy. */
record GbOffer(String name,String purpose,String role,String direction,String transport,int pt,int port,
               String wireSsrc,long start,long stop,long from,long to,int speed,int filter,int rtcp) {
    private static final Gb28181SdpParser PARSER=new Gb28181SdpParser(new Rfc4566SdpParser(),
            List.of(new YFieldParser(),new FFieldParser()),new Gb28181SemanticInterpreter());

    boolean historical() { return "playback".equals(purpose) || "download".equals(purpose); }

    private static String one(List<String> lines,String prefix,boolean required) {
        String value=null;
        for (String line : lines) if (line.startsWith(prefix)) {
            if (value!=null) throw invalid();
            value=line.substring(prefix.length());
        }
        if (required && value==null) throw invalid();
        return value;
    }

    private static long epoch(long seconds,GbSettings config) {
        if (!config.sdk()) return Math.multiplyExact(seconds,1000);
        LocalDateTime wall=LocalDateTime.ofEpochSecond(seconds-2208988800L,0,ZoneOffset.UTC);
        var offsets=config.zone.getRules().getValidOffsets(wall);
        if (offsets.size()!=1) throw invalid();
        return wall.toInstant(offsets.get(0)).toEpochMilli();
    }

    static GbOffer parse(Message message,String channel,GbSettings config,boolean reverse) throws Exception {
        byte[] body=message.getRawContent();
        if (!(message.getHeader(ContentTypeHeader.NAME) instanceof ContentTypeHeader type)
                || !"application".equalsIgnoreCase(type.getContentType()) || !"sdp".equalsIgnoreCase(type.getContentSubType())
                || body==null || body.length==0 || body.length>4096) throw invalid();
        for (byte b : body) if (b!=10 && b!=13 && (b<32 || b>126)) throw invalid();
        String raw=new String(body,StandardCharsets.US_ASCII);
        var lines=raw.lines().map(String::strip).toList();
        var offer=PARSER.parse(raw,StandardCharsets.US_ASCII);
        if (!"0".equals(one(lines,"v=",true)) || !config.mediaHost.equals(offer.getAddress())
                || offer.getPort()==null || !config.inRange(offer.getPort())) throw invalid();
        one(lines,"o=",true);
        for (var line:lines) if ((line.startsWith("c=")&&!line.equals("c=IN IP4 "+config.mediaHost))
                || line.startsWith("k=") || line.startsWith("a=crypto") || (line.startsWith("a=rtcp") && !line.startsWith("a=rtcp:"))) throw invalid();
        String name=one(lines,"s=",true);
        String m=one(lines,"m=",true);
        String purpose=switch (name) {
            case "Play" -> m.startsWith("audio ")?"talk":"live";
            case "Playback" -> "playback";
            case "PlayBack" -> { if (!config.sdk()) throw invalid(); yield "playback"; }
            case "Download" -> "download";
            case "Talk" -> "talk";
            default -> throw invalid();
        };
        boolean audio="talk".equals(purpose), history="playback".equals(purpose)||"download".equals(purpose);
        String uri=one(lines,"u=",history);
        int filter=0;
        if (uri!=null) {
            if (!uri.matches(channel+":[0-3]")) throw invalid();
            filter=Integer.parseInt(uri.substring(21));
        }
        String ssrc=one(lines,"y=",!reverse);
        if (ssrc!=null && (!(ssrc.matches((history?"1":"0")+"[0-9]{9}") || config.sdk() && ssrc.matches(audio?"[0-9]{1,10}":"[0-9]{9}"))
                || Long.parseLong(ssrc)==0 || Long.parseLong(ssrc)>0xffffffffL || !ssrc.equals(offer.getSsrc()))) throw invalid();
        String[] t=one(lines,"t=",true).split(" ");
        if (t.length!=2 || !t[0].matches("[0-9]{1,10}") || !t[1].matches("[0-9]{1,10}")) throw invalid();
        long a=Long.parseLong(t[0]),b=Long.parseLong(t[1]);
        if (history ? (a==0 || b<=a || b-a>86400) : (a!=0 || b!=0)) throw invalid();
        String[] media=m.split(" ");
        if (media.length<4 || media.length>35 || !(audio?"audio":"video").equals(media[0])
                || !media[1].equals(String.valueOf(offer.getPort()))) throw invalid();
        String setup=one(lines,"a=setup:",false), connection=one(lines,"a=connection:",false);
        String transport;
        if ("RTP/AVP".equals(media[2]) && setup==null && connection==null) transport="udp";
        else if (!audio && "TCP/RTP/AVP".equals(media[2]) && "new".equals(connection) && setup!=null)
            transport=switch(setup) { case "active" -> "passive"; case "passive" -> "active"; default -> throw invalid(); };
        else throw invalid();
        var directions=lines.stream().filter(x->Set.of("a=recvonly","a=sendonly","a=sendrecv","a=inactive").contains(x)).toList();
        if (directions.size()!=1) throw invalid();
        String direction=switch(directions.get(0)) {
            case "a=recvonly" -> "sendonly";
            case "a=sendonly" -> "recvonly";
            case "a=sendrecv" -> "sendrecv";
            default -> throw invalid();
        };
        if (reverse && (!audio || !"recvonly".equals(direction))) throw invalid();
        if (!reverse) {
            if ("Talk".equals(name)) {
                if ("sendonly".equals(direction)) throw invalid();
            } else if (!"sendonly".equals(direction)) throw invalid();
        }
        var formats=new HashSet<Integer>();
        for (int index=3;index<media.length;index++) {
            int code=Integer.parseInt(media[index]);
            if (code<0 || code>127 || !formats.add(code)) throw invalid();
        }
        int pt=-1;
        var mapped=new HashSet<Integer>();
        for (String line : lines) if (line.startsWith("a=rtpmap:")) {
            String[] pair=line.substring(9).split(" ");
            if (pair.length!=2) throw invalid();
            int code=Integer.parseInt(pair[0]);
            if (!formats.contains(code) || !mapped.add(code)) throw invalid();
            if (audio ? code==8 && "PCMA/8000".equalsIgnoreCase(pair[1]) : code>=96 && "PS/90000".equalsIgnoreCase(pair[1])) {
                if (pt!=-1) throw invalid();
                pt=code;
            }
        }
        if (pt==-1) throw invalid();
        String role="main";
        boolean selected=false;
        for (String line:lines) if (line.startsWith("a=stream")) {
            if (selected || history || audio) throw invalid();
            selected=true;
            if (line.equals("a=streamnumber:1") || config.sdk() && Set.of("a=streamMode:sub","a=streamprofile:1").contains(line)) role="sub";
            else if (!line.equals("a=streamnumber:0") && !(config.sdk() && Set.of("a=streamMode:main","a=streamprofile:0").contains(line)))
                throw invalid();
        }
        String feedback=one(lines,"a=rtcp:",false);
        int rtcp=0;
        if (feedback!=null) {
            if (reverse || !feedback.matches("[0-9]{1,5}")) throw invalid();
            rtcp=Integer.parseInt(feedback);
            if (!config.inRange(rtcp) || rtcp==offer.getPort()) throw invalid();
        }
        String speed=one(lines,"a=downloadspeed:",false);
        if (speed!=null && (!"download".equals(purpose) || !Set.of("1","2","4","8").contains(speed))) throw invalid();
        return new GbOffer(name,purpose,role,direction,transport,pt,offer.getPort(),ssrc,a,b,history?epoch(a,config):0,
                history?epoch(b,config):0,speed==null?1:Integer.parseInt(speed),filter,rtcp);
    }

    static String address(GbSettings policy) throws Exception {
        if ("127.0.0.1".equals(policy.mediaHost)) return policy.mediaHost;
        try (var route=new DatagramSocket()) {
            route.connect(InetAddress.getByName(policy.mediaHost),policy.minPort);
            return route.getLocalAddress().getHostAddress();
        }
    }

    String sdp(String channel,String localIp,int localPort,int feedback) {
        String host="IN IP4 "+localIp;
        boolean audio="talk".equals(purpose),tcp=!"udp".equals(transport);
        return "v=0\r\no="+channel+" 0 0 "+host+"\r\ns="+name+"\r\n"
                +(historical()?"u="+channel+":"+filter+"\r\n":"")+"c="+host+"\r\nt="+start+" "+stop+"\r\n"
                +"m="+(audio?"audio":"video")+" "+localPort+(tcp?" TCP/RTP/AVP ":" RTP/AVP ")+pt+"\r\n"
                +"a="+direction+"\r\na=rtpmap:"+pt+(audio?" PCMA/8000":" PS/90000")+"\r\n"
                +(feedback>0?"a=rtcp:"+feedback+"\r\n":"")
                +(tcp?"a=setup:"+transport+"\r\na=connection:new\r\n":"")+"y="+wireSsrc+"\r\n";
    }
}
