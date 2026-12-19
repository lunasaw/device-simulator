package io.github.lunasaw.devicesimulator.onvif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.core.Inputs;
import io.github.lunasaw.onvif.server.EventSource;
import io.github.lunasaw.onvif.server.PtzPort;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.github.lunasaw.devicesimulator.core.Inputs.obj;

/** One boot's SDK control and event adapters. No independent head, preset or alarm store. */
public final class SharedControls implements PtzPort, EventSource {
    private final DevicePort device;
    private final String first;
    private final AtomicReference<Consumer<List<State>>> sink = new AtomicReference<>();

    public SharedControls(DevicePort device, String firstChannel) {
        this.device = device;
        this.first = firstChannel;
    }

    @Override public List<String> heads() {
        var heads = new ArrayList<String>();
        for (var channel : device.snapshot().path("channels"))
            heads.add(channel.required("channelId").asText());
        return List.copyOf(heads);
    }

    @Override public String head(String profile) {
        for (String key : heads()) {
            String prefix = first.equals(key) ? "" : key + "_";
            if ((prefix + "main").equals(profile) || (prefix + "sub").equals(profile)) return key;
        }
        throw new IllegalArgumentException("Unknown PTZ profile");
    }

    private static Position position(JsonNode pose) {
        return new Position(pose.required("pan").asDouble(), pose.required("tilt").asDouble(), pose.required("zoom").asDouble());
    }

    @Override public Status status(String head) {
        var pose = device.ptz(head);
        return new Status(position(pose), pose.path("panTiltMoving").asBoolean(), pose.path("zoomMoving").asBoolean());
    }

    private void command(String head, ObjectNode args) {
        try {
            device.change(head, "ptz", args);
        } catch (Inputs.Problem e) {
            if (e.status >= 409) throw new IllegalStateException("PTZ command conflicted");
            throw e;
        }
    }

    @Override public void move(String head, Mode mode, Double pan, Double tilt, Double zoom, Duration timeout) {
        ObjectNode args = obj().put("action", switch (mode) {
            case ABSOLUTE -> "absolute";
            case RELATIVE -> "relative";
            case CONTINUOUS -> "continuous";
        });
        if (pan != null) args.put("pan", pan);
        if (tilt != null) args.put("tilt", tilt);
        if (zoom != null) args.put("zoom", zoom);
        if (mode == Mode.CONTINUOUS) args.put("timeoutNanos", timeout.toNanos());
        command(head, args);
    }

    @Override public void stop(String head, boolean panTilt, boolean zoom) {
        command(head, obj().put("action", "stopAxes").put("panTilt", panTilt).put("zoom", zoom));
    }

    @Override public int maximumPresets() { return 255; }

    @Override public List<Preset> presets(String head) {
        List<Preset> result = new ArrayList<>();
        for (var preset : device.ptz(head).path("presets")) {
            String token = preset.path("token").asText("gb-" + preset.required("presetId").asInt());
            result.add(new Preset(token, preset.required("name").asText(), position(preset)));
        }
        return List.copyOf(result);
    }

    @Override public String setPreset(String head, String token, String name) {
        var args = obj().put("action", "presetSet").put("name", name).put("presetToken", token);
        command(head, args);
        return args.required("assignedToken").asText();
    }

    @Override public void gotoPreset(String head, String token) {
        command(head, obj().put("action", "presetGoto").put("presetToken", token));
    }

    @Override public void removePreset(String head, String token) {
        command(head, obj().put("action", "presetDelete").put("presetToken", token));
    }

    @Override public Runnable attach(Consumer<List<State>> receiver) {
        if (!sink.compareAndSet(null, receiver)) throw new IllegalStateException("Duplicate event listener");
        try {
            receiver.accept(properties());
            return () -> sink.compareAndSet(receiver, null);
        } catch (RuntimeException failure) {
            sink.compareAndSet(receiver, null);
            throw failure;
        }
    }

    /** Called in the device's serialized change notification, before a subsequent mutation. */
    public void changed(String kind, String channelId) {
        if (!Set.of("alarm", "channel", "guard").contains(kind)) return;
        var receiver = sink.get();
        if (receiver != null) receiver.accept(properties());
    }

    private List<State> properties() {
        List<State> values = new ArrayList<>();
        Instant now = Instant.now();
        for (var channel : device.snapshot().path("channels")) {
            String source = channel.required("channelId").asText();
            var alarms = new java.util.EnumMap<Topic, JsonNode>(Topic.class);
            for (var alarm : channel.path("alarms")) {
                Topic topic = switch (alarm.path("type").asText()) {
                    case "motion" -> Topic.MOTION;
                    case "tamper" -> Topic.TAMPER;
                    case "video-loss" -> Topic.VIDEO_LOSS;
                    case "storage" -> Topic.STORAGE;
                    default -> null;
                };
                if (topic != null) alarms.put(topic, alarm);
            }
            for (Topic topic : Topic.values()) {
                var alarm = alarms.get(topic);
                boolean offline = topic == Topic.VIDEO_LOSS && !channel.path("online").asBoolean();
                boolean active = alarm != null && "active".equals(alarm.path("state").asText());
                boolean armed = channel.path("armed").asBoolean();
                values.add(new State(source, topic, offline || (active && armed),
                    alarm == null || offline || !armed ? now : Instant.parse(alarm.required("time").asText()),
                    alarm == null || offline ? "" : alarm.path("eventId").asText()));
            }
        }
        return List.copyOf(values);
    }
}
