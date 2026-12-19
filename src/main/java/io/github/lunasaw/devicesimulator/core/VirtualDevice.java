package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import io.github.lunasaw.devicesimulator.gb.GbBindings;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.onvif.OnvifBinding;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static io.github.lunasaw.devicesimulator.core.Inputs.*;

/** Lifecycle work uses a separate monitor so close can drain SDK callbacks without a lock cycle. */
final class VirtualDevice {
    static class Adapters {
        DeviceMedia media(java.nio.file.Path path,Properties config,Set<String> channels) {
            return new DeviceMedia(path,config,channels);
        }
        Binding onvif(DevicePort port,Properties config,String target) {
            return new OnvifBinding(port,config,target);
        }
        Binding gb(DevicePort port,Properties config,String target) {
            return GbBindings.open(port,config,target);
        }
    }
    private final Adapters adapters;
    final String id;
    private final Devices db;
    private final ScheduledExecutorService timers;
    private final Set<String> retired=new HashSet<>();
    private final Map<String, CameraHead> heads=new HashMap<>();
    private final Map<String, ScheduledFuture<?>> faults=new HashMap<>();
    private final Object lifecycle=new Object();
    private ObjectNode spec, physical, lastGb, lastMedia, lastOnvif;
    private String state="stopped", error;
    private long epoch;
    private Boot current;
    private Track track;
    private final Map<String,Track> routes=new HashMap<>();
    private ScheduledFuture<?> pulse;
    private boolean deleted;

    VirtualDevice(Devices db,ObjectNode config,ScheduledExecutorService timers,Adapters adapters) {
        this.adapters=adapters;
        this.db=db;
        this.timers=timers;
        id=id(config,"deviceId");
        spec=config;
        reset(false);
    }
    private void reset(boolean online) {
        heads.clear();
        retired.clear();
        routes.clear();
        physical=spec.deepCopy();
        physical.remove("storageId");
        track=new Track(db,obj().put("latitude",0).put("longitude",-140));
        physical.set("position",track.sample());
        for(JsonNode item:physical.path("channels")) {
            ObjectNode c=(ObjectNode)item;
            String cid=id(c,"channelId");
            CameraHead head=new CameraHead(c);
            heads.put(cid,head);
            String ref=db.props.getProperty("device."+id+"."+cid+".route");
            if(ref!=null) {
                Track route=new Track(db,obj().put("ref",ref));
                routes.put(cid,route);
                c.set("position",route.sample());
            }
            c.remove("ptzConfig");
            c.put("online",online).put("armed",true).putArray("alarms");
            c.set("ptz",head.snapshot());
        }
    }
    private final class Boot implements DevicePort {
        final DeviceMedia media;
        volatile Binding gb,onvif;
        Boot(DeviceMedia media) { this.media=media; }
        private void check() { if(current!=this) throw new IllegalStateException("retired boot"); }
        public ObjectNode snapshot() {
            synchronized(VirtualDevice.this) { check(); return physical.deepCopy(); }
        }
        public ObjectNode ptz(String cid) {
            synchronized(VirtualDevice.this) {
                check();
                var ch=channel(cid);
                var head=heads.get(cid);
                head.tick(System.nanoTime());
                ObjectNode state=head.snapshot();
                ch.set("ptz",state);
                return state.deepCopy();
            }
        }
        public DeviceMedia media() {
            synchronized(VirtualDevice.this) { check(); return media; }
        }
        public void change(String cid,String operation,ObjectNode args) {
            synchronized(VirtualDevice.this) {
                check();
                switch(operation) {
                    case "basic" -> { fields(args,Devices.BASIC); update(args); }
                    case "network" -> {
                        ObjectNode next=spec.deepCopy();
                        next.set("network",args.deepCopy());
                        persist(next);
                        physical.set("network",args.deepCopy());
                    }
                    case "video" -> {
                        ObjectNode next=spec.deepCopy();
                        var settings=find(next.path("channels"),"channelId",cid).withObject("/video");
                        settings.setAll(args);
                        media.settings(cid,settings,args.has("main") || args.has("sub"),()->persist(next));
                        channel(cid).set("video",settings.deepCopy());
                    }
                    case "plan" -> {
                        ObjectNode next=spec.deepCopy();
                        find(next.path("channels"),"channelId",cid).set("plan",args.deepCopy());
                        persist(next);
                        channel(cid).set("plan",args.deepCopy());
                    }
                    case "ptz" -> {
                        ObjectNode ch=channel(cid);
                        CameraHead head=heads.get(cid);
                        head.command(args,config->{
                            ObjectNode next=spec.deepCopy();
                            find(next.path("channels"),"channelId",cid).set("ptzConfig",config);
                            persist(next);
                        });
                        ch.set("ptz",head.snapshot());
                    }
                    case "guard","reset" -> {
                        if(cid!=null) channel(cid);
                        for(JsonNode item:physical.path("channels")) {
                            if(cid!=null && !cid.equals(item.path("channelId").asText())) continue;
                            if(operation.equals("guard")) ((ObjectNode)item).put("armed",args.required("armed").asBoolean());
                            else for(JsonNode alarm:item.path("alarms"))
                                if(!args.has("type") || args.get("type").equals(alarm.get("type")))
                                    ((ObjectNode)alarm).put("latched",false);
                        }
                        if(operation.equals("reset")) signal("reset",cid);
                        else if(onvif!=null) onvif.changed("guard",cid);
                    }
                    default -> throw new IllegalArgumentException("unsupported command");
                }
            }
        }
        public void reboot() {
            timers.schedule(()->{
                synchronized(lifecycle) {
                    synchronized(VirtualDevice.this) { if(this!=current) return; }
                    stop(false);
                    start();
                }
            },250,TimeUnit.MILLISECONDS);
        }
        void tick() {
            synchronized(VirtualDevice.this) {
                if(current!=this) return;
                physical.set("position",track.sample());
                routes.forEach((cid,route)->channel(cid).set("position",route.sample()));
                long now=System.nanoTime();
                for(var e:heads.entrySet()) {
                    CameraHead head=e.getValue();
                    head.tick(now);
                    ObjectNode h=head.snapshot();
                    channel(e.getKey()).set("ptz",h);
                    media.pose(e.getKey(),h.path("pan").asDouble(),h.path("tilt").asDouble(),h.path("zoom").asDouble());
                }
            }
        }
    }
    private void signal(String kind,String channel) {
        Boot boot=current;
        if(boot==null) return;
        if(boot.gb!=null) boot.gb.changed(kind,channel);
        if(boot.onvif!=null) boot.onvif.changed(kind,channel);
    }
    private ObjectNode channel(String cid) { return find(physical.path("channels"),"channelId",cid); }
    private void persist(ObjectNode next) {
        db.change(List.of(next),null);
        spec=next;
    }

