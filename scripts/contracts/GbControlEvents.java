package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.GbControlHead;
import javax.sip.header.ToHeader;
import java.util.List;
import static io.github.lunasaw.devicesimulator.gb.GbControlFixture.*;
import static io.github.lunasaw.devicesimulator.gb.GbXml.tag;

/** Deterministic leases and reports. Verify the outbound payload, tags and delivery count separately. */
final class GbControlEvents {
    static void run() throws Exception {
        catalog();
        alarmFilters();
        positions();
        leases();
        dialog();
        alarmReceipt();
        pose();
        gps();
    }

    private static void catalog() throws Exception {
        try (var f = new GbControlFixture()) {
            f.channel(B).put("online", false);
            f.subscribe("directory", 50, "Catalog", DEVICE, "");
            var first = f.lastNotice();
            eq("Catalog", first.type());
            eq("1", field(first.body(), "SumNum"));
            eq("OFF", field(first.body(), "Event"));
            eq(B, field(rows(first.body(), "Item").get(0), "DeviceID"));
            f.events.changed("channel", "C1", f.snapshot());
            eq(1, f.notices.size());
            f.channel(B).put("online", true);
            f.events.changed("channel", "C2", f.snapshot());
            eq(2, f.notices.size());
            eq("ON", field(f.lastNotice().body(), "Event"));
            f.channel(B).put("online", false);
            f.alarm(A, "video-loss", "active", 1);
            f.subscribe("single", 0, "Catalog", DEVICE, "");
            eq(4, f.notices.size());
            var start = f.notices.get(2);
            eq("VLOST", field(start.body(), "Event"));
            check(!start.terminal() && f.lastNotice().terminal(), "one-shot catalog ended before last page");
            eq("OFF", field(f.lastNotice().body(), "Event"));
            eq(1, f.events.size);
            pass("EVENT-001", "目录首包只报异常，状态不变无新增，单次多页通知仅末页终止");
        }
    }

    private static void alarmFilters() throws Exception {
        try (var first = new GbControlFixture(); var other = new GbControlFixture("lab", "34020000002000000002")) {
            String filter = tag("StartAlarmPriority", 2) + tag("EndAlarmPriority", 3)
                    + tag("AlarmMethod", "5/6") + tag("AlarmType", 2)
                    + tag("StartAlarmTime", "2026-01-05T23:59:40") + tag("EndAlarmTime", "2026-01-05T23:59:42");
            first.subscribe("p1", 20, "Alarm", A, filter);
            other.subscribe("p2", 20, "Alarm", DEVICE, tag("AlarmMethod", "6"));
            for (var f : List.of(first, other)) {
                eq("", f.lastNotice().xml());
                f.alarm(A, "motion", "active", 1);
                f.edge(A, "motion");
                f.alarm(B, "motion", "active", 2);
                f.edge(B, "motion");
                f.alarm(A, "tamper", "active", 2);
                f.edge(A, "tamper");
                eq(1, f.notices.size());
                f.alarm(A, "motion", "active", 2);
                f.edge(A, "motion");
                f.alarm(B, "storage", "active", 2);
                f.edge(B, "storage");
                f.advance(2);
                f.alarm(A, "motion", "active", 2);
                f.edge(A, "motion");
                eq(2, f.notices.size());
            }
            eq("p1", first.lastNotice().call());
            eq("motion", field(first.lastNotice().body(), "AlarmDescription"));
            eq(A, field(first.lastNotice().body(), "DeviceID"));
            eq("p2", other.lastNotice().call());
            eq("storage", field(other.lastNotice().body(), "AlarmDescription"));
            eq(B, field(other.lastNotice().body(), "DeviceID"));
            pass("EVENT-002", "两个上级按方式、类型、优先级、通道和半开时间窗独立筛选告警");
        }
    }

