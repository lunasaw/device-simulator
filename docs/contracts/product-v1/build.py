"""Generate the review artifacts offline. Never edit an Apifox export in place."""
import argparse
import csv
import hashlib
import json
import re
from pathlib import Path

import examples as ex
import review_cases
from models import ID, PROTOCOL, enum, integer, ref, schemas, string
from operations import operations

ROOT = Path(__file__).resolve().parent
PRD = ROOT.parents[1] / "product/device-simulator-prd.md"
BASE = "4f0b78b4e90a1f06f36c7878b222872d7bf8890e"
PRD_HASH = "139d763c2167133958da6cc21f12f5e1a93ad2bc8be9fd2ef106e174090dbe03"
TITLE = "Device Simulator"
MOCK_HEADER = "X-Voglander-Scenario"
MEDIA = "application/json"
SCENARIOS = list(csv.DictReader((ROOT / "acceptance.tsv").read_text().splitlines(), delimiter="\t"))
PAGE_MAP = {
    1: "24 73", 2: "27 28 29 30", 3: "31 32 33 34", 4: "35 36 37",
    5: "38 39 40 41 42", 6: "43 44 45 46", 7: "47 48 49", 8: "50 51 52 53 54 55",
    9: "56 57 58 59 60", 10: "61 62 63", 11: "64", 12: "65 66 67", 13: "68",
    14: "69 87", 15: "70", 16: "71 72", 17: "73 74", 18: "75 76",
}


def trace():
    if hashlib.sha256(PRD.read_bytes()).hexdigest() != PRD_HASH:
        raise ValueError("PRD bytes changed. Review the mapping before changing the pin.")
    prd = PRD.read_text()
    ac = dict((k, (title, f.split("、"))) for k, title, f in re.findall(
        r"^\| (AC-\d+) ([^|]+?) \| ([0-9、]+) \|", prd, re.M))
    functions = dict(re.findall(r"^\| (\d\d) \| ([^|]+?) \|", prd, re.M))
    pages = dict(re.findall(r"\*\*页面决策 (\d+) · (.+?)\*\*", prd))
    ids = [row["AC"] for row in SCENARIOS]
    if list(ac) != [f"AC-{n:02}" for n in range(1, 88)] or list(ac) != ids[:87] or len(ids) != len(set(ids)):
        raise ValueError("AC coverage/order")
    if set(functions) != {f"{n:02}" for n in range(1, 37)} or set(pages) != {f"{n:02}" for n in PAGE_MAP}:
        raise ValueError("Decision coverage")
    links = {name: [] for name in operations}
    lines = ["# 需求、操作与验收证据", "",
             "按指定 PRD 的编号追溯。表中是待验条件，不能由静态校验推断业务通过。"
             "操作名可在[三端入口](operations.md)定位。EXT 是补充边界，不计入产品的 87 项。", "",
             "## 功能决策", "", "| 编号 | 决策 | 验收场景 |", "|---|---|---|"]
    for key, title in sorted(functions.items()):
        matches = [k for k, (_, f) in ac.items() if key in f]
        if not matches:
            raise ValueError(key)
        lines.append(f"| F{key} | {title} | {'、'.join(matches)} |")
    lines += ["", "## 页面决策", "", "| 编号 | 页面 | 相关验收场景 |", "|---|---|---|"]
    for key, title in sorted(pages.items()):
        lines.append(f"| P{key} | {title} | " + "、".join("AC-" + n for n in PAGE_MAP[int(key)].split()) + " |")
    lines += ["", "## 逐项核对", "",
              "末列是可单独选用的静态样例。在对应动作上设置 `X-Voglander-Scenario`，"
              "值取表中完整标识。样例之间可能互斥，不代表已经执行场景。"
              "交互、协议实得和跨步骤副作用仍需按[复核说明](audit.md)独立验收。",
              "", "| 场景 | 功能决策 | 相关动作与读回 | 判据 | Mock 选择值 |", "|---|---|---|---|---|"]
    for row in SCENARIOS:
        key = row["AC"]
        title, decisions = ac.get(key, ("补充检查", []))
        names = row["操作与读回"].split()
        if not names or not row["关键断言与隔离"]:
            raise ValueError(key)
        for name in names:
            links[name].append(key)
        actions = " ".join(f"`{name}`" for name in names)
        examples = " ".join(f"`ds.v2.{selector}`" for selector in row["Mock"].split())
        lines.append(f"| {key} {title} | {'、'.join(decisions)} | {actions} | {row['关键断言与隔离']} | {examples} |")
    if not all(links.values()):
        raise ValueError([k for k, v in links.items() if not v])
    return links, "\n".join(lines) + "\n"


def param(name, location, schema, required, description, value=None):
    result = {"name": name, "in": location, "required": required, "schema": schema, "description": description}
    if value is not None:
        result["example"] = value
    return result


