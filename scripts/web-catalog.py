"""Rebuild or check the Web client catalog from the reviewed DS2 operations."""
import argparse
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "docs/contracts/product-v1/openapi.json"
TARGET = ROOT / "web/src/api/catalog.ts"

HEADER = """// Auto-generated from docs/contracts/product-v1/openapi.json (DS2 @VERSION@, @COUNT@ operations).
// Run python3 scripts/web-catalog.py --write when OpenAPI changes.

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';

export interface DS2OperationSpec {
  operationId: DS2OperationId;
  method: HttpMethod;
  path: string;
  tag: string;
  summary: string;
  pathParams: readonly string[];
  queryParams: readonly string[];
  isWrite: boolean;
  hasBody: boolean;
  requiresRun: boolean;
  supportsRevision: boolean;
  supportsPlan: boolean;
  supportsConfirm: boolean;
  isAsync: boolean;
  isBinary: boolean;
}

export const DS2_CONTRACT_VERSION = '@VERSION@' as const;
export const DS2_CONTRACT_SHA256 = '@DIGEST@' as const;

export const DS2_OPERATIONS = {
"""
FOOTER = """} as const;

export type DS2OperationId = keyof typeof DS2_OPERATIONS;

export const DS2_OPERATION_LIST: readonly DS2OperationSpec[] = Object.values(DS2_OPERATIONS);

export const DS2_OPERATION_COUNT = DS2_OPERATION_LIST.length;
"""


def generate(raw):
    spec = json.loads(raw)
    seen, rows = set(), []
    for path, methods in spec["paths"].items():
        for method, op in methods.items():
            name = op["operationId"]
            if not name.isidentifier() or name in seen:
                raise ValueError("Duplicate or invalid operation " + name)
            seen.add(name)
            params = op["parameters"]
            headers = {p["name"] for p in params if p["in"] == "header"}
            content = op["responses"].get("200", {}).get("content", {})
            record = dict(operationId=name, method=method.upper(), path=path, tag=op["tags"][0],
                          summary=op["summary"], pathParams=[p["name"] for p in params if p["in"] == "path"],
                          queryParams=[p["name"] for p in params if p["in"] == "query"], isWrite=method != "get",
                          hasBody="requestBody" in op, requiresRun="X-DS-Run" in headers,
                          supportsRevision="If-Match" in headers, supportsPlan="X-DS-Mode" in headers,
                          supportsConfirm="X-DS-Confirm" in headers, isAsync="202" in op["responses"],
                          isBinary=any(c["schema"].get("format") == "binary" for c in content.values()))
            rows.append(f"  {name}: {json.dumps(record, ensure_ascii=False)},\n")
    header = HEADER.replace("@VERSION@", spec["info"]["version"]).replace("@COUNT@", str(len(rows)))
    return header.replace("@DIGEST@", hashlib.sha256(raw).hexdigest()) + "".join(rows) + FOOTER


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true")
    args = parser.parse_args()
    raw = SOURCE.read_bytes()
    lock = json.loads(SOURCE.with_name("review-index.json").read_bytes())
    if hashlib.sha256(raw).hexdigest() != lock["openapiSHA256"]:
        raise SystemExit("Input disagreement with the Apifox review index")
    output = generate(raw).encode()
    if args.write:
        TARGET.write_bytes(output)
    if TARGET.read_bytes() != output:
        raise SystemExit("Web catalog out of date")
    print("Web catalog matches", lock["version"], lock["openapiSHA256"])


if __name__ == "__main__":
    main()
