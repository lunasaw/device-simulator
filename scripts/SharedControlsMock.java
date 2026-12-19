package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.onvif.SharedControls;
import io.github.lunasaw.onvif.server.EventSource;
import io.github.lunasaw.onvif.server.PtzPort;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** In-memory DevicePort contract. No device listener, persisted files, media or signalling. */
public final class SharedControlsMock {
    private static final class Device implements DevicePort {
        final ObjectNode device = obj();
        final AtomicLong now = new AtomicLong();
        final Map<String,CameraHead> heads = new HashMap<>();
        final Map<String,ObjectNode> saved = new HashMap<>();
        boolean stale;
        boolean rejectSave;

        Device() {
            add("C1");
            add("C2");
        }

        void add(String id) {
            device.withArray("channels").addObject().put("channelId",id).put("online",true)
                .put("armed",true).putArray("alarms");
            heads.put(id,new CameraHead(obj(),now::get));
        }

        void restore() {
            heads.replaceAll((id,head) -> {
                ObjectNode spec = obj();
                if (saved.containsKey(id)) spec.set("ptzConfig",saved.get(id));
                return new CameraHead(spec,now::get);
            });
        }

        ObjectNode channel(String id) { return Inputs.find(device.path("channels"),"channelId",id); }
        @Override public ObjectNode snapshot() {
            if (stale) throw new IllegalStateException("retired boot");
            heads.forEach((id,head) -> {
                head.tick(now.get());
                channel(id).set("ptz",head.snapshot());
            });
            return device.deepCopy();
        }
        @Override public void change(String id,String op,ObjectNode args) {
            if (stale) throw new IllegalStateException("retired boot");
            require(op.equals("ptz"), "command dispatch");
            heads.get(id).command(args,config -> {
                if (rejectSave) throw new IllegalStateException("mock commit refused");
                saved.put(id,config.deepCopy());
            });
        }
        @Override public DeviceMedia media() { throw new AssertionError("media not used"); }
        @Override public void reboot() { throw new AssertionError("reboot not used"); }
    }

