package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.GbControlHead;
import javax.sip.message.Request;
import java.time.Instant;
import java.util.List;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static io.github.lunasaw.devicesimulator.gb.GbControlFixture.*;
import static io.github.lunasaw.devicesimulator.gb.GbXml.tag;

public final class GbControlContracts {
    public static void main(String[] args) throws Exception {
        queries();
        catalog();
        configuration();
        recording();
        GbControlPtz.run();
        GbControlEvents.run();
        eq(49, passed.size());
    }

    private static void queries() throws Exception {
        try (var f = new GbControlFixture("2022", "34020000002000000001")) {
            var info = f.query("DeviceInfo", DEVICE);
            eq("江南 & 路口", field(info, "DeviceName"));
            eq("模拟机-77", field(info, "Model"));
            eq("2", field(info, "Channel"));
            eq(1, rows(info, "CmdType").size());
            f.reject("Query", "DeviceInfo", UNKNOWN, "", 404);
            f.reject("Query", "DeviceInfo", A, tag("SN", 999), 400);
            pass("QUERY-001", "按 GB18030 回读中文名称、型号、通道数，拒绝未知编号与重复 SN");
            var healthy = f.query("DeviceStatus", A);
            eq("ONLINE", field(healthy, "Online"));
            eq("OK", field(healthy, "Status"));
            f.channel(B).put("online", false);
            var lost = f.query("DeviceStatus", B);
            eq("OFFLINE", field(lost, "Online"));
            eq("ERROR", field(lost, "Status"));
            f.reject("Query", "DeviceStatus", UNKNOWN, "", 404);
            pass("QUERY-002", "通道离线时状态变为 OFFLINE 和 ERROR，未知通道无业务应答");

            eq("OFF", field(healthy, "Record"));
            eq("ONDUTY", field(healthy, "DutyStatus"));
            f.control(A, tag("GuardCmd", "ResetGuard"), true);
            f.control(A, tag("RecordCmd", "Record"), true);
            var recording = f.query("DeviceStatus", A);
            eq("ON", field(recording, "Record"));
            eq("OFFDUTY", field(recording, "DutyStatus"));
            eq("OFF", field(f.query("DeviceStatus", B), "Record"));
            f.alarm(A, "motion", "active", 1);
            eq("ALARM", field(f.query("DeviceStatus", A), "DutyStatus"));
            pass("QUERY-003", "录制、撤防和报警后读回动态状态，录像不串通道");

            String home = "<HomePosition><Enabled>1</Enabled><ResetTime>3</ResetTime>"
                    + "<PresetIndex>7</PresetIndex></HomePosition>";
            f.reject("Control", "DeviceControl", A, home, 400);
            f.preset(0x81, 7);
            f.control(A, home, true);
            var response = f.query("HomePositionQuery", A);
            eq("1", field(response, "Enabled"));
            eq("7", field(response, "PresetIndex"));
            eq("3", field(response, "ResetTime"));
            f.command(1, 255, 0);
            f.advance(.25);
            f.stop();
            f.advance(2);
            closeTo(.25, f.axis("pan"));
            f.advance(1);
            closeTo(0, f.axis("pan"));
            f.control(A, "<HomePosition><Enabled>0</Enabled></HomePosition>", true);
            eq("0", field(f.query("HomePositionQuery", A), "Enabled"));
            pass("QUERY-004", "拒绝未定义的看守点，启用后回读目标与间隔，到期回位");

            eq("0", field(f.query("SDCardStatus", DEVICE), "SumNum"));
            f.storage.put("capacityBytes", 8L << 20).put("usedBytes", 2L << 20);
            var available = f.query("SDCardStatus", DEVICE);
            eq("8", field(available, "Capacity"));
            eq("6", field(available, "FreeSpace"));
            eq("ok", field(available, "Status"));
            f.storage.put("usedBytes", 10L << 20).put("fault", true);
            var full = f.query("SDCardStatus", DEVICE);
            eq("0", field(full, "FreeSpace"));
            eq("error", field(full, "Status"));
            pass("QUERY-005", "模拟缺卡、占用和满盘故障，核对容量、非负余量和错误状态");
        }
    }

