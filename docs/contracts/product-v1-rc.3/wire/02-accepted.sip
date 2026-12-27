SIP/2.0 200 OK
Via: SIP/2.0/UDP 127.0.0.1:5060;branch=z9hG4bK-invite
From: <sip:34020000002000000001@127.0.0.1:5060>;tag=upper1
To: <sip:34020000001310000007@127.0.0.1:5062>;tag=cam1
Call-ID: live-1@127.0.0.1
CSeq: 1 INVITE
Contact: <sip:34020000001310000007@127.0.0.1:5062>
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
