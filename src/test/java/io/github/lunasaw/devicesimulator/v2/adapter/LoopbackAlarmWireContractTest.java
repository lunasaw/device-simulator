package io.github.lunasaw.devicesimulator.v2.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

/**
 * Wire-level contract test pinning DS2 {@link LoopbackDeviceProtocolGateway#buildAlarmNotifyXml}
 * against Voglander Device Perception Events V1 ({@code motion.detected}).
 */
class LoopbackAlarmWireContractTest {
    private static final String CHANNEL_GB_ID = "34020000001310000001";
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-25T08:30:00.789Z");

    @Test void motionAlarmEmitsMethod5AndNestedInfoAlarmType2() {
        String xml = LoopbackDeviceProtocolGateway.buildAlarmNotifyXml(
                "9001", CHANNEL_GB_ID, StrictJson.obj().put("type", "MOTION"), OCCURRED_AT);
        assertThat(xml)
                .contains("<Notify>")
                .contains("<CmdType>Alarm</CmdType>")
                .contains("<SN>9001</SN>")
                .contains("<DeviceID>" + CHANNEL_GB_ID + "</DeviceID>")
                .contains("<AlarmPriority>2</AlarmPriority>")
                .contains("<AlarmMethod>5</AlarmMethod>")
                .contains("<AlarmTime>2026-12-25T08:30:00Z</AlarmTime>")
                .contains("<Info><AlarmType>2</AlarmType></Info>");
    }

    @Test void lowerForwardsMotionWithTheSharedCodeAndSameMethodAndNestedType() {
        var motion = StrictJson.obj().put("type", "MOTION").put("changedAt", OCCURRED_AT.toString());
        String xml = LoopbackPeerProtocolGateway.buildLowerAlarmXml("9002", CHANNEL_GB_ID, motion);
        assertThat(xml).contains("<DeviceID>" + CHANNEL_GB_ID + "</DeviceID>")
                .contains("<AlarmTime>2026-12-25T08:30:00Z</AlarmTime>")
                .contains("<AlarmPriority>4</AlarmPriority>")
                .contains("<AlarmMethod>5</AlarmMethod>")
                .contains("<Info><AlarmType>2</AlarmType></Info>");
        motion.put("priority", "2");
        assertThat(LoopbackPeerProtocolGateway.buildLowerAlarmXml("9002", CHANNEL_GB_ID, motion))
                .isEqualTo(LoopbackDeviceProtocolGateway.buildAlarmNotifyXml("9002", CHANNEL_GB_ID, motion, OCCURRED_AT));
    }

    @Test void nonMotionAlarmTypesEmitDistinctGb28181MethodAndNestedType() {
        String tamper = LoopbackDeviceProtocolGateway.buildAlarmNotifyXml(
                "9002", CHANNEL_GB_ID, StrictJson.obj().put("type", "TAMPER"), OCCURRED_AT);
        assertThat(tamper)
                .contains("<AlarmMethod>5</AlarmMethod>")
                .contains("<Info><AlarmType>13</AlarmType></Info>")
                .doesNotContain("<AlarmType>2</AlarmType>");

        String videoLoss = LoopbackDeviceProtocolGateway.buildAlarmNotifyXml(
                "9003", CHANNEL_GB_ID, StrictJson.obj().put("type", "VIDEO_LOSS"), OCCURRED_AT);
        assertThat(videoLoss)
                .contains("<AlarmMethod>2</AlarmMethod>")
                .contains("<Info><AlarmType>1</AlarmType></Info>");

        String storage = LoopbackDeviceProtocolGateway.buildAlarmNotifyXml(
                "9004", CHANNEL_GB_ID, StrictJson.obj().put("type", "STORAGE"), OCCURRED_AT);
        assertThat(storage)
                .contains("<AlarmMethod>6</AlarmMethod>")
                .contains("<Info><AlarmType>1</AlarmType></Info>");

        String input = LoopbackDeviceProtocolGateway.buildAlarmNotifyXml(
                "9005", CHANNEL_GB_ID, StrictJson.obj().put("type", "INPUT"), OCCURRED_AT);
        assertThat(input)
                .contains("<AlarmMethod>2</AlarmMethod>")
                .contains("<Info><AlarmType>2</AlarmType></Info>")
                .doesNotContain("<AlarmMethod>5</AlarmMethod>");
    }
}
