"""Compare branch-scoped exports without persisting their project settings or credentials."""
import argparse
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent
SPEC = json.loads((ROOT / "openapi.json").read_bytes())
MOCK = json.loads((ROOT / "mock.json").read_bytes())
OPS = {op["operationId"]: (path, verb, op) for path, methods in SPEC["paths"].items()
       for verb, op in methods.items()}
PROJECT, BRANCH, MODULE = 6629203, 9012421, 9078889
NAME = "ai/20261226-from-main-deviceSimulatorPeerLab"
AUTH_ID = 2098462
INDEX = ROOT / "review-index.json"
EXPORTS = ("export-openapi.json", "export-native.json", "export-native-all.json")


def same(left, right):
    # Python equality alone treats boolean flags and numeric values as interchangeable.
    if isinstance(left, bool) or isinstance(right, bool):
        return left is right
    if isinstance(left, dict) and isinstance(right, dict):
        return left.keys() == right.keys() and all(same(value, right[k]) for k, value in left.items())
    if isinstance(left, (tuple, list)) and isinstance(right, type(left)):
        return len(left) == len(right) and all(same(x, y) for x, y in zip(left, right))
    return left == right


def equal(left, right, key):
    if not same(left, right):
        raise ValueError(f"Apifox mismatch: {key}")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def normalize(node):
    """Ignore presentation metadata introduced by the exporter, never business fields."""
    if isinstance(node, list):
        return [normalize(item) for item in node]
    if not isinstance(node, dict):
        return node
    if "$ref" in node:
        return {"$ref": node["$ref"]}
    return {k: normalize(v) for k, v in node.items()
            if not (k.startswith("x-apifox") or (k == "headers" and not v)
                    or (k == "example" and v == "") or (k == "summary" and "value" in node))}


def compare_spec(export):
    equal(export["tags"], SPEC["tags"], "folders")
    for section in ("schemas", "securitySchemes", "responses"):
        expected, remote = SPEC["components"][section], export["components"][section]
        equal(expected.keys(), remote.keys(), section)
        for name, definition in expected.items():
            equal(normalize(definition), normalize(remote[name]), name)
    equal({(p, m) for p, methods in export["paths"].items() for m in methods},
          {(p, m) for p, m, _ in OPS.values()}, "method/path")
    for action, (path, method, op) in OPS.items():
        remote = export["paths"][path][method]
        equal(set(remote) - {"x-run-in-apifox", "x-apifox-folder", "deprecated"}, set(op),
              action + "/operation fields")
        for field, expected in op.items():
            received = remote.get(field)
            if field == "parameters":
                def sort_key(p):
                    return p["in"], p["name"]
                expected, received = sorted(expected, key=sort_key), sorted(received, key=sort_key)
            equal(normalize(received), normalize(expected), action + "/" + field)
        equal(remote["x-apifox-folder"], op["tags"][0], action + "/folder")
        equal(remote.get("deprecated", False), False, action + "/deprecated")


def native_endpoints(tree):
    if isinstance(tree, list):
        for item in tree:
            yield from native_endpoints(item)
    elif isinstance(tree, dict):
        if {"method", "path", "id", "operationId", "moduleId"}.issubset(tree):
            yield tree
        else:
            for value in tree.values():
                yield from native_endpoints(value)


def response_components(native, module):
    # CLI 2.2.12 omits DS2Error412/428 from the selected-API native export.
    # Require a second unfiltered module export. The exact same endpoint definitions
    # and all their examples and mocks must be present in both exports.
    selected = list(native_endpoints(native["apiCollection"]))
    ids = {str(ep["id"]) for ep in selected}
    complete = [ep for ep in native_endpoints(module["apiCollection"])
                if str(ep["id"]) in ids or ep["operationId"] in OPS]
    by_id = lambda ep: str(ep["id"])
    equal(sorted(selected, key=by_id), sorted(complete, key=by_id), "module/selected operations")

    def components(doc):
        items = [r for folder in doc["responseCollection"] if int(folder["moduleId"]) == MODULE
                 for r in folder["items"]]
        result = {int(r["id"]): r for r in items}
        equal(len(result), len(items), "unique reusable response IDs")
        for r in items:
            equal((int(r["moduleId"]), r["name"], r["jsonSchema"], r["contentType"]),
                  (MODULE, "DS2Error" + str(r["code"]), {"$ref": "#/definitions/338875970"}, "json"),
                  "response component " + str(r["id"]))
        return result

    scoped, all_responses = components(native), components(module)
    for key, value in scoped.items():
        equal(value, all_responses.get(key), "component overlap " + str(key))
    missing = {v["name"] for k, v in all_responses.items() if k not in scoped}
    if missing - {"DS2Error412", "DS2Error428"}:
        raise ValueError("Missing selected response components")
    return {key: r["name"] for key, r in all_responses.items()}