    private static void require(boolean condition,String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void reject(Class<? extends RuntimeException> type,Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            if (type.isInstance(failure)) return;
            throw failure;
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    private static void profiles() {
        Device device = new Device();
        SharedControls ctrl = new SharedControls(device,"C2");
        require(ctrl.head("main").equals("C2") && ctrl.head("sub").equals("C2"),"selected channel aliases");
        require(ctrl.head("C1_main").equals("C1"),"second channel");
        reject(IllegalArgumentException.class, () -> ctrl.head("C2_main"));
        device.add("C3");
        require(ctrl.heads().equals(List.of("C1","C2","C3")) && ctrl.head("C3_sub").equals("C3"),"added channel");
        device.stale=true;
        reject(IllegalStateException.class, () -> ctrl.stop("C1",true,true));
        reject(IllegalStateException.class, () -> ctrl.status("C1"));
    }

    private static void sharedMotion() {
        Device device = new Device();
        SharedControls ctrl = new SharedControls(device,"C1");
        // Same command payload as the GB adapter after parsing, without a SIP transaction.
        device.change("C1","ptz",obj().put("action","move").put("pan",.25).put("zoom",.5));
        device.now.addAndGet(1_000_000_000L);
        var before = ctrl.status(ctrl.head("sub"));
        require(before.position().pan()==.25 && before.position().zoom()==.5,"domain movement visible to PTZ");
        ctrl.stop("C1",true,false);
        require(!ctrl.status("C1").panTiltMoving() && ctrl.status("C1").zoomMoving(),"partial stop");
        ctrl.move("C1",PtzPort.Mode.CONTINUOUS,-.5,0d,null,Duration.ofMillis(250));
        reject(IllegalStateException.class, () -> ctrl.setPreset("C1","","blocked"));
        device.now.addAndGet(500_000_000L);
        var current = ctrl.status("C1");
        require(!current.panTiltMoving() && current.zoomMoving() && current.position().pan()==.125
            && current.position().zoom()==.75,"axis deadline and omitted zoom");
        ctrl.move("C1",PtzPort.Mode.CONTINUOUS,null,null,0d,Duration.ofSeconds(2));
        require(!ctrl.status("C1").zoomMoving(),"explicit zero stops");
        ctrl.move("C1",PtzPort.Mode.ABSOLUTE,.5,-.5,.25,Duration.ZERO);
        ctrl.move("C1",PtzPort.Mode.RELATIVE,.25,.25,null,Duration.ZERO);
        require(device.ptz("C1").path("pan").asDouble()==.75 && device.ptz("C1").path("zoom").asDouble()==.25,
            "PTZ position visible to domain");
        require(device.ptz("C2").path("pan").asDouble()==0, "other channel independent");
        reject(IllegalArgumentException.class, () -> ctrl.move("C1",PtzPort.Mode.ABSOLUTE,.2,.3,1.1,Duration.ZERO));
        require(ctrl.status("C1").position().pan()==.75,"invalid command atomicity");
    }

    private static void mapping() {
        Device device = new Device();
        SharedControls ctrl = new SharedControls(device,"C1");
        ctrl.move("C1",PtzPort.Mode.ABSOLUTE,.5,-.5,.25,Duration.ZERO);
        String token = ctrl.setPreset("C1","","one");
        require(device.ptz("C1").path("presets").get(0).path("presetId").asInt()==1,"numeric ID allocated");
        ctrl.move("C1",PtzPort.Mode.ABSOLUTE,.1,.2,.3,Duration.ZERO);
        device.change("C1","ptz",obj().put("action","presetGoto").put("presetId",1));
        require(ctrl.status("C1").position().pan()==.5,"numeric recall");
        device.change("C1","ptz",obj().put("action","presetSet").put("presetId",7));
        String seven = ctrl.presets("C1").stream().filter(p -> !p.token().equals(token)).findFirst().orElseThrow().token();
        require(ctrl.setPreset("C1",seven,"seven").equals(seven),"update keeps token");
        device.rejectSave=true;
        reject(IllegalStateException.class, () -> ctrl.removePreset("C1",token));
        require(ctrl.presets("C1").size()==2,"commit refusal must roll back");
        device.rejectSave=false;
        device.restore();
        require(ctrl.status("C1").position().pan()==0 && ctrl.presets("C1").size()==2,"restore durable values only");
        ctrl.gotoPreset("C1",seven);
        require(ctrl.status("C1").position().pan()==.5,"opaque recall");
        reject(IllegalArgumentException.class, () -> ctrl.gotoPreset("C2",seven));
        ctrl.removePreset("C1",token);
        require(!ctrl.setPreset("C1","","new").equals(token),"retired token not reused");
        reject(IllegalArgumentException.class, () -> ctrl.gotoPreset("C1",token));
    }

    private static void alarms() {
        Device device = new Device();
        SharedControls ctrl = new SharedControls(device,"C1");
        List<List<EventSource.State>> snapshots = new ArrayList<>();
        Runnable detach = ctrl.attach(snapshots::add);
        require(snapshots.get(0).size()==8 && snapshots.get(0).stream().noneMatch(EventSource.State::active),
            "four properties on each channel");
        String utc="2026-01-01T12:34:56Z";
        var row = device.channel("C1").withArray("alarms").addObject().put("type","motion").put("state","active")
            .put("eventId","alarm-1").put("time",utc);
        ctrl.changed("alarm","C1");
        List<EventSource.State> active = snapshots.get(1).stream().filter(EventSource.State::active).toList();
        require(active.equals(List.of(new EventSource.State("C1",EventSource.Topic.MOTION,true,Instant.parse(utc),"alarm-1"))),
            "channel, UTC and event identity");
        device.channel("C1").put("armed",false);
        ctrl.changed("guard","C1");
        require(snapshots.get(2).stream().noneMatch(EventSource.State::active),"disarm");
        device.channel("C1").put("armed",true);
        ctrl.changed("guard","C1");
        require(snapshots.get(3).stream().anyMatch(EventSource.State::active),"re-arm");
        row.put("state","cleared");
        ctrl.changed("alarm","C1");
        require(snapshots.get(4).stream().noneMatch(EventSource.State::active),"recovery");
        device.channel("C2").put("online",false);
        ctrl.changed("channel","C2");
        require(snapshots.get(5).stream().anyMatch(s -> s.active() && s.source().equals("C2")
            && s.topic()==EventSource.Topic.VIDEO_LOSS),"offline video loss");
        detach.run();
        ctrl.changed("channel","C2");
        require(snapshots.size()==6,"detach");
    }

    public static void main(String[] args) {
        profiles();
        sharedMotion();
        mapping();
        alarms();
        System.out.println("{\"mock\":true,\"cases\":[\"profiles\",\"sharedMotion\",\"mapping\",\"alarms\"],\"failed\":0,\"skipped\":0}");
    }
}
