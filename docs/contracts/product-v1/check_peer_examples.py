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

    for key in ("C1", "C2", "C3", "C4", "C5", "C6", "C7a", "C7b", "C8"):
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
