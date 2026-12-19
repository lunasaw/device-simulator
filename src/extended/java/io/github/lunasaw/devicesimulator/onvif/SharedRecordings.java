package io.github.lunasaw.devicesimulator.onvif;

import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;
import io.github.lunasaw.devicesimulator.media.DeviceMedia.Clip;
import io.github.lunasaw.onvif.server.RecordingProvider;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** No secondary archive, timer, or writer. The boot capability fences every access. */
public final class SharedRecordings implements RecordingProvider {
    private final DevicePort device;

    public SharedRecordings(DevicePort device) {
        this.device=device;
    }

    private record Camera(String device,String channel) {
        String token(String type,String id) {
            String identity=device+"/"+channel+"/"+type+"/"+id;
            return type+"-"+UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        }
        Recording describe(DeviceMedia.Coverage range) {
            var clips=range.clips();
            Clip first=clips.get(0), last=clips.get(clips.size()-1);
            return new Recording(token("recording",range.key()),token("track",range.key()),
                    "urn:device-simulator:"+device+":"+channel,channel,first.type()+" video "+channel,
                    Instant.ofEpochMilli(first.startMillis()),Instant.ofEpochMilli(last.endMillis()));
        }
        Job describe(DeviceMedia.ManualJob task) {
            var state=task.failed()?State.Error : task.sealing()?State.PartiallyActive :
                    !task.enabled()?State.Idle : task.writing()?State.Active:State.PartiallyActive;
            return new Job(token("job","manual"),token("recording",task.target()),task.enabled(),state);
        }
    }

    private List<Camera> cameras() {
        var snapshot=device.snapshot();
        var result=new ArrayList<Camera>();
        String id=snapshot.required("deviceId").asText();
        for(var row:snapshot.required("channels"))
            result.add(new Camera(id,row.required("channelId").asText()));
        return result;
    }

    @Override public List<Recording> recordings() {
        var result=new ArrayList<Recording>();
        var media=device.media();
        for(var camera:cameras())
            for(var range:media.continuous(camera.channel)) result.add(camera.describe(range));
        return List.copyOf(result);
    }

    @Override public URI replay(Recording expected) {
        var media=device.media();
        for(var camera:cameras()) {
            if(!camera.channel.equals(expected.name())) continue;
            for(var range:media.continuous(camera.channel)) {
                if(expected.equals(camera.describe(range)))
                    return URI.create(media.rtspRecording(camera.channel,range,expected.trackToken()));
            }
        }
        throw new IllegalArgumentException("recording no longer available");
    }

    @Override public List<Job> jobs() {
        var media=device.media();
        if(media.storage().path("capacityBytes").asLong()<=0) return List.of();
        return cameras().stream().map(camera->camera.describe(media.manualJob(camera.channel))).toList();
    }

    @Override public void setMode(Job expected,boolean active) {
        var media=device.media();
        for(var camera:cameras()) {
            if(!camera.token("job","manual").equals(expected.token())) continue;
            var job=media.manualJob(camera.channel);
            if(!camera.token("recording",job.target()).equals(expected.recordingToken()))
                throw new IllegalArgumentException("stale recording target");
            media.manualMode(camera.channel,job.target(),active);
            return;
        }
        throw new IllegalArgumentException("unknown recording job");
    }
}
