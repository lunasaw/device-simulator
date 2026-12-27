"""Cross-check rc.4 examples by identity and observation, independently of their schema."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def check_peer_examples(spec, cases):
    operations = {op["operationId"]: op for methods in spec["paths"].values() for op in methods.values()}
    seen = set()

    def require(key, valid):
        if key in seen or not valid:
            raise ValueError("rc.4 example check: " + key)
        seen.add(key)

    def body(key):
        sample = cases.get("ds.v2." + key)
        if sample is None:
            raise ValueError("Missing review case " + key)
        return sample["body"]

    def request(action, key):
        return operations[action]["x-ds-request-examples"][key]

    expected = {
        "C1": ("D7", "P1"), "C2": ("D7", "P2"), "C3": ("temp3", "P1"),
        "C4": ("Lower", "P1"), "C5": ("Lower", "P2"), "C6": ("RemoteLower", "P1"),
        "C7a": ("D7", "Client"), "C7b": ("Camera", "Client"), "C8": ("D7", "Vms"),
    }
    for key, identity in expected.items():
        view = body("labView." + key)
        pair = view["pair"]
        require(key + "/readback", pair == request("openLab", key)["pair"])
        onvif = key in ("C7a", "C7b", "C8")
        managed, controller = ((pair["responder"], pair["initiator"]) if onvif
                               else (pair["initiator"], pair["responder"]))
        require(key + "/direction", pair["protocol"] == ("ONVIF" if onvif else "GB28181")
                and controller["kind"] == "PEER" and managed["kind"] == (
                    "DEVICE" if key in ("C1", "C2", "C7a", "C8") else "PEER"))
        require(key + "/scope", managed["sceneId"] == controller["sceneId"] == view["sceneId"])
        require(key + "/identity", (managed["id"], controller["id"]) == identity and
                view["viewId"] == request("openLab", key)["viewId"] and
                view["externalView"] == ("UNSELECTED" if key in ("C2", "C5", "C8") else "NOT_APPLICABLE"))
    peers = request("createPeer", "twoUppers")
    first, second = peers["uppers"]
    source, = peers["sharedSources"]
    require("distinct-grants", first["peerId"] == "P1" and second == {"peerId": "P2", "grants": []}
            and len(first["grants"]) == 1 and first["grants"][0]["channelId"] == source["channelId"]
            and first["grants"][0]["gbId"] != source["gbId"])
    pending = body("peer.pendingCredential")
    edit = request("configurePeer", "clearPassword")
    require("pending", edit["apply"] == "LATER" and edit["config"]["clearPassword"] is True
            and pending["applyState"] == "PENDING" and pending["activeRevision"] < pending["revision"]
            and pending["active"]["passwordConfigured"] is pending["status"]["passwordConfigured"] is True
            and pending["saved"]["passwordConfigured"] is False
            and pending["saved"]["credentialRef"] == edit["config"]["credentialRef"])
    initial = body("registrations.unresolved")["items"][0]
    ref = request("createPeer", "saveLease")["registrationRef"]
    require("unresolved", "resolvedRole" not in initial and initial["origin"] == "DYNAMIC_EXTERNAL"
            and not initial["authenticated"] and "catalogChannels" not in initial)
    require("save", all(initial[k] == ref[k] for k in ("target", "runId", "upperGeneration", "leaseId")))
    require("selected-lease", body("labView.C3")["pair"]["initiator"] == initial["target"] and
            body("labView.C3")["leaseId"] == initial["leaseId"])
    saved = body("registrations.saved")["items"][0]
    require("saved", saved["origin"] == "EXTERNAL_PEER" and saved["leaseId"] == initial["leaseId"]
            and saved["resolvedRole"] == "GB_DEVICE" and saved["channelCount"] == len(saved["catalogChannels"]))
    archive = request("createPeer", "saveLease")
    require("saved-identity", archive["source"] == "EXTERNAL" and archive["role"] == saved["resolvedRole"]
            and archive["upperPeerId"] == initial["upperPeerId"] == saved["upperPeerId"]
            and archive["gbId"] == initial["deviceGbId"] == saved["deviceGbId"])
    expired = body("registrations.expiredLease")["items"][0]
    require("expired", expired["state"]["state"] == "EXPIRED" and expired["state"]["heartbeat"] == "STALE"
            and expired["channelCount"] == 0 and expired["catalogChannels"] == []
            and not expired["catalogComplete"] and expired["target"] == saved["target"])
    for key, row in [("initial", initial), ("saved", saved), ("expired", expired)]:
        binding = row["state"]
        require(key + "/lease", row["runId"] == ref["runId"] and
                row["upperGeneration"] == binding["generation"] == ref["upperGeneration"] and
                row["leaseId"] == binding["leaseId"] == ref["leaseId"] and
                row["upperPeerId"] == binding["peerId"] and row["deviceGbId"] == binding["gbId"] and
                binding["bindingId"] == body("labView.C3")["bindingId"] and
                binding["expiresAt"] == row["expiresAt"])
    partial = body("queryResult.missingBatch")
    require("missing-batch", not partial["complete"] and partial["leaseId"] == saved["leaseId"] and
            partial["entries"] and partial["issue"]["code"] == "TIMEOUT")
    require("empty-catalog", body("queryResult.confirmedEmpty")["complete"] and
            not body("queryResult.confirmedEmpty")["entries"])
    inbound, operation = body("session.inbound"), body("operation.inbound")
    require("request-recovery", body("byRequest.inbound") == operation)
    require("inbound-dialog", inbound["initiatedBy"] == operation["initiatedBy"] == "EXTERNAL_INBOUND"
            and operation["sessionId"] == inbound["sessionId"] and operation["operationId"] == inbound["operationId"]
            and "labId" not in inbound and "labId" not in operation)
    require("observation", "receiver" not in inbound and inbound["receiverObservation"] == "UNAVAILABLE" and
            [s["state"] for s in inbound["stages"]][2:] == ["UNCONFIRMED"] * 3)
    require("inbound-stages", operation["state"] == "UNCONFIRMED" and inbound["state"] == "ACTIVE"
            and operation["stages"] == inbound["stages"] and
            [s["phase"] for s in inbound["stages"]] == ["SIGNAL", "SEND", "FIRST_PACKET", "DECODE", "PRESENT"]
            and [s["state"] for s in inbound["stages"]][:2] == ["SUCCEEDED", "SUCCEEDED"]
            and inbound["sender"]["packets"] > 0 and inbound["sender"]["bytes"] > 0)
    for key in ("tcpPassive", "tcpActive"):
        session, play = body("session." + key), request("play", key)
        require(key + "/receiver", session["transport"] == "TCP" and session["tcpMode"] == play["transport"]
                and session["mediaEngine"] == play["mediaEngine"] == "ZLM")
        require(key + "/no-fake-decode", "decodedFrames" not in session["receiver"] and
                session["stages"][3]["state"] != "SUCCEEDED")
    demux, decode = body("timeline.decoder")["items"]
    require("demux", demux["checkpoint"] == "DEMUX" and "phase" not in demux)
    require("decode", decode["decoder"] and decode["phase"] == "DECODE" and
            decode["sessionId"] == demux["sessionId"] and decode["generation"] == demux["generation"])
    require("decoder-scope", all(demux[field] == decode[field] for field in
                                 ("runId", "sceneId", "operationId", "actor", "recipient"))
            and decode["seq"] > demux["seq"] and decode["elapsedMs"] >= demux["elapsedMs"])
    reader = body("preview.releasedReader")
    require("reader-release", reader["state"] == "RELEASED"
            and reader["source"] == {"source": "RECEIVER", "sessionId": decode["sessionId"]})
    require("no-secret", all('"password"' not in json.dumps(sample, ensure_ascii=False) for sample in cases.values()))
    for key, status, code in (("openLab.role", 422, "ROLE_MISMATCH"), ("query.externalControl", 422, "ROLE_MISMATCH"),
                              ("play.noChannel", 422, "PRECONDITION"), ("remotePtz.noShare", 403, "NOT_SHARED"),
                              ("play.ambiguousTcp", 422, "UNSUPPORTED"), ("openLab.staleLease", 410, "EXPIRED"),
                              ("createPeer.addressDenied", 403, "TARGET_DENIED")):
        require(key, cases["ds.v2." + key]["status"] == status and body(key)["error"]["code"] == code
                and body(key)["effect"] == "NONE")
    return len(seen)


if __name__ == "__main__":
    print(check_peer_examples(json.loads((ROOT / "openapi.json").read_bytes()),
                              json.loads((ROOT / "mock.json").read_bytes())["cases"]))
