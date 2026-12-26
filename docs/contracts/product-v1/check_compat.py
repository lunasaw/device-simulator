"""Replay the pinned DS2 rc.3 inputs and responses against the local candidate, offline."""
import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path

from jsonschema import Draft4Validator, FormatChecker
from referencing import Registry

ROOT = Path(__file__).resolve().parent
ARCHIVE = ROOT.with_name("product-v1-rc.3")
MEDIA = "application/json"
# SHA256SUMS from b29160d6de8804c589589bac3a1aa606840c85c9:docs/contracts/product-v1.
MANIFEST_SHA256 = "3708387330ee7356389e6794a3c8345dbd4e6207cdc5ef73a6b5f103820c823b"


def read_pair(root):
    return json.loads((root / "openapi.json").read_bytes()), json.loads((root / "mock.json").read_bytes())


def require(condition, label):
    if not condition:
        raise ValueError(f"rc.3 incompatibility: {label}")


def same(actual, expected, label):
    # Preserve the generated fixture, including member order and JSON scalar types.
    require(json.dumps(actual, ensure_ascii=False) == json.dumps(expected, ensure_ascii=False), label)


def baseline():
    manifest = (ARCHIVE / "SHA256SUMS").read_bytes()
    require(hashlib.sha256(manifest).hexdigest() == MANIFEST_SHA256, "SHA256SUMS")
    pins = {path: sha for sha, path in (line.split("  ") for line in manifest.decode().splitlines())}
    files = {}
    for path, digest in pins.items():
        raw = (ARCHIVE / path).read_bytes()
        require(hashlib.sha256(raw).hexdigest() == digest, f"{path} SHA-256")
        if path.endswith(".json"):
            files[path] = json.loads(raw)
    index = files["review-index.json"]
    for name in ("openapi", "mock"):
        require(index[name + "SHA256"] == pins[name + ".json"], f"{name} review index")
    cases = files["mock.json"]["cases"]
    require(index["rules"].keys() == cases.keys() and len(set(index["rules"].values())) == 374, "Mock IDs")
    return files["openapi.json"], files["mock.json"], len(pins)


def parameters(items, name):
    result = {(p["in"], p["name"]): p for p in items}
    require(len(result) == len(items), name + " duplicate parameters")
    return result