    private static void catalog() throws Exception {
        try (var f = new GbControlFixture()) {
            f.data.withArray("channels").remove(1);
            var single = f.query("Catalog", DEVICE);
            eq("1", field(single, "SumNum"));
            eq("1", rows(single, "DeviceList").get(0).getAttribute("Num"));
            var camera = rows(single, "Item").get(0);
            eq(A, field(camera, "DeviceID"));
            eq(DEVICE, field(camera, "ParentID"));
            eq("镜头-C1", field(camera, "Name"));
            f.reject("Query", "Catalog", B, "", 404);
            pass("CATALOG-001", "独立目录核对通道和父设备编号，缺失通道返回 404");
        }
        try (var f = new GbControlFixture("2022", "34020000002000000001")) {
            f.channel(B).put("online", false).put("sub", "");
            var a = rows(f.query("Catalog", A), "Item").get(0);
            var b = rows(f.query("Catalog", B), "Item").get(0);
            eq("ON", field(a, "Status"));
            eq("OFF", field(b, "Status"));
            eq("0/1", field(a, "StreamNumberList"));
            eq("0", field(b, "StreamNumberList"));
            for (var row : List.of(a, b)) eq(DEVICE, field(row, "ParentID"));
            f.pausePages = true;
            f.send(f.message("Query", "Catalog", DEVICE, "550", ""), 200);
            eq(3, f.messages.size());
            eq(A, field(rows(f.latest(), "Item").get(0), "DeviceID"));
            f.finishPage(true);
            eq(B, field(rows(f.latest(), "Item").get(0), "DeviceID"));
            f.finishPage(true);
            pass("CATALOG-002", "NVR 按目标与全量查询交叉核对父子归属、在线状态和码流列表");

            f.add("C3", "34020000001310000003");
            f.messages.clear();
            f.send(f.message("Query", "Catalog", DEVICE, "551", ""), 200);
            for (int n = 1; n <= 3; n++) {
                eq(n, f.messages.size());
                eq(1, f.pending.size());
                var page = f.latest();
                eq("551", field(page, "SN"));
                eq("3", field(page, "SumNum"));
                eq("1", rows(page, "DeviceList").get(0).getAttribute("Num"));
                eq("镜头-C" + n, field(page, "Name"));
                if (n == 1) f.channel(B).put("name", "changed after query");
                f.finishPage(true);
            }
            eq(0, f.pending.size());
            f.send(f.message("Query", "Catalog", DEVICE, "552", ""), 200);
            f.finishPage(false);
            eq(4, f.messages.size());
            eq(1, f.metrics().required("incompleteResponses").asInt());
            f.data.putArray("channels");
            f.pausePages = false;
            var none = f.query("Catalog", DEVICE);
            eq("0", field(none, "SumNum"));
            eq(0, rows(none, "DeviceList").size());
            pass("CATALOG-003", "冻结三批同 SN 目录，逐批确认才续发，拒绝时中止并计数，空集不带列表");
        }
        try (var f = new GbControlFixture()) {
            f.subscribe("catalog", 60, "Catalog", DEVICE, "");
            String wire = "34020000001310000003";
            f.add("C3", wire);
            f.events.changed("channel", "C3", f.snapshot());
            eq("ADD", field(f.lastNotice().body(), "Event"));
            eq(wire, field(rows(f.lastNotice().body(), "Item").get(0), "DeviceID"));
            f.channel(wire).put("name", "改名 & 3");
            f.events.changed("channel", "C3", f.snapshot());
            eq("UPDATE", field(f.lastNotice().body(), "Event"));
            eq("改名 & 3", field(f.query("Catalog", wire), "Name"));
            f.events.changed("channel", "C3", f.snapshot());
            eq(3, f.notices.size());
            f.data.withArray("channels").remove(2);
            f.events.changed("channel", "C3", f.snapshot());
            eq("DEL", field(f.lastNotice().body(), "Event"));
            eq(wire, field(rows(f.lastNotice().body(), "Item").get(0), "DeviceID"));
            f.reject("Query", "Catalog", wire, "", 404);
            pass("CATALOG-004", "目录增删改与单通道回读一致，重复状态无新增通知");

            f.subscribe("scoped", 60, "Catalog", B, "");
            int before = f.notices.size();
            for (String kind : List.of("video-loss", "storage")) {
                f.alarm(A, kind, "active", 1);
                f.edge(A, kind);
                eq(kind.equals("video-loss") ? "VLOST" : "DEFECT", field(f.lastNotice().body(), "Event"));
                f.alarm(A, kind, "cleared", 1);
                f.edge(A, kind);
                eq("ON", field(f.lastNotice().body(), "Event"));
            }
            for (boolean online : List.of(false, true)) {
                f.channel(A).put("online", online);
                f.events.changed("channel", "C1", f.snapshot());
                eq(online ? "ON" : "OFF", field(f.lastNotice().body(), "Event"));
            }
            eq(before + 6, f.notices.size());
            for (var n : f.notices.subList(before, f.notices.size())) {
                eq("catalog", n.call());
                eq(A, field(rows(n.body(), "Item").get(0), "DeviceID"));
            }
            pass("CATALOG-005", "视频丢失、存储故障和上下线按通道生成 VLOST、DEFECT、OFF、ON 差量");
        }
    }

