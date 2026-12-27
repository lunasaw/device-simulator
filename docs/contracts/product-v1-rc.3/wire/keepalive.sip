MESSAGE sip:34020000002000000001@127.0.0.1:5060 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bK-ka1
From: <sip:34020000001320000007@127.0.0.1:5062>;tag=ka1
To: <sip:34020000002000000001@127.0.0.1:5060>
Call-ID: keepalive-1@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 170

<?xml version="1.0" encoding="GB2312"?>
<Notify>
<CmdType>Keepalive</CmdType>
<SN>702</SN>
<DeviceID>34020000001320000007</DeviceID>
<Status>OK</Status>
</Notify>