def check_compat(spec, mocks):
    """Return counters for verify.py. Use archived examples, never candidate-generated expectations."""
    old, old_mocks, file_count = baseline()
    counts = Counter(rc3Files=file_count)
    version = spec["info"]["version"]
    require(mocks["version"] == version, "Mock version")
    require(mocks["header"] == old_mocks["header"], "Mock header")
    components = spec["components"]
    auth = components["securitySchemes"].get("DS2Local", {})
    for key in ("type", "in", "name"):
        require(auth.get(key) == old["components"]["securitySchemes"]["DS2Local"][key], "DS2Local " + key)

    validators = {}
    formats = FormatChecker()

    def validate(schema, value, label):
        key = json.dumps(schema)
        if key not in validators:
            # Empty registry forbids fetching external references.
            validators[key] = Draft4Validator(dict(schema, components=components),
                                              format_checker=formats, registry=Registry())
        error = next(validators[key].iter_errors(value), None)
        if error:
            raise ValueError(f"rc.3 incompatibility: {label} {error.json_path} ({error.validator})")

    for key, response in old["components"]["responses"].items():
        current = components["responses"].get(key, {}).get("content", {}).get(MEDIA, {})
        same(current.get("examples"), response["content"][MEDIA]["examples"], key)
        counts["rc3SharedErrors"] += 1

    def check_parameters(name, previous, current):
        before, after = parameters(previous, name), parameters(current, name)
        require(before.keys() <= after.keys(), name + " missing parameter")
        for key, param in after.items():
            label = f"{name}/{key[0]}/{key[1]}"
            require(param.get("required", False) == before.get(key, {}).get("required", False), label + " required")
            if key not in before:
                continue
            prior = before[key]
            same(param.get("schema"), prior["schema"], label + " schema")
            if "example" in prior:
                same(param.get("example"), prior["example"], label + " example")
                validate(param["schema"], prior["example"], label)
                counts["rc3ParameterExamples"] += 1
            counts["rc3Parameters"] += 1

    def check_request(name, previous, current):
        before = previous.get("requestBody", {})
        after = current.get("requestBody", {})
        require(before.get("required", False) == after.get("required", False), name + " body required")
        if not before:
            return
        media = after.get("content", {}).get(MEDIA, {})
        value = before["content"][MEDIA]["example"]
        same(media.get("example"), value, name + " request")
        validate(media["schema"], value, name + " request")
        counts["rc3Requests"] += 1
        for key, value in previous.get("x-ds-request-examples", {}).items():
            label = f"{name}/{key}"
            same(current.get("x-ds-request-examples", {}).get(key), value, label)
            validate(media["schema"], value, label)
            counts["rc3AlternateRequests"] += 1

    def check_response(name, status, previous, current):
        label = f"{name}/{status}"
        if "$ref" in previous:
            key = previous["$ref"].split("/")[-1]
            if "$ref" in current:
                require(current["$ref"] == previous["$ref"], label + " wrong response reference")
                current = components["responses"][key]
            # A new named error may replace a shared response with an inline one.
            # Replay the original generic error at that operation and status anyway.
            previous = old["components"]["responses"][key]
        content = current.get("content", {})
        require(previous["content"].keys() <= content.keys(), label + " response content")
        if MEDIA not in previous["content"]:
            same(current.get("headers"), previous.get("headers"), label + " headers")
            for kind, definition in previous["content"].items():
                same(content[kind], definition, label + " " + kind)
                counts["rc3BinaryMedia"] += 1
            return
        media = content[MEDIA]
        for selector, example in previous["content"][MEDIA]["examples"].items():
            case_label = f"{label}/{selector}"
            value = example["value"]
            validate(media["schema"], value, case_label)
            counts["rc3Errors" if int(status) >= 400 else "rc3Responses"] += 1
            if selector not in old_mocks["cases"]:
                examples = media.get("examples", {})
                if selector in examples:
                    same(examples[selector], example, case_label + " error")
                else:
                    require(any(k.startswith(f"ds.v2.{name}.") for k in examples), case_label + " inline error")
                continue
            if name == "instance" and status == "200":
                value = dict(value, contractVersion=version)
                validate(media["schema"], value, case_label)
            same(media.get("examples", {}).get(selector), {"value": value}, case_label + " response")
            expected = dict(old_mocks["cases"][selector], body=value)
            same(mocks["cases"].get(selector), expected, case_label + " Mock")
            counts["rc3Mocks"] += 1

    operation_ids = Counter(op["operationId"] for item in spec["paths"].values()
                            for op in item.values() if isinstance(op, dict) and "operationId" in op)
    for path, methods in old["paths"].items():
        item = spec["paths"].get(path, {})
        for method, previous in methods.items():
            name = previous["operationId"]
            current = item.get(method, {})
            require(current.get("operationId") == name, f"{name} {method.upper()} {path}")
            require(operation_ids[name] == 1, name + " duplicate operation")
            require(current.get("security") == previous["security"], name + " security")
            check_parameters(name, previous["parameters"], item.get("parameters", []) + current.get("parameters", []))
            check_request(name, previous, current)
            for status, response in previous["responses"].items():
                check_response(name, status, response, current["responses"].get(status, {}))
            counts["rc3Operations"] += 1
    require(counts["rc3Operations"] == 138 and counts["rc3Mocks"] == 374, "incomplete replay")
    return counts


