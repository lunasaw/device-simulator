package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.function.LongSupplier;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

/** Deployment routes use offsets in seconds. Longitude always interpolates across the shorter arc. */
final class Track {
    private record Fix(double t,double lon,double lat) {
        Fix {
            require(t>=0 && t<=86400 && Math.abs(lon)<=180 && Math.abs(lat)<=90,"invalid waypoint");
        }
    }
    private final List<Fix> fixes=new ArrayList<>();
    private final long start;
    private final Instant origin;
    private final LongSupplier clock;
    private int i;
    private final String ref;

    Track(Devices db,ObjectNode input) {
        this(input,ref->{
            db.authorized("route",ref);
            return db.props.getProperty("route."+ref,"");
        },System::nanoTime,Instant.now());
    }
    Track(ObjectNode input,Function<String,String> route,LongSupplier clock,Instant origin) {
        this.clock=clock;
        start=clock.getAsLong();
        this.origin=origin;
        ref=input.path("ref").textValue();
        if(input.has("ref")) {
            require(!input.has("longitude") && !input.has("latitude"),"ref or coordinates");
            for(String s:route.apply(id(input,"ref")).split(";",-1)) {
                String[] v=s.trim().split(",");
                require(v.length==3,"route");
                Fix f=new Fix(Double.parseDouble(v[0]),Double.parseDouble(v[1]),Double.parseDouble(v[2]));
                require(fixes.isEmpty()?f.t==0:f.t>fixes.get(fixes.size()-1).t,"time order");
                fixes.add(f);
            }
        } else {
            require(input.path("longitude").isNumber() && input.path("latitude").isNumber(),"coordinates");
            fixes.add(new Fix(0,input.get("longitude").asDouble(),input.get("latitude").asDouble()));
        }
    }
    ObjectNode sample() {
        long elapsed=clock.getAsLong()-start;
        double t=elapsed/1e9;
        while(i+1<fixes.size() && fixes.get(i+1).t<=t) i++;
        Fix p=fixes.get(i),q=i+1<fixes.size()?fixes.get(i+1):p;
        double x=Math.IEEEremainder(q.lon-p.lon,360),y=q.lat-p.lat;
        double ratio=q==p?0:(t-p.t)/(q.t-p.t);
        double east=x*Math.cos(Math.toRadians((p.lat+q.lat)/2));
        double speed=q==p?0:Math.hypot(east,y)*111.195*3600/(q.t-p.t);
        ObjectNode out=obj().put("time",origin.plusNanos(elapsed).toString()).put("speed",speed)
            .put("longitude",Math.IEEEremainder(p.lon+x*ratio,360)).put("latitude",p.lat+y*ratio);
        // Ground course, clockwise from north. A stationary fix has no course.
        if(speed>0) out.put("direction",(Math.toDegrees(Math.atan2(east,y))+360)%360);
        if(ref!=null) out.put("ref",ref);
        return out;
    }
}
