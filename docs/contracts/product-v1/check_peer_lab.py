"""Peer and media invariants for the DS2 review artifact, independent of the generator."""
import json
from collections import Counter
from pathlib import Path

from jsonschema import Draft4Validator, FormatChecker

ROOT = Path(__file__).resolve().parent


def check_peer_lab(spec=None):
    spec = spec or json.loads((ROOT / "openapi.json").read_bytes())
    schemas = spec["components"]["schemas"]
    ops = {op["operationId"]: op for methods in spec["paths"].values() for op in methods.values()}
    seen, failed, counts = set(), [], Counter()

    def expect(key, value, group="peerLabInvariants"):
        if key in seen:
            raise ValueError("Duplicate case " + key)
        seen.add(key)
        if not value:
            failed.append(key)
        counts[group] += 1

    def sample(name, data, label, accepted=True):
        schema = (schemas["DS2" + name] if name[0].isupper()
                  else ops[name]["requestBody"]["content"]["application/json"]["schema"])
        ok = Draft4Validator(dict(schema, components=spec["components"]),
                             format_checker=FormatChecker()).is_valid(data)
        expect(name + "/" + label, ok == accepted, "peerLabAccepted" if accepted else "peerLabRejected")

    expect("rc4", spec["info"]["version"] == "2.0.0-rc.4")
    upper = dict(name="A", source="LOCAL", role="GB_UPPER", gbId="34020000002000000001")
    address = dict(ip="127.0.0.1", port=5060)
    lower = dict(name="L", source="LOCAL", role="GB_LOWER", realm="3402000000",
                 sharedSources=[dict(deviceId="D1", channelId="G1", sourceChannelId="C1",
                                     gbId="34020000001320000001")],
                 uppers=[dict(peerId="A", grants=[]), dict(peerId="B", grants=[dict(channelId="G1")])])
    peer = dict(name="外部", source="EXTERNAL", role="GB_DEVICE")
    device = dict(peer, gbId="34020000001320000002")
    passive = dict(device, upperPeerId="A")
    temporal = dict(kind="PEER", id="temp1", sceneId="S1", generation=3)
    lease = dict(target=temporal, runId="run1", upperGeneration=3, leaseId="Q1")
    onvif = dict(peer, role="ONVIF_DEVICE", address=dict(address, port=8080, scheme="HTTP"))
    sample("createPeer", dict(upper, realm="3402000000", authMode="DIGEST", registrationPolicy="ALLOWLIST",
                              password="synthetic-input", allowlistRef="office"), "allowlist")
    sample("createPeer", dict(upper, authMode="NONE", registrationPolicy="OPEN"), "separate-none")
    sample("createPeer", lower, "lower-grants-and-code")
    for role in ("GB_UPPER", "GB_DEVICE", "GB_LOWER"):
        sample("createPeer", dict(peer, role=role, address=address, password="synthetic-input"), role + "-direct")
        sample("createPeer", dict(peer, role=role, targetRef="alias"), role + "-alias")
        sample("createPeer", dict(peer, role=role, targetRef="alias", address=address), role + "-both", False)
        sample("createPeer", dict(peer, role=role), role + "-unroutable", False)
        sample("createPeer", dict(passive, role=role, registrationRef=lease), role + "-lease", role != "GB_UPPER")
    sample("createPeer", passive, "passive")
    sample("createPeer", dict(passive, targetRef="alias"), "passive-and-alias", False)
    sample("createPeer", dict(passive, address=address), "passive-and-address", False)
    sample("createPeer", dict(peer, upperPeerId="A"), "missing-id", False)
    sample("createPeer", dict(passive, registrationRef=dict(lease, upperGeneration=0)), "zero-generation", False)
    sample("createPeer", dict(upper, role="GB_DEVICE"), "device-is-not-local-peer", False)
    sample("createPeer", dict(upper, password="  "), "blank-password", False)
    sample("createPeer", dict(upper, clearPassword=True), "clear-on-create", False)
    sample("createPeer", dict(upper, credentialReady=True), "read-only-input", False)
    sample("createPeer", onvif, "onvif-ip")
    sample("createPeer", dict(onvif, address=dict(host="127.0.0.1", port=80, scheme="HTTP")), "onvif-host", False)
    sample("createPeer", dict(onvif, password="synthetic-input"), "onvif-only-alias-credentials", False)
    for label, patch, valid in (("keep", {}, True), ("clear", dict(clearPassword=True), True),
                                ("replace", dict(password="synthetic-input"), True),
                                ("conflict", dict(password="synthetic-input", clearPassword=True), False),
                                ("no-false-clear", dict(clearPassword=False), False)):
        sample("configurePeer", dict(config=dict(upper, **patch), apply="LATER"), label, valid)
    sample("PeerConfig", dict(upper, passwordConfigured=True, credentialReady=False), "read-status")
    sample("PeerConfig", dict(upper, password="synthetic-input"), "secret", False)
    sample("PeerConfig", dict(upper, clearPassword=True), "mutator", False)
    sample("PeerConfig", dict(passive, registrationRef=lease), "live-reference", False)
    for idx, cfg in enumerate((passive, dict(device, address=address), onvif, dict(upper, passwordConfigured=True),
                               dict(upper, password="synthetic-input"), dict(upper, clearPassword=True))):
        sample("ImportedPeer", cfg, "blocked-" + str(idx), False)
    sample("ImportedPeer", dict(device, targetRef="alias"), "alias")
    sample("Target", dict(kind="CHANNEL", id="G1", sceneId="S1", peerId="P1"), "peer-channel")
    sample("Target", dict(kind="CHANNEL", id="G1", sceneId="S1"), "unowned-channel", False)
    sample("Target", dict(temporal, kind="DYNAMIC_EXTERNAL"), "no-new-kind", False)
    pair = dict(protocol="GB28181", initiator=temporal, responder=dict(kind="PEER", id="A", sceneId="S1"))
    for role in ("GB_DEVICE", "GB_LOWER", "GB_UPPER", "ONVIF_DEVICE"):
        sample("openLab", dict(viewId="v1", pair=dict(pair, managedRole=role, leaseId="Q1")),
               role, role in ("GB_DEVICE", "GB_LOWER"))
    for mode in ("TCP_ACTIVE", "TCP_PASSIVE"):
        sample("play", dict(transport=mode, mediaEngine="ZLM", media=dict(type="LIVE")), mode)
    sample("play", dict(transport="TCP", mediaEngine="ZLM", tcpMode="TCP_PASSIVE", media=dict(type="LIVE")),
           "legacy-tcp-with-direction")
    sample("play", dict(transport="QUIC", media=dict(type="LIVE")), "unknown-transport", False)
    state = dict(bindingId="B1", peerId="A", generation=1, state="REGISTERED",
                 heartbeat="FRESH", gbId=device["gbId"], sharedChannels=[])
    row = dict(target=temporal, state=state, authenticated=False, channelCount=0, deviceGbId=device["gbId"],
               remoteAddress=address, transport="TCP", leaseId="Q1", runId="run1", upperGeneration=3,
               expiresAt="2026-12-26T12:00:00Z", alarmCount=0, origin="DYNAMIC_EXTERNAL", catalogComplete=False)
    sample("Registration", row, "unknown-role")
    sample("Registration", dict(row, resolvedRole="GB_LOWER", catalogChannels=[], catalogComplete=True), "empty")
    sample("Registration", dict(row, resolvedRole="GB_UPPER"), "not-managed", False)
    sample("Registration", dict(row, origin="EXTERNAL"), "not-origin", False)
    session = dict(sceneId="S1", runId="run1", sessionId="M1", operationId="I1", generation=1,
                   target=temporal, type="LIVE", state="NEGOTIATING", stages=[], transport="TCP",
                   tcpMode="TCP_ACTIVE", mediaEngine="ZLM", initiatedBy="EXTERNAL_INBOUND",
                   startedAt="2026-12-26T12:00:00Z")
    sample("Session", session, "without-lab")
    sample("Session", dict(session, transport="TCP_ACTIVE"), "old-transport-enum", False)
    sample("Session", {k: v for k, v in session.items() if k != "operationId"}, "no-operation", False)
    sample("Stage", dict(phase="DEMUX", state="SUCCEEDED"), "demux-is-evidence", False)
    for name, fields in {
        "PeerState": "generation listenAddress advertisedAddress lastInteractionAt passwordConfigured",
        "Operation": "initiatedBy mediaEngine",
        "Relation": "leaseId origin upperGeneration",
        "Lab": "leaseId upperGeneration",
        "Evidence": "checkpoint decoder origin leaseId generation",
        "Session": "mediaEngine initiatedBy tcpMode",
        "Binding": "leaseId transport",
    }.items():
        for field in fields.split():
            expect(name + "." + field, field in schemas["DS2" + name]["properties"])
    for name in ("PeerCreate", "PeerUpdate"):
        fields = [obj["properties"]["password"] for obj in schemas.get("DS2" + name, {}).get("oneOf", [])
                  if "password" in obj["properties"]]
        expect(name + ".password", bool(fields) and all(x.get("writeOnly") and "example" not in x for x in fields))
    if failed:
        raise ValueError(f"{len(failed)}/{len(seen)} peer/lab checks failed: {', '.join(failed)}")
    return dict(counts)


if __name__ == "__main__":
    print(check_peer_lab())
