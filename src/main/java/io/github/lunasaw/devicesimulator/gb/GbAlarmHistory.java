package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.lunasaw.gb28181.common.history.AlarmHistory;
import io.github.lunasaw.gb28181.common.history.AlarmHistoryXml;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;

import static io.github.lunasaw.devicesimulator.gb.GbXml.text;

/** Boot-scoped alarm edges. The SDK owns the wire format, filtering and pagination. */
final class GbAlarmHistory {
    private final ArrayDeque<AlarmHistory.Item> records = new ArrayDeque<>();
    private long sequence;
    private Instant evictedThrough;

    // The owner calls once per armed transition, even between registrations. Reset only changes the latch.
    synchronized void append(JsonNode device, String channel, String kind) {
        for (var c : device.path("channels")) {
            if (!channel.equals(text(c,"channelId")) || !c.path("armed").asBoolean()) continue;
            for (var event : c.path("alarms")) {
                if (!kind.equals("alarm:" + text(event,"type"))) continue;
                var code = GbEvents.alarmCode(text(event,"type"));
                Instant when = Instant.parse(text(event,"time"));
                var record = new AlarmHistory.Item(sequence+1, text(c,"gbId"), when, event.path("priority").asInt(1),
                        Integer.parseInt(code.method()), Integer.parseInt(code.type()), text(event,"state"));
                if (records.size() == AlarmHistory.MAX_ITEMS) {
                    Instant removed = records.removeFirst().time();
                    if (evictedThrough == null || removed.isAfter(evictedThrough)) evictedThrough = removed;
                }
                records.addLast(record);
                sequence++;
                return;
            }
        }
    }

    synchronized void metrics(ObjectNode out) {
        out.put("alarmHistorySize", records.size()).put("alarmHistoryEvicted", sequence - records.size());
    }

    List<String> query(String xml, String owner) {
        List<AlarmHistory.Item> frozen;
        Instant cutoff;
        synchronized (this) {
            frozen = List.copyOf(records);
            cutoff = evictedThrough;
        }
        try {
            return AlarmHistoryXml.answer(xml, owner, frozen, cutoff);
        } catch (IllegalArgumentException invalid) {
            throw GbXml.invalid();
        }
    }
}