    private static void configuration() throws Exception {
        try (var f = new GbControlFixture()) {
            String basic = tag("ConfigType", "BasicParam");
            var before = f.query("ConfigDownload", DEVICE, basic);
            eq("江南 & 路口", field(before, "Name"));
            eq("3600", field(before, "Expiration"));
            eq("10", field(before, "HeartBeatInterval"));
            eq("3", field(before, "HeartBeatCount"));
            f.reject("Query", "ConfigDownload", DEVICE, tag("ConfigType", "Unknown"), 501);
            pass("CONFIG-001", "读取 BasicParam 名称和注册心跳参数，拒绝未知配置类别");

            String update = "<BasicParam><Name>改名后的设备</Name><Expiration>900</Expiration>"
                    + "<HeartBeatInterval>20</HeartBeatInterval><HeartBeatCount>4</HeartBeatCount></BasicParam>";
            f.control("DeviceConfig", DEVICE, update, true);
            var read = f.query("ConfigDownload", DEVICE, basic);
            eq("改名后的设备", field(read, "Name"));
            eq("900", field(read, "Expiration"));
            eq("20", field(read, "HeartBeatInterval"));
            eq("4", field(read, "HeartBeatCount"));
            f.reject("Control", "DeviceConfig", DEVICE, update.replace("改名后的设备", "无效").replace(">900<", ">0<"), 400);
            eq("改名后的设备", field(f.query("ConfigDownload", DEVICE, basic), "Name"));
            f.data.put("name", "transient");
            String boot = tag("TeleBoot", "Boot");
            Request first = f.message("Control", "DeviceControl", DEVICE, "600", boot);
            f.send(first, 200);
            eq("改名后的设备", field(f.query("ConfigDownload", DEVICE, basic), "Name"));
            pass("CONFIG-002", "配置整组校验，非法租期不改名，模拟重启后从保存快照回读");

            f.send(first, 200);
            f.send(f.message("Control", "DeviceControl", DEVICE, "600", boot), 200);
            f.reject("Control", "DeviceControl", A, boot, 400);
            f.reject("Control", "DeviceControl", DEVICE, tag("TeleBoot", "Reset"), 400);
            eq(1, f.reboots);
            eq(DEVICE, field(f.query("DeviceInfo", DEVICE), "DeviceID"));
            pass("CONFIG-003", "TeleBoot 在应答后调用重启端口，原事务及同 SN 重放均只重启一次");

            f.channel(A).put("armed", false);
            f.control(A, tag("GuardCmd", "SetGuard"), true);
            eq("ONDUTY", field(f.query("DeviceStatus", A), "DutyStatus"));
            var motion = f.alarm(A, "motion", "active", 2);
            f.edge(A, "motion");
            eq("motion", field(f.latest(), "AlarmDescription"));
            pass("CONFIG-004", "目标布防后状态可查，运动侦测经主动报警端口发出");
            f.control(A, tag("GuardCmd", "ResetGuard"), true);
            check(!f.channel(A).path("armed").asBoolean() && f.channel(B).path("armed").asBoolean(), "guard scope");
            int n = f.messages.size();
            var tamper = f.alarm(A, "tamper", "active", 1);
            f.edge(A, "tamper");
            eq(n, f.messages.size());
            f.reject("Control", "DeviceControl", A, tag("GuardCmd", "Guard"), 400);
            pass("CONFIG-005", "撤防只影响指定通道，抑制后续主动报警，拒绝无效命令");

            var other = f.alarm(B, "motion", "active", 1);
            String reset = "<AlarmCmd>ResetAlarm</AlarmCmd><Info><AlarmMethod>5</AlarmMethod><AlarmType>2</AlarmType></Info>";
            f.control(A, reset, true);
            check(!motion.get("latched").asBoolean() && tamper.get("latched").asBoolean() && other.get("latched").asBoolean(),
                    "reset touched wrong alarm");
            f.reject("Control", "DeviceControl", A, reset.replace(">2<", ">35<"), 400);
            check(tamper.get("latched").asBoolean(), "invalid reset applied");
            pass("CONFIG-006", "按通道、方式及类型复位锁存，其他报警保留，未知组合被拒绝");
        }
    }

