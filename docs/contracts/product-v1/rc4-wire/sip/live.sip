### invite
INVITE sip:34020000001310000007@127.0.0.1:5062;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>
Call-ID: live-tcp-1@127.0.0.1
CSeq: 1 INVITE
Max-Forwards: 70
Contact: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>
Subject: 34020000001310000007:0100000001,34020000002000000001:0
Content-Type: application/sdp
Content-Length: 159

v=0
o=34020000002000000001 0 0 IN IP4 127.0.0.1
s=Play
c=IN IP4 127.0.0.1
t=0 0
m=video 15000 RTP/AVP 96
a=recvonly
a=rtpmap:96 PS/90000
y=0100000001
### answer
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>;tag=cam1
Call-ID: live-tcp-1@127.0.0.1
CSeq: 1 INVITE
Contact: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>
Content-Type: application/sdp
Content-Length: 159

v=0
o=34020000001310000007 0 0 IN IP4 127.0.0.1
s=Play
c=IN IP4 127.0.0.1
t=0 0
m=video 15002 RTP/AVP 96
a=sendonly
a=rtpmap:96 PS/90000
y=0100000001
### ack
ACK sip:34020000001310000007@127.0.0.1:5062;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-ack
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>;tag=cam1
Call-ID: live-tcp-1@127.0.0.1
CSeq: 1 ACK
Max-Forwards: 70
Content-Length: 0
### bye
BYE sip:34020000001310000007@127.0.0.1:5062;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-bye
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>;tag=cam1
Call-ID: live-tcp-1@127.0.0.1
CSeq: 2 BYE
Max-Forwards: 70
Content-Length: 0
### released
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK-bye
From: <sip:34020000002000000001@127.0.0.1:5060;transport=tcp>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062;transport=tcp>;tag=cam1
Call-ID: live-tcp-1@127.0.0.1
CSeq: 2 BYE
Content-Length: 0
