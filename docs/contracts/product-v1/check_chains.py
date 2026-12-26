"""Correlate independently selectable contract examples. Never open a network connection."""
import base64
import csv
import hashlib
import io
import json
import re
from collections import Counter
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def check_chains(spec, cases):
    ops = {o["operationId"]: o for route in spec["paths"].values() for o in route.values()}
    checks = set()

    def expect(label, condition):
        if label in checks or not condition:
            raise ValueError(f"Invalid or repeated chain assertion: {label}")
        checks.add(label)

    def body(key):
        return cases["ds.v2." + key]["body"]

    def items(key):
        return body(key)["items"]

    def request(action, variant=None):
        op = ops[action]
        if variant:
            return op["x-ds-request-examples"][variant]
        return op["requestBody"]["content"]["application/json"]["example"]

    def phases(key):
        return {s["phase"]: s["state"] for s in body(key)["stages"]}

    def dt(raw):
        return datetime.fromisoformat(raw)

    # Declaration coverage and examples that reflect real identifiers, not just matching shapes.
    for name in ("instance.ok", "instance.restarted"):
        instance = body(name)
        expect(name + "/inventory", instance["contractVersion"] == spec["info"]["version"] and
               sorted(instance["supportedActions"]) == sorted(ops))
    expect("stale process", body("instance.restarted")["runId"] != body("instance.ok")["runId"] and
           body("play.oldRun")["runId"] == body("instance.restarted")["runId"] and
           body("play.oldRun")["error"]["code"] == "INSTANCE_MISMATCH" and
           body("operation.interrupted")["effect"] == "UNKNOWN")
    expect("external diagnostic url", body("labView.platformExpired")["externalViewUrl"] ==
           items("endpoints.platform")[0]["diagnosticViewUrl"] and
           items("endpoints.platform")[0]["embedSupport"] == "SUPPORTED")
    expect("empty timeline", body("timeline.initial")["earliestSeq"] == body("timeline.initial")["lastSeq"] == 0 and
           body("timeline.initial")["items"] == [])
    expect("created deviceId", body("operation.created")["deviceId"] == "D7")
    for n in (0, 1, 2, 8, 9):
        page = body("workspace." + (f"size{n}" if n != 1 else "ok"))
        expect(f"workspace/{n}", page["configured"] == page["scene"]["deviceCount"] ==
               page["running"] + page["offline"] == n)
    expect("workspace error", "configured" not in body("workspace.unavailable"))
    for action, result in (("createDevice", "created"), ("play", "timeout"), ("startPressure", "pressure")):
        receipt, op = body(action + ".ok"), body("byRequest." + result)
        expect(action + "/lookup", all(receipt[f] == op[f] for f in
               ("runId", "requestId", "operationId", "action", "acceptedAt")) and op == body("operation." + result))
    for action in ("deleteScene", "factoryReset", "restore"):
        plan = body(action + ".plan")
        expect(action + "/impact", bool(plan["targets"] and plan["affected"] and plan["sessions"]) and
               set(plan["sessions"]) <= {t["id"] for t in plan["affected"] if t["kind"] == "SESSION"})
        for key, status, code in [("unconfirmedPlan", 428, "PLAN_REQUIRED"), ("stale", 409, "STALE_PLAN")]:
            sample = cases[f"ds.v2.{action}.{key}"]
            expect(f"{action}/{key}", sample["status"] == status and sample["body"]["error"]["code"] == code and
                   sample["body"]["effect"] == "NONE")
    expect("revision on apply", body("device.pending")["revision"] == request("applyDevice", "pending")["revision"]
           < body("device.rollback")["revision"])
    expect("settings rollback", body("settings.pending")["saved"] != body("settings.pending")["active"] ==
           body("settings.rollback")["active"] and body("settings.pending")["revision"] < body("settings.rollback")["revision"])
    expect("conflict owner", body("configureSettings.blocked")["issues"][0]["changes"][0]["owner"] in
           items("ports.conflict")[0]["owners"])
    original, copy = body("device.ok")["active"], body("device.copied")["active"]
    expect("copy identities", all(original["identity"][k] != copy["identity"][k]
           for k in ("mac", "serial", "gbId", "onvifUuid")) and
           original["channels"][0]["gbId"] != copy["channels"][0]["gbId"])
    nvr, replica = body("device.nvr"), body("device.nvrCopy")
    expect("NVR channels", len(nvr["active"]["channels"]) == len(nvr["status"]["channels"]) == 16)
    expect("selected channel", [(c["channelId"], c["activeStreams"]) for c in nvr["status"]["channels"]
           if c["activeStreams"]] == [("C11", 1)] and items("alarms.channel11")[0]["channelId"] == "C11")
    failed_source = nvr["status"]["channels"][11]
    expect("NVR source", failed_source["channelId"] == "C12" and not failed_source["online"] and
           failed_source["source"]["access"] == "ONVIF_RTSP" and failed_source["issue"]["phase"] == "SETUP" and
           [s["phase"] for s in failed_source["sourceStages"] if s["state"] == "FAILED"] == ["SETUP"])
    for dev, ipc in ((nvr, "D7"), (replica, "D8")):
        expect("NVR reference/" + ipc, [c["source"]["ipcId"] for c in dev["active"]["channels"]
               if c["source"]["type"] == "IPC"] == [ipc, ipc])
    copied = replica["status"]
    expect("copy scope", copied["sceneId"] == body("scene.nvrCopy")["sceneId"] != nvr["status"]["sceneId"] and
           copied["deviceId"] != nvr["status"]["deviceId"])
    expect("copy inactive", body("scene.nvrCopy")["state"] == "STOPPED" and copied["power"] == "OFF" and
           not (copied["generation"] or copied["bindings"] or copied["sessionIds"] or copied["faultIds"]) and
           not any(c["online"] or c["activeStreams"] or c.get("issue") for c in copied["channels"]))
    before, after = body("device.grants")["status"], body("device.upperAOff")["status"]
    for i, key in enumerate(("upperA", "upperB")):
        catalog, binding = body("queryResult." + key), before["bindings"][i]
        grants = binding["sharedChannels"]
        expect("directory/" + key, catalog["total"] == len(grants) == i + 1 and
               [(entry["target"]["id"], entry["sharedCode"]) for entry in catalog["entries"]] ==
               [(row["channelId"], row["gbId"]) for row in grants])
        expect("owner/" + key, all(entry["target"]["deviceId"] == before["deviceId"] and
               entry["target"]["peerId"] == binding["peerId"] and
               entry["target"]["bindingId"] == binding["bindingId"] for entry in catalog["entries"]))
    expect("binding isolation", after["bindings"][0]["state"] == "MANUAL_OFF" and
           after["bindings"][1] == before["bindings"][1] and
           before["sessionIds"] == after["sessionIds"] == [body("session.upperB")["sessionId"]] and
           body("session.upperB")["bindingId"] == after["bindings"][1]["bindingId"] and
           body("play.denied")["error"]["code"] == "NOT_SHARED")
    expect("ptz identity", request("remotePtz")["presetId"] == request("remotePtz", "call")["presetId"] ==
           body("channel.preset")["ptz"]["presets"][0]["presetId"])
    expect("ONVIF identity", body("queryResult.onvif")["entries"][0]["fields"][0]["value"] ==
           original["identity"]["serial"])
    expect("alarms by peer", [item["state"] for item in items("alarms.cleared")[0]["deliveries"]] ==
           ["CONFIRMED", "UNCONFIRMED"] and items("notifications.ok")[0]["subscriptionId"] ==
           body("operation.subscription")["subscriptionId"] == items("subscriptions.cancelled")[0]["subscriptionId"])
    for key in ("broadcast", "talk"):
        session = body("session." + key)
        expect("audio/" + key, session["type"] == request("play", key)["media"]["type"] and
               all("levelDbfs" in session[side] for side in ("sender", "receiver")) and
               all((side in session) == (key == "talk") for side in ("reverseSender", "reverseReceiver")))
    expect("signaling only", all(phases("session.signalOnly")[p] == "SKIPPED"
           for p in ("SEND", "FIRST_PACKET", "DECODE", "PRESENT")) and
           not {"sender", "receiver"}.intersection(body("session.signalOnly")))
    gap = request("playbackControl", "seekGap")["at"]
    expect("no replay in gap", items("segments.gap")[0]["window"]["end"] <= gap <
           items("segments.gap")[1]["window"]["start"] and body("playbackControl.gap")["effect"] == "NONE")
    expect("unavailable observation", body("session.unknown")["receiverObservation"] == "UNAVAILABLE" and
           body("session.timeout")["receiverObservation"] == "OBSERVED" and
           phases("session.timeout")["DECODE"] == "NOT_STARTED" and "mediaPath" not in body("preview.missing"))
    expect("isolated preview", body("preview.receiver")["source"] == request("openPreview", "receiver")["source"] and
           body("preview.receiver")["source"]["sessionId"] == body("session.recovered")["sessionId"] and
           body("preview.ok")["source"]["source"] == "LOCAL" and "sessionId" not in body("preview.ok")["source"])

    # A completed capture and its selected operations must reconstruct the same actions.
    start, current, stopped = body("operation.capture"), body("capture.recording"), body("capture.complete")
    record = body("extract.recording")
    expect("capture range", start["captureId"] == stopped["captureId"] == current["captureId"] ==
           request("extract", "recording")["captureId"] and start["viewId"] == current["viewId"] ==
           stopped["viewId"] and start["labId"] == stopped["labId"] == record["labId"])
    expect("capture ordering", start["acceptedAt"] == current["startedAt"] == stopped["startedAt"] and
           dt(start["finishedAt"]) <= dt(body("play.ok")["acceptedAt"]) < dt(body("stopSession.ok")["acceptedAt"]) <
           dt(stopped["endedAt"]) and "endedAt" not in current)
    expect("capture selection", items("captures.complete") == [stopped] and
           current["operationIds"] == stopped["operationIds"][:current["operationCount"]] and
           stopped["operationIds"] == [s["operationId"] for s in record["steps"]] and
           stopped["operationCount"] == len(record["steps"]) == 3)
    expect("capture actions", [s["action"] for s in record["steps"]] == ["query", "play", "stopSession"] and
           [s["seq"] for s in record["steps"]] == [1, 2, 3])
    for step in record["steps"]:
        name = step["action"]
        values = {(p["location"], p["key"]): p for p in step["parameters"]}
        path = {"/" + p["name"]: p["example"] for p in ops[name]["parameters"] if p["in"] == "path"}
        expect("recorded paths/" + name, {p: v["value"] for (loc, p), v in values.items() if loc == "PATH"} == path)
        expected = {}

        def flatten(value, key=""):
            if isinstance(value, (dict, list)):
                for field, item in (value.items() if isinstance(value, dict) else enumerate(value)):
                    flatten(item, key + "/" + str(field).replace("~", "~0").replace("/", "~1"))
            else:
                expected[key] = ({str: "STRING", int: "INTEGER", float: "NUMBER", bool: "BOOLEAN"}[type(value)],
                                 str(value).lower() if isinstance(value, bool) else str(value))

        flatten(request(name))
        expect("recorded body/" + name, len(values) == len(step["parameters"]) and
               {p: (v["type"], v["value"]) for (loc, p), v in values.items() if loc == "BODY"} == expected)
        expect("recorded evidence/" + name, set(step["evidenceIds"]) ==
               {e["evidenceId"] for e in record["evidence"] if e["operationId"] == step["operationId"]})
    manual = body("extract.manual")["steps"][0]
    expect("manual observation", manual["owner"] == "MANUAL" and
           manual["intent"] == request("noteManualStep")["note"] and
           manual["operationId"] == body("operation.manual")["operationId"] and
           body("operation.manual")["effect"] == "SAVED" and
           manual["observed"] == [{"phase": "PRESENT", "state": "UNCONFIRMED"}])
    expect("missing evidence", body("extract.partial")["missingIds"] == ["op-query"] and
           body("extract.missing")["steps"] == [] and body("extract.missing")["availability"] == "EXPIRED")
    for key in ("timeline.timeout", "timeline.onvif", "reportEvidence.ok", "reportEvidence.failure"):
        events = items(key)
        seq = [e["seq"] for e in events]
        times = [dt(e["at"]) for e in events]
        expect("evidence ordering/" + key, seq == sorted(set(seq)) and times == sorted(times))
        expect("evidence linkage/" + key, all(e["sceneId"] == "S1" and e["runId"] == "run1" and
               ("relatedId" not in e or e["relatedId"] in {s["evidenceId"] for s in events[:i]})
               for i, e in enumerate(events)))
    expect("ONVIF pair", {e["labId"] for e in items("timeline.onvif")} == {body("labView.onvif")["labId"]} and
           {e["operationId"] for e in items("timeline.onvif")} == {body("queryResult.onvif")["operationId"]} and
           items("timeline.onvif")[-1] == body("evidence.onvif"))
    expect("SIP and RTP correlation", {e["sessionId"] for e in items("timeline.timeout")} ==
           {body("session.timeout")["sessionId"]} and
           {e["correlation"] for e in items("timeline.timeout")} == {"live-1"} and
           items("timeline.timeout")[-1]["observation"] == "SENT")

    # File payloads, immutable recipes, allocations and isolated cleanup.
    for key in ("inventory", "track"):
        uploaded = request("stageFile", None if key == "track" else key)
        data = base64.b64decode(uploaded["contentBase64"], validate=True)
        expect("staged bytes/" + key, hashlib.sha256(data).hexdigest() == uploaded["sha256"])
        rows = list(csv.DictReader(io.StringIO(data.decode())))
        if key == "inventory":
            row_ids = [item["rowId"] for item in items("taskItems.batch")]
            expect("inventory row keys", row_ids == [row["rowId"] for row in rows] and
                   json.loads(rows[1]["overrides"])["network"]["sipPort"] == items("ports.conflict")[0]["port"])
            expect("inventory input", body("operation.inventory")["fileId"] ==
                   request("batch", "import")["fileId"] == body("task.batch")["batch"]["fileId"])
        else:
            track = body("device.moving")["active"]["track"]
            expect("trajectory coordinates", track["points"] == [
                {k: float(v) if k != "dwellSeconds" else int(v) for k, v in row.items()} for row in rows])
            expect("trajectory import", body("operation.staged")["fileId"] == request("importTrack")["fileId"])
    recipes = {r["recipeId"]: r for r in items("recipes.saved")}
    for action, kind in (("batch", "GENERATION"), ("startPressure", "PRESSURE")):
        req = request(action, "saved")
        saved = recipes[req["recipeId"]]
        expect(action + "/recipe", req["recipeRevision"] == saved["revision"] and
               saved["recipe"]["type"] == kind and saved["recipe"][kind.lower()] == request(action)[kind.lower()])
    for key in ("fixed", "fresh"):
        allocations = items("allocations." + key)
        plan = body("startPressure." + ("plan" if key == "fixed" else "fresh"))
        expect("allocations/" + key, allocations == plan["allocations"] and len(allocations) == plan["totalAllocations"])
    fixed, fresh = items("allocations.fixed"), items("allocations.fresh")
    for field in ("gbId", "serial", "mac", "onvifUuid"):
        expect("fresh/" + field, len({item["identity"][field] for item in fixed + fresh}) == len(fixed + fresh))
    expect("fresh/channelCodes", {code for a in fixed for code in a["channelCodes"]}.isdisjoint(
           {code for a in fresh for code in a["channelCodes"]}))
    expect("temporary task", [a["allocation"] for a in items("taskItems.temporary")] == fixed and
           all(a["target"]["taskId"] == body("task.ok")["taskId"] for a in items("taskItems.temporary")))
    expect("conflict", not body("startPressure.collision")["executable"] and
           body("startPressure.collision")["issues"][0]["changes"][0]["owner"]["sceneId"] != "S1")
    expect("observations", items("metrics.invite")[0]["firstFrames"] <= items("metrics.invite")[0]["firstPackets"]
           <= items("metrics.invite")[0]["receiverSamples"] and
           not {"firstPackets", "firstFrames", "requestedConcurrency", "successRate"}.intersection(items("metrics.passive")[0]))

    for key in ("batch", "cleanupRetry"):
        op, task = body("operation." + key), body("task." + key)
        receipt = body(op["action"] + ".ok")
        expect("task parent/" + key, task["operationId"] == op["operationId"] == receipt["operationId"] and
               task["taskId"] == op["taskId"] and task["state"] == op["state"] and
               receipt["acceptedAt"] == op["acceptedAt"] == task["startedAt"] and
               task["endedAt"] == op["finishedAt"])
    for key in ("stopped", "batch", "cleanupRetry"):
        counts = body("task." + key)["counts"]
        states = Counter(item["state"] for item in items("taskItems." + key))
        expect("task totals/" + key, counts["planned"] == sum(states.values()) and
               (counts["passed"], counts["failed"], counts["notStarted"]) ==
               (states["PASSED"], states["FAILED"], states["NOT_STARTED"]))
    failed = items("taskItems.restoreFailed")[0]
    recovery = items("taskItems.cleanupRetry")[0]
    pending = body("task.restoreFailed")["cleanup"]["remaining"]
    expect("restore only residual", request("retryItems")["itemIds"] == [p["itemId"] for p in pending] ==
           [failed["itemId"]] == [recovery["parentItemId"]] and recovery["target"] == failed["target"] and
           recovery["after"] == failed["before"] and recovery["before"] == failed["after"] and
           body("task.cleanupRetry")["cleanup"]["remaining"] == [])
    expect("batch only failed", [r["itemId"] for r in items("taskItems.batch") if r["state"] == "FAILED"] ==
           request("retryItems", "failed")["itemIds"])
    expect("report after cleanup", body("task.clean")["reportId"] == body("report.pressure")["reportId"] and
           dt(body("task.clean")["endedAt"]) <= dt(body("report.pressure")["createdAt"]))
    comparison = body("compareReports.identity")
    for key, policy, ref in (("pressure", "FIXED", "baselineId"), ("fresh", "FRESH", "currentId")):
        report = body("report." + key)
        conditions = report["conditions"]
        expect("identity in report/" + key, report["reportId"] == comparison[ref] and
               conditions["identityPolicy"] == conditions["pressure"]["devices"]["identityPolicy"] == policy and
               all(t["taskId"] == report["taskId"] for t in conditions["targets"]))
    failures = [f for f in items("findings.failure") if f["verdict"] == "FAILED"]
    expect("failure report", body("report.failure")["reportId"] == body("compareReports.regression")["currentId"] and
           len(failures) == body("report.failure")["counts"]["failed"] and
           failures == body("compareReports.regression")["newFailures"] and
           [f["itemId"] for f in failures] == request("retest")["itemIds"])
    for suffix in ("ok", "failure"):
        saved = {e["evidenceId"] for e in items("reportEvidence." + suffix)}
        expect("report evidence/" + suffix, all(set(f["evidenceIds"]) <= saved for f in items("findings." + suffix)))

    def balanced(value):
        if isinstance(value, list):
            return all(balanced(v) for v in value)
        if not isinstance(value, dict):
            return True
        if "counts" in value:
            c = value["counts"]
            if (c["planned"] != c["executed"] + c["skipped"] + c["notStarted"] or
                    c["executed"] != c["passed"] + c["failed"] + c["unconfirmed"] + c["inProgress"]):
                return False
            if "latest" in value and c != value["latest"]["counts"]:
                return False
            if "successRate" in value:
                confirmed = c["passed"] + c["failed"]
                if not confirmed or abs(value["successRate"] - c["passed"] / confirmed) > 1e-9:
                    return False
        return all(balanced(v) for v in value.values())

    expect("nested counts", all(balanced(c["body"]) for c in cases.values()))
    expect("active versus terminal", all((b["state"] in ("ACCEPTED", "RUNNING")) == ("finishedAt" not in b)
           for c in cases.values() if c["action"] in ("byRequest", "operation") and c["status"] == 200
           for b in [c["body"]]))
    trace = list(csv.DictReader((ROOT / "acceptance.tsv").read_text().splitlines(), delimiter="\t"))
    # Preserve the original 87 + 9 assertions and exact text before checking the additional rows.
    from hashlib import sha256
    historical = (ROOT / "acceptance.tsv").read_bytes().splitlines(keepends=True)[:96 + 1]
    expect("rc3 scenarios unchanged", sha256(b"".join(historical)).hexdigest() ==
           "d6729e852ad16d95049fa693ea52d44cd55ffa4ac3d55999c5a1d0fe4f99ab91")
    expect("rc4 additional scenarios", [row["AC"] for row in trace[96:]] ==
           [f"EXT-{n:02d}" for n in range(10, 16)])
    expect("all scenarios", [row["AC"] for row in trace[:96]] ==
           [f"AC-{n:02d}" for n in range(1, 88)] + [f"EXT-{n:02d}" for n in range(1, 10)])
    audit = (ROOT / "audit.md").read_text()
    for prefix, count in (("F", 36), ("P", 18)):
        expect(prefix + " decisions", set(re.findall(rf"\b{prefix}(\d\d)\b", audit)) ==
               {f"{n:02}" for n in range(1, count + 1)})
    return len(checks)
