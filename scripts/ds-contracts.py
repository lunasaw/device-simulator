#!/usr/bin/env python3
"""Replay the Apifox export in memory. No HTTP listener or Apifox CLI execution."""
import hashlib
import json
from pathlib import Path

from jsonschema import Draft7Validator, FormatChecker

source = Path(__file__).resolve().parents[1] / 'docs/acceptance/contracts/apifox-ds.json'


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def select(rules, endpoint, header):
    return [r for r in rules if r["apiDetailId"] == endpoint and all(
        c['location'] == 'header' and c['comparison'] == 'equal' and c['enable']
        and c['name'] == 'X-Voglander-Scenario' and header == c['value']
        for c in r['conditions'])]


def run():
    raw = source.read_bytes()
    export = json.loads(raw)
    endpoints = {e['id']: e for e in export['endpoints']}
    rules = export['rules']
    require((export['projectId'], export['branchId']) == (6629203, 6336767), "unexpected contract origin")
    require(len(endpoints) == len(export['endpoints']) == 15, "incomplete DS endpoint export")
    require({r['id'] for r in rules} == set(range(17919703, 17919732)) and len(rules) == 29, "rule IDs")
    matched = set()
    for r in rules:
        endpoint = endpoints[r['apiDetailId']]
        operation = endpoint['path'].removeprefix('/sim/v1/')
        response = r['response']
        code = response['code']
        selector = f'ds.v1.{operation}.{code}'
        require(select(rules, endpoint['id'], selector) == [r], selector)
        for invalid in (None, selector+'.unknown', selector.upper()):
            require(not select(rules, endpoint['id'], invalid), "unexpected match")
        require(all(not select(rules, other, selector) for other in endpoints if other != endpoint['id']), "cross-endpoint hit")
        require(response['bodyType'] == 'json' and any(h['key'].lower() == 'content-type'
            and h['value'] == 'application/json' for h in response['headers']), "content type")
        examples = [x for x in endpoint['responseExamples'] if x['id'] == r['exampleId']]
        require(len(examples) == 1 and examples[0]['data'] == response['bodyData'], f"example differs on {r['id']}")
        spec = next(x for x in endpoint['responses'] if x['code'] == code)
        require(str(spec['id']) == str(examples[0]['responseId']), "response association")
        body = json.loads(response['bodyData'])
        Draft7Validator.check_schema(spec['jsonSchema'])
        Draft7Validator(spec['jsonSchema'], format_checker=FormatChecker()).validate(body)
        require(body['action'] == operation and body['ok'] is (code == 200), "operation or outcome")
        if code == 403:
            require(body.get('reason') and 'devices' not in body, "permission denial")
        matched.add((operation, code))
    require(len(matched) == 29, "duplicate contract")
    print(f"Apifox Mock endpoints={len(endpoints)} rules={len(matched)} skipped=0 sha256={hashlib.sha256(raw).hexdigest()}")


if __name__ == '__main__':
    run()
