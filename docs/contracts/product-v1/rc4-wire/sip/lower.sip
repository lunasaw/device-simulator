### ptz-a
MESSAGE sip:34020000001310000102@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-ptza
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=ptz-u1
To: <sip:34020000001310000102@127.0.0.1:5062>
Call-ID: ptz-a@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 190

<?xml version="1.0" encoding="GB2312"?>
<Control>
<CmdType>DeviceControl</CmdType>
<SN>705</SN>
<DeviceID>34020000001310000102</DeviceID>
<PTZCmd>A50F018100010037</PTZCmd>
</Control>
### ok-a
SIP/2.0 200 OK
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-ptza
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=ptz-u1
To: <sip:34020000001310000102@127.0.0.1:5062>;tag=lower
Call-ID: ptz-a@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### alarm-a
MESSAGE sip:34020000002000000001@127.0.0.1:5060 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bK-alarma
From: <sip:34020000002000000009@127.0.0.1:5062>;tag=alarma
To: <sip:34020000002000000001@127.0.0.1:5060>
Call-ID: alarm-a@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 253

<?xml version="1.0" encoding="GB2312"?>
<Notify>
<CmdType>Alarm</CmdType>
<SN>704</SN>
<DeviceID>34020000001310000102</DeviceID>
<AlarmPriority>2</AlarmPriority>
<AlarmMethod>5</AlarmMethod>
<AlarmTime>2026-12-23T10:00:00</AlarmTime>
</Notify>
### ptz-b
MESSAGE sip:34020000001310000202@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.2:5060;branch=z9hG4bK-ptzb
From: <sip:34020000002000000002@127.0.0.2:5060>;tag=ptz-u1
To: <sip:34020000001310000202@127.0.0.1:5062>
Call-ID: ptz-b@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 190

<?xml version="1.0" encoding="GB2312"?>
<Control>
<CmdType>DeviceControl</CmdType>
<SN>705</SN>
<DeviceID>34020000001310000202</DeviceID>
<PTZCmd>A50F018100010037</PTZCmd>
</Control>
### ok-b
SIP/2.0 200 OK
Via: SIP/2.0/UDP 127.0.0.2:5060;branch=z9hG4bK-ptzb
From: <sip:34020000002000000002@127.0.0.2:5060>;tag=ptz-u1
To: <sip:34020000001310000202@127.0.0.1:5062>;tag=lower
Call-ID: ptz-b@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### alarm-b
MESSAGE sip:34020000002000000002@127.0.0.2:5060 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bK-alarmb
From: <sip:34020000002000000009@127.0.0.1:5062>;tag=alarmb
To: <sip:34020000002000000002@127.0.0.2:5060>
Call-ID: alarm-b@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 253

<?xml version="1.0" encoding="GB2312"?>
<Notify>
<CmdType>Alarm</CmdType>
<SN>704</SN>
<DeviceID>34020000001310000202</DeviceID>
<AlarmPriority>2</AlarmPriority>
<AlarmMethod>5</AlarmMethod>
<AlarmTime>2026-12-23T10:00:00</AlarmTime>
</Notify>
### denied
MESSAGE sip:34020000001310000003@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-ptzdenied
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=ptz-u1
To: <sip:34020000001310000003@127.0.0.1:5062>
Call-ID: ptz-denied@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 190

<?xml version="1.0" encoding="GB2312"?>
<Control>
<CmdType>DeviceControl</CmdType>
<SN>705</SN>
<DeviceID>34020000001310000003</DeviceID>
<PTZCmd>A50F018100010037</PTZCmd>
</Control>
### forbidden
SIP/2.0 403 Forbidden
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-ptzdenied
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=ptz-u1
To: <sip:34020000001310000003@127.0.0.1:5062>;tag=denied
Call-ID: ptz-denied@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