def parameters(name, op):
    params = []
    for key in re.findall(r"{(\w+)}", op["route"]):
        value = ex.path_example(name, key)
        params.append(param(key, "path", PROTOCOL if key == "protocol" else ID, True,
                            "精确定位，必须属于路径中的父对象或实例。", value))
    query = dict(op["query"])
    if op["page"]:
        query.update(cursor=ID, limit=integer(1, 200, default=50))
    for raw, schema in query.items():
        key = raw.rstrip("!")
        desc = {"cursor": "上一页 nextCursor，改变条件后清空。", "limit": "最多返回项数。",
                "since": "含起始时间。", "until": "不含结束时间。", "waitMs": "无新消息时最多等待的毫秒数。",
                "after": "仅取序号大于该值的记录。", "viewId": "独占预览租约所属视图标识，与租约归属不符时拒绝。"}.get(key, "限定查询范围。多个条件取交集。")
        params.append(param(key, "query", schema, raw.endswith("!"), desc, ex.ID_VALUES.get(key) if raw.endswith("!") else None))
    if name != "instance":
        params.append(param("X-DS-Run", "header", ID, True, "instance 返回的 runId，防止跨进程误写。", "run1"))
    if not op["response"]:
        params.append(param("Idempotency-Key", "header", ID, True, "同次执行重试保留此值。预览不占用执行键。", "req-" + name))
        if "v" in op["flags"]:
            params.append(param("If-Match", "header", string('"7"', pattern='^"[1-9][0-9]*"$'), True,
                                "目标已保存版本的强 ETag。预览与执行用同一版本。", '"7"'))
        if ex.needs_plan(name):
            params.append(param("X-DS-Mode", "header", enum("PREVIEW EXECUTE"), True,
                                "PREVIEW 无业务副作用。EXECUTE 重检版本、可用性与影响。", "PREVIEW"))
            params.append(param("X-DS-Plan", "header", ID, False,
                                "EXECUTE 时传入对应 planId。仅内置默认设备的快速创建可省。"))
            if "c" in op["flags"] or name == "batch":
                params.append(param("X-DS-Confirm", "header", enum("YES"), False,
                                    "有确认要求的 EXECUTE 必须传 YES，预览或取消不传。"))
    return params


def variants(name, op):
    cases = {}
    if name != "previewContent":
        cases["ok"] = (200, ex.READS[name]) if op["response"] else (202, ex.receipt(name))
    if op["page"]:
        cases["empty"] = (200, ex.page())
    if ex.needs_plan(name):
        cases["plan"] = (200, ex.plan(name))
    cases.update(ex.EXTRA.get(name, {}))
    cases.update(review_cases.CASES.get(name, {}))
    return cases


def response(description, schema, examples=None):
    media = dict(schema=schema)
    if examples:
        media["examples"] = examples
    return {"description": description, "content": {MEDIA: media}}


