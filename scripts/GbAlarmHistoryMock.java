package io.github.lunasaw.devicesimulator.gb;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.gb28181.common.history.AlarmHistory;
import io.github.lunasaw.gb28181.common.history.AlarmHistoryXml;

import java.time.Instant;
import java.util.List;
import java.util.Properties;

/** Offline extension contract. No SIP engine, network peer, service or HTTP fixtures. */
public final class GbAlarmHistoryMock {
    private static final String OWNER = "34020000001320000007";
    private static final String FIRST = "34020000001310000007";
    private static final String SECOND = "34020000001310000008";
    private static final Instant START = Instant.parse("2026-12-19T00:00:00Z");

    private static GbSettings settings(String mode) {
        var properties = new Properties();
        properties.setProperty("gb.lab.port", "5060");
        if (mode != null) properties.setProperty("gb.lab.alarmHistory", mode);
        return new GbSettings(properties, "lab");
    }

    private static void check(boolean ok, String contract) {
        if (!ok) throw new AssertionError(contract);
    }

    private static void rejects(Class<? extends RuntimeException> expected, Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException ex) {
            if (expected.isInstance(ex)) return;
            throw ex;
        }
        throw new AssertionError("expected " + expected.getSimpleName());
    }

    public static void main(String[] args) {
        check(settings(null).history == null, "opt-in only");
        rejects(IllegalArgumentException.class, () -> settings("yes"));
        if (args.length == 1 && "--no-sdk".equals(args[0])) {
            rejects(IllegalArgumentException.class, () -> settings("true"));
            System.out.println("PASS GB-EVENT-010 baseline without candidate SDK");
        } else {
            check(args.length == 0, "unexpected arguments");
            Extended.run();
            System.out.println("PASS\tGB-EVENT-010\t验证告警历史的时间窗、方式过滤、分页、绑定隔离、越界及 256 条保留上限");
        }
    }

    // Keep the baseline run free of linkage to the optional SDK.
    private static final class Extended {
        private static final ObjectNode device = GbXml.object().put("gbId", OWNER);
        private static final ObjectNode first = channel("C1", FIRST);
        private static final ObjectNode second = channel("C2", SECOND);

        private static ObjectNode channel(String local, String gbId) {
            var c = device.withArray("channels").addObject();
            c.put("channelId", local).put("gbId", gbId).put("armed", true).putArray("alarms");
            return c;
        }

        private static void edge(GbAlarmHistory log, ObjectNode channel, String kind, String state, int offset) {
            var alarms = channel.withArray("alarms");
            var changed = GbXml.object().put("type", kind).put("state", state).put("time", START.plusSeconds(offset).toString());
            for (int i = 0; i < alarms.size(); i++) {
                if (kind.equals(alarms.get(i).path("type").asText())) {
                    alarms.remove(i);
                    break;
                }
            }
            alarms.add(changed);
            log.append(device, channel.path("channelId").asText(), "alarm:" + kind);
        }

        private static AlarmHistory.Query query(String target, String methods, int type, int start, int end) {
            return new AlarmHistory.Query("701", target, START.plusSeconds(start), START.plusSeconds(end), 1, 4, methods, type);
        }

        private static List<AlarmHistory.Item> collect(GbAlarmHistory history, AlarmHistory.Query query) {
            var frozen = device.deepCopy();
            var pages = history.query(AlarmHistoryXml.write(query), OWNER);
            var collector = new AlarmHistory.Collector(OWNER, query);
            AlarmHistory.Result result = null;
            for (String xml : pages) {
                check(xml.startsWith("<Response>") && !xml.contains("Notify"), "no live alarm");
                check(result == null, "unexpected trailing page");
                result = collector.accept(AlarmHistoryXml.readPage(xml));
            }
            check(result != null, "incomplete dataset");
            check(device.equals(frozen), "history changed physical state");
            return result.items();
        }

        static void run() {
            var policy = settings("true");
            var log = policy.history;
            var other = settings("true").history;
            var all = query(OWNER, "0", 0, 0, 1000);
            var legacy = new GbXml("Query", "Alarm", "701", OWNER, GbXml.object());
            rejects(UnsupportedOperationException.class, () -> new GbCommands(null, policy, null).query(legacy, device));
            rejects(GbCommands.Missing.class, () -> GbCommands.channel(device, "34020000001310000009"));
            check(collect(log, all).isEmpty(), "empty at boot");
            edge(log, first, "motion", "active", 0);
            edge(log, second, "storage", "active", 1);
            edge(log, first, "tamper", "active", 2);
            edge(log, first, "motion", "cleared", 3);
            first.put("armed", false);
            edge(log, first, "video-loss", "active", 4);
            first.put("armed", true);
            check(collect(other, all).isEmpty(), "independent binding");
            var captured = collect(log, all);
            check(captured.size() == 4 && captured.get(1).method() == 6 && captured.get(2).type() == 13,
                    "one record per armed edge across two pages");
            var motion = collect(log, query(FIRST, "5", 2, 0, 4));
            check(motion.size() == 2 && motion.get(0).state().equals("active") && motion.get(1).state().equals("cleared"),
                    "motion and recovery");
            check(collect(log, query(FIRST, "5", 2, 0, 3)).equals(List.of(motion.get(0))), "exclusive end");
            check(collect(log, query(SECOND, "5", 2, 0, 4)).isEmpty(), "channel isolation");
            String xml = AlarmHistoryXml.write(all);
            rejects(IllegalArgumentException.class, () -> log.query(xml.replace("sip-proxy-1", "unknown"), OWNER));
            for (int i = 4; i <= 256; i++) edge(log, second, "motion", i % 2 == 0 ? "active" : "cleared", i);
            var metrics = GbXml.object();
            log.metrics(metrics);
            check(metrics.path("alarmHistorySize").asInt() == 256 && metrics.path("alarmHistoryEvicted").asInt() == 1,
                    "bounded retention");
            rejects(IllegalStateException.class, () -> log.query(xml, OWNER));
            check(collect(log, query(OWNER, "0", 0, 1, 1000)).size() == 256, "retained 128 pages");
        }
    }
}
