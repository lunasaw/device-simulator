#!/usr/bin/env python3
"""HTTP-only ONVIF checks for one dedicated loopback simulator. Never follows RTSP URLs."""
import argparse
import base64
import hashlib
import http.client
import json
import os
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit
from xml.sax.saxutils import escape

SOAP = "http://www.w3.org/2003/05/soap-envelope"
TYPES = "http://www.onvif.org/ver10/schema"
WSN = "http://docs.oasis-open.org/wsn/b-2"
WSS = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-"
SERVICES = {key: f"http://www.onvif.org/ver{20 if key == 'ptz' else 10}/{key}/wsdl"
            for key in ("device", "media", "ptz", "events", "recording", "search", "replay")}
SERVICES["wsn"] = WSN


def check(condition, message):
    if not condition:
        raise AssertionError(message)


def tag(name, value):
    return f"<m:{name}>{escape(str(value))}</m:{name}>"


def value(node, name):
    result = node.findtext(".//{*}" + name)
    check(result, f"missing {name}")
    return result


def stamp(raw):
    return datetime.fromisoformat(raw.replace("Z", "+00:00"))


def username_token(user, password):
    nonce = os.urandom(20)
    created = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    digest = hashlib.sha1(nonce + created.encode() + password.encode()).digest()
    return f"""<s:Header><w:Security xmlns:w="{WSS}wssecurity-secext-1.0.xsd">
        <w:UsernameToken><w:Username>{escape(user)}</w:Username>
        <w:Password Type="{WSS}username-token-profile-1.0#PasswordDigest">{base64.b64encode(digest).decode()}</w:Password>
        <w:Nonce>{base64.b64encode(nonce).decode()}</w:Nonce>
        <u:Created xmlns:u="{WSS}wssecurity-utility-1.0.xsd">{created}</u:Created>
        </w:UsernameToken></w:Security></s:Header>"""


