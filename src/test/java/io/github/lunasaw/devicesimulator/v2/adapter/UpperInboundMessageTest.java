package io.github.lunasaw.devicesimulator.v2.adapter;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sip.header.CSeqHeader;
import javax.sip.message.Request;
import java.net.InetSocketAddress;

import static io.github.lunasaw.devicesimulator.v2.adapter.UpperSipFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

class UpperInboundMessageTest {
    private UpperSipFixture f;
    private static final String CHANNEL = "34020000001310000102";

    @BeforeEach void setup() throws Exception {
        f = new UpperSipFixture();
        f.startNone();
    }

    @AfterEach void cleanup() { f.close(); }

    static Request alarm(String channel, int seq) throws Exception {
        return message(DEVICE, LoopbackSipSupport.manscdp("Notify", "Alarm", "704", channel,
                "<AlarmPriority>2</AlarmPriority><AlarmMethod>5</AlarmMethod><AlarmTime>2026-12-23T10:00:00</AlarmTime>"), seq);
    }

    static Request heartbeat(String device, int seq) throws Exception {
        return message(DEVICE, LoopbackSipSupport.manscdp("Notify", "Keepalive", "702", device, "<Status>OK</Status>"), seq);
    }

    @Test void unregisteredOrForgedAlarmNeverIncrementsTheUpperCounter() throws Exception {
        assertThat(f.udp.reply(alarm(CHANNEL, 1)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperAlarmCount("U1")).isZero();
        assertThat(f.udp.reply(register(2, 60)).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(alarm(CHANNEL, 3), new InetSocketAddress("127.0.0.1", 5666)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.upperAlarmCount("U1")).isZero();
        assertThat(f.gateway.registrations("U1", 3).get(0).path("alarmCount").asInt(-1)).isZero();
    }

    @Test void alarmWithSharedChannelIsAttributedToTheSenderLeaseAndDeduplicated() throws Exception {
        assertThat(f.udp.reply(register(1, 60)).getStatusCode()).isEqualTo(200);
        var registration = f.event();
        Request alarm = alarm(CHANNEL, 2);
        assertThat(f.udp.reply(alarm).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(alarm).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(alarm(CHANNEL, 3)).getStatusCode()).isEqualTo(200);
        var event = f.event();
        assertThat(event.leaseId()).isEqualTo(registration.leaseId());
        assertThat(event.deviceGbId()).isEqualTo(DEVICE);
        assertThat(event.method()).isEqualTo("ALARM");
        assertThat(f.gateway.upperAlarmCount("U1")).isOne();
        var row = f.gateway.registrations("U1", 3).get(0);
        assertThat(row.path("alarmCount").asInt()).isOne();
        assertThat(row.has("lastHeartbeatAt")).isFalse();
        assertThat(f.events).isEmpty();
    }

    @Test void keepaliveRequiresRegisteredSourceAndMatchingXmlIdentity() throws Exception {
        assertThat(f.udp.reply(heartbeat(DEVICE, 1)).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(register(2, 60)).getStatusCode()).isEqualTo(200);
        assertThat(f.udp.reply(heartbeat(OTHER, 3)).getStatusCode()).isEqualTo(403);
        assertThat(f.udp.reply(heartbeat(DEVICE, 4), new InetSocketAddress("127.0.0.2", 5062)).getStatusCode()).isEqualTo(403);
        assertThat(f.gateway.registrations("U1", 3).get(0).has("lastHeartbeatAt")).isFalse();
    }

    @ParameterizedTest @ValueSource(strings = {"<bad>", "<!DOCTYPE Notify><Notify/>",
            "<Notify><CmdType>Keepalive</CmdType></Notify>", "<Notify><CmdType>Alarm</CmdType><SN>2</SN></Notify>",
            "<Notify><CmdType>Keepalive</CmdType><SN>3</SN><DeviceID>34020000001320000007</DeviceID>"
                    + "<DeviceID>34020000001320000007</DeviceID><Status>OK</Status></Notify>"})
    void malformedNotifyMustNotGetAnOk(String xml) throws Exception {
        assertThat(f.udp.reply(message(DEVICE, xml, 2)).getStatusCode()).isNotEqualTo(200);
        assertThat(f.gateway.upperAlarmCount("U1")).isZero();
    }

    @Test void unsupportedMethodDoesNotReceiveAFalseSuccess() throws Exception {
        var request = heartbeat(DEVICE, 1);
        request.setMethod(Request.SUBSCRIBE);
        ((CSeqHeader) request.getHeader(CSeqHeader.NAME)).setMethod(Request.SUBSCRIBE);
        assertThat(f.udp.reply(request).getStatusCode()).isEqualTo(501);
    }

    @Test void lateQueryResponseDoesNotReceiveAFalseSuccess() throws Exception {
        var xml = LoopbackSipSupport.manscdp("Response", "Catalog", "705", DEVICE, "<SumNum>0</SumNum>");
        assertThat(f.udp.reply(message(DEVICE, xml, 2)).getStatusCode()).isNotEqualTo(200);
    }
}
