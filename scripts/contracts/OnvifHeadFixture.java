package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.onvif.SharedControls;
import java.time.Instant;
import java.util.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** A mock device boot with native PTZ state, deterministic time and in-memory persistence. */
public final class OnvifHeadFixture implements DevicePort {
    private long now;
    private final ObjectNode state=obj();
    private final Map<String,CameraHead> heads=new LinkedHashMap<>();
    private final Map<String,ObjectNode> saved=new HashMap<>();
    public final SharedControls controls=new SharedControls(this,"C1");

    public OnvifHeadFixture(String deviceId) {
        state.put("deviceId",deviceId);
        for (String id:List.of("C1","C2")) {
            state.withArray("channels").addObject().put("channelId",id).put("online",true)
                .put("armed",true).putArray("alarms");
            heads.put(id,new CameraHead(obj(),()->now));
        }
    }
    public void advance(long millis) { now+=millis*1_000_000L; }
    public ObjectNode snapshot() {
        heads.forEach((id,head)->{
            head.tick(now);
            Inputs.find(state.path("channels"),"channelId",id).set("ptz",head.snapshot());
        });
        return state.deepCopy();
    }
    public DeviceMedia media() { throw new AssertionError("media should be unused"); }
    public void change(String id,String op,ObjectNode args) {
        if(!op.equals("ptz")) throw new AssertionError("unexpected write");
        heads.get(id).command(args,config -> saved.put(id,config.deepCopy()));
    }
    public void reboot() {
        heads.replaceAll((id,head)->{
            var spec=obj();
            if(saved.containsKey(id)) spec.set("ptzConfig",saved.get(id));
            return new CameraHead(spec,()->now);
        });
    }
    public void gbMove() {
        change("C1","ptz",obj().put("action","move").put("pan",.25).put("tilt",-.15).put("zoom",.1));
    }
    public void gbPreset(int number) {
        change("C1","ptz",obj().put("action","presetSet").put("presetId",number));
    }
    public ObjectNode alarm(String channel,String type,boolean active) {
        var list=Inputs.find(state.path("channels"),"channelId",channel).withArray("alarms");
        ObjectNode row=null;
        for(var n:list) if(n.path("type").asText().equals(type)) row=(ObjectNode)n;
        if(row==null) row=list.addObject().put("type",type);
        if(active && !"active".equals(row.path("state").asText())) row.put("eventId",UUID.randomUUID().toString());
        now+=1_000_000L;
        row.put("state",active?"active":"cleared").put("time",Instant.parse("2026-12-01T00:00:00Z").plusNanos(now).toString());
        controls.changed("alarm",channel);
        return row.deepCopy();
    }
}
