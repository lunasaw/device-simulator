package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static io.github.lunasaw.devicesimulator.gb.GbXml.text;

/** Boot-scoped alarm edges. The optional SDK owns the wire format, filtering and pagination. */
final class GbAlarmHistory {
    private static final String PACKAGE = "io.github.lunasaw.gb28181.common.history.";
    private final Constructor<?> item;
    private final Method answer;
    private final int capacity;
    private final ArrayDeque<Sample> records = new ArrayDeque<>();
    private long sequence;
    private Instant evictedThrough;

    private record Sample(long id, String channel, Instant time, int priority, int method, int type, String state) {}

    GbAlarmHistory() {
        try {
            Class<?> model = Class.forName(PACKAGE + "AlarmHistory");
            if (!"sip-proxy-1".equals(model.getField("DIALECT").get(null))) throw new IllegalArgumentException();
            capacity = model.getField("MAX_ITEMS").getInt(null);
            if (capacity != 256) throw new IllegalArgumentException();
            item = Class.forName(PACKAGE + "AlarmHistory$Item").getConstructor(
                    long.class, String.class, Instant.class, int.class, int.class, int.class, String.class);
            answer = Class.forName(PACKAGE + "AlarmHistoryXml").getMethod(
                    "answer", String.class, String.class, List.class, Instant.class);
        } catch (ReflectiveOperationException | LinkageError | IllegalArgumentException missing) {
            throw new IllegalArgumentException("GB alarmHistory requires Sip-Proxy AlarmHistory sip-proxy-1");
        }
    }

    // The owner calls once per armed transition, even between registrations. Reset only changes the latch.
    synchronized void append(JsonNode device, String channel, String kind) {
        for (var c : device.path("channels")) {
            if (!channel.equals(text(c,"channelId")) || !c.path("armed").asBoolean()) continue;
            for (var event : c.path("alarms")) {
                if (!kind.equals("alarm:" + text(event,"type"))) continue;
                var code = GbEvents.alarmCode(text(event,"type"));
                Instant when = Instant.parse(text(event,"time"));
                if (records.size() == capacity) {
                    Instant removed = records.removeFirst().time;
                    if (evictedThrough == null || removed.isAfter(evictedThrough)) evictedThrough = removed;
                }
                records.addLast(new Sample(++sequence, text(c,"gbId"), when, event.path("priority").asInt(1),
                        Integer.parseInt(code.method()), Integer.parseInt(code.type()), text(event,"state")));
                return;
            }
        }
    }

    synchronized void metrics(ObjectNode out) {
        out.put("alarmHistorySize", records.size()).put("alarmHistoryEvicted", sequence - records.size());
    }

    List<String> query(String xml, String owner) {
        List<Sample> frozen;
        Instant cutoff;
        synchronized (this) {
            frozen = List.copyOf(records);
            cutoff = evictedThrough;
        }
        try {
            var items = new ArrayList<>(frozen.size());
            for (var sample : frozen) {
                items.add(item.newInstance(sample.id, sample.channel, sample.time, sample.priority,
                        sample.method, sample.type, sample.state));
            }
            Object pages = answer.invoke(null, xml, owner, items, cutoff);
            if (!(pages instanceof List<?> list) || list.isEmpty()) throw new IllegalStateException();
            return list.stream().map(String.class::cast).toList();
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof IllegalArgumentException) throw GbXml.invalid();
            throw new IllegalStateException("History unavailable");
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("History codec unavailable");
        }
    }
}
