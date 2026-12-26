"""Check synthetic native message correlations offline, without sending packets."""
from pathlib import Path
from struct import unpack
from xml.etree import ElementTree as ET

WIRE = Path(__file__).resolve().parent / "wire"


def check(condition, detail):
    if not condition:
        raise ValueError(detail)


def message(path):
    text = path.read_text(encoding="ascii")
    headers, _, body = text.partition("\n\n")
    start, *rest = headers.splitlines()
    fields = dict(line.split(": ", 1) for line in rest)
    check(len(fields) == len(rest), path)
    wire_body = body.replace("\n", "\r\n").encode("ascii")
    check(int(fields.get("Content-Length", 0)) == len(wire_body), path)
    check("Authorization" not in fields, path)
    return start, fields, body


def verify_wire():
    sip = {p.stem: message(p) for p in WIRE.glob("*.sip")}
    dialogs = ["01-invite", "02-accepted", "03-ack", "04-bye", "05-released", "02-rejected", "03-rejected-ack"]
    legs = [sip[k][1] for k in dialogs]
    check(len({x["Call-ID"] for x in legs}) == len({x["From"] for x in legs}) == 1, "crossed SIP dialog")
    check([x["CSeq"] for x in legs] == ["1 INVITE", "1 INVITE", "1 ACK", "2 BYE", "2 BYE",
                                         "1 INVITE", "1 ACK"], "SIP CSeq")
    check(legs[0]["Via"] == legs[1]["Via"] == legs[5]["Via"] == legs[6]["Via"] != legs[2]["Via"],
          "INVITE transaction")
    check(len({x["To"] for x in legs[1:5]}) == 1 and legs[4]["To"] != legs[5]["To"] == legs[6]["To"],
          "SIP tags")
    check(legs[3]["Via"] == legs[4]["Via"], "BYE transaction")
    check(sip[dialogs[5]][0].startswith("SIP/2.0 488 "), "rejection")
    q, r = sip["catalog-query"], sip["catalog-response"]
    check(q[1]["Call-ID"] != r[1]["Call-ID"], "reverse transaction")
    request, result = ET.fromstring(q[2]), ET.fromstring(r[2])
    for key in ["SN", "DeviceID", "CmdType"]:
        check(request.findtext(key) and request.findtext(key) == result.findtext(key), key)
    check(int(result.findtext("SumNum")) == int(result.find("DeviceList").get("Num"))
          == len(result.findall("./DeviceList/Item")), "catalog count")
    check(result.findtext("./DeviceList/Item/DeviceID") in sip[dialogs[0]][0], "catalog target")
    # REGISTER handshake, rejection, and unregister
    regs = [sip[k] for k in ("register-01-initial", "register-02-challenge", "register-03-ok",
                             "register-03-rejected", "register-04-unregister")]
    check(len({r[1]["Call-ID"] for r in regs}) == 1, "REGISTER Call-ID")
    check(regs[0][1]["Via"] == regs[1][1]["Via"] and regs[1][0].startswith("SIP/2.0 401 "), "REGISTER challenge")
    check("WWW-Authenticate" in regs[1][1] and 'realm="3402000000"' in regs[1][1]["WWW-Authenticate"], "Digest realm")
    check(regs[2][0].startswith("SIP/2.0 200 ") and regs[2][1]["Expires"] == "3600", "REGISTER 200")
    check(regs[3][0].startswith("SIP/2.0 403 ") and regs[3][1]["CSeq"] == "2 REGISTER", "REGISTER 403")
    check(regs[4][1]["Expires"] == "0" and regs[4][1]["CSeq"] == "3 REGISTER", "REGISTER unregister")

    # Keepalive, SUBSCRIBE/NOTIFY, PTZ, MANSRTSP INFO, GB28181-2022
    ka = ET.fromstring(sip["keepalive"][2])
    check(ka.findtext("CmdType") == "Keepalive" and ka.findtext("Status") == "OK", "Keepalive XML")
    sub, notf = sip["subscribe-alarm"], sip["notify-alarm"]
    check(sub[1]["Call-ID"] == notf[1]["Call-ID"] and sub[1]["Event"] == notf[1]["Event"] == "presence", "SUBSCRIBE dialog")
    check(notf[1]["Subscription-State"].startswith("active;"), "NOTIFY state")
    check(ET.fromstring(sub[2]).findtext("CmdType") == ET.fromstring(notf[2]).findtext("CmdType") == "Alarm", "Alarm XML")
    ptz = ET.fromstring(sip["ptz-control"][2])
    check(ptz.findtext("CmdType") == "DeviceControl" and ptz.findtext("PTZCmd") == "A50F018100010037", "PTZ XML")
    info = sip["playback-info"]
    check(info[1]["Content-Type"] == "Application/MANSRTSP" and "Scale: 2.0" in info[2] and "Range: npt=600-" in info[2], "MANSRTSP INFO")
    check('encoding="GB18030"' in sip["catalog-2022"][2], "GB28181-2022 encoding")

    # ONVIF SOAP & WS-Discovery & PullPoint
    soap = {p.stem: ET.parse(p).getroot() for p in WIRE.glob("*.xml")}
    ws = "{http://www.w3.org/2005/08/addressing}"
    msg_id = soap["get-device-information"].findtext(".//" + ws + "MessageID")
    for key in ["not-authorized", "device-information"]:
        check(msg_id and soap[key].findtext(".//" + ws + "RelatesTo") == msg_id, key)
    check(soap["not-authorized"].findtext(".//{*}Subcode/{*}Value") == "ter:NotAuthorized", "SOAP Fault")
    check(soap["device-information"].findtext(".//{*}SerialNumber") == "DS-007", "device identity")
    wsa04 = "{http://schemas.xmlsoap.org/ws/2004/08/addressing}"
    probe_id = soap["onvif-probe"].findtext(".//" + wsa04 + "MessageID")
    check(probe_id and soap["onvif-probe-matches"].findtext(".//" + wsa04 + "RelatesTo") == probe_id, "WS-Discovery correlation")
    check(soap["onvif-probe-matches"].findtext(".//{*}EndpointReference/{*}Address") ==
          "urn:uuid:00000000-0000-4000-8000-000000000007", "WS-Discovery EPR")
    check(soap["onvif-pull-messages"].findtext(".//{*}Topic") and
          soap["onvif-pull-messages"].find(".//{*}SimpleItem[@Name='IsMotion']").get("Value") == "true", "PullPoint motion")

    # RTSP SETUP, PLAY, TEARDOWN
    rtsp = {p.stem: message(p) for p in WIRE.glob("*.rtsp")}
    check({rtsp[k][1]["CSeq"] for k in ("play", "play-ok", "play-failed")} == {"3"}, "RTSP PLAY CSeq")
    check(rtsp["rtsp-setup"][1]["CSeq"] == "2" and "interleaved=0-1" in rtsp["rtsp-setup"][1]["Transport"], "RTSP SETUP")
    check(rtsp["rtsp-teardown"][1]["CSeq"] == "4" and rtsp["rtsp-teardown"][1]["Session"] == rtsp["play"][1]["Session"], "RTSP TEARDOWN")
    check(rtsp["play-ok"][1]["Session"] == rtsp["play"][1]["Session"], "RTSP Session")
    check(rtsp["play-failed"][0].startswith("RTSP/1.0 454 "), "RTSP failure")

    # PS/RTP prefix
    raw = bytes.fromhex((WIRE / "ps-rtp.hex").read_text())
    flags, pt, seq, timestamp, ssrc = unpack("!BBHII", raw[:12])
    check(flags == 0x80 and raw[12:] == b"\x00\x00\x01\xba", "RTP / PS prefix")
    for leg, direction in zip(dialogs[:2], ("recvonly", "sendonly")):
        sdp = sip[leg][2].splitlines()
        check(f"y={ssrc:010}" in sdp and f"a=rtpmap:{pt} PS/90000" in sdp and "a=" + direction in sdp, leg)
    check(seq == 101 and timestamp == 90000, "RTP clock sample")
    check(len(sip) == 20 and len(rtsp) == 5 and len(soap) == 6, "fixture coverage")
    return len(sip) + len(rtsp) + len(soap) + 1


if __name__ == "__main__":
    print(verify_wire(), "synthetic messages and media prefixes checked")
