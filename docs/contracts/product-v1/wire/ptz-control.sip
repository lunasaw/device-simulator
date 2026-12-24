MESSAGE sip:34020000001310000007@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-ptz1
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=ptz-u1
To: <sip:34020000001310000007@127.0.0.1:5062>
Call-ID: ptz-1@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 190

<?xml version="1.0" encoding="GB2312"?>
<Control>
<CmdType>DeviceControl</CmdType>
<SN>705</SN>
<DeviceID>34020000001310000007</DeviceID>
<PTZCmd>A50F018100010037</PTZCmd>
</Control>
