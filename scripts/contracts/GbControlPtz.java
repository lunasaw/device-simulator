package io.github.lunasaw.devicesimulator.gb;

import io.github.lunasaw.devicesimulator.core.GbControlHead;
import static io.github.lunasaw.devicesimulator.gb.GbControlFixture.*;
import static io.github.lunasaw.devicesimulator.gb.GbXml.tag;

/** Motion commands traverse the SDK instruction decoder and the actual CameraHead clock. */
final class GbControlPtz {
    static void run() throws Exception {
        directions();
        lens();
        presets();
        patrol();
        scan();
    }

    private static void directions() throws Exception {
        try (var f = new GbControlFixture()) {
            int[] keys = {1, 2, 4, 8};
            double[] expected = {1, -1, -1, 1};
            for (int i = 0; i < keys.length; i++) {
                boolean horizontal = i < 2;
                String axis = horizontal ? "pan" : "tilt", fixed = horizontal ? "tilt" : "pan";
                double previous = f.axis(fixed);
                f.command(keys[i], horizontal ? 255 : 0, horizontal ? 0 : 255);
                f.advance(3);
                closeTo(expected[i], f.axis(axis));
                closeTo(previous, f.axis(fixed));
                check(!f.pose().path("moving").asBoolean(), "movement at motor limit");
            }
            closeTo(0, f.channel(B).path("ptz").path("pan").asDouble());
            f.reject("Control", "DeviceControl", A, tag("PTZCmd", "A50F0101FF000000"), 400);
            f.reject("Control", "DeviceControl", DEVICE, ptz(1, 255, 0, 0), 404);
            pass("PTZ-001", "四方向真实指令驱动云台至限位，另一轴和其他通道不动，坏校验被拒绝");
        }
        try (var f = new GbControlFixture()) {
            f.command(1 | 8, 255, 51);
            f.advance(.5);
            closeTo(.5, f.axis("pan"));
            closeTo(.1, f.axis("tilt"));
            f.stop();
            f.reject("Control", "DeviceControl", A, ptz(3, 255, 0, 0), 400);
            f.reject("Control", "DeviceControl", A, ptz(12, 0, 255, 0), 400);
            f.advance(.5);
            closeTo(.5, f.axis("pan"));
            closeTo(.1, f.axis("tilt"));
            pass("PTZ-002", "斜向向量按不同速度移动两轴，左右和上下冲突均拒绝");

            f.move(0x10, 0, 0, 15);
            f.advance(.3);
            closeTo(.3, f.axis("zoom"));
            f.advance(2);
            closeTo(1, f.axis("zoom"));
            f.move(0x20, 0, 0, 15);
            f.advance(.25);
            closeTo(.75, f.axis("zoom"));
            f.advance(1);
            closeTo(0, f.axis("zoom"));
            f.reject("Control", "DeviceControl", A, ptz(0x30, 0, 0, 15), 400);
            pass("PTZ-003", "变倍按高四位速度单调放大和缩小，双向限位及冲突命令均生效");
        }
    }

    private static void lens() throws Exception {
        try (var f = new GbControlFixture()) {
            f.command(0x41, 255, 0);
            f.advance(.25);
            closeTo(.25, f.axis("focus"));
            f.command(0x42, 255, 0);
            f.advance(.5);
            closeTo(-.25, f.axis("focus"));
            f.command(0x40, 0, 0);
            f.advance(1);
            closeTo(-.25, f.axis("focus"));
            f.reject("Control", "DeviceControl", A, ptz(0x43, 255, 0, 0), 400);
            pass("PTZ-004", "聚焦正反向改变焦点，FI 停止后保持，拒绝双向冲突");

            f.command(0x44, 0, 255);
            f.advance(.4);
            closeTo(.4, f.axis("iris"));
            f.command(0x48, 0, 255);
            f.advance(.6);
            closeTo(-.2, f.axis("iris"));
            closeTo(0, f.axis("pan"));
            closeTo(-.25, f.axis("focus"));
            f.reject("Control", "DeviceControl", A, ptz(0x4c, 0, 255, 0), 400);
            pass("PTZ-005", "光圈开合改变镜头读数且不影响方位与焦点，拒绝冲突位");

            f.command(1, 255, 0);
            f.advance(.1);
            f.stop();
            f.advance(.1);
            closeTo(.1, f.axis("pan"));
            closeTo(-.4, f.axis("iris"));
            f.command(0x40, 0, 0);
            var stable = f.pose().deepCopy();
            f.advance(.7);
            eq(stable, f.pose());
            f.advance(16);
            eq(stable, f.pose());
            f.command(2, 255, 0);
            f.command(0x40, 0, 0);
            f.advance(.2);
            closeTo(-.1, f.axis("pan"));
            pass("PTZ-006", "00 停 PTZ 保留 FI，40 停 FI 保留 PTZ，跨看门狗期限姿态稳定");
        }
    }

