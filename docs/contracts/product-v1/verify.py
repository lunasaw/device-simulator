"""Offline contract checks. Does not start a simulator, protocol peer or pressure task."""
import argparse
import base64
import csv
import hashlib
import json
import re
import shlex
from collections import Counter
from check_chains import check_chains
from check_compat import check_compat
from check_wire import verify_wire
from check_review import review
from check_peer_lab import check_peer_lab
from check_peer_examples import check_peer_examples

from jsonschema import Draft4Validator, FormatChecker
from build import ROOT, MEDIA, artifacts, MOCK_HEADER


def require(condition, message):
    if not condition:
        raise ValueError(message)


def resolve(spec, obj):
    if "$ref" not in obj:
        return obj
    path = obj["$ref"]
    require(path.startswith("#/components/"), path)
    for part in path[2:].split("/"):
        spec = spec[part]
    return spec


def check_cli(ops, components):
    """Parse the documented CLI examples without invoking a shell or sending requests."""
    commands = re.findall(r"^ds_review (.+)$", (ROOT / "agent/SKILL.md").read_text(), re.M)
    require(commands, "No CLI examples")
    waits = set()
    writes = {}

    def argument(raw, schema):
        if schema.get("type") == "integer":
            require(re.fullmatch(r"-?(?:0|[1-9][0-9]*)", raw), raw)
            return int(raw)
        if schema.get("type") == "boolean":
            require(raw in ("true", "false"), raw)
            return raw == "true"
        return raw

    for command in commands:
        name, *tokens = shlex.split(command)
        flags = {}
        while tokens:
            key = tokens.pop(0)
            require(key.startswith("--") and key[2:] not in flags, command)
            switch = key in ("--async", "--preview", "--execute", "--confirm")
            require(switch or (tokens and not tokens[0].startswith("--")), command)
            flags[key[2:]] = True if switch else tokens.pop(0)
        if name == "wait":
            choices = {"operation": ({"operationId"}, {"terminal"}),
                       "task": ({"sceneId", "taskId"}, {"terminal"}),
                       "session": ({"sceneId", "sessionId"}, {"FIRST_PACKET", "DECODE", "PRESENT", "RELEASE"})}
            matches = [op for op, (scope, conditions) in choices.items()
                       if set(flags) - {"for", "timeout"} == scope and flags.get("for") in conditions]
            require(len(matches) == 1, command)
            waits.add(matches[0])
            if "timeout" in flags:
                match = re.fullmatch(r"([1-9][0-9]*)(ms|s|m)", flags["timeout"])
                require(match and int(match[1]) * {"ms": 1, "s": 1000, "m": 60000}[match[2]] <= 3600000, command)
            for p in ops[matches[0]]["parameters"]:
                if p["in"] == "path":
                    Draft4Validator(p["schema"]).validate(flags[p["name"]])
            continue
        op = ops[name]
        params = {p["name"]: p for p in op["parameters"]}
        required = {k for k, p in params.items() if p["required"] and p["in"] != "header"}
        allowed = {k for k, p in params.items() if p["in"] != "header"}
        for key in allowed.intersection(flags):
            schema = params[key]["schema"]
            Draft4Validator(schema, format_checker=FormatChecker()).validate(argument(flags[key], schema))
        if "Idempotency-Key" in params:
            required.add("requestId")
            allowed.add("async")
            Draft4Validator(params["Idempotency-Key"]["schema"]).validate(flags.get("requestId"))
        if "If-Match" in params:
            required.add("revision")
            Draft4Validator(params["If-Match"]["schema"]).validate('"' + flags.get("revision", "") + '"')
        if "X-DS-Mode" in params:
            allowed.update(("preview", "execute", "planId"))
            require(("preview" in flags) != ("execute" in flags), command)
            if "preview" in flags:
                require(not {"confirm", "async", "planId"}.intersection(flags), command)
            if "planId" in flags:
                Draft4Validator(params["X-DS-Plan"]["schema"]).validate(flags["planId"])
            if "execute" in flags and name != "createDevice":
                required.add("planId")
        if "X-DS-Confirm" in params:
            allowed.add("confirm")
        if "requestBody" in op:
            required.add("body")
            definition = op["requestBody"]["content"][MEDIA]
            source = flags.get("body", "")
            if source.startswith("@"):
                aliases = {"copyScene": "@copy.json", "batch": "@batch.json", "startPressure": "@pressure.json"}
                require(aliases.get(name) == source, command)
                value = definition["example"]
            else:
                value = json.loads(source)
            schema = dict(definition["schema"], components=components)
            Draft4Validator(schema, format_checker=FormatChecker()).validate(value)
            if "execute" in flags and "X-DS-Confirm" in params and (name != "batch" or value["action"] == "DELETE"):
                required.add("confirm")
            else:
                require("confirm" not in flags, command)
            if "requestId" in flags and "Idempotency-Key" in params:
                identity = (name, {k: v for k, v in flags.items() if k not in
                            ("preview", "execute", "planId", "confirm", "async", "body")}, value)
                require(writes.setdefault(flags["requestId"], identity) == identity, command)
        require(required <= set(flags) <= (allowed | required), command)
    require(waits == {"operation", "task", "session"}, "missing wait example")
    return len(commands)