def self_test():
    """Mutate only in-memory copies of rc.3. The archived files stay read-only."""
    spec, mocks = read_pair(ARCHIVE)
    paths = spec["paths"]
    instance = paths["/sim/v2/instance"]["get"]
    create = paths["/sim/v2/scenes/{sceneId}/peers"]["post"]
    preview = paths["/sim/v2/scenes/{sceneId}/previews/{previewId}/content"]["get"]
    body = create["requestBody"]["content"][MEDIA]
    alternate = create["x-ds-request-examples"]
    errors = spec["components"]["responses"]["DS2Error400"]["content"][MEDIA]
    accepted = create["responses"]["202"]["content"][MEDIA]
    selector = "ds.v2.createPeer.ok"
    case = mocks["cases"][selector]
    required = {"name": "extra", "in": "query", "required": True, "schema": {"type": "string"}}
    generic = errors["examples"]["INVALID_INPUT"]["value"]
    altered = dict(errors, examples={"INVALID_INPUT": {"value": dict(generic, effect="UNKNOWN")}})
    check_compat(spec, mocks)
    mutations = [
        ("instance", paths, "/sim/v2/instance", {}),
        ("instance", instance, "operationId", "other"),
        ("instance", paths, "/sim/v2/instance", {"get": instance, "post": instance}),
        ("instance", instance, "parameters", [required]),
        ("instance", instance, "security", []),
        ("DS2Local", spec["components"]["securitySchemes"]["DS2Local"], "name", "New-Token"),
        ("createPeer", create, "parameters", create["parameters"][:-1]),
        ("createPeer", create, "requestBody", {}),
        ("createPeer", create["parameters"][2], "required", False),
        ("createPeer", create["parameters"][2], "schema", {"type": "integer"}),
        ("createPeer", create["parameters"][2], "example", "changed"),
        ("createPeer", create["requestBody"], "required", False),
        ("createPeer", body, "example", dict(body["example"], name="changed")),
        ("createPeer", body, "schema", {"not": {"enum": [body["example"]]}}),
        ("direct", body, "schema", {"not": {"enum": [alternate["direct"]]}}),
        ("direct", alternate, "direct", dict(alternate["direct"], name="changed")),
        ("createPeer", create, "responses", {}),
        ("previewContent", preview["responses"]["200"], "content", {}),
        ("400", instance["responses"], "400", {"$ref": "#/components/responses/DS2Error404"}),
        ("400", errors, "schema", {"type": "string"}),
        ("400", instance["responses"], "400", {"content": {MEDIA: altered}}),
        ("400", instance["responses"], "400", {"content": {MEDIA: dict(errors, schema={"type": "string"})}}),
        ("400", errors["examples"]["INVALID_INPUT"]["value"], "effect", "UNKNOWN"),
        ("202", accepted, "schema", {"type": "string"}),
        (selector, accepted["examples"][selector]["value"], "replayed", True),
        (selector, mocks["cases"], selector, {}),
        (selector, mocks, "cases", {key: value for key, value in mocks["cases"].items() if key != selector}),
        (selector, case, "status", 200),
        (selector, case, "action", "instance"),
        ("header", mocks, "header", "other"),
        (selector, case["body"], "replayed", 0),  # False == 0 in Python, distinct JSON.
        ("instance", mocks["cases"]["ds.v2.instance.ok"]["body"], "runId", "other"),
    ]
    missed = []
    for label, target, key, replacement in mutations:
        original = target[key]
        target[key] = replacement
        try:
            check_compat(spec, mocks)
        except ValueError as error:
            if label not in str(error):
                raise
        else:
            missed.append(f"{label}/{key}")
        finally:
            target[key] = original
    if missed:
        raise AssertionError(f"rc.3 regressions accepted: {missed}")

    # A new optional parameter and a version bump with both instance examples updated are compatible.
    instance["parameters"].append(dict(required, required=False))
    spec["info"]["version"] = mocks["version"] = "2.0.0-rc.4"
    for key in ("ds.v2.instance.ok", "ds.v2.instance.restarted"):
        instance["responses"]["200"]["content"][MEDIA]["examples"][key]["value"]["contractVersion"] = mocks["version"]
        mocks["cases"][key]["body"]["contractVersion"] = mocks["version"]
    # Adding a named refusal inlines the old generic error response at this status.
    named = "ds.v2.instance.bad"
    example = errors["examples"]["INVALID_INPUT"]
    instance["responses"]["400"] = {"content": {MEDIA: dict(errors, examples={named: example})}}
    mocks["cases"][named] = dict(action="instance", status=400, body=example["value"])
    check_compat(spec, mocks)
    return len(mutations)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true", help="also run in-memory regression mutations")
    args = parser.parse_args()
    result = check_compat(*read_pair(ROOT))
    if args.self_test:
        result["rc3RejectedMutations"] = self_test()
    print(json.dumps(result, sort_keys=True))
