package io.github.lunasaw.devicesimulator.media;

import java.time.*;
import java.time.format.*;
import java.time.temporal.ChronoField;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.github.lunasaw.devicesimulator.media.DeviceMedia.Clip;

/** Pure PLAY validation. The RTSP connection supplies its immutable list of authorized clips. */
record ReplayRequest(List<Clip> selected,String range,long start,long end,boolean seek,
                     double speed,boolean unpaced,int interval) {
    private static final DateTimeFormatter CLOCK=new DateTimeFormatterBuilder().appendPattern("uuuuMMdd'T'HHmmss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND,1,9,true).optionalEnd().appendLiteral('Z')
            .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    private static long parse(String stamp) {
        try {
            Instant instant=LocalDateTime.parse(stamp,CLOCK).toInstant(ZoneOffset.UTC);
            // Millisecond frame timestamps must stay inside the requested half-open interval.
            return instant.toEpochMilli()+(instant.getNano()%1_000_000==0?0:1);
        }
        catch(DateTimeException error) { throw new IllegalArgumentException("invalid clock"); }
    }

    // A recording URI is a snapshot. Do not let a replacement clip cover a stale URI.
    // Generic multi-clip routes may contain gaps. Pin just the continuous group containing
    // the selected window and keep that authorization unchanged for subsequent PLAYs.
    private static List<Clip> coverage(List<Clip> clips,long from,long to) {
        int first=0;
        while(first<clips.size() && clips.get(first).endMillis()<=from) first++;
        if(first==clips.size() || clips.get(first).startMillis()>from)
            throw new IllegalArgumentException("gap at start");
        int last=first;
        while(first>0 && clips.get(first-1).endMillis()==clips.get(first).startMillis()) first--;
        while(last+1<clips.size() && clips.get(last).endMillis()==clips.get(last+1).startMillis()) last++;
        if(to>clips.get(last).endMillis()) throw new IllegalArgumentException("gap in range");
        return clips.subList(first,last+1);
    }

    static ReplayRequest parse(List<Clip> clips,Map<String,String> args,boolean initial,boolean tcp) {
        boolean replay=!clips.isEmpty();
        String range=args.get("range");
        double speed=Double.parseDouble(args.getOrDefault("scale","1"));
        String rate=args.getOrDefault("rate-control","yes");
        boolean unpaced="no".equalsIgnoreCase(rate);
        if(!(speed>=0.25 && speed<=8) || !(unpaced || "yes".equalsIgnoreCase(rate))
                || unpaced && (speed!=1 || !replay || !tcp))
            throw new IllegalArgumentException("unsupported rate control");
        if(args.containsKey("immediate") && (!replay || !"yes".equalsIgnoreCase(args.get("immediate"))))
            throw new IllegalArgumentException("unsupported queued PLAY");
        int interval=0;
        String frames=args.getOrDefault("frames","all").toLowerCase(Locale.ROOT);
        if(!frames.equals("all")) {
            if(!replay) throw new IllegalArgumentException("live frame selection");
            if(frames.matches("intra/[1-9][0-9]{0,7}")) interval=Integer.parseInt(frames.substring(6));
            else if(!frames.equals("intra") && !frames.equals("predicted"))
                throw new IllegalArgumentException("invalid frame selection");
        }
        long from=0,to=0;
        List<Clip> selected=List.of();
        if(replay) {
            from=clips.get(0).startMillis();
            to=clips.get(clips.size()-1).endMillis();
            if(range!=null) {
                if(!range.startsWith("clock=")) throw new IllegalArgumentException();
                var times=range.substring(6).split("-",-1);
                if(times.length!=2) throw new IllegalArgumentException();
                long start=parse(times[0]),end=times[1].isEmpty()?to:parse(times[1]);
                if(start<from || end>to || end<=start) throw new IllegalArgumentException();
                from=start;to=end;
            }
            if(initial || range!=null) selected=coverage(clips,from,to);
        } else if(speed!=1 || range!=null && !range.matches("npt=(now|0(\\.0+)?)-"))
            throw new IllegalArgumentException("live range");
        return new ReplayRequest(selected,range,from,to,initial || range!=null,speed,unpaced,interval);
    }

    String reply(boolean replay) {
        return (range==null?"":"Range: "+range+"\r\n")+"Scale: "+speed+"\r\n"+
                (replay?"Rate-Control: "+(unpaced?"no":"yes")+"\r\n":"");
    }
}
