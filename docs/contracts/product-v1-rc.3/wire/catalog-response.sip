MESSAGE sip:34020000002000000001@127.0.0.1:5060 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5062;branch=z9hG4bK-device
From: <sip:34020000001320000007@127.0.0.1:5062>;tag=device1
To: <sip:34020000002000000001@127.0.0.1:5060>
Call-ID: catalog-device@127.0.0.1
CSeq: 1 MESSAGE
Max-Forwards: 70
Content-Type: Application/MANSCDP+xml
Content-Length: 554

<?xml version="1.0" encoding="GB2312"?>
<Response>
<CmdType>Catalog</CmdType>
<SN>701</SN>
<DeviceID>34020000001320000007</DeviceID>
<SumNum>1</SumNum>
<DeviceList Num="1"><Item><DeviceID>34020000001310000007</DeviceID><Name>Gate</Name><Manufacturer>Demo</Manufacturer><Model>PTZ</Model><Owner>Local</Owner><CivilCode>340200</CivilCode><Address>Gate</Address><Parental>0</Parental><ParentID>34020000001320000007</ParentID><SafetyWay>0</SafetyWay><RegisterWay>1</RegisterWay><Secrecy>0</Secrecy><Status>ON</Status></Item></DeviceList>
</Response>
