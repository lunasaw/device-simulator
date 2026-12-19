package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.sip.common.utils.SipRequestUtils;
import javax.sip.header.*;
import javax.sip.message.Request;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static io.github.lunasaw.devicesimulator.gb.GbService.*;
import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** Dialog-scoped subscriptions. All mutation is serialized by the owning GbService. */
final class GbEvents {
    private record Key(String call,String requester,String target,String event,String eventId) {}
    record Alarm(String method,String type) {}
    private static final Map<String,Alarm> alarms=Map.of(
            "motion",new Alarm("5","2"),"video-loss",new Alarm("2","1"),
            "storage",new Alarm("6","1"),"tamper",new Alarm("5","13"));
    private static final class Lease {
        final String localTag=UUID.randomUUID().toString();
        final Key key;
        final EventHeader event;
        GbXml query;
        long end,lastCseq,next,startTime,endTime;
        int interval,min,max;
        String lastPose;
        Map<String,JsonNode> catalog=Map.of();
        Lease(Key key,EventHeader event) { this.key=key; this.event=event; }
    }
    private final GbService service;
    private final LongSupplier clock;
    private final Map<Key,Lease> leases=new LinkedHashMap<>();
    private final Map<String,Long> receipts=new HashMap<>();
    private final Set<String> latched=new HashSet<>();
    private final Map<String,String> lastAlarm=new HashMap<>();
    volatile int size;
    volatile long failures,acknowledged,unconfirmed;

    GbEvents(GbService service) { this(service,System::nanoTime); }
    GbEvents(GbService service,LongSupplier clock) { this.service=service; this.clock=clock; }

    static Alarm alarmCode(String type) { return alarms.get(type); }

    static String alarmType(String method,String type) {
        for (var entry : alarms.entrySet())
            if (entry.getValue().equals(new Alarm(method,type))) return entry.getKey();
        throw invalid();
    }

    void subscribe(Request req,int sender,JsonNode dev) throws Exception {
        if (!(req.getHeader(EventHeader.NAME) instanceof EventHeader event)
                || !(req.getHeader(ExpiresHeader.NAME) instanceof ExpiresHeader expires)) throw invalid();
        int seconds=expires.getExpires();
        if (seconds<0 || seconds>86400) throw invalid();
        String type=event.getEventType();
        if (!Set.of("Catalog","Alarm","MobilePosition","PTZPosition").contains(type)
                || event.getEventId()!=null && !event.getEventId().matches("[0-9]{1,20}")) {
            service.reply(req,sender,489);
            return;
        }
        var key=new Key(call(req),from(req),target(req),type,event.getEventId());
        var old=leases.get(key);
        if (old==null && to(req)!=null || old!=null && (!old.localTag.equals(to(req)) || old.end<=clock.getAsLong())) {
            service.reply(req,sender,481);
            return;
        }
        if (old!=null && sequence(req)<=old.lastCseq) throw invalid();
        if (old==null && leases.size()>=32) throw new IllegalStateException();
        var lease=old==null?new Lease(key,event):old;
        var q=req.getRawContent()==null || req.getRawContent().length==0 ? lease.query : GbXml.read(req,service.policy.charset);
        if (q==null || !"Query".equals(q.root()) || !q.command().equals(type)
                || old!=null && !q.target().equals(old.query.target())) throw invalid();
        route(req,q,dev);
        if ("PTZPosition".equals(type)) GbCommands.requireChannel(dev,q.target());
        int interval=q.number("Interval",5), low=q.number("StartAlarmPriority",1), high=q.number("EndAlarmPriority",4);
        if (low==0) low=1;
        if (high==0) high=4;
        if (q.fields().has("AlarmMethod") && !text(q.fields(),"AlarmMethod").matches("0|[1-7](/[1-7])*")) throw invalid();
        if (interval<1 || interval>3600 || low<1 || high>4 || low>high) throw invalid();
        long start=q.fields().has("StartAlarmTime")?service.commands.millis(text(q.fields(),"StartAlarmTime")):Long.MIN_VALUE;
        long end=q.fields().has("EndAlarmTime")?service.commands.millis(text(q.fields(),"EndAlarmTime")):Long.MAX_VALUE;
        if (start>=end) throw invalid();
        var response=SipRequestUtils.createResponse(200,req);
        ((ToHeader)response.getHeader(ToHeader.NAME)).setTag(lease.localTag);
        response.setHeader(SipRequestUtils.createExpiresHeader(seconds));
        response.setHeader(SipRequestUtils.createContactHeader(key.target,service.engine.localIp()+":"+service.engine.sipPort()));
        lease.query=q;
        lease.lastCseq=sequence(req);
        lease.interval=interval;
        lease.min=low; lease.max=high;
        lease.startTime=start; lease.endTime=end;
        lease.end=clock.getAsLong()+TimeUnit.SECONDS.toNanos(seconds);
        if (seconds>0) leases.put(key,lease);
        else leases.remove(key);
        size=leases.size();
        service.reply(req,sender,response);
        if (seconds==0 && old!=null) send(lease,"",true);
        else if (old==null || seconds==0) initial(lease,dev,seconds==0);
    }