    private static void positions() throws Exception {
        try (var f = new GbControlFixture()) {
            String quick = f.subscribe("fast", 20, "MobilePosition", DEVICE, tag("Interval", 2));
            f.subscribe("slow", 20, "MobilePosition", DEVICE, tag("Interval", 5));
            eq(2, f.events.size);
            f.tick(1);
            eq(2, f.notices.size());
            f.tick(1);
            eq(3, f.notices.size());
            eq("fast", f.lastNotice().call());
            f.subscription(f.subscription("fast", 2, quick, 0, "MobilePosition", DEVICE, null), 200);
            check(f.lastNotice().terminal(), "missing fast termination");
            f.tick(2);
            eq(4, f.notices.size());
            f.tick(1);
            eq("slow", f.lastNotice().call());
            eq(5, f.notices.size());
            eq(1, f.events.size);
            pass("EVENT-003", "移动位置双周期分别触发，取消短周期后长周期仍按原时刻通知");
        }
    }

    private static void leases() throws Exception {
        try (var f = new GbControlFixture()) {
            String local = f.subscribe("renew", 3, "Alarm", A, "");
            f.tick(2);
            var refresh = f.subscription("renew", 2, local, 5, "Alarm", A, null);
            f.subscription(refresh, 200);
            eq(local, ((ToHeader)f.lastReply().getHeader("To")).getTag());
            f.tick(2);
            eq(1, f.events.size);
            try {
                f.events.subscribe(refresh, 5060, f.snapshot());
                throw new AssertionError("duplicate CSeq extended the lease");
            } catch (IllegalArgumentException expected) {
                eq(1, f.notices.size());
            }
            f.tick(3);
            eq(0, f.events.size);
            check(f.lastNotice().terminal(), "duplicate extended lifetime");
            pass("EVENT-004", "同对话新 CSeq 延长租期，拒绝旧序号，重放不改变到期时刻");
        }
        try (var f = new GbControlFixture()) {
            String local = f.subscribe("cancel", 20, "MobilePosition", DEVICE, tag("Interval", 1));
            f.subscription(f.subscription("cancel", 2, local, 0, "MobilePosition", DEVICE, null), 200);
            eq(0, f.events.size);
            check(f.lastNotice().terminal(), "missing final NOTIFY");
            f.subscription(f.subscription("cancel", 3, local, 30, "MobilePosition", DEVICE, null), 481);
            f.tick(40);
            eq(2, f.notices.size());
            eq(0, f.events.size);
            pass("EVENT-005", "退订发送最后一条通知，旧对话续订返回 481，后续无周期事件");
        }
        try (var f = new GbControlFixture()) {
            String local = f.subscribe("expire", 2, "Alarm", A, "");
            f.tick(1.99);
            eq(1, f.events.size);
            f.advance(.01);
            f.subscription(f.subscription("expire", 2, local, 10, "Alarm", A, null), 481);
            f.tick(0);
            eq(0, f.events.size);
            eq("terminated;reason=timeout", f.lastNotice().state());
            f.tick(10);
            f.alarm(A, "motion", "active", 1);
            f.edge(A, "motion");
            eq(2, f.notices.size());
            pass("EVENT-006", "到期边界拒绝续订，终止通知只发一次，后续报警不命中过期租约");
        }
    }

    private static void dialog() throws Exception {
        try (var f = new GbControlFixture()) {
            var first = f.subscription("dialog", 1, null, 60, "Catalog", DEVICE, "");
            f.send(first, 200);
            var local = ((ToHeader)f.lastReply().getHeader("To")).getTag();
            f.send(first, 200);
            eq(1, f.notices.size());
            var sent = f.lastNotice();
            eq(DEVICE, sent.identity());
            eq("dialog", sent.call());
            eq(local, sent.local());
            eq("remote-dialog", sent.remote());
            eq("Catalog", sent.type());
            eq("19", sent.eventId());
            check(sent.state().startsWith("active;expires="), "missing active state");
            f.send(f.subscription("dialog", 2, "wrong", 0, "Catalog", DEVICE, null), 481);
            eq(1, f.metrics().path("subscriptions").asInt());
            f.send(f.subscription("wrong-event", 1, null, 60, "Unsupported", DEVICE, ""), 489);
            f.notifyStatus = 481;
            f.channel(A).put("online", false);
            f.service.changed("channel", "C1");
            f.drain();
            f.drain();
            eq(0, f.metrics().path("subscriptions").asInt());
            eq(1, f.metrics().path("notifyFailures").asInt());
            pass("EVENT-007", "NOTIFY 保留对话双标签与 Event 标识，事务重放去重，错标签拒绝，对端 481 释放订阅");
        }
    }

