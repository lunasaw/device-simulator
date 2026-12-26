package io.github.lunasaw.devicesimulator.gb;

import static org.junit.jupiter.api.Assertions.*;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.lunasaw.devicesimulator.core.DevicePort;
import io.github.lunasaw.devicesimulator.media.DeviceMedia;

/**
 * Wire-level Mock contract test pinning GB28181 Notify.Alarm XML emitted by {@link GbEvents}
 * against Voglander Device Perception Events V1 ({@code motion.detected}).
 */
class GbMotionEventWireContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEVICE_GB_ID = "34020000001320000001";
    private static final String CHANNEL_ID = "ch-1";
    private static final String CHANNEL_GB_ID = "34020000001310000001";

    @Test void motionAlarmCodeMatchesVoglanderV1AndNonMotionCodesStayDistinct() {
        var motion = GbEvents.alarmCode("motion");
        assertNotNull(motion);
        assertEquals("5", motion.method());
        assertEquals("2", motion.type());
        assertEquals("motion", GbEvents.alarmType("5", "2"));

        for (String nonMotion : new String[]{"video-loss", "storage", "tamper"}) {
            var code = GbEvents.alarmCode(nonMotion);
            assertNotNull(code, nonMotion);
            assertFalse("5".equals(code.method()) && "2".equals(code.type()),
                    () -> nonMotion + " must not collide with V1 motion.detected (5/2)");
        }
    }

    @Test void emitsVoglanderV1MotionNotifyAlarmXmlWithNestedInfoAndLocalAlarmTime() throws Exception {
        try (var peer = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             var engine = new GbEngine("127.0.0.1", peer.getLocalPort())) {
            peer.setSoTimeout(4000);

            var register = engine.start(DEVICE_GB_ID);
            answerRegister200(peer);
            assertTrue(register.get(4, TimeUnit.SECONDS));

            var config = new Properties();
            config.setProperty("gb.lab.host", "127.0.0.1");
            config.setProperty("gb.lab.port", Integer.toString(peer.getLocalPort()));
            config.setProperty("gb.lab.zone", "Asia/Shanghai");
            var settings = new GbSettings(config, "lab");
            var snapshotHolder = new ObjectNode[]{snapshotWithAlarm("motion", "ev-motion-1", "2026-12-25T08:30:00Z", 2)};
            DevicePort port = stubPort(snapshotHolder);
            var plan = new GbPlan(port, ZoneId.of("Asia/Shanghai"));
            var monitor = new SingleGbMonitor();

            try (var service = new GbService(port, settings, engine, monitor, DEVICE_GB_ID, plan)) {
                var events = new GbEvents(service);

                // 1. V1 motion.detected wire packet
                events.changed("alarm:motion", CHANNEL_ID, snapshotHolder[0]);
                String motionXml = receiveAlarmMessageAndAck(peer);
                assertTrue(motionXml.contains("<Notify>") && motionXml.contains("<CmdType>Alarm</CmdType>"), motionXml);
                assertTrue(motionXml.contains("<DeviceID>" + CHANNEL_GB_ID + "</DeviceID>"),
                        "NVR/IPC channel gbId must appear in <DeviceID>: " + motionXml);
                assertTrue(motionXml.contains("<AlarmPriority>2</AlarmPriority>"), motionXml);
                assertTrue(motionXml.contains("<AlarmMethod>5</AlarmMethod>"), motionXml);
                assertTrue(motionXml.contains("<Info><AlarmType>2</AlarmType></Info>"),
                        "AlarmType=2 must be nested under <Info>: " + motionXml);
                // 2026-12-25T08:30:00Z in Asia/Shanghai -> local offset-less 2026-12-25T16:30:00
                assertTrue(motionXml.contains("<AlarmTime>2026-12-25T16:30:00</AlarmTime>"), motionXml);
                Matcher sn = Pattern.compile("<SN>([0-9]+)</SN>").matcher(motionXml);
                assertTrue(sn.find() && !sn.group(1).isBlank(), motionXml);

                // 2. Non-motion tamper (5/13) must not emit Info/AlarmType=2
                snapshotHolder[0] = snapshotWithAlarm("tamper", "ev-tamper-1", "2026-12-25T08:31:00Z", 3);
                events.changed("alarm:tamper", CHANNEL_ID, snapshotHolder[0]);
                String tamperXml = receiveAlarmMessageAndAck(peer);
                assertTrue(tamperXml.contains("<AlarmMethod>5</AlarmMethod>"), tamperXml);
                assertTrue(tamperXml.contains("<Info><AlarmType>13</AlarmType></Info>"), tamperXml);
                assertFalse(tamperXml.contains("<AlarmType>2</AlarmType>"), tamperXml);

                // 3. Non-motion storage (6/1) must not emit AlarmMethod=5
                snapshotHolder[0] = snapshotWithAlarm("storage", "ev-storage-1", "2026-12-25T08:32:00Z", 1);
                events.changed("alarm:storage", CHANNEL_ID, snapshotHolder[0]);
                String storageXml = receiveAlarmMessageAndAck(peer);
                assertTrue(storageXml.contains("<AlarmMethod>6</AlarmMethod>"), storageXml);
                assertTrue(storageXml.contains("<Info><AlarmType>1</AlarmType></Info>"), storageXml);
                assertFalse(storageXml.contains("<AlarmMethod>5</AlarmMethod>"), storageXml);
            }
        }
    }

    private static ObjectNode snapshotWithAlarm(String type, String eventId, String isoUtc, int priority) {
        ObjectNode root = JSON.createObjectNode();
        root.put("gbId", DEVICE_GB_ID);
        ArrayNode channels = root.putArray("channels");
        ObjectNode ch = channels.addObject();
        ch.put("channelId", CHANNEL_ID);
        ch.put("gbId", CHANNEL_GB_ID);
        ch.put("armed", true);
        ch.put("online", true);
        ArrayNode alarms = ch.putArray("alarms");
        ObjectNode alarm = alarms.addObject();
        alarm.put("eventId", eventId);
        alarm.put("type", type);
        alarm.put("state", "active");
        alarm.put("time", isoUtc);
        alarm.put("priority", priority);
        return root;
    }

    private static DevicePort stubPort(ObjectNode[] snapshotHolder) {
        return new DevicePort() {
            @Override public ObjectNode snapshot() { return snapshotHolder[0]; }
            @Override public DeviceMedia media() { return null; }
            @Override public void reboot() {}
            @Override public void change(String channelId, String operation, ObjectNode args) {}
        };
    }

    private static void answerRegister200(DatagramSocket peer) throws Exception {
        var packet = readPacket(peer);
        String wire = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
        assertTrue(wire.startsWith("REGISTER "), wire);
        reply200(peer, packet, wire);
    }

    private static String receiveAlarmMessageAndAck(DatagramSocket peer) throws Exception {
        var packet = readPacket(peer);
        String wire = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
        assertTrue(wire.startsWith("MESSAGE "), wire);
        reply200(peer, packet, wire);
        int sep = wire.indexOf("\r\n\r\n");
        assertTrue(sep > 0, wire);
        return wire.substring(sep + 4);
    }

    private static DatagramPacket readPacket(DatagramSocket peer) throws Exception {
        byte[] buf = new byte[16384];
        var packet = new DatagramPacket(buf, buf.length);
        peer.receive(packet);
        return packet;
    }

    private static void reply200(DatagramSocket peer, DatagramPacket packet, String wire) throws Exception {
        String response = "SIP/2.0 200 OK\r\n"
                + "Via: " + header(wire, "Via") + "\r\n"
                + "From: " + header(wire, "From") + "\r\n"
                + "To: " + header(wire, "To") + ";tag=contract-peer\r\n"
                + "Call-ID: " + header(wire, "Call-ID") + "\r\n"
                + "CSeq: " + header(wire, "CSeq") + "\r\n"
                + "Content-Length: 0\r\n\r\n";
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        peer.send(new DatagramPacket(bytes, bytes.length, packet.getSocketAddress()));
    }

    private static String header(String wire, String name) {
        for (String line : wire.split("\r\n")) {
            if (line.regionMatches(true, 0, name + ":", 0, name.length() + 1)) {
                return line.substring(name.length() + 1).trim();
            }
        }
        return fail("Missing SIP header " + name + " in:\n" + wire);
    }
}