class Camera:
    def __init__(self, args):
        self.args = args
        self.urls = {"device": args.endpoint}
        self.origin = urlsplit(args.endpoint)
        self.calls = []
        self.password = Path(args.password_file).read_text().removesuffix("\n") if args.user else None
        check(self.origin.hostname == "127.0.0.1" and self.origin.port, "only loopback candidates")

    def call(self, service, op, fields="", *, url=None, status=200, public=False):
        endpoint = urlsplit(url or self.urls[service])
        check(endpoint.scheme == "http" and endpoint.netloc == self.origin.netloc and not endpoint.username
              and not endpoint.fragment and not endpoint.query and endpoint.path.startswith("/"), "unexpected service origin")
        ns = SERVICES[service]
        header = "" if public or not self.password else username_token(self.args.user, self.password)
        body = f"""<s:Envelope xmlns:s="{SOAP}" xmlns:m="{ns}" xmlns:tt="{TYPES}" xmlns:w="{WSN}">
            {header}<s:Body><m:{op}>{fields}</m:{op}></s:Body></s:Envelope>"""
        step = {"op": op, "expected": status}
        self.calls.append(step)
        conn = http.client.HTTPConnection(endpoint.hostname, endpoint.port, timeout=10)
        try:
            conn.request("POST", endpoint.path, body.encode(), {"Content-Type": "application/soap+xml; charset=utf-8"})
            response = conn.getresponse()
            step["actual"] = response.status
            check(response.status == status, f"{op} HTTP {response.status}, expected {status}")
            root = ET.fromstring(response.read(262145))
        finally:
            conn.close()
        parts = root.find("{" + SOAP + "}Body")
        check(root.tag == "{" + SOAP + "}Envelope" and parts is not None and len(parts) == 1, f"invalid {op} envelope")
        result = parts[0]
        expected = f"{{{ns}}}{op}Response" if status == 200 else f"{{{SOAP}}}Fault"
        check(result.tag == expected, f"{op} response QName")
        if status != 200:
            check(value(result, "Text"), op + " empty Fault")
        return result

    def inspect(self):
        call = self.call
        clock = call("device", "GetSystemDateAndTime", public=True)
        utc = clock.find(".//{*}UTCDateTime")
        actual = datetime(*(int(value(utc, part)) for part in ("Year", "Month", "Day", "Hour", "Minute", "Second")),
                          tzinfo=timezone.utc)
        check(abs(time.time() - actual.timestamp()) < 10, "UTC mismatch")
        if self.password:
            call("device", "GetDeviceInformation", public=True, status=401)
        info = call("device", "GetDeviceInformation")
        for field in ("Manufacturer", "Model", "SerialNumber", "FirmwareVersion", "HardwareId"):
            value(info, field)
        if self.args.model:
            check(value(info, "Model") == self.args.model, "model mismatch")
        if self.args.serial:
            check(value(info, "SerialNumber") == self.args.serial, "serial mismatch")
        directory = call("device", "GetServices", tag("IncludeCapability", "false"))
        addresses = {value(service, "Namespace"): value(service, "XAddr") for service in directory}
        expected = {"device", "media", "ptz", "events"}
        if self.args.replay or self.args.archive or self.args.managed:
            expected.update(("recording", "replay"))
        if self.args.archive or self.args.managed:
            expected.add("search")
        check(set(addresses) == {SERVICES[key] for key in expected} and len(directory) == len(addresses), "service set")
        self.urls = {key: addresses[SERVICES[key]] for key in expected}
        check(self.urls["device"] == self.args.endpoint, "device XAddr")
        for category in ("Media", "All"):
            caps = call("device", "GetCapabilities", tag("Category", category))
            published = {x.text for x in caps.iterfind(".//{*}XAddr")}
            check(published == ({self.urls["media"]} if category == "Media" else set(self.urls.values())), "XAddr set")

    def media(self):
        profiles = self.call("media", "GetProfiles")
        check([p.attrib["token"] for p in profiles] == ["main", "sub"], "profile tokens")
        self.streams = set()
        for p in profiles:
            token = p.attrib["token"]
            check(value(p, "Encoding") == "H264" and all(int(value(p, key)) > 0
                  for key in ("Width", "Height", "FrameRateLimit")), "profile parameters")
            stream = value(self.call("media", "GetStreamUri", SETUP + tag("ProfileToken", token)), "Uri")
            parsed = urlsplit(stream)
            check(parsed.scheme == "rtsp" and parsed.hostname == self.origin.hostname and parsed.path
                  and parsed.port and not parsed.username, "stream URI policy")
            if getattr(self.args, token):
                check(stream == getattr(self.args, token), "unexpected stream URI")
            self.streams.add(stream)
        check(len(self.streams) == 2, "profile streams collide")
        self.call("media", "GetStreamUri", SETUP + tag("ProfileToken", "unknown"), status=400)
        self.call("media", "GetStreamUri", SETUP, status=400)

    def ptz(self):
        def send(op, fields="", token="main", status=200):
            return self.call("ptz", op, tag("ProfileToken", token) + fields, status=status)

        def pose(token="main", state="IDLE"):
            status = send("GetStatus", token=token)
            vector = status.find(".//{*}Position")
            check(status.findtext(".//{*}MoveStatus/{*}PanTilt") == state, "motion state")
            return tuple(float(vector.find("{*}" + elem).attrib[axis])
                         for elem, axis in (("PanTilt", "x"), ("PanTilt", "y"), ("Zoom", "x")))

        def move(values, name="Position", extra="", status=200):
            op = {"Position": "AbsoluteMove", "Translation": "RelativeMove", "Velocity": "ContinuousMove"}[name]
            x, y, z = values
            fields = f'<m:{name}><tt:PanTilt x="{x}" y="{y}"/><tt:Zoom x="{z}"/></m:{name}>'
            return send(op, fields + extra, "sub" if name == "Translation" else "main", status)

        config = self.call("ptz", "GetConfigurations")[0]
        key = config.attrib["token"]
        cfg = self.call("ptz", "GetConfiguration", tag("PTZConfigurationToken", key))
        node = value(cfg, "NodeToken")
        check(self.call("ptz", "GetNodes")[0].attrib["token"] == node, "node token")
        self.call("ptz", "GetNode", tag("NodeToken", node))
        self.call("ptz", "GetNode", tag("NodeToken", "unknown"), status=400)
        options = self.call("ptz", "GetConfigurationOptions", tag("ConfigurationToken", key))
        check(options.findtext(".//{*}PTZTimeout/{*}Max") == "PT30S" and
              options.findtext(".//{*}PTZTimeout/{*}Min") == "PT0.001S", "timeout range")
        for space, low in (("AbsolutePanTiltPositionSpace", "-1"), ("AbsoluteZoomPositionSpace", "0"),
                           ("ContinuousZoomVelocitySpace", "-1")):
            bounds = options.find(".//{*}" + space + "/{*}XRange")
            check(value(bounds, "Min") == low and value(bounds, "Max") == "1", "coordinate range")
        send("GetStatus", token="unknown", status=400)
        before = pose()
        preset = None
        try:
            move((0.2, 0.1, 0.3))
            check(pose("sub") == (0.2, 0.1, 0.3), "absolute move")
            move((0.1, -0.1, 0.1), "Translation")
            target = pose()
            check(all(abs(a - b) < 0.02 for a, b in zip(target, (0.3, 0, 0.4))), "relative move")
            move((2, 0, 0), status=400)
            check(pose() == target, "failed move changed pose")
            preset = value(send("SetPreset", tag("PresetName", "测试 & A")), "PresetToken")
            key = tag("PresetToken", preset)
            for name in ("测试 & A", "入口 <B>"):
                if name.startswith("入口"):
                    send("SetPreset", tag("PresetName", name) + key)
                items = {p.attrib["token"]: value(p, "Name") for p in send("GetPresets", token="sub")}
                check(items.get(preset) == name, "preset name")
            move((0, 0, 0))
            send("GotoPreset", key)
            check(pose() == target, "preset recall")
            send("RemovePreset", key)
            check(not any(p.attrib["token"] == preset for p in send("GetPresets")), "preset removal")
            preset = None
            send("GotoPreset", key, status=400)
            check(pose() == target, "removed preset changed pose")
            move((0.35, 0, 0), "Velocity", tag("Timeout", "PT2S"))
            time.sleep(0.08)
            check(pose(state="MOVING")[0] > target[0], "continuous position")
            send("Stop", tag("PanTilt", "true") + tag("Zoom", "true"))
            stopped = pose()
            time.sleep(0.13)
            check(pose() == stopped, "PTZ drift after Stop")
            move((-0.2, 0, 0), "Velocity", tag("Timeout", "PT0.06S"))
            time.sleep(0.1)
            check(pose()[0] < stopped[0], "auto stop")
        finally:
            if preset:
                send("RemovePreset", tag("PresetToken", preset))
            move(before)
            check(pose() == before, "PTZ cleanup")

    def events(self):
        call = self.call
        props = call("events", "GetEventProperties")
        check(props.find(".//{*}Motion") is not None, "motion topic")
        create = "CreatePullPointSubscription"
        topic = '<m:Filter><w:TopicExpression>RuleEngine/CellMotionDetector/Motion</w:TopicExpression></m:Filter>'
        call("events", create, topic.replace("Motion", "Unknown"), status=400)
        call("events", create, tag("InitialTerminationTime", "PT0S"), status=400)
        fields = tag("Timeout", "PT0S") + tag("MessageLimit", 16)
        short = value(call("events", create, tag("InitialTerminationTime", "PT0.5S")), "Address")
        call("events", "PullMessages", fields, url=short)
        waiting = time.monotonic()
        call("events", "PullMessages", tag("Timeout", "PT3S") + tag("MessageLimit", 1), url=short, status=404)
        check(time.monotonic() - waiting < 2.0, "expired PullPoint did not release waiting reader")
        call("events", "PullMessages", fields, url=short, status=404)
        reply = call("events", create, topic + tag("InitialTerminationTime", "PT30S"))
        address = value(reply, "Address")
        try:
            check(address != short, "expired address reused")
            other = value(call("events", create), "Address")
            try:
                check(other != address, "PullPoint addresses collide")
                batch = call("events", "PullMessages", fields, url=other)
                check(len(batch.findall(".//{*}NotificationMessage")) == 2, "second PullPoint initial events")
            finally:
                call("wsn", "Unsubscribe", url=other)
            later = call("wsn", "Renew", tag("TerminationTime", "PT60S"), url=address)
            check(stamp(value(later, "TerminationTime")) > stamp(value(reply, "TerminationTime")), "renewal")
            call("events", "PullMessages", tag("MessageLimit", 0), url=address, status=400)
            for limit, expected in ((1, ["true"]), (16, ["false"]), (16, [])):
                batch = call("events", "PullMessages", tag("Timeout", "PT0S") + tag("MessageLimit", limit), url=address)
                states = [node.attrib["Value"] for node in batch.iterfind(".//{*}Data/{*}SimpleItem")]
                check(states == expected, "SDK initial motions")
            call("events", "SetSynchronizationPoint", url=address)
            sync = call("events", "PullMessages", fields, url=address)
            message = sync.find(".//{" + TYPES + "}Message")
            check(message.attrib["PropertyOperation"] == "Initialized" and
                  message.find(".//{*}Data/{*}SimpleItem").attrib["Value"] == "false", "SDK sync point")
        finally:
            call("wsn", "Unsubscribe", url=address)
        call("events", "PullMessages", fields, url=address, status=404)

    def archive(self):
        call = self.call
        listing = call("recording", "GetRecordings")
        rec = value(listing, "RecordingToken")
        token = tag("RecordingToken", rec)
        cfg = call("recording", "GetRecordingConfiguration", token)
        check(value(cfg, "Address") == self.args.endpoint, "recording source")
        for service, op in (("recording", "GetRecordingConfiguration"), ("replay", "GetReplayUri")):
            call(service, op, tag("RecordingToken", "missing"), status=400)
        if self.args.managed:
            call("replay", "GetReplayUri", SETUP + token, status=400)
            self.job(rec)
        if "search" in self.urls:
            info = call("search", "GetRecordingInformation", token)
            check(value(info, "RecordingToken") == rec and value(info, "TrackType") == "Video", "archive metadata")
            span = tuple(stamp(value(info, key)) for key in ("EarliestRecording", "LatestRecording"))
            check(span[0] < span[1], "recording duration")
            if self.args.interval:
                check(span == tuple(map(stamp, self.args.interval)), "UTC range mismatch")
            self.search(rec, span)
        playback = value(call("replay", "GetReplayUri", SETUP + token), "Uri")
        endpoint = urlsplit(playback)
        check(endpoint.scheme == "rtsp" and endpoint.hostname == self.origin.hostname and playback not in self.streams,
              "not an isolated archive URI")
        if self.args.replay:
            check(playback == self.args.replay, "archive URI mismatch")

    def search(self, rec, span):
        call = self.call
        begin = "FindRecordings"
        call("search", begin, "<m:Scope/>" + tag("KeepAliveTime", "PT0S"), status=400)
        expired = value(call("search", begin, "<m:Scope/>" + tag("KeepAliveTime", "PT0.1S")), "SearchToken")
        time.sleep(0.15)
        call("search", "GetSearchState", tag("SearchToken", expired), status=400)
        for name, matched in ((rec, True), ("missing", False)):
            scope = f"<m:Scope><tt:IncludedRecordings>{escape(name)}</tt:IncludedRecordings></m:Scope>"
            token = tag("SearchToken", value(call("search", begin, scope + tag("KeepAliveTime", "PT10S")), "SearchToken"))
            try:
                state = call("search", "GetSearchState", token)
                check(value(state, "State") == "Completed", "search state")
                page = "GetRecordingSearchResults"
                call("search", page, token + tag("MaxResults", 0), status=400)
                batch = call("search", page, token + tag("MaxResults", 1))
                items = batch.findall(".//{*}RecordingInformation")
                check(len(items) == int(matched) and value(batch, "SearchState") == "Completed", "search match")
                if matched:
                    check(value(items[0], "RecordingToken") == rec and
                          tuple(stamp(value(items[0], key)) for key in ("EarliestRecording", "LatestRecording")) == span,
                          "search coverage")
                check(call("search", page, token).find(".//{*}RecordingInformation") is None, "duplicate search page")
            finally:
                call("search", "EndSearch", token)
            call("search", "GetSearchState", token, status=400)

    def job(self, rec):
        def invoke(op, fields="", status=200):
            return self.call("recording", op, key + fields, status=status)

        task = value(self.call("recording", "GetRecordingJobs"), "JobToken")
        key = tag("JobToken", task)
        check(task != rec and value(invoke("GetRecordingJobConfiguration"), "RecordingToken") == rec, "job mapping")
        mode = "SetRecordingJobMode"
        invoke(mode, tag("Mode", "invalid"), status=400)
        op = "GetRecordingJobState"
        check(invoke(op).findtext(".//{" + TYPES + "}State") == "Idle", "initial recording state")
        try:
            invoke(mode, tag("Mode", "Active"))
            until = time.monotonic() + 4
            while invoke(op).findtext(".//{" + TYPES + "}State") != "Active":
                check(time.monotonic() < until, "recording start timeout")
                time.sleep(0.1)
            time.sleep(0.6)
        finally:
            invoke(mode, tag("Mode", "Idle"))
        check(invoke(op).findtext(".//{" + TYPES + "}State") == "Idle", "seal recording")
        invoke(mode, tag("Mode", "Active"), status=400)

    def reproduce_gaps(self):
        """Separate 0.1.2 diagnostics. These are not feature passes."""
        self.inspect()
        call = self.call
        for service, op, fields in (
            ("device", "GetNetworkInterfaces", ""),
            ("media", "GetVideoEncoderConfigurations", ""),
            ("media", "GetSnapshotUri", tag("ProfileToken", "main")),
        ):
            call(service, op, fields, status=400)
        uri = value(call("events", "CreatePullPointSubscription"), "Address")
        try:
            call("events", "PullMessages", tag("Timeout", "PT0S") + tag("MessageLimit", 17),
                 url=uri, status=400)
        finally:
            call("wsn", "Unsubscribe", url=uri)

        def actuator(action, fields=""):
            return call("ptz", action, tag("ProfileToken", "main") + fields)

        original = actuator("GetStatus")
        check(original.findtext(".//{*}MoveStatus/{*}PanTilt") == "IDLE" and
              original.findtext(".//{*}MoveStatus/{*}Zoom") == "IDLE", "requires stationary test fixture")
        pose = original.find(".//{*}Position")
        x, y, z = [float(pose.find("{*}" + e).attrib[a]) for e, a in (("PanTilt", "x"), ("PanTilt", "y"), ("Zoom", "x"))]
        preset = None
        try:
            actuator("AbsoluteMove", '<m:Position><tt:PanTilt x="0" y="0"/><tt:Zoom x="0"/></m:Position>')
            actuator("ContinuousMove", '<m:Velocity><tt:Zoom x="0.1"/></m:Velocity>')
            actuator("ContinuousMove", '<m:Velocity><tt:PanTilt x="0.1" y="0"/></m:Velocity>')
            state = actuator("GetStatus")
            check(state.findtext(".//{*}MoveStatus/{*}Zoom") == "IDLE" and
                  state.findtext(".//{*}MoveStatus/{*}PanTilt") == "MOVING", "SDK gap changed")
            preset = value(actuator("SetPreset"), "PresetToken")
        finally:
            actuator("AbsoluteMove", f'<m:Position><tt:PanTilt x="{x}" y="{y}"/><tt:Zoom x="{z}"/></m:Position>')
            if preset:
                actuator("RemovePreset", tag("PresetToken", preset))