    private static void presets() throws Exception {
        try (var f = new GbControlFixture()) {
            f.preset(0x81, 7);
            String token = f.pose().path("presets").get(0).required("token").asText();
            f.move(1 | 8 | 16, 255, 51, 15);
            f.advance(.5);
            f.stop();
            f.preset(0x81, 7);
            f.preset(0x81, 7);
            eq(2, f.savedPresets);
            eq(1, f.pose().path("presets").size());
            eq(token, f.pose().path("presets").get(0).path("token").asText());
            var restored = new GbControlHead(f.channel(A), f.now::get);
            eq(f.pose().get("presets"), restored.snapshot().get("presets"));
            f.reject("Control", "DeviceControl", A, ptz(0x81, 0, 0, 0), 400);
            pass("PTZ-007", "同编号覆盖保留令牌，重复设置不重复保存，重建机头后预置位仍可读");

            var result = f.query("PresetQuery", A);
            eq("1", field(result, "SumNum"));
            eq("1", rows(result, "PresetList").get(0).getAttribute("Num"));
            eq("7", field(result, "PresetID"));
            eq("Preset 7", field(result, "PresetName"));
            var empty = f.query("PresetQuery", B);
            eq("0", field(empty, "SumNum"));
            eq("0", rows(empty, "PresetList").get(0).getAttribute("Num"));
            eq(0, rows(empty, "PresetID").size());
            pass("PTZ-008", "分通道核对预置位编号、名称和列表数量，其他通道无该项");

            f.move(2 | 4 | 32, 255, 255, 15);
            f.advance(.4);
            closeTo(.1, f.axis("pan"));
            f.preset(0x82, 7);
            f.advance(.5);
            var position = f.query("PTZPosition", A);
            closeTo(90, number(position, "Pan"));
            closeTo(9, number(position, "Tilt"));
            closeTo(2.5, number(position, "Zoom"));
            check(!f.pose().get("moving").asBoolean(), "goto did not stop movement");
            pass("PTZ-009", "偏离后调用预置位，读回保存的水平角、垂直角与倍率");

            f.command(0x84, 3, 7);
            f.reject("Control", "DeviceControl", A, ptz(0x83, 0, 7, 0), 400);
            f.command(0x85, 3, 7);
            f.preset(0x83, 7);
            eq(0, rows(f.query("PresetQuery", A), "PresetID").size());
            var savedPose = f.pose().deepCopy();
            f.reject("Control", "DeviceControl", A, ptz(0x82, 0, 7, 0), 400);
            eq(savedPose, f.pose());
            pass("PTZ-010", "拒绝删除巡航引用点，解除引用后可删除，再调用被拒且不移动");
        }
    }

