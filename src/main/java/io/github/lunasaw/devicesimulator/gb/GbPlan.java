package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import java.time.*;
import java.util.*;
import java.util.function.LongSupplier;
import static io.github.lunasaw.devicesimulator.gb.GbXml.*;

/** A.2.1.15 weekly timer. Hand only the next UTC interval to the single recording writer. */
final class GbPlan {
    private record Slot(int day,LocalTime start,LocalTime stop) {}
    private record Plan(ObjectNode config,String response,List<Slot> slots,long end) {}
    private static ObjectNode disabled() {
        return object().put("RecordEnable",0).put("RecordScheduleSumNum",0).put("StreamNumber",0);
    }
    private final DevicePort device;
    private final ZoneId zone;
    private final Map<String,Plan> plans=new HashMap<>();
    volatile long failures;
    private final LongSupplier clock;
    GbPlan(DevicePort device,ZoneId zone) { this(device,zone,System::currentTimeMillis); }
    GbPlan(DevicePort device,ZoneId zone,LongSupplier clock) {
        this.device=device;
        this.zone=zone;
        this.clock=clock;
    }

    private static LocalTime time(JsonNode segment,String prefix) {
        return LocalTime.of(number(segment,prefix+"Hour",-1),number(segment,prefix+"Min",-1),number(segment,prefix+"Sec",-1));
    }

    private static String fields(String prefix,LocalTime time) {
        return tag(prefix+"Hour",time.getHour())+tag(prefix+"Min",time.getMinute())+tag(prefix+"Sec",time.getSecond());
    }

    private static void saveTime(ObjectNode entry,String prefix,LocalTime value) {
        entry.put(prefix+"Hour",value.getHour()).put(prefix+"Min",value.getMinute()).put(prefix+"Sec",value.getSecond());
    }

    synchronized void restore(JsonNode snapshot) {
        for (var ch:snapshot.path("channels")) if (ch.has("plan"))
            apply(text(ch,"channelId"),ch.path("plan"),false);
    }

    synchronized void set(String channel,JsonNode spec) { apply(channel,spec,true); }

    private void apply(String channel,JsonNode spec,boolean persist) {
        int enabled=number(spec,"RecordEnable",-1), days=number(spec,"RecordScheduleSumNum",0);
        if (days!=spec.path("RecordSchedule").size() || days>7 || number(spec,"StreamNumber",0)!=0) throw invalid();
        if (enabled==0) {
            replace(channel,disabled(),0,0,persist);
            plans.remove(channel);
            return;
        }
        if (enabled!=1 || days==0) throw invalid();
        var config=disabled().put("RecordEnable",1).put("RecordScheduleSumNum",days);
        var slots=new ArrayList<Slot>();
        var used=new BitSet(604800);
        var weekdays=new HashSet<Integer>();
        var xml=new StringBuilder("<VideoRecordPlan>"+tag("RecordEnable",1)+tag("RecordScheduleSumNum",days));
        for (var day : spec.path("RecordSchedule")) {
            int n=number(day,"WeekDayNum",-1), parts=number(day,"TimeSegmentSumNum",-1);
            if (n<1 || n>7 || !weekdays.add(n) || parts<1 || parts>8 || parts!=day.path("TimeSegment").size()) throw invalid();
            var dayNode=config.withArray("RecordSchedule").addObject().put("WeekDayNum",n).put("TimeSegmentSumNum",parts);
            xml.append("<RecordSchedule>").append(tag("WeekDayNum",n)).append(tag("TimeSegmentSumNum",parts));
            for (var segment : day.path("TimeSegment")) {
                var start=time(segment,"Start");
                var end=time(segment,"Stop");
                if (start.equals(end)) throw invalid();
                int a=(n-1)*86400+start.toSecondOfDay(), b=(n-1)*86400+end.toSecondOfDay();
                if (b<a) b+=86400;
                for (int i=a;i<b;i++) {
                    if (used.get(i%604800)) throw invalid();
                    used.set(i%604800);
                }
                slots.add(new Slot(n,start,end));
                var interval=dayNode.withArray("TimeSegment").addObject();
                saveTime(interval,"Start",start);
                saveTime(interval,"Stop",end);
                xml.append("<TimeSegment>").append(fields("Start",start)).append(fields("Stop",end)).append("</TimeSegment>");
            }
            xml.append("</RecordSchedule>");
        }
        xml.append(tag("StreamNumber",0)).append("</VideoRecordPlan>");
        schedule(channel,new Plan(config,xml.toString(),slots,0),persist);
    }

    private void replace(String channel,ObjectNode config,long from,long to,boolean persist) {
        var media=device.media();
        if (persist) device.change(channel,"plan",config.deepCopy());
        try {
            media.schedule(channel,from,to);
        } catch (RuntimeException rejected) {
            // The media scheduler validates before removing the previous job. Restore its saved config too.
            if (persist) {
                var old=plans.get(channel);
                device.change(channel,"plan",old==null?disabled():old.config.deepCopy());
            }
            throw rejected;
        }
    }

    private void schedule(String channel,Plan plan,boolean persist) {
        long now=clock.getAsLong();
        var today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long first=Long.MAX_VALUE,last=0;
        for (int day=-1;day<=7;day++) {
            var date=today.plusDays(day);
            for (var slot:plan.slots) if (slot.day==date.getDayOfWeek().getValue()) {
                var start=date.atTime(slot.start);
                var stop=date.atTime(slot.stop);
                if (stop.isBefore(start)) stop=stop.plusDays(1);
                if (zone.getRules().getValidOffsets(start).size()!=1 || zone.getRules().getValidOffsets(stop).size()!=1)
                    throw invalid();
                long from=start.atZone(zone).toInstant().toEpochMilli(), to=stop.atZone(zone).toInstant().toEpochMilli();
                if (from<first && to>now) { first=from; last=to; }
            }
        }
        replace(channel,plan.config,first,last,persist);
        plans.put(channel,new Plan(plan.config,plan.response,plan.slots,last));
    }

    synchronized void advance() {
        if (plans.isEmpty()) return;
        for (String channel : List.copyOf(plans.keySet())) {
            Plan value=plans.get(channel);
            if (value.end>clock.getAsLong()) continue;
            try { schedule(channel,value,false); }
            catch (RuntimeException error) {
                failures++;
                plans.put(channel,new Plan(value.config,value.response,value.slots,clock.getAsLong()+5000));
            }
        }
    }

    synchronized String read(String channel) {
        Plan value=plans.get(channel);
        return value==null ? "<VideoRecordPlan>"+tag("RecordEnable",0)+tag("RecordScheduleSumNum",0)
                +tag("StreamNumber",0)+"</VideoRecordPlan>" : value.response;
    }
}