SETUP = ("<m:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol>"
         "</tt:Transport></m:StreamSetup>")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("endpoint")
    for name in ("user", "password-file", "model", "serial", "main", "sub", "replay"):
        parser.add_argument("--" + name)
    parser.add_argument("--interval", nargs=2)
    parser.add_argument("--details", action="store_true")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--archive", action="store_true", help="expect one searchable static archive")
    modes.add_argument("--managed", action="store_true", help="record via SOAP in a fresh, dedicated SDK fixture")
    modes.add_argument("--sdk-gaps", action="store_true", help="reproduce known 0.1.2 gaps on a fresh SDK target without replay")
    args = parser.parse_args()
    if bool(args.user) != bool(args.password_file) or (args.managed and not args.user):
        parser.error("credentials must be paired and are required for recording jobs")
    camera = Camera(args)
    if args.sdk_gaps:
        camera.reproduce_gaps()
        print(json.dumps(dict(diagnostic="SDK only, no feature passes", steps=camera.calls,
                              gaps=["network interfaces", "encoder list", "snapshot URI", "MessageLimit=17",
                                    "missing axis stops moving zoom", "moving preset accepted"])))
        return 0
    steps = [camera.inspect, camera.media, camera.ptz, camera.events]
    if args.archive or args.managed or args.replay:
        steps.append(camera.archive)
    passed = []
    error = None
    for step in steps:
        try:
            step()
            passed.append(step.__name__)
        except Exception as exc:
            error = {"group": step.__name__, "error": str(exc) if isinstance(exc, AssertionError) else type(exc).__name__}
            break
    summary = dict(passed=passed, failed=error, unexecuted=len(steps)-len(passed)-int(error is not None),
                   requests=len(camera.calls), expectedFaults=sum(r["expected"] != 200 for r in camera.calls))
    if args.details:
        summary["steps"] = camera.calls
    print(json.dumps(summary, ensure_ascii=False))
    return int(error is not None)


if __name__ == "__main__":
    raise SystemExit(main())