    private static void recording() throws Exception {
        try (var f = new GbControlFixture()) {
            String record = tag("RecordCmd", "Record");
            var start = f.message("Control", "DeviceControl", A, "501", record);
            f.send(start, 200);
            eq("OK", field(f.latest(), "Result"));
            f.send(start, 200);
            f.send(f.message("Control", "DeviceControl", A, "501", record), 200);
            f.reject("Control", "DeviceControl", A, record + tag("StreamNumber", 1), 400);
            eq(1, f.opens);
            eq("ON", field(f.query("DeviceStatus", A), "Record"));
            eq("OFF", field(f.query("DeviceStatus", B), "Record"));
            pass("CONFIG-007", "手录指令仅打开一次模拟写入端口，重复投递不建新段，拒绝子码流");

            f.advance(15);
            f.control(A, tag("RecordCmd", "StopRecord"), true);
            eq("OFF", field(f.query("DeviceStatus", A), "Record"));
            String range = "<StartTime>2026-01-05T23:59:30</StartTime><EndTime>2026-01-06T00:00:00</EndTime>";
            var clip = f.query("RecordInfo", A, range + tag("Type", "manual"));
            eq("1", field(clip, "SumNum"));
            eq("clip-C1-1", field(clip, "FilePath"));
            eq("2026-01-05T23:59:40", field(clip, "StartTime"));
            eq("2026-01-05T23:59:55", field(clip, "EndTime"));
            eq("0", field(f.query("RecordInfo", B, range), "SumNum"));
            eq("0", field(f.query("RecordInfo", A, range + tag("Type", "time")), "SumNum"));
            pass("CONFIG-008", "停录后读取模拟封口片段起止时间，按通道和录像类型隔离");

            f.control(A, tag("IFrameCmd", "Send"), false);
            f.reject("Control", "DeviceControl", A, tag("IFameCmd", "Send"), 400);
            f.reject("Control", "DeviceControl", A, tag("IFrameCmd", "Skip"), 400);
            verify(f.media, times(1)).keyframe("C1");
        }
        try (var f = new GbControlFixture("sdk", "34020000002000000001")) {
            f.control(B, tag("IFameCmd", "Send"), false);
            f.channel(B).put("online", false);
            f.reject("Control", "DeviceControl", B, tag("IFrameCmd", "Send"), 480);
            verify(f.media, times(1)).keyframe("C2");
            pass("CONFIG-009", "标准和兼容拼写分别到达关键帧端口，非 SDK 档兼容拼写及离线请求被拒绝");
        }
        try (var f = new GbControlFixture()) {
            String plan = "<VideoRecordPlan><RecordEnable>1</RecordEnable><RecordScheduleSumNum>1</RecordScheduleSumNum>"
                    + "<RecordSchedule><WeekDayNum>1</WeekDayNum><TimeSegmentSumNum>1</TimeSegmentSumNum><TimeSegment>"
                    + "<StartHour>23</StartHour><StartMin>59</StartMin><StartSec>50</StartSec>"
                    + "<StopHour>0</StopHour><StopMin>0</StopMin><StopSec>10</StopSec>"
                    + "</TimeSegment></RecordSchedule><StreamNumber>0</StreamNumber></VideoRecordPlan>";
            f.control("DeviceConfig", A, plan, true);
            var first = f.schedules.get(0);
            eq(Instant.parse("2026-01-05T15:59:50Z").toEpochMilli(), first[0]);
            eq(Instant.parse("2026-01-05T16:00:10Z").toEpochMilli(), first[1]);
            var config = f.channel(A).path("plan").deepCopy();
            check(config.path("RecordEnable").isInt(), "plan must be persisted as numbers");
            String field = tag("ConfigType", "VideoRecordPlan");
            eq("50", field(f.query("ConfigDownload", A, field), "StartSec"));
            f.reject("Control", "DeviceConfig", A, plan.replace("SumNum>1", "SumNum>2"), 400);
            f.reject("Control", "DeviceConfig", A, plan.replace("Number>0", "Number>1"), 400);
            f.rejectSchedule = true;
            f.reject("Control", "DeviceConfig", A, plan.replace("Sec>50", "Sec>51"), 480);
            eq(config, f.channel(A).path("plan"));
            f.rejectSchedule = false;
            f.advance(25);
            var restored = new GbPlan(f, f.settings.zone, f::time);
            restored.restore(f.snapshot());
            eq(first[0], f.schedules.get(1)[0]);
            eq(first[1], f.schedules.get(1)[1]);
            f.advance(6);
            restored.advance();
            eq(first[0] + 604800000L, f.schedules.get(2)[0]);
            eq(first[1] + 604800000L, f.schedules.get(2)[1]);
            f.control("DeviceConfig", A, "<VideoRecordPlan><RecordEnable>0</RecordEnable></VideoRecordPlan>", true);
            eq(0L, f.schedules.get(3)[1]);
            eq("0", field(f.query("ConfigDownload", A, field), "RecordEnable"));
            pass("CONFIG-010", "跨午夜录像计划下发 UTC 时段，校验拒绝与调度回滚，恢复后滚动到下周并可取消");
        }
    }
}