    private void initial(Lease lease,JsonNode dev,boolean terminal) {
        switch (lease.key.event) {
            case "Catalog" -> catalog(lease,dev,true,terminal);
            case "MobilePosition","PTZPosition" -> reportPosition(lease,dev,terminal);
            case "Alarm" -> send(lease,"",terminal);
        }
    }

    private void reportPosition(Lease lease,JsonNode dev,boolean terminal) {
        lease.next=clock.getAsLong()+TimeUnit.SECONDS.toNanos(lease.interval);
        String target=lease.query.target();
        if ("MobilePosition".equals(lease.key.event)) {
            var pages=service.commands.positions(dev,target,serial());
            for (int i=0;i<pages.size();i++) send(lease,pages.get(i),terminal && i==pages.size()-1);
        } else {
            String pose=GbPtz.position(GbCommands.requireChannel(dev,target).path("ptz"));
            if (!pose.equals(lease.lastPose) || terminal)
                send(lease,frame("Notify","PTZPosition",serial(),target,pose),terminal);
            lease.lastPose=pose;
        }
    }

    private String serial() { return service.engine.serial(service.id); }

    private void send(Lease lease,String xml,boolean terminal) {
        int expires=(int)Math.max(1,TimeUnit.NANOSECONDS.toSeconds(lease.end-clock.getAsLong()));
        String state=terminal?"terminated;reason=timeout":"active;expires="+expires;
        long generation=service.generation();
        try {
            var k=lease.key;
            service.engine.notify(service.id,k.target,k.call,lease.localTag,k.requester,lease.event,state,xml)
                    .whenComplete((r,err)->service.submit(generation,()->{
                        if (r==null || r.getStatusCode()>=300) failures++;
                        if (r!=null && r.getStatusCode()==481) leases.remove(k,lease);
                        size=leases.size();
                    }));
        } catch(Exception e) { failures++; }
    }

    private static String status(JsonNode channel) {
        if (!channel.path("online").asBoolean()) return "OFF";
        boolean fault=false;
        for (var alarm:channel.path("alarms")) if ("active".equals(text(alarm,"state"))) {
            if ("video-loss".equals(text(alarm,"type"))) return "VLOST";
            if ("storage".equals(text(alarm,"type"))) fault=true;
        }
        return fault?"DEFECT":"ON";
    }

    private void catalog(Lease lease,JsonNode dev,boolean initial,boolean terminal) {
        var next=new LinkedHashMap<String,JsonNode>();
        var items=new ArrayList<String>();
        for (var channel:dev.path("channels")) {
            String id=text(channel,"gbId");
            if (!lease.query.target().equals(service.id) && !id.equals(lease.query.target())) continue;
            next.put(id,channel);
            var old=lease.catalog.get(id);
            String state=status(channel);
            String event=null;
            if (initial) { if (!"ON".equals(state)) event=state; }
            else if (old==null) event="ADD";
            else if (!status(old).equals(state)) event=state;
            else if (!text(old,"name").equals(text(channel,"name"))) event="UPDATE";
            if (event!=null) items.add(service.commands.catalogItem(dev,channel,event));
        }
        if (!initial) lease.catalog.forEach((id,channel)->{
            if (!next.containsKey(id)) items.add(service.commands.catalogItem(dev,channel,"DEL"));
        });
        lease.catalog=next;
        if (items.isEmpty() && !initial) return;
        int i=0;
        do {
            var page=items.subList(i,Math.min(items.size(),i+1));
            send(lease,frame("Notify","Catalog",serial(),lease.query.target(),tag("SumNum",page.size())+list("DeviceList",page)),terminal && i+1>=items.size());
            i++;
        } while (i<items.size());
    }

