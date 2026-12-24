NOTIFY sip:34020000002000000001@127.0.0.1:5060 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bK-not1
From: <sip:34020000001320000007@127.0.0.1:5062>;tag=sub-d1
To: <sip:34020000002000000001@127.0.0.1:5060>;tag=sub-u1
Call-ID: sub-alarm-1@127.0.0.1
CSeq: 1 NOTIFY
Event: presence
Subscription-State: active;expires=115
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 253

<?xml version="1.0" encoding="GB2312"?>
<Notify>
<CmdType>Alarm</CmdType>
<SN>704</SN>
<DeviceID>34020000001310000007</DeviceID>
<AlarmPriority>2</AlarmPriority>
<AlarmMethod>5</AlarmMethod>
<AlarmTime>2026-12-23T10:00:00</AlarmTime>
</Notify>
