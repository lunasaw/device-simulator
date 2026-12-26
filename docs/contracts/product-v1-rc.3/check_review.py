"""PRD regression checks against the delivered JSON, with no application or network."""
import base64
import csv
import io
import json
import re
from pathlib import Path

from jsonschema import Draft4Validator, FormatChecker

ROOT = Path(__file__).resolve().parent


def review():
    spec = json.loads((ROOT / "openapi.json").read_bytes())
    samples = json.loads((ROOT / "mock.json").read_bytes())["cases"]
    models = spec["components"]["schemas"]
    ops = {op["operationId"]: op for methods in spec["paths"].values() for op in methods.values()}
    failures = []
    checks = set()

    def expect(name, passed):
        if name in checks:
            raise ValueError("duplicate review check: " + name)
        checks.add(name)
        if not passed:
            failures.append(name)

    def body(key):
        return samples["ds.v2." + key]["body"]

    def request(action):
        return ops[action]["requestBody"]["content"]["application/json"]

    def accepts(schema, data):
        return Draft4Validator(dict(schema, components=spec["components"]),
                               format_checker=FormatChecker()).is_valid(data)

    def input_case(name, action, data, valid):
        expect(name, accepts(request(action)["schema"], data) == valid)

    def fields(name):
        return models["DS2" + name].get("properties", {})

    sample_load = request("startPressure")["example"]["pressure"]
    network = lambda values: {"templateId": "ptz", "overrides": {"network": values}}
    input_case("F27 dedicated address required", "createDevice", network({"mode": "DEDICATED_IP"}), False)
    input_case("F27 explicit listener required", "createDevice", network({"mode": "SHARED_LISTENER"}), False)
    input_case("F27 separate ports by default", "createDevice", network({"mode": "SHARED_IP"}), True)
    input_case("F29 no kind mutation", "configureDevice", {"patch": {"kind": "NVR"}, "apply": "NOW"}, False)
    input_case("F29 no identity mutation", "configureDevice",
               {"patch": {"identity": body("device.ok")["active"]["identity"]}, "apply": "NOW"}, False)
    input_case("F01 at least one protocol", "createDevice",
               {"templateId": "ptz", "overrides": {"protocols": []}}, False)
    input_case("F13 route needs a destination", "configureDevice",
               {"patch": {"track": {"mode": "ROUTE", "points": [{"latitude": 1, "longitude": 1}],
                                     "speedMps": 1}}, "apply": "NOW"}, False)
    input_case("F15 no alarm-only trigger for faults", "injectFault",
               {"target": {"scope": "DEVICE"}, "rule": {"type": "POWER_LOSS",
                "schedule": {"trigger": "SCENE", "event": "START"}}}, False)
    input_case("F15 no heartbeat fault on a channel", "injectFault",
               {"target": {"scope": "CHANNEL", "channelId": "C1"},
                "rule": {"type": "HEARTBEAT_PAUSE", "schedule": {"trigger": "MANUAL"}}}, False)
    input_case("F10 recording range required", "query", {"type": "RECORDINGS"}, False)
    input_case("F16 no simulated client role for an external upper", "createPeer",
               {"role": "GB_UPPER", "source": "EXTERNAL", "name": "U", "targetRef": "U1",
                "responsePolicy": "REJECT_BUSY"}, False)
    input_case("F17 manual ONVIF address under deployment policy", "createPeer",
               {"name": "E", "role": "ONVIF_DEVICE", "source": "EXTERNAL",
                "address": {"ip": "127.0.0.1", "port": 9090, "scheme": "HTTP"}}, True)
    input_case("F17 no external without target", "createPeer",
               {"name": "E", "role": "ONVIF_DEVICE", "source": "EXTERNAL"}, False)
    input_case("F21 saved generation recipe", "batch",
               {"action": "GENERATE", "recipeId": "Q2", "recipeRevision": 7}, True)
    input_case("F21 rule must be versioned", "batch", {"action": "GENERATE", "recipeId": "Q2"}, False)
    input_case("F22 device cannot invite", "startPressure", {"pressure": dict(
               sample_load, load=dict(sample_load["load"], action="LIVE"))}, False)
    input_case("F22 no SIP registration for ONVIF", "startPressure", {"pressure": dict(
               sample_load, protocol="ONVIF", role="ONVIF_CLIENT", profiles=["S"])}, False)
    input_case("F22 no passive concurrency", "startPressure", {"pressure": dict(sample_load,
               load={"mode": "PASSIVE", "durationSeconds": 20, "concurrency": 10})}, False)
    input_case("F24 scene input is JSON", "stageFile", dict(request("stageFile")["example"], purpose="SCENE"), False)
    input_case("F28 no custom protocol", "createDevice",
               {"templateId": "ptz", "overrides": {"protocols": ["PRIVATE"]}}, False)
    input_case("F32 no partial discard", "applyDevice", {"action": "DISCARD"}, False)
    input_case("F35 explicit delete", "batch", {"action": "DELETE", "selection": {"deviceIds": ["D7"]}}, False)
    input_case("F36 no scene-bound group in template", "createTemplate",
               {"name": "test", "value": {"type": "DEVICE", "kind": "IPC", "channelCount": 1,
                                           "defaults": {"groupIds": ["G1"]}}}, False)
    expect("AC-04 protocol failure detail", "sourceStages" in fields("ChannelState"))
    expect("AC-10 notification sequence", "seq" in fields("Notification"))
    expect("AC-13 lower binding before registration", "bindings" in fields("PeerState"))
    expect("AC-41 visible view ownership", "viewId" in fields("Lab"))
    expect("AC-45 PTZ readback is not a query result", "queryResult" not in ops["remotePtz"]["x-ds-readback"])
    expect("AC-51 captures are searchable", "captures" in ops)
    expect("AC-54 manual intent is recordable", "noteManualStep" in ops)
    expect("AC-56 absent media observation is not zero", "firstPackets" not in models["DS2Metrics"]["required"])
    expect("AC-60 failed cleanup can be targeted", "itemId" in fields("Result"))
    expect("AC-78 link by scene", "sceneId" in fields("Evidence"))
    expect("AC-82 CLI has instance and key",
           all(f in body("capabilities.ok")["items"][0]["example"] for f in ("--instance", "--requestId", "--json")))
    for action in ("editTemplate", "deleteTemplate"):
        key = next(p["example"] for p in ops[action]["parameters"] if p["name"] == "templateId")
        expect("AC-87 writable " + action, key != body("template.ok")["templateId"] or not body("template.ok")["builtIn"])
    data = io.StringIO(base64.b64decode(body("file.ok")["contentBase64"]).decode())
    inventory = csv.DictReader(data)
    expect("F21 inventory headers", inventory.fieldnames == list(fields("InventoryRow")))

    # rc.3 audit regression checks (P0/P1/P2)
    input_case("P0-3 applyTemplate forbids SESSION faultScope", "applyTemplate",
               {"templateId": "faultCustom", "templateRevision": 1, "apply": "NOW",
                "faultScope": {"scope": "SESSION", "sessionId": "M1"}}, False)
    expect("P0-2 preview requires viewId",
           any(p["name"] == "viewId" and p["in"] == "query" and p["required"] for p in ops["preview"]["parameters"]))
    expect("P0-2 previewContent requires viewId",
           any(p["name"] == "viewId" and p["in"] == "query" and p["required"] for p in ops["previewContent"]["parameters"]))
    expect("P0-2 previewContent supports audio/mp4",
           {"video/mp4", "audio/mp4", "audio/wav"} <= set(ops["previewContent"]["responses"]["200"]["content"]))
    expect("P0-1 external diagnostic view contract",
           "labExternalView" in ops and "externalViewUrl" in fields("Lab") and
           {"diagnosticViewUrl", "embedSupport"} <= set(fields("Endpoint")))
    expect("P0-4 instance-level report routes",
           all(path.startswith("/sim/v2/reports/{reportId}")
               for path, methods in spec["paths"].items() for op in methods.values()
               if op["operationId"] in ("report", "findings", "reportEvidence", "markReport",
                                        "exportReport", "compareReports", "retest", "deleteReport")))
    input_case("P1-1 partial identity override on createDevice", "createDevice",
               {"templateId": "ptz", "overrides": {"identity": {"gbId": "34020000001320000099"}}}, True)
    input_case("P1-1 partial media patch on configureDevice", "configureDevice",
               {"patch": {"media": {"mode": "SIGNAL_ONLY"}}, "apply": "NOW"}, True)
    expect("P1-2 credentials listing and upper transport/realm",
           "credentials" in ops and {"transport", "realm"} <= set(fields("Upper")))
    input_case("P1-4 importScene supports identity strategy", "importScene",
               {"fileId": "sceneFile", "name": "保留导入", "identity": "PRESERVE"}, True)
    expect("P2-1 restore drops immutable backup If-Match",
           all(p["name"] != "If-Match" for p in ops["restore"]["parameters"]))
    expect("P2-2 empty EventPage valid",
           accepts(models["DS2EventPage"], {"items": [], "earliestSeq": 0, "lastSeq": 0, "nextAfter": 0, "history": "COMPLETE"}))
    expect("P2-3 DS2Alarm drops legacy notifications",
           "notifications" not in fields("Alarm") and "deliveries" in models["DS2Alarm"]["required"])
    input_case("P2-4 whitespace-only name rejected", "createScene", {"name": "   "}, False)
    expect("P2-4 ONVIF path allows dot",
           accepts(models["DS2OnvifAddress"], {"ip": "127.0.0.1", "port": 80, "scheme": "HTTP", "path": "/onvif/device_service.cgi"}))
    expect("P2-4 Target BINDING requires deviceId or peerId",
           not accepts(models["DS2Target"], {"kind": "BINDING", "id": "B1", "sceneId": "S1"}))
    expect("P2-4 Target ALARM requires deviceId and channelId",
           not accepts(models["DS2Target"], {"kind": "ALARM", "id": "A1", "sceneId": "S1", "deviceId": "D7"}))

    if failures:
        raise ValueError(f"{len(failures)}/{len(checks)} review regressions:\n" + "\n".join(failures))
    return len(checks)


if __name__ == "__main__":
    print(review(), "contract review checks passed")