def check_runtime_resource(resource):
    require(resource.is_file() and resource.read_bytes() == (ROOT / "openapi.json").read_bytes(),
            "Missing or changed runtime OpenAPI")


def test(official=False):
    check_runtime_resource(ROOT.parents[2] / "src/main/resources/v2/openapi.json")
    for name, value in artifacts().items():
        require((ROOT / name).read_bytes() == value.encode(), f"Generated file drift {name}")
    spec = json.loads((ROOT / "openapi.json").read_bytes())
    mocks = json.loads((ROOT / "mock.json").read_bytes())
    if official:
        from openapi_spec_validator import validate
        validate(spec)
    counts = Counter()
    counts["wireFixtures"] = verify_wire()
    counts["reviewChecks"] = review()
    counts.update(check_peer_lab(spec))
    counts.update(check_compat(spec, mocks))
    counts["paths"] = len(spec["paths"])
    counts["schemas"] = len(spec["components"]["schemas"])
    counts["tags"] = len(spec["tags"])
    ops = {}
    cases = {}
    validators = {}

    def check(schema, data, label, reject=False):
        key = schema.get("$ref")
        if not key or key not in validators:
            validator = Draft4Validator(dict(schema, components=spec["components"]), format_checker=FormatChecker())
            if key:
                validators[key] = validator
        else:
            validator = validators[key]
        errors = list(validator.iter_errors(data))
        if reject:
            require(errors, f"Unexpectedly valid: {label}")
            counts["rejectedInvalidInputs"] += 1
        else:
            if errors:
                raise ValueError(f"{label}: {errors[0].json_path} {errors[0].message}")
            counts["validatedExamples"] += 1

    def walk(node):
        if isinstance(node, dict):
            if "$ref" in node:
                resolve(spec, node)
            if "default" in node and "type" in node:
                check(node, node["default"], "schema default")
            for value in node.values():
                walk(value)
        if isinstance(node, list):
            for value in node:
                walk(value)

    walk(spec)
    for path, methods in spec["paths"].items():
        require(path.startswith("/sim/v2/"), path)
        for method, op in methods.items():
            name = op["operationId"]
            require(name not in ops and op["summary"] and op["description"] and op["tags"], name)
            ops[name] = op
            counts["operations"] += 1
            params = {p["name"]: p for p in op["parameters"]}
            require(set(re.findall(r"{(\w+)}", path)) == {p["name"] for p in params.values()
                    if p["in"] == "path" and p["required"]}, name)
            for p in params.values():
                if "example" in p:
                    check(p["schema"], p["example"], name + "/" + p["name"])
            if method != "get":
                counts["nonGetOperations"] += 1
                body = op["requestBody"]
                counts["withBody"] += 1
                definition = body["content"][MEDIA]
                schema = resolve(spec, definition["schema"])
                if not (schema.get("properties") or schema.get("oneOf")):
                    counts["emptyObjectBodies"] += 1
                require(body["required"], name)
                check(definition["schema"], definition["example"], name)
                for key, example in op.get("x-ds-request-examples", {}).items():
                    check(definition["schema"], example, f"{name}/{key}")
                    counts["alternateRequests"] += 1
                check(definition["schema"], dict(definition["example"], unknownField=True), name, True)
            if "202" in op["responses"]:
                counts["mutations"] += 1
                require(params["Idempotency-Key"]["required"] and op["x-ds-readback"], name)
            for status, response in op["responses"].items():
                doc = resolve(spec, response)
                if MEDIA not in doc["content"]:
                    require(name == "previewContent" and status == "200", name)
                    continue
                item = doc["content"][MEDIA]
                require(item["examples"], name)
                for selector, example in item["examples"].items():
                    check(item["schema"], example["value"], name + "/" + selector)
                    if selector.startswith("ds.v2."):
                        require(selector.startswith("ds.v2." + name + ".") and selector not in cases, selector)
                        cases[selector] = dict(action=name, status=int(status), body=example["value"])
    counts["emptyObjectBodies"] += 0
    require(counts["emptyObjectBodies"] == 0 and counts["nonGetOperations"] == counts["withBody"] > 0, counts)
    counts["cliExamples"] = check_cli(ops, spec["components"])
    require(cases == mocks["cases"] and len(cases) > 0, "Mock/response disagreement")
    require({case["action"] for case in cases.values()} == set(ops), "Missing mock action")
    require({n for op in ops.values() for n in op["x-ds-readback"]} <= set(ops), "Missing readback")
    counts["namedMocks"] = len(cases)
    counts["chainChecks"] = check_chains(spec, cases)
    counts["peerLabExampleChecks"] = check_peer_examples(spec, cases)

    require(mocks["header"] == MOCK_HEADER, "mock selection header")
    for selector, case in cases.items():
        action, body = case["action"], case["body"]
        if case["status"] == 202:
            require(body["action"] == action and body["operationId"] and body["requestId"], selector)
        if case["status"] >= 400:
            require(body["effect"] == "NONE" and body["error"]["code"], selector)
        if selector.endswith(".plan"):
            require(body["action"] == action and body["executable"], selector)
        if selector.endswith(".empty"):
            require(body["items"] == [] and body["total"] == 0 and "nextCursor" not in body, selector)
    for op in ops.values():
        require(op["security"] == [{"DS2Local": []}], op["operationId"] + " security")
        if "202" in op["responses"]:
            require(all("202" not in ops[name]["responses"] for name in op["x-ds-readback"]),
                    "non-query readback in " + op["operationId"])

    for doc in ROOT.rglob("*.md"):
        for url in re.findall(r"\[[^\]]+\]\(([^)]+)\)", doc.read_text()):
            if not url.startswith(("https://", "http://", "#")):
                path = (doc.parent / url.split("#")[0]).resolve()
                if ROOT in path.parents:
                    require(path.exists(), f"broken link in {doc.name}: {url}")
    for key in re.findall(r"`(ds\.v2\.\w+\.\w+)`", (ROOT / "flows.md").read_text()):
        require(key in cases, key)
    archive = ROOT.parents[1] / "acceptance/contracts/full-1.tsv"
    if archive.exists():
        previous = {row["id"] for row in csv.DictReader(archive.read_text().splitlines(), delimiter="\t")}
        mentioned = set(re.findall(r"(?:GB|ONVIF|MEDIA)-[A-Z]+-\d{3}", (ROOT / "protocols.md").read_text()))
        require(mentioned <= previous, f"unknown historical IDs: {mentioned - previous}")

    def mock(name):
        return cases["ds.v2." + name]["body"]

    def request(name):
        return ops[name]["requestBody"]["content"][MEDIA]

    for name in ("createDevice", "play", "startPressure"):
        a, b = mock(name + ".ok"), mock(name + ".replay")
        require(dict(a, replayed=True) == b and mock(name + ".mismatch")["error"]["code"] == "IDEMPOTENCY_CONFLICT", name)
    for name in ("factoryReset", "restore", "deleteScene"):
        require(mock(name + ".plan")["requiresConfirmation"] and mock(name + ".stale")["effect"] == "NONE", name)
    require(mock("device.pending")["saved"] != mock("device.pending")["active"] and
            mock("device.rollback")["active"] == mock("device.ok")["active"], "Rollback")
    require(mock("device.registered")["status"]["bindings"][0] == mock("device.rejected")["status"]["bindings"][0],
            "Independent bindings")
    require(mock("play.ok")["operationId"] == mock("byRequest.timeout")["operationId"] and
            mock("byRequest.timeout")["sessionId"] == mock("session.timeout")["sessionId"], "Media correlation")
    require(mock("session.timeout")["receiver"]["packets"] == 0 and "receiver" not in mock("session.unknown"),
            "Missing observation is not zero")
    require(mock("session.timeout")["stages"][2]["state"] == "TIMEOUT" and
            mock("session.unknown")["stages"][2]["state"] == "UNCONFIRMED" and
            mock("session.recovered")["sessionId"] != mock("session.released")["sessionId"], "Evidence scope")
    require(mock("task.unconfirmed")["cleanup"]["local"] == "RELEASED" and
            mock("task.restoreFailed")["cleanup"]["restored"] == "FAILED", "Cleanup")
    require(mock("extract.timeout")["steps"][0]["suggestions"] == mock("extract.ok")["steps"][0]["suggestions"],
            "Failure cannot change expectations")
    for value in (mock("snapshot.ok"), mock("file.ok"), request("stageFile")["example"]):
        data = base64.b64decode(value["contentBase64"], validate=True)
        require(value["sha256"] == hashlib.sha256(data).hexdigest() and value.get("sizeBytes", len(data)) == len(data),
                "File bytes")
    for action, bad in [
        ("play", {"media": {"type": "REPLAY"}}),
        ("startPressure", {"pressure": dict(request("startPressure")["example"]["pressure"],
           devices=dict(source="EXISTING", selection=dict(deviceIds=["D7"]), identityPolicy="FRESH"))}),
        ("createDevice", {"templateId": "ptz", "overrides": {"network": {"mode": "SHARED_IP", "sipPort": 65536}}}),
        ("batch", {"action": "DELETE", "selection": {"deviceIds": []}, "confirm": "DELETE"}),
        ("configureDevice", {"patch": {}, "apply": "NOW"}),
        ("deleteScene", {"confirm": "NO"}),
        ("injectFault", {"target": {"scope": "BINDING"}, "rule": request("injectFault")["example"]["rule"]}),
        ("createDevice", {"templateId": "ptz", "startNow": None}),
        ("remotePtz", {"action": "MOVE", "pan": 2, "tilt": 0, "zoom": 0, "timeoutMs": 30}),
    ]:
        check(request(action)["schema"], bad, action, True)
    print(json.dumps(dict(counts), ensure_ascii=False, sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--oas", action="store_true", help="also check with openapi-spec-validator")
    test(parser.parse_args().oas)
