### initial
REGISTER sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t1
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>
Call-ID: tcp-reg@127.0.0.1
CSeq: 1 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>
Max-Forwards: 70
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### challenge
SIP/2.0 401 Unauthorized
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t1
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=challenge
Call-ID: tcp-reg@127.0.0.1
CSeq: 1 REGISTER
X-GB-Ver: 3.0
Content-Length: 0
### none
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t1
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=none
Call-ID: tcp-reg@127.0.0.1
CSeq: 1 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;expires=3600
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### retry
REGISTER sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t2
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>
Call-ID: tcp-reg@127.0.0.1
CSeq: 2 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>
Max-Forwards: 70
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### busy
SIP/2.0 486 Busy Here
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t2
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=busy
Call-ID: tcp-reg@127.0.0.1
CSeq: 2 REGISTER
X-GB-Ver: 3.0
Content-Length: 0
### denied
SIP/2.0 403 Forbidden
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t2
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=denied
Call-ID: tcp-reg@127.0.0.1
CSeq: 2 REGISTER
X-GB-Ver: 3.0
Content-Length: 0
### accepted
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t2
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=accepted
Call-ID: tcp-reg@127.0.0.1
CSeq: 2 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;expires=3600
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### refresh
REGISTER sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t3
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>
Call-ID: tcp-reg@127.0.0.1
CSeq: 3 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>
Max-Forwards: 70
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### renewed
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t3
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=renewed
Call-ID: tcp-reg@127.0.0.1
CSeq: 3 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>;expires=3600
X-GB-Ver: 3.0
Expires: 3600
Content-Length: 0
### logout
REGISTER sip:34020000002000000001@127.0.0.1:5060;transport=tcp SIP/2.0
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t4
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>
Call-ID: tcp-reg@127.0.0.1
CSeq: 4 REGISTER
Contact: <sip:34020000001320000007@127.0.0.1:5062;transport=tcp>
Max-Forwards: 70
X-GB-Ver: 3.0
Expires: 0
Content-Length: 0
### gone
SIP/2.0 200 OK
Via: SIP/2.0/TCP 127.0.0.1:5062;branch=z9hG4bK-t4
From: <sip:34020000001320000007@3402000000>;tag=reg1
To: <sip:34020000001320000007@3402000000>;tag=gone
Call-ID: tcp-reg@127.0.0.1
CSeq: 4 REGISTER
X-GB-Ver: 3.0
Expires: 0
Content-Length: 0
