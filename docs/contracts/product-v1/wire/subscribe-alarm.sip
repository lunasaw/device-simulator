SUBSCRIBE sip:34020000001320000007@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-sub1
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=sub-u1
To: <sip:34020000001320000007@127.0.0.1:5062>
Call-ID: sub-alarm-1@127.0.0.1
CSeq: 1 SUBSCRIBE
Contact: <sip:34020000002000000001@127.0.0.1:5060>
Event: presence
Expires: 120
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 257

<?xml version="1.0" encoding="GB2312"?>
<Query>
<CmdType>Alarm</CmdType>
<SN>703</SN>
<DeviceID>34020000001320000007</DeviceID>
<StartAlarmPriority>1</StartAlarmPriority>
<EndAlarmPriority>4</EndAlarmPriority>
<AlarmMethod>0</AlarmMethod>
</Query>