def build():
    links, coverage = trace()
    paths, mocks, tags = {}, {}, []
    index = ["# Web、CLI 与 HTTP 操作表", "",
             "每行给出一个可调用的动作。CLI 在 `sim v2` 后接动作名，HTTP 路径统一加 `/sim/v2`。"
             "字段和请求示例见 [OpenAPI](openapi.json)。读成功退出 0。写入先读 operation，再按表回读。"
             "拒绝、回退、超时与清理对应[统一状态及退出码](README.md#退出码)。", "",
             "V 核对 If-Match，P 先预览，C 明确确认。快速创建与批量删除的条件见正文。"]
    responses = {}
    for status, (code, message) in ex.ERRORS.items():
        responses["DS2Error" + str(status)] = response(message, ref("Error"), {
            code: {"value": ex.failure(status, "example", effect="UNKNOWN" if status == 500 else "NONE")}})
    for name, op in operations.items():
        tag = op["tag"]
        if tag not in tags:
            tags.append(tag)
            index += ["", "## " + tag, "", "| Web 操作 | CLI 动作 | HTTP | 前提与结果 | 约束 | 读回 |",
                      "|---|---|---|---|---|---|"]
        flags = op["flags"].upper() or "—"
        if name == "batch":
            flags += " / 删除 C"
        if name == "createDevice":
            flags = "按需 P"
        method = op["method"]
        path = op["route"]
        readback = op["readback"] or "直接返回"
        index.append(f"| {op['title']} | `{name}` | `{method} {path[7:]}` | {op['rule']} | {flags} | {readback} |")
        desc = [op["rule"], f"CLI `sim v2 {name}`。关联场景 {', '.join(links[name])}。"]
        if op["response"]:
            desc.append("读取无业务副作用。查询成功不代表被查询的动作已成功。")
        else:
            desc.append(f"202 仅受理。用 operationId 查 operation，丢失响应按原键查 byRequest。再读 {readback}。"
                        "重试同键同内容，异参拒绝。4xx 拒绝无变更，5xx 先查 effect。")
            if ex.needs_plan(name):
                desc.append("先用 PREVIEW 取得影响与 planId。确认后原样 EXECUTE，范围变化返回 409 STALE_PLAN。")
                if name == "createDevice":
                    desc.append("内置模板无手动网络、唯一身份或外部目标覆盖时可直接 EXECUTE，仍需要请求键。")
            if "c" in op["flags"]:
                desc.append("执行需 X-DS-Confirm=YES。")
            elif name == "batch":
                desc.append("DELETE 执行时必须明确 X-DS-Confirm=YES。")
        desc.append("Mock 在 " + MOCK_HEADER + " 传精确选择值，仅使用 ds.v2. 开头的响应样例名。")
        endpoint = {"operationId": name, "summary": op["title"], "tags": [tag],
                    "description": "\n\n".join(desc), "parameters": parameters(name, op),
                    "security": [{"DS2Local": []}], "x-apifox-status": "developing",
                    "x-ds-acceptance": links[name], "x-ds-readback": op["readback"].split()}
        if op["body"]:
            endpoint["requestBody"] = dict(required=True, content={MEDIA: dict(schema=op["body"], example=ex.INPUTS[name])})
            if name in review_cases.REQUESTS:
                endpoint["x-ds-request-examples"] = review_cases.REQUESTS[name]
        codes = [400, 403, 404, 405, 409, 410, 422, 429, 500, 503]
        if op["body"]:
            codes += [413, 415]
        if "v" in op["flags"]:
            codes.append(412)
        if op["flags"] or ex.needs_plan(name):
            codes.append(428)
        cases = {}
        for label, (code, body) in variants(name, op).items():
            selector = f"ds.v2.{name}.{label}"
            cases.setdefault(code, {})[selector] = {"value": body}
            mocks[selector] = dict(action=name, status=code, body=body)
        statuses = {}
        if name == "previewContent":
            statuses["200"] = {"description": "按来源返回视频分片 MP4（fMP4）或音频流（fMP4 / WAV）",
                               "headers": {"X-DS-Media-Codec": {
                                   "required": False,
                                   "description": "可选 RFC 6381 编解码字符串（供浏览器 MSE SourceBuffer 初始化）",
                                   "schema": string("avc1.42E01E", maxLength=128)}},
                               "content": {t: dict(schema=dict(type="string", format="binary"))
                                           for t in ("video/mp4", "audio/mp4", "audio/wav")}}
        for code in sorted(set(codes) | set(cases)):
            if code == 200:
                schema = op["response"] or ref("Plan")
                text = "读取成功" if op["response"] else "预览完成，检查 executable、issues 和影响清单"
            elif code == 202:
                schema, text = ref("Receipt"), "请求已受理，按 operationId 回读"
            elif code not in cases:
                statuses[str(code)] = {"$ref": "#/components/responses/DS2Error" + str(code)}
                continue
            else:
                schema, text = ref("Error"), "业务拒绝或异常，按 error.code、effect 和阶段处理"
            statuses[str(code)] = response(text, schema, cases[code])
        endpoint["responses"] = statuses
        if method.lower() in paths.setdefault(path, {}):
            raise ValueError(f"duplicate {path}")
        paths[path][method.lower()] = endpoint
    for row in SCENARIOS:
        selectors = row["Mock"].split()
        if not selectors or len(set(selectors)) != len(selectors):
            raise ValueError(row["AC"] + " missing or duplicate selectors")
        for selector in selectors:
            if mocks["ds.v2." + selector]["action"] not in row["操作与读回"].split():
                raise ValueError(row["AC"] + " invalid selector for this scenario: " + selector)
    spec = {
        "openapi": "3.0.3", "info": dict(title=TITLE, version=ex.VERSION, description=(
            "Device Simulator 产品 v1.0 控制面评审稿。既有 /sim/v1 保持。默认仅本机，无产品账号。"
            "所有已受理操作跨客户端回读，协议与平台证据分别确认。示例均为合成数据。")),
        "servers": [{"url": "http://127.0.0.1:{port}", "variables": {
            "port": {"default": "19090", "description": "示例端口，实际从实例描述读取"}}}],
        "tags": [{"name": t} for t in tags], "security": [{"DS2Local": []}],
        "paths": paths, "components": {
            "securitySchemes": {"DS2Local": {"type": "apiKey", "in": "header", "name": "X-DS-Token",
                                             "description": "本机实例凭据。仅在受保护的本地通道获取，禁止写入日志或用例。"}},
            "schemas": schemas, "responses": responses},
        "x-ds-prd": dict(commit=BASE, sha256=PRD_HASH),
        "x-ds-file-schemas": ["DS2SceneDocument", "DS2ReportDocument", "DS2InventoryRow", "DS2ImportedPeer"],
    }
    return spec, mocks, coverage, "\n".join(index) + "\n"


def dump(value):
    return json.dumps(value, ensure_ascii=False, indent=2) + "\n"


def artifacts():
    spec, mocks, coverage, index = build()
    return {"openapi.json": dump(spec), "mock.json": dump(dict(version=ex.VERSION, header=MOCK_HEADER, cases=mocks)),
            "traceability.md": coverage, "operations.md": index}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--write", action="store_true", help="only regenerate the local proposal")
    args = parser.parse_args()
    for filename, content in artifacts().items():
        if args.write:
            (ROOT / filename).write_bytes(content.encode())
        elif (ROOT / filename).read_bytes() != content.encode():
            raise SystemExit(f"Drift: {filename}")
        print(hashlib.sha256(content.encode()).hexdigest(), filename)