    private static void alarmReceipt() throws Exception {
        try (var f = new GbControlFixture()) {
            f.alarm(A, "motion", "active", 3);
            f.edge(A, "motion");
            f.edge(A, "motion");
            eq(1, f.messages.size());
            var alert = f.latest();
            eq("Notify", alert.getTagName());
            eq("Alarm", field(alert, "CmdType"));
            eq("3", field(alert, "AlarmPriority"));
            eq("5", field(alert, "AlarmMethod"));
            eq("2", field(alert, "AlarmType"));
            eq("2026-01-05T23:59:40", field(alert, "AlarmTime"));
            String sn = field(alert, "SN");
            eq(0L, f.events.acknowledged);
            var receipt = f.message("Response", "Alarm", A, sn, tag("Result", "OK"));
            var parsed = GbXml.read(receipt, f.settings.charset);
            f.events.acknowledge(parsed);
            eq(1L, f.events.acknowledged);
            try {
                f.events.acknowledge(parsed);
                throw new AssertionError("duplicate receipt counted");
            } catch (IllegalArgumentException expected) {
                eq(1L, f.events.acknowledged);
            }
            f.alarm(A, "tamper", "active", 3);
            f.edge(A, "tamper");
            f.tick(12);
            eq(1L, f.events.unconfirmed);
            eq(1L, f.events.acknowledged);
            pass("EVENT-008", "主动告警按事件去重，核对级别、方式和采集时刻，业务回执与未确认分别计数");
        }
        try (var f = new GbControlFixture()) {
            f.alarm(A, "video-loss", "active", 1);
            f.edge(A, "video-loss");
            f.alarm(A, "video-loss", "cleared", 1);
            f.edge(A, "video-loss");
            f.alarm(A, "video-loss", "active", 1);
            f.edge(A, "video-loss");
            eq(1, f.messages.size());
            eq("2", field(f.latest(), "AlarmMethod"));
            f.control(A, "<AlarmCmd>ResetAlarm</AlarmCmd><Info><AlarmMethod>2</AlarmMethod><AlarmType>1</AlarmType></Info>", true);
            f.events.changed("reset", "C1", f.snapshot());
            f.alarm(A, "video-loss", "cleared", 1);
            f.edge(A, "video-loss");
            eq(2, f.messages.size());
            f.alarm(A, "video-loss", "active", 1);
            f.edge(A, "video-loss");
            eq(3, f.messages.size());
            eq("video-loss", field(f.latest(), "AlarmDescription"));
            pass("EVENT-009", "视频丢失解除不虚构恢复报警，锁存期间抑制再报，复位后可再次触发");
        }
    }

    private static void pose() throws Exception {
        try (var f = new GbControlFixture()) {
            f.subscribe("pose", 4, "PTZPosition", A, tag("Interval", 1));
            closeTo(0, number(f.lastNotice().body(), "Pan"));
            f.command(1, 51, 0);
            f.tick(1);
            closeTo(36, number(f.lastNotice().body(), "Pan"));
            f.stop();
            f.tick(1);
            eq(2, f.notices.size());
            f.tick(2);
            check(f.lastNotice().terminal(), "missing PTZ termination");
            f.command(2, 51, 0);
            f.tick(1);
            eq(3, f.notices.size());
            pass("EVENT-011", "精准位置订阅报告运动增量，静止去重，到期后继续移动不再通知");
        }
    }

