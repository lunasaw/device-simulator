### trying
SIP/2.0 100 Trying
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>
Call-ID: live-1@127.0.0.1
CSeq: 1 INVITE
Content-Length: 0
### cancel
CANCEL sip:34020000001310000007@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>
Call-ID: live-1@127.0.0.1
CSeq: 1 CANCEL
Max-Forwards: 70
Content-Length: 0
### cancel-ok
SIP/2.0 200 OK
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>;tag=cancelled
Call-ID: live-1@127.0.0.1
CSeq: 1 CANCEL
Content-Length: 0
### terminated
SIP/2.0 487 Request Terminated
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>;tag=cancelled
Call-ID: live-1@127.0.0.1
CSeq: 1 INVITE
Content-Length: 0
### ack
ACK sip:34020000001310000007@127.0.0.1:5062 SIP/2.0
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>;tag=cancelled
Call-ID: live-1@127.0.0.1
CSeq: 1 ACK
Max-Forwards: 70
Content-Length: 0