    void changed(String kind,String channel,JsonNode dev) {
        switch (kind) {
            case "channel" -> {
                for (var lease:leases.values())
                    if ("Catalog".equals(lease.key.event)) catalog(lease,dev,false,false);
            }
            case "position" -> {
                for (var body:service.commands.positions(dev,service.id,serial()))
                    service.engine.publish(service.id,"MobilePosition",body);
            }
            case "reset" -> {
                for (var c:dev.path("channels")) if (channel==null || channel.equals(text(c,"channelId")))
                    for (var item:c.path("alarms")) if (!item.path("latched").asBoolean())
                        latched.remove(text(c,"gbId")+"/"+text(item,"type"));
            }
            default -> {
                if (!kind.startsWith("alarm:")) return;
                if ("alarm:video-loss".equals(kind) || "alarm:storage".equals(kind))
                    for (var lease:leases.values())
                        if ("Catalog".equals(lease.key.event)) catalog(lease,dev,false,false);
                for (var c:dev.path("channels")) if (channel.equals(text(c,"channelId")))
                    for (var item:c.path("alarms")) if (kind.equals("alarm:"+text(item,"type"))) alarm(dev,c,item);
            }
        }
    }

    private void alarm(JsonNode dev,JsonNode channel,JsonNode item) {
        String device=text(channel,"gbId"), type=text(item,"type"), time=text(item,"time");
        String key=device+"/"+type;
        String transition=text(item,"eventId")+"/"+text(item,"state")+"/"+time;
        if (transition.equals(lastAlarm.put(key,transition)) || !channel.path("armed").asBoolean()
                || !"active".equals(text(item,"state"))) return;
        var code=alarms.get(type);
        if (code==null || receipts.size()>=128) { failures++; return; }
        if (code.method.equals("2") && !latched.add(key)) return;
        long at=Instant.parse(time).toEpochMilli();
        var position=dev.path("position");
        int priority=item.path("priority").asInt(1);
        String sn=serial();
        String body=tag("AlarmPriority",priority)+tag("AlarmMethod",code.method)+tag("AlarmTime",service.commands.local(at))
                +tag("AlarmDescription",type);
        if (position.has("longitude") && position.has("latitude"))
            body+=tag("Longitude",text(position,"longitude"))+tag("Latitude",text(position,"latitude"));
        body+="<Info>"+tag("AlarmType",code.type)+"</Info>";
        String xml=frame("Notify","Alarm",sn,device,body);
        receipts.put(device+"/"+sn,clock.getAsLong()+TimeUnit.SECONDS.toNanos(12));
        service.engine.publish(service.id,"Alarm",xml);
        for (var lease:leases.values()) {
            if (!"Alarm".equals(lease.key.event) || clock.getAsLong()>=lease.end || at<lease.startTime || at>=lease.endTime
                    || !lease.query.target().equals(service.id) && !lease.query.target().equals(device)
                    || lease.min>priority || lease.max<priority) continue;
            JsonNode f=lease.query.fields();
            if (f.has("AlarmType") && !text(f,"AlarmType").equals(code.type)) continue;
            if (f.has("AlarmMethod") && !"0".equals(text(f,"AlarmMethod")) && !List.of(text(f,"AlarmMethod").split("/")).contains(code.method)) continue;
            send(lease,xml,false);
        }
    }

    void acknowledge(GbXml q) {
        if (!"Alarm".equals(q.command()) || !Set.of("OK","ERROR").contains(text(q.fields(),"Result"))
                || receipts.remove(q.target()+"/"+q.sn())==null) throw invalid();
        if ("OK".equals(text(q.fields(),"Result"))) acknowledged++;
        else unconfirmed++;
    }

    void tick(long now) {
        receipts.values().removeIf(end->{ if (end<=now) { unconfirmed++; return true; } return false; });
        for (var lease:List.copyOf(leases.values())) {
            if (now>=lease.end) {
                leases.remove(lease.key);
                size=leases.size();
                send(lease,"",true);
            } else if (now>=lease.next && ("MobilePosition".equals(lease.key.event)||"PTZPosition".equals(lease.key.event))) {
                reportPosition(lease,service.device.snapshot(),false);
            }
        }
    }

    void clear() {
        leases.clear();
        size=0;
        unconfirmed+=receipts.size();
        receipts.clear();
        lastAlarm.clear();
        latched.clear();
    }
}
