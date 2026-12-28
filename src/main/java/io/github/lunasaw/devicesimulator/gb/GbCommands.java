package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.gb28181.common.entity.response.DeviceInfo;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** Device side of MESSAGE. Freeze query results before constructing independent response transactions. */
final class GbCommands {
    private final DevicePort device;
    private final GbSettings policy;
    private final GbPlan plan;
    private final DateTimeFormatter time = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    GbCommands(DevicePort device,GbSettings policy,GbPlan plan) {
        this.device=device;
        this.policy=policy;
        this.plan=plan;
    }

    static JsonNode channel(JsonNode dev,String gbId) {
        if (gbId.equals(text(dev,"gbId"))) return null;
        for (JsonNode ch : dev.path("channels")) if (gbId.equals(text(ch,"gbId"))) return ch;
        throw new Missing();
    }

    static final class Missing extends IllegalArgumentException {}

    static JsonNode requireChannel(JsonNode dev,String gbId) {
        var channel = channel(dev,gbId);
        if (channel!=null) return channel;
        if (dev.path("channels").size()==1) return dev.path("channels").get(0);
        throw new Missing();
    }

    String local(long millis) { return time.format(Instant.ofEpochMilli(millis).atZone(policy.zone)); }

    long millis(String value) {
        LocalDateTime local = LocalDateTime.parse(value,DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        var offsets = policy.zone.getRules().getValidOffsets(local);
        if (offsets.size()!=1) throw invalid();
        return local.toInstant(offsets.get(0)).toEpochMilli();
    }

    List<String> query(GbXml q,JsonNode dev) {
        var ch=channel(dev,q.target());
        var items = new ArrayList<String>();
        switch (q.command()) {
            case "Catalog":
                for (var entry : dev.path("channels"))
                    if (ch==null || ch==entry) items.add(catalogItem(dev,entry,null));
                return pages(q,"DeviceList",items);
            case "RecordInfo":
                var field = q.fields();
                long start=millis(text(field,"StartTime")), end=millis(text(field,"EndTime"));
                String type=field.path("Type").asText("all");
                if (end<=start || !Set.of("all","time","alarm","manual").contains(type)
                        || q.number("Secrecy",0)!=0 || q.number("IndistinctQuery",0)!=0 || field.has("FilePath"))
                    throw invalid();
                for (var entry : dev.path("channels")) if (ch==null || ch==entry) {
                    for (var clip : device.media().query(text(entry,"channelId"),start,end)) {
                        if (!"all".equals(type) && !type.equals(clip.type())) continue;
                        items.add("<Item>"+tag("DeviceID",text(entry,"gbId"))+tag("Name",text(entry,"name"))
                                +tag("FilePath",clip.id())+tag("StartTime",local(clip.startMillis()))
                                +tag("EndTime",local(clip.endMillis()))+tag("Secrecy",0)+tag("Type",clip.type())+"</Item>");
                        if (items.size()>4096) throw new IllegalStateException("Record list too large");
                    }
                }
                return pages(q,"RecordList",items);
            case "DeviceInfo":
                var info=new DeviceInfo(q.command(),q.sn(),q.target());
                info.setDeviceName(text(ch==null?dev:ch,"name"));
                info.setModel(text(dev,"model"));
                info.setChannel(ch==null?dev.path("channels").size():1);
                info.setManufacturer("lunasaw");
                info.setFirmware("Device Simulator 0.1");
                // The SDK declares CmdType in both DeviceBase and DeviceInfo. Write the envelope once.
                return List.of(q.response(tag("DeviceName",info.getDeviceName())+tag("Result","OK")
                        +tag("Manufacturer",info.getManufacturer())+tag("Model",info.getModel())
                        +tag("Firmware",info.getFirmware())+tag("Channel",info.getChannel())));
            case "DeviceStatus":
                boolean online=ch==null || ch.path("online").asBoolean(), recording=false;
                for (var entry : dev.path("channels")) if (ch==null || ch==entry) {
                    recording |= device.media().recording(text(entry,"channelId"));
                    boolean alarm=false;
                    for (var event : entry.path("alarms"))
                        alarm |= "active".equals(text(event,"state")) || event.path("latched").asBoolean();
                    items.add("<Item>"+tag("DeviceID",text(entry,"gbId"))
                            +tag("DutyStatus",alarm?"ALARM":entry.path("armed").asBoolean()?"ONDUTY":"OFFDUTY")+"</Item>");
                }
                return List.of(q.response(tag("Result","OK")+tag("Online",online?"ONLINE":"OFFLINE")
                        +tag("Status",online?"OK":"ERROR")+tag("Record",recording?"ON":"OFF")
                        +tag("DeviceTime",local(System.currentTimeMillis()))+list("Alarmstatus",items)));
            case "ConfigDownload":
                for (String key : text(q.fields(),"ConfigType").split("/",-1)) {
                    String value = switch (key) {
                        case "BasicParam" -> "<BasicParam>"+tag("Name",text(dev,"name"))
                                +tag("Expiration",dev.path("expiration").asInt())
                                +tag("HeartBeatInterval",dev.path("heartbeatInterval").asInt())
                                +tag("HeartBeatCount",dev.path("heartbeatCount").asInt())+"</BasicParam>";
                        case "VideoRecordPlan" -> plan.read(text(requireChannel(dev,q.target()),"channelId"));
                        default -> throw new UnsupportedOperationException();
                    };
                    items.add(q.response(tag("Result","OK")+value));
                }
                return items;
            case "SDCardStatus":
                var storage=device.media().storage();
                long capacity=storage.path("capacityBytes").asLong();
                if (capacity<=0) return List.of(q.response(tag("SumNum",0)));
                return List.of(q.response(tag("SumNum",1)+list("SDCardStatusInfo",List.of("<Item>"
                        +tag("ID",1)+tag("HddName","Simulator")+tag("Status",storage.path("fault").asBoolean()?"error":"ok")
                        +tag("Capacity",capacity/1048576)+tag("FreeSpace",Math.max(0,capacity-storage.path("usedBytes").asLong())/1048576)
                        +"</Item>"))));
            case "MobilePosition": return positions(dev,q.target(),q.sn());
            case "Alarm": throw new UnsupportedOperationException();
            default: return List.of(q.response(GbPtz.read(q,requireChannel(dev,q.target()).path("ptz"))));
        }
    }

    private List<String> pages(GbXml q,String name,List<String> items) {
        String sum=tag("SumNum",items.size());
        if (items.isEmpty()) return List.of(q.response(sum));
        var batches = new ArrayList<String>();
        var batch = new ArrayList<String>();
        int bytes=0, limit=policy.tcp()?12000:780;
        for (var item : items) {
            int size=item.getBytes(policy.charset).length;
            if (size>limit) throw invalid();
            if (bytes+size>limit) {
                batches.add(q.response(sum+list(name,batch)));
                batch.clear();
                bytes=0;
            }
            batch.add(item);
            bytes+=size;
        }
        batches.add(q.response(sum+list(name,batch)));
        return batches;
    }

    String catalogItem(JsonNode dev,JsonNode ch,String event) {
        String id=text(ch,"gbId");
        String result="<Item>"+tag("DeviceID",id);
        if (event==null || "ADD".equals(event) || "UPDATE".equals(event)) {
            result+=tag("Name",text(ch,"name"))+tag("Manufacturer","lunasaw")+tag("Model",text(dev,"model"))
                    +tag("Owner","Lab")+tag("CivilCode",id.substring(0,6))+tag("Address","Lab")
                    +tag("Parental",0)+tag("ParentID",text(dev,"gbId"))+tag("SafetyWay",0)
                    +tag("RegisterWay",1)+tag("Secrecy",0)+tag("Status",ch.path("online").asBoolean()?"ON":"OFF");
            if ("2022".equals(policy.profile))
                result+="<Info>"+tag("StreamNumberList",text(ch,"sub").isBlank()?"0":"0/1")+"</Info>";
        }
        return result+(event==null?"":tag("Event",event))+"</Item>";
    }

    private String location(JsonNode point) {
        if (!point.hasNonNull("longitude") || !point.hasNonNull("latitude"))
            throw new IllegalStateException("Position unavailable");
        String body=tag("Longitude",point.path("longitude").asDouble())+tag("Latitude",point.path("latitude").asDouble());
        if (point.hasNonNull("speed")) body+=tag("Speed",point.path("speed").asDouble());
        if (point.hasNonNull("direction")) body+=tag("Direction",point.path("direction").asDouble());
        return body;
    }

    private String capture(JsonNode point) { return local(Instant.parse(text(point,"time")).toEpochMilli()); }

    List<String> positions(JsonNode dev,String target,String serial) {
        var requested=channel(dev,target);
        var point=requested!=null && requested.hasNonNull("position")?requested.path("position"):dev.path("position");
        if (!"2022".equals(policy.profile)) {
            String body=tag("Time",capture(point))+location(point);
            return List.of(frame("Notify","MobilePosition",serial,target,body));
        }
        List<String> items=new ArrayList<>();
        if (requested==null) for (var entry:dev.path("channels")) {
            if (!entry.hasNonNull("position")) continue;
            var fix=entry.path("position");
            items.add("<Item>"+tag("DeviceID",text(entry,"gbId"))+tag("CaptureTime",capture(fix))+location(fix)+"</Item>");
        }
        if (items.isEmpty()) items.add("<Item>"+tag("DeviceID",target)+tag("CaptureTime",capture(point))+location(point)+"</Item>");
        String reportTime=tag("Time",local(System.currentTimeMillis()));
        int limit=policy.tcp()?32:3;
        var pages=new ArrayList<String>();
        for (int i=0;i<items.size();i+=limit) {
            var batch=items.subList(i,Math.min(items.size(),i+limit));
            String body=reportTime+tag("SumNum",batch.size())+list("DeviceList",batch);
            pages.add(frame("Notify","MobilePosition",serial,target,body));
        }
        return pages;
    }

    /** Return false for controls with no application-level Response (A.2.3.1). */
    boolean control(GbXml q,JsonNode dev) {
        ObjectNode fields=q.fields();
        JsonNode ch=channel(dev,q.target());
        String local=ch==null?null:text(ch,"channelId");
        if ("DeviceConfig".equals(q.command())) {
            if (fields.size()!=4) throw new UnsupportedOperationException();
            if (fields.has("BasicParam") && !fields.has("VideoRecordPlan") && ch==null) {
                var params=fields.path("BasicParam");
                var args=object();
                if (params.has("Name")) {
                    String name=text(params,"Name");
                    if (name.isBlank() || !policy.charset.newEncoder().canEncode(name)) throw invalid();
                    args.put("name",name);
                }
                if (params.has("Expiration")) args.put("expiration",number(params,"Expiration",-1));
                if (params.has("HeartBeatInterval")) args.put("heartbeatInterval",number(params,"HeartBeatInterval",-1));
                if (params.has("HeartBeatCount")) args.put("heartbeatCount",number(params,"HeartBeatCount",-1));
                if (args.isEmpty() || args.size()!=params.size()) throw invalid();
                device.change(null,"basic",args);
            } else if (fields.has("VideoRecordPlan") && !fields.has("BasicParam")) {
                plan.set(text(requireChannel(dev,q.target()),"channelId"),fields.path("VideoRecordPlan"));
            } else throw new UnsupportedOperationException();
            return true;
        }
        if (!"DeviceControl".equals(q.command())) throw new UnsupportedOperationException();
        var actions=List.of("PTZCmd","RecordCmd","GuardCmd","AlarmCmd","TeleBoot","IFrameCmd","IFameCmd","HomePosition")
                .stream().filter(fields::has).toList();
        if (actions.isEmpty()) throw new UnsupportedOperationException();
        if (actions.size()!=1) throw invalid();
        String action=actions.get(0), value=text(fields,action);
        if ("TeleBoot".equals(action)) {
            if (!"Boot".equals(value) || ch!=null) throw invalid();
            return false; // Initiate the restart only after replying to the accepted transaction.
        }
        if ("GuardCmd".equals(action)) {
            if (!Set.of("SetGuard","ResetGuard").contains(value)) throw invalid();
            device.change(local,"guard",object().put("armed","SetGuard".equals(value)));
            return true;
        }
        if ("AlarmCmd".equals(action)) {
            if (!"ResetAlarm".equals(value)) throw invalid();
            var args=object();
            var info=fields.path("Info");
            if (info.has("AlarmMethod") || info.has("AlarmType")) {
                String method=text(info,"AlarmMethod"), type=text(info,"AlarmType");
                if (!("0".equals(method) && type.isEmpty())) args.put("type",GbEvents.alarmType(method,type));
            }
            device.change(local,"reset",args);
            return true;
        }
        var entry=requireChannel(dev,q.target());
        local=text(entry,"channelId");
        if (!entry.path("online").asBoolean()) throw new IllegalStateException("Channel offline");
        switch (action) {
            case "PTZCmd" -> device.change(local,"ptz",GbPtz.decode(value));
            case "HomePosition" -> {
                var home=fields.path(action);
                int enable=number(home,"Enabled",-1);
                if (enable!=0 && enable!=1) throw invalid();
                device.change(local,"ptz",object().put("action","home").put("enabled",enable==1)
                        .put("resetTime",number(home,"ResetTime",60)).put("presetId",number(home,"PresetIndex",1)));
                // GB/T 28181—2022 9.3.1 e)：看守位控制需另发同 SN 的执行结果。
                return true;
            }
            case "IFrameCmd","IFameCmd" -> {
                if (!"Send".equals(value) || "IFameCmd".equals(action) && !policy.sdk()) throw invalid();
                device.media().keyframe(local);
            }
            case "RecordCmd" -> {
                if (!Set.of("Record","StopRecord").contains(value) || q.number("StreamNumber",0)!=0) throw invalid();
                device.media().record(local,"Record".equals(value));
                return true;
            }
            default -> throw new UnsupportedOperationException();
        }
        return false;
    }
}