def rule_check(native, endpoint_list, mock_list, module):
    components = response_components(native, module)
    equal(sorted(components.values()), sorted(SPEC["components"]["responses"]), "reusable responses")
    rows = list(native_endpoints(native["apiCollection"]))
    by_action = {r["operationId"]: r for r in rows}
    equal(len(rows), len(OPS), "endpoint count")
    equal(by_action.keys(), OPS.keys(), "native operations")
    endpoint_ids = {(v["path"], v["method"]): v["id"] for v in endpoint_list}
    equal(len(endpoint_ids), len(OPS), "listed endpoints")
    equal(len(endpoint_list), len(OPS), "listed duplicates")
    equal(len({item["folderId"] for item in endpoint_list}), len(SPEC["tags"]), "folder count")
    for item in endpoint_list:
        op = SPEC["paths"][item["path"]][item["method"]]
        equal((item["status"], item["name"]), (op["x-apifox-status"], op["summary"]), op["operationId"])
    mock_ids = {v["name"]: v for v in mock_list}
    equal(len(mock_list), len(mock_ids), "listed Mock duplicates")
    equal(mock_ids.keys(), MOCK["cases"].keys(), "listed rules")
    endpoints, rules = {}, {}
    for action, ep in by_action.items():
        path, method, op = OPS[action]
        api_id = int(ep["id"])
        equal((ep["path"], ep["method"], int(ep["moduleId"])), (path, method, MODULE), action)
        equal(endpoint_ids[(path, method)], api_id, action + "/id")
        equal(ep["status"], "developing", action + "/status")
        security = ep["securityScheme"]
        equal(security["required"], True, action + "/security")
        equal([g["schemeIds"] for g in security["schemeGroups"] if g["id"] == security["use"]["id"]],
              [[AUTH_ID]], action + "/active scheme")
        responses = {r["id"]: r for r in ep["responses"]}
        equal(len(responses), len(ep["responses"]), action + "/response IDs")
        equal(sorted(str(r["code"]) for r in responses.values()), sorted(op["responses"]),
              action + "/response codes")
        for response in responses.values():
            code = str(response["code"])
            ref = op["responses"][code].get("$ref")
            component = response.get("referencedResponseId")
            if ref:
                equal(components.get(component), ref.rsplit("/", 1)[-1], action + "/" + code + "/reference")
            else:
                equal(component, None, action + "/" + code + "/unexpected reference")
        named = {e["name"]: e for e in ep["responseExamples"]}
        equal(len(named), len(ep["responseExamples"]), action + "/duplicate examples")
        equal(set(named), {n for n, value in MOCK["cases"].items() if value["action"] == action},
              action + "/response examples")
        for name, example in named.items():
            owner = responses[example["responseId"]]
            sample = MOCK["cases"][name]
            equal(int(owner["code"]), sample["status"], name + "/response binding")
            equal(json.loads(example["data"]), sample["body"], name + "/native example")
        endpoints[action] = api_id
        for mock in ep["mocks"]:
            name = mock["name"]
            equal(name in rules, False, "duplicate " + name)
            sample = MOCK["cases"][name]
            equal(sample["action"], action, name + "/action")
            equal(mock_ids[name]["apiDetailId"], api_id, name + "/endpoint")
            equal(mock["conditions"], [dict(name=MOCK["header"], location="header", comparison="equal",
                                            value=name, enable=True)], name + "/matcher")
            equal(mock.get("ipCondition", {}).get("enable", False), False, name + "/ip")
            response = mock["response"]
            equal((response["code"], response["bodyType"], response["delay"]),
                  (sample["status"], "json", 0), name + "/status")
            equal(response["headers"], [{"key": "Content-Type", "value": "application/json"}], name + "/headers")
            equal(json.loads(response["bodyData"]), sample["body"], name + "/body")
            equal(response["disableMockJs"] and response["disableTemplating"], True, name + "/static")
            rules[name] = mock_ids[name]["id"]
    equal(rules.keys(), MOCK["cases"].keys(), "native rule coverage")
    equal(len(set(rules.values())), len(rules), "unique Mock IDs")
    # Exercise exact selection offline against the exported conditions, never the network.
    for name in MOCK["cases"]:
        own = by_action[MOCK["cases"][name]["action"]]
        other = rows[(rows.index(own) + 1) % len(rows)]
        def select(endpoint, headers):
            return [rule["name"] for rule in endpoint["mocks"] if all(
                headers.get(c["name"]) == c["value"] for c in rule["conditions"])]
        headers = {MOCK["header"]: name}
        equal(select(own, headers), [name], name + "/exact")
        equal(select(own, {}), [], name + "/missing")
        equal(select(own, {MOCK["header"]: name + ".other"}), [], name + "/modified")
        equal(select(other, headers), [], name + "/other endpoint")
    return endpoints, rules