    void configure(ObjectNode args) {
        synchronized(lifecycle) {
            synchronized(this) { update(args); }
        }
    }

    private void update(ObjectNode args) {
        conflict(!deleted && Set.of("running","stopped").contains(state),"device busy");
        if(current!=null) fields(args,Devices.BASIC+" deviceId channels");
        ObjectNode patch=args.deepCopy();
        ObjectNode next=spec.deepCopy();
        for(String p:List.of("Gb","Onvif")) {
            String target=p.toLowerCase(Locale.ROOT)+"Target";
            if(flag(patch,"disable"+p)) {
                require(!patch.has(target),"conflicting target");
                next.remove(target);
            }
            patch.remove("disable"+p);
        }
        if(patch.has("channels")) {
            require(patch.get("channels").isArray(),"channels");
            var seen=new HashSet<String>();
            for(JsonNode ch:patch.path("channels")) {
                fields(ch,"channelId gbId name main sub");
                String key=id(ch,"channelId");
                conflict(seen.add(key),"duplicate channel");
                if(heads.containsKey(key)) {
                    ObjectNode old=find(spec.path("channels"),"channelId",key);
                    for(String k:List.of("ptzConfig","plan","video","main","sub","gbId","name"))
                        if(old.has(k) && !ch.has(k)) ((ObjectNode)ch).set(k,old.get(k));
                    if(current!=null) for(String k:List.of("main","sub","gbId"))
                        conflict(old.path(k).equals(ch.path(k)),"channel identity or source changed");
                } else conflict(!retired.contains(key),"restart before reusing retired channel");
            }
        }
        next.setAll(patch);
        next=Devices.normalize(next);
        boolean edit=current!=null && patch.has("channels");
        if(edit) {
            conflict("NVR".equals(spec.path("kind").asText()),"online edits require NVR");
            if(current.onvif!=null) {
                String bound=current.onvif.snapshot().path("channelId").asText();
                find(next.path("channels"),"channelId",bound);
            }
            for(JsonNode item:spec.path("channels")) if(item.has("plan") && item.path("plan").path("RecordEnable").asInt()==1)
                find(next.path("channels"),"channelId",id(item,"channelId"));
        }
        persist(next);
        if(current==null) { reset(false); return; }
        if(edit) {
            ArrayNode table=array();
            Set<String> gone=new HashSet<>(heads.keySet());
            for(JsonNode row:spec.path("channels")) {
                String key=id(row,"channelId");
                if(gone.remove(key)) {
                    table.add(channel(key).put("name",string(row,"name")));
                } else {
                    ObjectNode c=((ObjectNode)row).deepCopy();
                    for(String role:List.of("main","sub")) current.media.source(key,role,id(c,role));
                    CameraHead head=new CameraHead(c);
                    heads.put(key,head);
                    String ref=db.props.getProperty("device."+id+"."+key+".route");
                    if(ref!=null) routes.put(key,new Track(db,obj().put("ref",ref)));
                    c.put("online",true).put("armed",true).putArray("alarms");
                    c.set("ptz",head.snapshot());
                    table.add(c);
                }
            }
            for(String old:gone) {
                retired.add(old);
                heads.remove(old); routes.remove(old);
                current.media.retire(old);
            }
            physical.set("channels",table);
            signal("channel",null);
        }
        for(String k:Devices.BASIC.split(" ")) physical.set(k,spec.get(k));
        signal("basic",null);
    }

