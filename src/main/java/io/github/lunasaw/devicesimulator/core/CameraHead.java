package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.LongSupplier;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

/** Caller serializes commands. Lens and pan/tilt have independent dead-man timers. */
final class CameraHead {
    private final ObjectNode config;
    private final double[] pos=new double[5], velocity=new double[5];
    private static final String[] AXES={"pan","tilt","zoom","focus","iris"};
    private final LongSupplier clock;
    private long last, motorUntil, zoomUntil, lensUntil, nextPoint, lastAction;
    private ObjectNode scan, patrol;
    private int index;
    private final ObjectNode aux=obj();

    CameraHead(JsonNode spec) {
        this(spec,System::nanoTime);
    }
    CameraHead(JsonNode spec,LongSupplier clock) {
        this.clock=clock;
        last=lastAction=clock.getAsLong();
        config=spec.has("ptzConfig")?((ObjectNode)spec.get("ptzConfig")).deepCopy():obj();
        for(String k:List.of("presets","cruises","scans")) config.withArray(k);
    }
    private ObjectNode preset(int id) {
        return find(config.path("presets"),"presetId",String.valueOf(id));
    }
    private void go(ObjectNode p) {
        for(int i=0;i<3;i++) pos[i]=p.path(AXES[i]).asDouble();
    }
    private void stop() {
        patrol=null; scan=null; Arrays.fill(velocity,0,3,0);
    }
    private static double clamp(double x, double min) { return Math.max(min,Math.min(1,x)); }
    void tick(long now) {
        for(int i=0;i<5;i++) {
            long until=i<2?motorUntil:i==2?zoomUntil:lensUntil;
            double seconds=Math.max(0,Math.min(now,until)-last)/1e9;
            pos[i]=clamp(pos[i]+seconds*velocity[i],i==2?0:-1);
            boolean atLimit=velocity[i]>0 && pos[i]>=1 || velocity[i]<0 && pos[i]<=(i==2?0:-1);
            if(now>=until || atLimit && !(i==0 && scan!=null)) velocity[i]=0;
        }
        if(scan!=null) {
            double left=scan.get("left").asDouble(),right=scan.get("right").asDouble();
            if(pos[0]>=right || pos[0]<=left) {
                pos[0]=Math.max(left,Math.min(right,pos[0]));
                velocity[0]=Math.copySign(Math.abs(velocity[0]),pos[0]==left?1:-1);
            }
        }
        if(patrol!=null && now>=nextPoint) {
            JsonNode points=patrol.get("points");
            ObjectNode target=preset(points.get(index).asInt());
            double delta=(now-last)/1e9*patrol.path("speed").asDouble(64)/128;
            boolean reached=true;
            for(int i=0;i<3;i++) {
                double diff=target.path(AXES[i]).asDouble()-pos[i];
                pos[i]+=Math.copySign(Math.min(delta,Math.abs(diff)),diff);
                reached &= Math.abs(diff)<=delta;
            }
            if(reached) {
                index=(index+1)%points.size();
                nextPoint=now+patrol.path("dwell").asLong(2)*1_000_000_000L;
            }
        }
        JsonNode home=config.path("home");
        if(home.path("enabled").asBoolean() && now-lastAction>=home.path("resetTime").asLong()*1_000_000_000L
                && patrol==null && scan==null && !moving()) {
            go(preset(home.path("presetId").asInt()));
            lastAction=now;
        }
        last=now;
    }
    private boolean moving() {
        for(double v:velocity) if(v!=0) return true;
        return patrol!=null || scan!=null;
    }
    ObjectNode snapshot() {
        ObjectNode state=config.deepCopy().put("moving",moving());
        state.put("panTiltMoving",velocity[0]!=0 || velocity[1]!=0 || scan!=null || patrol!=null);
        state.put("zoomMoving",velocity[2]!=0 || patrol!=null);
        state.set("aux",aux.deepCopy());
        for(int i=0;i<AXES.length;i++) state.put(AXES[i],pos[i]);
        return state;
    }
    private static ObjectNode group(ArrayNode groups,int number,boolean add) {
        for(JsonNode group:groups) if(group.path("group").asInt()==number) return (ObjectNode)group;
        require(add,"undefined group");
        ObjectNode group=groups.addObject().put("group",number);
        group.putArray("points");
        return group;
    }
    private void moveAxes(ObjectNode args,String action,long now) {
        boolean continuous="continuous".equals(action);
        long until=continuous?now+number(args,"timeoutNanos",1_000_000,30_000_000_000L):0;
        require(args.has("pan")==args.has("tilt") && (args.has("pan") || args.has("zoom")),"missing PTZ vector");
        double[] values=new double[3];
        for(int i=0;i<3;i++) if(args.has(AXES[i])) {
            double value=args.get(AXES[i]).asDouble(Double.NaN);
            require(Math.abs(value)<=1 && !(i==2 && "absolute".equals(action) && value<0),"axis range");
            values[i]=value;
        }
        if(scan!=null || patrol!=null) stop();
        for(int i=0;i<3;i++) if(args.has(AXES[i])) {
            if(continuous) {
                velocity[i]=values[i];
                if(i==2) zoomUntil=until;
                else motorUntil=until;
            } else {
                velocity[i]=0;
                pos[i]=clamp(("relative".equals(action)?pos[i]:0)+values[i],i==2?0:-1);
            }
        }
    }
    private static String token(JsonNode row) {
        return row.path("token").asText("gb-"+row.path("presetId").asInt());
    }
    private int resolvePreset(String token,boolean canCreate) {
        boolean[] used=new boolean[256];
        for(JsonNode row:config.path("presets")) {
            int id=row.path("presetId").asInt();
            if(token(row).equals(token)) return id;
            used[id]=true;
        }
        require(token.isEmpty() && canCreate,"unknown preset");
        for(int i=1;i<used.length;i++) if(!used[i]) return i;
        throw new IllegalStateException("preset capacity reached");
    }
    // Work on an isolated config. Publish only after the owner commits its snapshot.
    void command(ObjectNode a,java.util.function.Consumer<ObjectNode> save) {
        String action=string(a,"action");
        int id=integer(a,"presetId",0,255,0),group=integer(a,"group",0,255,0);
        long now=clock.getAsLong();
        tick(now);
        boolean tokenRequest=a.has("presetToken");
        if(tokenRequest) id=resolvePreset(a.get("presetToken").asText(),action.equals("presetSet"));
        ObjectNode next=config.deepCopy();
        ArrayNode presets=next.withArray("presets"),cruises=next.withArray("cruises"),scans=next.withArray("scans");
        switch(action) {
            case "move","lens" -> {
                int start=action.equals("lens")?3:0, end=start==3?5:3;
                double[] speeds=new double[5];
                for(int i=start;i<end;i++) {
                    double speed=a.path(AXES[i]).asDouble(0);
                    require(Math.abs(speed)<=1,"speed");
                    speeds[i]=speed;
                }
                if(start==0) { stop(); motorUntil=zoomUntil=now+15_000_000_000L; }
                else lensUntil=now+15_000_000_000L;
                System.arraycopy(speeds,start,velocity,start,end-start);
            }
            case "stop" -> stop();
            case "absolute","relative","continuous" -> moveAxes(a,action,now);
            case "stopAxes" -> {
                boolean panTilt=flag(a,"panTilt"), zoom=flag(a,"zoom");
                if(panTilt) { scan=null; velocity[0]=velocity[1]=0; }
                if(zoom) velocity[2]=0;
                if(panTilt || zoom) patrol=null;
            }
            case "presetSet","presetDelete" -> {
                require(id>0,"presetId");
                if(tokenRequest && action.equals("presetSet")) conflict(!moving(),"moving");
                if(action.equals("presetDelete")) {
                    preset(id);
                    for(JsonNode c:cruises) for(JsonNode p:c.path("points")) conflict(p.asInt()!=id,"preset in cruise");
                    conflict(!next.path("home").path("enabled").asBoolean() ||
                            next.path("home").path("presetId").asInt()!=id,"home preset");
                }
                JsonNode old=null;
                for(int i=presets.size()-1;i>=0;i--) if(presets.get(i).path("presetId").asInt()==id) old=presets.remove(i);
                if(action.equals("presetSet")) {
                    String key=old==null?"ptz-"+UUID.randomUUID():token(old);
                    String name=a.path("name").asText("");
                    if(name.isBlank()) name=old==null?"Preset "+id:old.path("name").asText();
                    presets.addObject().put("presetId",id).put("token",key).put("name",name)
                        .put("pan",pos[0]).put("tilt",pos[1]).put("zoom",pos[2]);
                    if(tokenRequest) a.put("assignedToken",key);
                }
            }
            case "presetGoto" -> { ObjectNode p=preset(id); stop(); go(p); }
            case "cruiseAdd","cruiseDelete","cruiseDwell","cruiseSpeed","cruise" -> {
                ObjectNode g=group(cruises,group,action.equals("cruiseAdd"));
                ArrayNode points=g.withArray("points");
                switch(action) {
                    case "cruiseAdd" -> { preset(id); require(points.size()<255,"point limit"); points.add(id); }
                    case "cruiseDelete" -> {
                        if(id!=0) {
                            int i=0;
                            while(i<points.size() && points.get(i).asInt()!=id) i++;
                            require(i<points.size(),"unknown point");
                            points.remove(i);
                        }
                        if(id==0 || points.isEmpty()) for(int i=0;i<cruises.size();i++)
                            if(cruises.get(i)==g) { cruises.remove(i); break; }
                    }
                    case "cruiseDwell" -> g.put("dwell",(int)number(a,"dwell",1,4095));
                    case "cruiseSpeed" -> g.put("speed",(int)number(a,"speed",1,4095));
                    default -> { require(!points.isEmpty(),"empty cruise"); stop(); patrol=g; index=0; nextPoint=now; }
                }
            }
            case "scanLeft","scanRight","scanSpeed","scan" -> {
                ObjectNode g=group(scans,group,!action.equals("scan"));
                switch(action) {
                    case "scanLeft" -> g.put("left",pos[0]);
                    case "scanRight" -> g.put("right",pos[0]);
                    case "scanSpeed" -> g.put("speed",(int)number(a,"speed",1,4095));
                    default -> {
                        require(g.has("left") && g.has("right") && g.path("left").asDouble()<g.path("right").asDouble(),"scan limits");
                        stop(); scan=g; motorUntil=Long.MAX_VALUE; velocity[0]=g.path("speed").asDouble(64)/128;
                    }
                }
            }
            case "home" -> {
                boolean enabled=flag(a,"enabled");
                if(enabled) { preset(id); number(a,"resetTime",1,86400); }
                next.putObject("home").put("enabled",enabled).put("presetId",id).put("resetTime",a.path("resetTime").asInt());
            }
            case "aux" -> aux.put(Long.toString(number(a,"number",1,255)),flag(a,"enabled"));
            default -> throw new IllegalArgumentException("unsupported PTZ");
        }
        if(!config.equals(next)) {
            save.accept(next);
            if(patrol!=null || scan!=null) stop();
            config.setAll(next);
        }
        lastAction=now;
    }
}