    private static void gps() throws Exception {
        try (var f = new GbControlFixture()) {
            f.events.changed("position", null, f.snapshot());
            var fix = f.latest();
            eq(DEVICE, field(fix, "DeviceID"));
            eq("Notify", fix.getTagName());
            eq("MobilePosition", field(fix, "CmdType"));
            eq("2026-01-05T23:59:40", field(fix, "Time"));
            closeTo(120.25, number(fix, "Longitude"));
            closeTo(30.35, number(fix, "Latitude"));
            f.events.changed("position", null, f.snapshot());
            check(!field(fix, "SN").equals(field(f.latest(), "SN")), "position SN reused");
            pass("GPS-001", "固定位置按站点时区上报经纬度，身份正确且不同事务序号独立");

            var once = f.query("MobilePosition", A);
            eq("2026-01-05T23:59:40", field(once, "Time"));
            eq(0, f.metrics().path("subscriptions").asInt());
            f.subscribe("oneshot", 0, "MobilePosition", DEVICE, "");
            check(f.lastNotice().terminal(), "single request left a lease");
            f.tick(30);
            eq(1, f.notices.size());
            eq(0, f.events.size);
            f.reject("Query", "MobilePosition", UNKNOWN, "", 404);
            pass("GPS-002", "一次位置查询按原 SN 返回，零租期应答后无定时任务，未知目标拒绝");

            var route = GbControlHead.route("0,179.999,0;10,-179.999,0;20,-179.999,0.001", f.now::get, EPOCH);
            f.advance(5);
            f.data.set("position", route.get());
            var east = f.query("MobilePosition", DEVICE);
            closeTo(180, Math.abs(number(east, "Longitude")));
            closeTo(90, number(east, "Direction"));
            closeTo(80.0604, number(east, "Speed"));
            f.advance(10);
            f.data.set("position", route.get());
            var north = f.query("MobilePosition", DEVICE);
            closeTo(.0005, number(north, "Latitude"));
            closeTo(0, number(north, "Direction"));
            closeTo(40.0302, number(north, "Speed"));
            f.advance(5);
            f.data.set("position", route.get());
            var stopped = f.query("MobilePosition", DEVICE);
            closeTo(0, number(stopped, "Speed"));
            closeTo(.001, number(stopped, "Latitude"));
            eq(0, rows(stopped, "Direction").size());
            pass("GPS-003", "真实轨迹跨日期变更线按短弧东行再转北，核对速度、方向与静止读数");
        }
        try (var f = new GbControlFixture("2022", "34020000002000000001")) {
            var one = GbControlHead.route("0,120,30;10,120.01,30", f.now::get, EPOCH);
            var two = GbControlHead.route("0,121,31;10,121,31.02", f.now::get, EPOCH);
            f.advance(2);
            f.channel(A).set("position", one.get());
            f.advance(3);
            f.channel(B).set("position", two.get());
            var list = f.query("MobilePosition", DEVICE);
            eq("2", field(list, "SumNum"));
            eq("2", rows(list, "DeviceList").get(0).getAttribute("Num"));
            var items = rows(list, "Item");
            eq(A, field(items.get(0), "DeviceID"));
            eq(B, field(items.get(1), "DeviceID"));
            eq("2026-01-05T23:59:42", field(items.get(0), "CaptureTime"));
            eq("2026-01-05T23:59:45", field(items.get(1), "CaptureTime"));
            closeTo(120.002, number(items.get(0), "Longitude"));
            closeTo(31.01, number(items.get(1), "Latitude"));
            var targeted = f.query("MobilePosition", B);
            eq("1", field(targeted, "SumNum"));
            closeTo(31.01, number(targeted, "Latitude"));
            pass("GPS-004", "2022 列表独立采样两条通道路线，核对采集时间、坐标及按通道过滤");
        }
    }
}