    byte[] jpeg(ObjectNode input) {
        fields(input,"deviceId channelId role");
        String key=id(input,"channelId"), role=choice(input,"role","main","sub");
        Boot boot=running();
        synchronized(this) { channel(key); }
        byte[] data=boot.media.jpeg(key,role);
        synchronized(this) { boot.check(); channel(key); }
        return data;
    }
    private void start() {
        Properties props=db.forDevice(id);
        Boot boot;
        synchronized(this) {
            conflict(!deleted && state.equals("stopped"),"device not stopped");
            cancelFaults();
            state="starting"; error=null; epoch++;
            reset(true);
            lastGb=lastOnvif=lastMedia=null;
        }
        String phase="media";
        try {
            boot=new Boot(adapters.media(db.dir.resolve(spec.get("storageId").asText()),props,Set.copyOf(heads.keySet())));
            synchronized(this) { current=boot; }
            for(JsonNode ch:spec.path("channels")) {
                for(String role:List.of("main","sub")) boot.media.source(id(ch,"channelId"),role,id(ch,role));
                if(ch.has("video")) boot.media.settings(id(ch,"channelId"),ch.get("video"),false,()->{});
            }
            phase="ONVIF";
            if(spec.has("onvifTarget")) boot.onvif=adapters.onvif(boot,props,id(spec,"onvifTarget"));
            phase="GB";
            if(spec.has("gbTarget")) boot.gb=adapters.gb(boot,props,id(spec,"gbTarget"));
            synchronized(this) {
                state="running";
                pulse=timers.scheduleWithFixedDelay(boot::tick,100,100,TimeUnit.MILLISECONDS);
            }
        } catch(RuntimeException e) {
            stop(false);
            synchronized(this) { error=e instanceof OnvifBinding.StartupFailure ? e.getMessage() : phase+" startup failed"; throw new Problem(409,error); }
        }
    }
    private void cancelFaults() {
        faults.values().forEach(f->f.cancel(false));
        faults.clear();
    }
    private void stop(boolean loss) {
        Boot boot;
        synchronized(this) {
            cancelFaults();
            conflict(!state.equals("stopping"),"release pending");
            if(state.equals("stopped")) return;
            state="stopping";
            boot=current; current=null;
            if(pulse!=null) pulse.cancel(false);
        }
        boolean pending=false;
        if(boot!=null) {
            for(Binding b:new Binding[]{boot.gb,boot.onvif}) if(b!=null) try {
                if(loss) b.powerLoss(); else b.close();
                ObjectNode result=b.snapshot();
                synchronized(this) { if(b==boot.gb) lastGb=result; else lastOnvif=result; }
            } catch(RuntimeException ex) { pending=true; }
            try {
                boot.media.close();
                ObjectNode result=boot.media.snapshot();
                synchronized(this) { lastMedia=result; }
            } catch(RuntimeException ex) { pending=true; }
        }
        synchronized(this) {
            reset(false);
            if(pending) { error="release pending"; throw new Problem(409,error); }
            state="stopped";
        }
    }
    void lifecycle(String action) {
        synchronized(lifecycle) {
            switch(action) {
                case "start" -> start();
                case "stop" -> stop(false);
                case "restart" -> { stop(false); start(); }
                case "register","unregister" -> {
                    Binding gb=running().gb;
                    allowed(gb!=null,"GB disabled");
                    if(action.equals("register")) gb.register(); else gb.unregister();
                }
                case "delete" -> {
                    synchronized(this) {
                        conflict(state.equals("stopped")&&!deleted,"stop before delete");
                        db.change(List.of(),id);
                        cancelFaults(); deleted=true;
                    }
                }
                default -> throw new Problem(400,"action");
            }
        }
    }
    private synchronized Boot running() {
        conflict(!deleted && "running".equals(state),"device not running");
        return current;
    }
    private void fault(ObjectNode a) {
        fields(a,"deviceId type clear sessionId durationMs");
        String type=choice(a,"type","power-loss","heartbeat","stream-loss");
        require(type.equals("stream-loss")==a.has("sessionId"),"sessionId");
        String key=type+(a.has("sessionId")?":"+string(a,"sessionId"):"");
        int duration=integer(a,"durationMs",100,3600000,60000);
        if(flag(a,"clear")) {
            require(!a.has("durationMs"),"duration with clear");
            clear(key,null);
            return;
        }
        Boot boot=running();
        synchronized(this) { conflict(!faults.containsKey(key),"already active"); }
        switch(type) {
            case "power-loss" -> stop(true);
            case "heartbeat" -> {
                allowed(boot.gb!=null,"GB disabled");
                boot.gb.pauseHeartbeat(true);
            }
            case "stream-loss" -> {
                try { boot.media.interrupt(string(a,"sessionId")); }
                catch(IllegalArgumentException ex) { throw new Problem(404,"unknown active session"); }
            }
        }
        synchronized(this) {
            ScheduledFuture<?>[] ref=new ScheduledFuture<?>[1];
            ref[0]=timers.schedule(()->{ synchronized(lifecycle) { clear(key,ref[0]); } },duration,TimeUnit.MILLISECONDS);
            faults.put(key,ref[0]);
        }
    }
    private void clear(String key,ScheduledFuture<?> owner) {
        synchronized(this) {
            if(owner!=null && owner!=faults.get(key)) return;
            ScheduledFuture<?> f=faults.remove(key);
            conflict(f!=null,"inactive fault");
            f.cancel(false);
        }
        if(key.equals("power-loss")) start();
        else if(key.equals("heartbeat")) running().gb.pauseHeartbeat(false);
    }
    void apply(String action,ObjectNode a,ObjectNode result) {
        synchronized(lifecycle) {
            if(action.equals("faults")) { fault(a); return; }
            Boot b=running();
            if(action.equals("position")) {
                fields(a,"deviceId ref longitude latitude");
                synchronized(this) {
                    track=new Track(db,a);
                    physical.set("position",track.sample());
                    signal("position",null);
                }
                return;
            }
            String cid=id(a,"channelId");
            ObjectNode c;
            synchronized(this) { c=channel(cid); }
            switch(action) {
                case "recordings" -> {
                    fields(a,"deviceId channelId startMs endMs");
                    long start=number(a,"startMs",0,4102444800000L),end=number(a,"endMs",1,4102444800000L);
                    require(end>start,"time range");
                    result.set("recordings",JSON.valueToTree(b.media.query(cid,start,end)));
                }
                case "channels" -> {
                    fields(a,"deviceId channelId state");
                    boolean online=choice(a,"state","on","off").equals("on");
                    if(online) b.media.online(cid); else b.media.offline(cid);
                    synchronized(this) {
                        if(online!=c.path("online").asBoolean()) {
                            c.put("online",online); signal("channel",cid);
                        }
                    }
                }
                case "sources" -> {
                    fields(a,"deviceId channelId role ref");
                    String role=choice(a,"role","main","sub"),ref=id(a,"ref");
                    synchronized(this) {
                        ObjectNode old=spec,next=spec.deepCopy();
                        find(next.path("channels"),"channelId",cid).put(role,ref);
                        persist(next);
                        try { b.media.source(cid,role,ref); } catch(RuntimeException ex) { persist(old); throw ex; }
                        c.put(role,ref);
                        signal("channel",cid);
                    }
                }
                case "alarms" -> {
                    fields(a,"deviceId channelId type state");
                    String type=choice(a,"type","motion","tamper","video-loss","storage");
                    String value=choice(a,"state","active","cleared");
                    synchronized(this) {
                        ObjectNode event=null;
                        for(JsonNode n:c.path("alarms")) if(type.equals(n.path("type").asText())) event=(ObjectNode)n;
                        if(event==null) {
                            conflict(value.equals("active"),"alarm never active");
                            event=c.withArray("alarms").addObject().put("type",type);
                        }
                        if(value.equals(event.path("state").asText())) return;
                        event.put("state",value).put("time",Instant.now().toString());
                        if(value.equals("active")) event.put("latched",c.get("armed").asBoolean())
                            .put("eventId",UUID.randomUUID().toString());
                        if(c.get("armed").asBoolean()) {
                            if(b.gb!=null) b.gb.changed("alarm:"+type,cid);
                            if(b.onvif!=null) b.onvif.changed("alarm",cid);
                        }
                    }
                }
                default -> throw new Problem(404,"operation");
            }
        }
    }
    synchronized ObjectNode snapshot() {
        ObjectNode out=physical.deepCopy().put("state",state).put("epoch",epoch).put("error",error);
        out.set("faults",JSON.valueToTree(faults.keySet()));
        Boot b=current;
        out.set("gb",b!=null && b.gb!=null?b.gb.snapshot():lastGb);
        out.set("onvif",b!=null && b.onvif!=null?b.onvif.snapshot():lastOnvif);
        out.set("media",b!=null?b.media.snapshot():lastMedia);
        return out;
    }
}