    private static void patrol() throws Exception {
        try (var f = new GbControlFixture()) {
            f.preset(0x81, 9);
            f.command(1, 255, 0);
            f.advance(.5);
            f.stop();
            f.preset(0x81, 4);
            f.command(0x84, 2, 9);
            f.command(0x84, 2, 4);
            f.command(0x86, 2, 128);
            f.command(0x87, 2, 2);
            f.command(0x88, 2, 0);
            f.advance(.5);
            closeTo(0, f.axis("pan"));
            f.advance(1.99);
            closeTo(0, f.axis("pan"));
            f.advance(.51);
            closeTo(.5, f.axis("pan"));
            f.advance(1);
            closeTo(.5, f.axis("pan"));
            f.stop();
            f.advance(10);
            closeTo(.5, f.axis("pan"));
            check(!f.pose().path("moving").asBoolean(), "cruise did not stop");
            f.reject("Control", "DeviceControl", A, ptz(0x88, 3, 0, 0), 400);
            pass("PTZ-011", "双点巡航按序驻留并到达，停止后不再切点，拒绝未知组");

            var tracks = f.query("CruiseTrackListQuery", A);
            eq("1", field(tracks, "SumNum"));
            eq("2", field(tracks, "Number"));
            var track = f.query("CruiseTrackQuery", A, tag("Number", 2));
            eq(field(tracks, "Name"), field(track, "Name"));
            eq("2", field(track, "SumNum"));
            var points = rows(track, "CruisePoint");
            eq(2, points.size());
            eq("9", field(points.get(0), "PresetIndex"));
            eq("4", field(points.get(1), "PresetIndex"));
            for (var p : points) {
                eq("2", field(p, "StayTime"));
                eq("15", field(p, "Speed"));
            }
            f.command(0x86, 2, 7);
            var slow = f.query("CruiseTrackQuery", A, tag("Number", 2));
            for (var point : rows(slow, "CruisePoint")) eq("7", field(point, "Speed"));
            f.reject("Query", "CruiseTrackQuery", B, tag("Number", 2), 400);
            pass("PTZ-014", "巡航总表与明细组名、点序、驻留和速度一致，其他通道不泄露");
        }
    }

    private static void scan() throws Exception {
        try (var f = new GbControlFixture()) {
            f.command(0x89, 1, 1);
            f.reject("Control", "DeviceControl", A, ptz(0x89, 1, 0, 0), 400);
            f.command(1, 255, 0);
            f.advance(.5);
            f.stop();
            f.command(0x89, 1, 2);
            f.command(0x8a, 1, 128);
            f.command(0x89, 1, 0);
            closeTo(.5, f.axis("pan"));
            f.advance(.2);
            closeTo(.3, f.axis("pan"));
            f.advance(.5);
            closeTo(0, f.axis("pan"));
            f.advance(.2);
            closeTo(.2, f.axis("pan"));
            f.stop();
            f.advance(2);
            closeTo(.2, f.axis("pan"));
            pass("PTZ-012", "缺扫描边界时拒绝启动，设定后两端换向并可停止");

            f.command(0x8c, 3, 0);
            f.command(0x8c, 3, 0);
            check(f.pose().path("aux").required("3").asBoolean(), "aux disabled");
            eq(1, f.pose().path("aux").size());
            f.command(0x8d, 3, 0);
            check(!f.pose().path("aux").required("3").asBoolean(), "aux still active");
            f.reject("Control", "DeviceControl", A, ptz(0x8c, 0, 0, 0), 400);
            pass("PTZ-013", "重复辅助开关指令幂等，关闭可读，编号零被拒绝");

            var before = f.query("PTZPosition", A);
            f.move(2 | 4 | 16, 255, 255, 15);
            f.advance(.5);
            var moving = f.query("PTZPosition", A);
            closeTo(36, number(before, "Pan"));
            closeTo(-54, number(moving, "Pan"));
            closeTo(-45, number(moving, "Tilt"));
            closeTo(2.5, number(moving, "Zoom"));
            f.stop();
            f.advance(1);
            var after = f.query("PTZPosition", A);
            for (String axis : new String[]{"Pan", "Tilt", "Zoom"}) eq(field(moving, axis), field(after, axis));
            pass("PTZ-015", "运动中精确位置按角度和倍率读回，停止后三个轴保持稳定");
        }
    }
}
