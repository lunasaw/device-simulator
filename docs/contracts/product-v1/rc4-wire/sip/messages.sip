### heartbeat
MESSAGE sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-ka1
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=ka1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>
Call-ID: keepalive-1@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 171

<?xml version="1.0" encoding="GB18030"?>
<Notify>
<CmdType>Keepalive</CmdType>
<SN>702</SN>
<DeviceID>34020000001320000007</DeviceID>
<Status>OK</Status>
</Notify>
### heartbeat-ok
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-ka1
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=ka1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=rxheartbeat
Call-ID: keepalive-1@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### query
MESSAGE sip:34020000001320000007@127.0.0.1:5062;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-cat2022
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper22
To: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>
Call-ID: catalog-2022@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 146

<?xml version="1.0" encoding="GB18030"?>
<Query>
<CmdType>Catalog</CmdType>
<SN>706</SN>
<DeviceID>34020000001320000007</DeviceID>
</Query>
### query-ok
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-cat2022
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper22
To: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=rxquery
Call-ID: catalog-2022@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### page1
MESSAGE sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-page1
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>
Call-ID: catalog-page1@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 563

<?xml version="1.0" encoding="GB18030"?>
<Response>
<CmdType>Catalog</CmdType>
<SN>706</SN>
<DeviceID>34020000001320000007</DeviceID>
<SumNum>2</SumNum>
<DeviceList Num="1"><Item><DeviceID>34020000001310000007</DeviceID><Name>北门𠀀</Name><Manufacturer>Demo</Manufacturer><Model>PTZ</Model><Owner>Local</Owner><CivilCode>340200</CivilCode><Address>北门𠀀</Address><Parental>0</Parental><ParentID>34020000001320000007</ParentID><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList>
</Response>
### page1-ok
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-page1
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=rxpage1
Call-ID: catalog-page1@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### page2
MESSAGE sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-page2
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>
Call-ID: catalog-page2@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 555

<?xml version="1.0" encoding="GB18030"?>
<Response>
<CmdType>Catalog</CmdType>
<SN>706</SN>
<DeviceID>34020000001320000007</DeviceID>
<SumNum>2</SumNum>
<DeviceList Num="1"><Item><DeviceID>34020000001310000008</DeviceID><Name>南门</Name><Manufacturer>Demo</Manufacturer><Model>PTZ</Model><Owner>Local</Owner><CivilCode>340200</CivilCode><Address>南门</Address><Parental>0</Parental><ParentID>34020000001320000007</ParentID><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList>
</Response>
### page2-ok
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-page2
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=rxpage2
Call-ID: catalog-page2@127.0.0.1
CSeq: 1 MESSAGE
Content-Length: 0
### empty
MESSAGE sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-empty
From: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>
Call-ID: catalog-empty@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 195

<?xml version="1.0" encoding="GB18030"?>
<Response>
<CmdType>Catalog</CmdType>
<SN>706</SN>
<DeviceID>34020000001320000007</DeviceID>
<SumNum>0</SumNum>
<DeviceList Num="0"/>
</Response>
