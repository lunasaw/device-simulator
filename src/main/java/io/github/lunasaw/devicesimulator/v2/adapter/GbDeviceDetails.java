package io.github.lunasaw.devicesimulator.v2.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.github.lunasaw.devicesimulator.v2.adapter.LoopbackSipSupport.xmlTag;

/** The same alarm mapping is used for unsolicited alarms, history, and selective reset. */
final class GbDeviceDetails {
    private GbDeviceDetails() {}

    record AlarmCode(String method, String type) {}
    static AlarmCode code(String type) {
        return switch (type) {
            case "MOTION" -> new AlarmCode("5", "2");
            case "TAMPER" -> new AlarmCode("5", "13");
            case "STORAGE" -> new AlarmCode("6", "1");
            case "INPUT" -> new AlarmCode("2", "2");
            default -> new AlarmCode("2", "1");
        };
    }

    static String alarmNotifyXml(String sn, String channelGbId, ObjectNode alarm, Instant occurredAt, String defaultPriority) {
        String type = alarm == null ? "MOTION" : alarm.path("type").asText("MOTION");
        AlarmCode mapped = code(type);
        String priority = alarm == null ? defaultPriority : alarm.path("priority").asText(defaultPriority);
        String timestamp = occurredAt.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        String body = xmlTag("AlarmPriority", priority)
                + xmlTag("AlarmMethod", mapped.method())
                + xmlTag("AlarmTime", timestamp)
                + xmlTag("AlarmDescription", type)
                + "<Info>" + xmlTag("AlarmType", mapped.type()) + "</Info>";
        return LoopbackSipSupport.manscdp("Notify", "Alarm", sn, channelGbId, body);
    }

    static String config(JsonNode config, String section, int expires, int heartbeat) {
        JsonNode main = config.at("/media/main");
        String content = switch (section) {
            case "BASIC", "BasicParam" -> "<BasicParam>" + xmlTag("Name", config.path("name").asText())
                    + xmlTag("Expiration", expires) + xmlTag("HeartBeatInterval", heartbeat) + "</BasicParam>";
            case "VIDEO", "VideoParamAttribute" -> main.isObject() ?
                    "<VideoParamAttribute>" + xmlTag("StreamNumber", 0)
                            + xmlTag("VideoFormat", main.path("codec").asText())
                            + xmlTag("Resolution", main.path("width").asInt() + "x" + main.path("height").asInt())
                            + xmlTag("FrameRate", main.path("fps").asInt())
                            + xmlTag("VideoBitRate", main.path("bitrateKbps").asInt())
                            + "</VideoParamAttribute>" : "";
            case "AUDIO", "AudioParam" -> {
                String mode = config.at("/media/audio").asText("NONE");
                boolean enabled = !"NONE".equals(mode) && !"DISABLED".equals(mode);
                yield "<AudioParam>" + xmlTag("AudioEnable", enabled ? 1 : 0)
                        + (enabled ? xmlTag("AudioFormat", "PCMA") + xmlTag("SampleRate", 8000)
                        + xmlTag("Channels", 1) : "") + "</AudioParam>";
            }
            default -> "";
        };
        return xmlTag("Result", content.isEmpty() ? "ERROR" : "OK") + content;
    }

    private static boolean matches(JsonNode alarm, Map<String, String> fields) {
        var code = code(alarm.path("type").asText());
        String method = fields.getOrDefault("AlarmMethod", "0");
        String type = fields.getOrDefault("AlarmType", "0");
        return ("0".equals(method) || method.equals(code.method())) && ("0".equals(type) || type.equals(code.type()));
    }

    static Set<String> resetTargets(List<ObjectNode> alarms, Map<String, String> fields) {
        return alarms.stream().filter(alarm -> "ACTIVE".equals(alarm.path("state").asText()) && matches(alarm, fields))
                .map(alarm -> alarm.path("alarmId").asText()).collect(Collectors.toSet());
    }

    static String alarmHistory(List<ObjectNode> alarms, Map<String, String> fields, String channelCode,
                               GbRecordingWindow window) {
        Instant from = Instant.parse(window.start()), end = Instant.parse(window.end());
        StringBuilder items = new StringBuilder();
        int count = 0;
        for (var alarm : alarms) {
            String timestamp = alarm.path("triggeredAt").asText(alarm.path("changedAt").asText());
            Instant when = Instant.parse(timestamp);
            if (when.isBefore(from) || when.isAfter(end) || !matches(alarm, fields)) continue;
            String priority = alarm.path("priority").asText("2");
            if (priority.compareTo(fields.getOrDefault("StartAlarmPriority", "1")) < 0 ||
                    priority.compareTo(fields.getOrDefault("EndAlarmPriority", "4")) > 0) continue;
            var type = alarm.path("type").asText();
            var code = code(type);
            items.append("<Item>").append(xmlTag("DeviceID", channelCode))
                    .append(xmlTag("AlarmPriority", priority)).append(xmlTag("AlarmMethod", code.method()))
                    .append(xmlTag("AlarmTime", window.format(timestamp))).append(xmlTag("AlarmDescription", type))
                    .append(xmlTag("AlarmType", code.type())).append(xmlTag("AlarmStatus", alarm.path("state").asText()))
                    .append("</Item>");
            count++;
        }
        return xmlTag("Result", "OK") + xmlTag("SumNum", count)
                + "<AlarmList Num=\"" + count + "\">" + items + "</AlarmList>";
    }
}