def validate_index(index):
    equal((index["projectId"], index["branchId"], index["moduleId"]), (PROJECT, BRANCH, MODULE), "scope")
    equal(index["branch"], NAME, "branch name")
    equal(index["version"], SPEC["info"]["version"], "version")
    equal(set(index["exports"]), set(EXPORTS), "export types")
    if not all(re.fullmatch(r"[a-f0-9]{64}", digest) for digest in index["exports"].values()):
        raise ValueError("Invalid export SHA-256")
    equal(index["openapiSHA256"], sha(ROOT / "openapi.json"), "input OAS")
    equal(index["mockSHA256"], sha(ROOT / "mock.json"), "input mock")
    for section, keys in (("endpoints", OPS), ("rules", MOCK["cases"])):
        data = index[section]
        equal(data.keys(), keys.keys(), section)
        equal(len(set(data.values())), len(data), section + " IDs")
        if not all(type(i) is int and i > 0 for i in data.values()):
            raise ValueError("Invalid IDs")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--exports", type=Path, help="private CLI export directory")
    parser.add_argument("--index-out", type=Path, help="write a new, sanitized index only")
    parser.add_argument("--exact", action="store_true", help="also check raw file hashes against frozen exports")
    opts = parser.parse_args()
    if opts.exact and (not opts.exports or not INDEX.is_file()):
        parser.error("--exact requires --exports and a frozen review-index.json")
    if opts.exports:
        def read(name):
            return json.loads((opts.exports / name).read_bytes())

        def listed(name):
            doc = read(name)
            equal(doc["success"], True, name)
            equal(doc["context"]["projectId"], PROJECT, name)
            return doc["data"]

        branch = listed("branch.json")
        equal((branch["id"], branch["isAiBranch"], branch["isMain"]), (BRANCH, True, False), "AI branch")
        equal((branch["projectId"], branch["name"], branch["isArchived"]), (PROJECT, NAME, False), "branch state")
        equal(branch["isAiWritableBranch"], True, "writable AI branch")
        export = read("export-openapi.json")
        compare_spec(export)
        endpoints, rules = rule_check(read("export-native.json"), listed("endpoints.json"), listed("mocks.json"),
                                      read("export-native-all.json"))
        for action, api_id in endpoints.items():
            path, verb, _ = OPS[action]
            equal(export["paths"][path][verb]["x-run-in-apifox"],
                  f"https://app.apifox.com/web/project/{PROJECT}/apis/api-{api_id}-run", action + "/url")
        index = dict(projectId=PROJECT, branchId=BRANCH, branch=branch["name"], moduleId=MODULE,
                     version=SPEC["info"]["version"], openapiSHA256=sha(ROOT / "openapi.json"),
                     mockSHA256=sha(ROOT / "mock.json"),
                     exports={f: sha(opts.exports / f) for f in EXPORTS},
                     endpoints=endpoints, rules=rules)
        if INDEX.is_file():
            locked = json.loads(INDEX.read_bytes())
            validate_index(locked)
            for key in index:
                if key != "exports" or opts.exact:
                    equal(index[key], locked[key], "locked " + key)
    else:
        index = json.loads(INDEX.read_bytes())
    validate_index(index)
    if opts.index_out:
        if not opts.exports:
            parser.error("--exports required when creating an index")
        with opts.index_out.open("x") as output:
            json.dump(index, output, indent=2, sort_keys=True, ensure_ascii=False)
            output.write("\n")
    print("export" if opts.exports else "local index", len(index["endpoints"]), "operations",
          len(index["rules"]), "rules checked")


if __name__ == "__main__":
    main()
