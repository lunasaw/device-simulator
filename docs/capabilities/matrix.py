"""Validate the repository capability graph and rebuild its read-only views."""
import argparse
import csv
import hashlib
from collections import Counter
from pathlib import Path
import re
from xml.etree import ElementTree

import yaml

import peer_lab

DOC = Path(__file__).resolve().parents[1]
CAP = DOC / "capabilities"
SECTIONS = {"GB": "gb28181", "ONVIF": "onvif", "MEDIA": "media", "CORE": "core"}
STATES = "已实现且已验证 已实现但未验证 部分实现 SDK已支持但未接入 实验分支已有 尚未实现 依赖上游扩展 不适用 待确认".split()
FIELDS = "id name operation version business status sdk implementation evidence gap module dependency acceptance case".split()
PHASES = (1, 2, 3, 4)


def assignment(group, capability):
    return capability.get("track", "设备") + " · " + str(capability.get("phase", group["phase"]))


class Unique(yaml.SafeLoader):
    def construct_mapping(self, node, deep=False):
        keys = [k.value for k, _ in node.value]
        if len(keys) != len(set(keys)):
            raise ValueError("重复 YAML 键 " + str(keys))
        return super().construct_mapping(node, deep)


def require(ok, msg):
    if not ok:
        raise ValueError(msg)


def check_archive(groups, sdk):
    """Cross-check the published full-run evidence, never synthesize results from YAML."""
    devices = {c["id"]: c for g in groups for c in g["capabilities"] if c.get("track", "设备") == "设备"}
    evidence = DOC / "acceptance" / "contracts"
    first = None
    for n in (1, 2):
        summary = (evidence / f"full-{n}.txt").read_text(encoding="utf-8").splitlines()
        raw = (evidence / f"full-{n}.tsv").read_bytes()
        require(summary[0] == f"Mock contract round {n}" and summary[-1] == "PASS", "回归轮次或状态错误")
        require(hashlib.sha256(raw).hexdigest() in summary, "归档明细摘要不匹配")
        require(summary[4] == f"SDK sip={sdk['sip']} onvif={sdk['onvif']}", "验收 SDK 与依赖版本不一致")
        require(re.fullmatch(r"Maven inputs sha256=[0-9a-f]{64}", summary[3]), "缺少构建输入摘要")
        jars = [f"{a}-{sdk[k]}.jar" for k, names in (
            ("sip", ["sip-common", "gb28181-common", "gb28181-client", "gb28181-server"]),
            ("onvif", ["onvif-client", "onvif-server"])) for a in names]
        require(all(re.fullmatch(r"[0-9a-f]{64} " + re.escape(name), row)
                    for name, row in zip(jars, summary[6:12])) and len(summary[6:12]) == len(jars), "缺少 SDK 制品摘要")
        if first is not None:
            require(first == (summary[2:13], raw), "两轮候选或契约结果不同")
        first = (summary[2:13], raw)
        seen = set()
        for result in csv.DictReader(raw.decode("utf-8").splitlines(), delimiter="\t"):
            key = result["id"]
            require(key in devices and key not in seen, f"第 {n} 轮编号错误 {key}")
            seen.add(key)
            c = devices[key]
            require(result["result"] == "PASS" and result["case"] == c["case"]
                    and c["status"] == STATES[0] and result["runner"] in c["evidence"]
                    and c.get("mock_contract") == result["observation"], f"第 {n} 轮证据不一致 {key}")
        require(seen == set(devices), f"第 {n} 轮设备集合不匹配")
    print(f"Mock archive: {len(devices)} devices x 2 rounds")


def check(data):
    methods = peer_lab.validate(data.get("peer_lab"), DOC.parent)
    pom = ElementTree.parse(DOC.parent / "pom.xml")
    for sdk in ("sip", "onvif"):
        version = pom.findtext(f"./{{*}}properties/{{*}}{sdk}.version")
        require(version and version == data["sdk"][sdk], sdk + " 默认版本与 pom.xml 不一致")
    phases = (DOC / "roadmap/implementation-phases.md").read_text(encoding="utf8")
    phase_rows = re.findall(r"^\| (\d+) \| ([^|]+)\|", phases, re.MULTILINE)
    require(tuple(int(p) for p, _ in phase_rows) == PHASES, "路线图阶段重复、缺失或乱序")
    mapped = (CAP / "voglander-mapping.md").read_text(encoding="utf8")
    scenarios = {
        key: (DOC / "acceptance" / (slug + "-cases.md")).read_text(encoding="utf8")
        for key, slug in SECTIONS.items()
    }
    ids, cases, tasks = set(), set(), {}
    for g in data["groups"]:
        t = g["task"]
        require(t not in tasks and re.fullmatch("T-(GB|ONVIF|MEDIA|CORE)-[A-Z]+", t), t)
        kind = g["protocol"]
        require(t == f"T-{kind}-{g['category']}", t + " 协议或分类不一致")
        require(g["phase"] in PHASES and g["priority"] in ("P0","P1","P2"), t)
        pattern = re.compile(r"\b" + re.escape(t) + r"\b", re.ASCII)
        require([int(p) for p, row in phase_rows if pattern.search(row)] == [g["phase"]],
                t + " 路线图阶段不一致")
        require(pattern.search(scenarios[kind]), t + " 缺少验收流程")
        if kind in ("GB", "ONVIF"):
            require(pattern.search(mapped), t + " 缺少平台业务映射")
        require(g["name"] and g["scope"] and g["done"] and g["capabilities"], t)
        require((DOC/g["design"]).is_file(), g["design"])
        for dep in g["requires"]:
            require(dep in tasks and tasks[dep] <= g["phase"], t + " 依赖顺序 " + dep)
        tasks[t] = g["phase"]
        for c in g["capabilities"]:
            i = c["id"]
            require(all(isinstance(c.get(f), str) and c[f].strip() for f in FIELDS), i)
            require(re.fullmatch(t[2:] + "-[0-9]{3}", i) and i not in ids, i)
            require(c["case"] == "TC-" + i and c["case"] not in cases, i)
            require(c["status"] in STATES, i)
            phase = c.get("phase", g["phase"])
            require(phase in PHASES and all(tasks[d] <= phase for d in g["requires"]), i + " 行阶段或前置冲突")
            require(c.get("track", "设备") in ("设备", "测试", "外部"), i + " 归属未知")
            if c["status"] == "不适用":
                require(c.get("track") == "外部", i + " 平台职责不能排设备开发")
            if "mock_contract" in c:
                require(isinstance(c["mock_contract"], str) and c["mock_contract"].strip(), i+" 缺 Mock 契约")
            if c["status"] == STATES[0]:
                require(c["evidence"] not in ("未验","未验证","无","待确认"), i)
            ids.add(i)
            cases.add(c["case"])
    require(set(tasks.values()) == set(PHASES), "阶段缺失")
    entrypoints = (DOC / "acceptance/entrypoints.md").read_text(encoding="utf8")
    rows = re.findall(r"^\| (TC-CORE-API-\d{3}) \|", entrypoints, re.MULTILINE)
    require(sorted(rows) == sorted(c for c in cases if c.startswith("TC-CORE-API-")),
            "CLI 和 Web 验收用例重复或与能力源不一致")
    for path in DOC.rglob("*.md"):
        if path.name.endswith("-matrix.md") or path.name == "development-backlog.md":
            continue
        words = path.read_text(encoding="utf8")
        for key in re.findall(r"\b(?:T-)?(?:GB|ONVIF|MEDIA|CORE)-[A-Z]+(?:-\d{3})?\b", words, re.ASCII):
            if key.startswith("T-") or key[-1].isdigit():
                require(key in tasks or key in ids, str(path) + " " + key)
    print(f"{len(ids)} capabilities, {len(cases)} cases, {len(tasks)} task groups")
    return methods


def criterion(c):
    if "mock_contract" in c:
        return "Mock 契约核对"+c["mock_contract"]+"。可选专项观察为"+c["acceptance"]
    return c["acceptance"]


def table(head, rows):
    def row(cells):
        return "| " + " | ".join(str(x).replace("|","\\|").replace("\n"," ") for x in cells) + " |"
    return "\n".join([row(head), row(["---"]*len(head)), *map(row, rows)])


def render(groups, sdk):
    intro = ("由 [capabilities.yaml](../capabilities/capabilities.yaml) 生成，修改源后重新生成。"
             f"设备 Mock 契约使用 Sip-Proxy {sdk['sip']} 和 Onvif-Proxy {sdk['onvif']}。")
    devices = [(g,c) for g in groups for c in g["capabilities"] if c.get("track","设备")=="设备"]
    counts = Counter(c["status"] for _,c in devices)
    by_status = ["# 设备能力交付清单", intro,
                 f"共 {len(devices)} 条设备能力，按实际状态列出。测试夹具和外部观察在各协议矩阵单列。"
                 "每个编号对应同名 TC，验收条件见相应矩阵。参阅[两轮全量 Mock 报告](../acceptance/full-204.md)及[默认版本历史报告](../acceptance/device-report.md)。",
                 table(["设备状态","条数"],[(s,counts[s]) for s in STATES if s!="不适用"])]
    for state in STATES:
        if counts[state]:
            by_status.extend([f"## {state} · {counts[state]}",
                table(["能力与名称","阶段","代码或阻断处","证据","适用边界"],
                      [(f"[{c['id']}](../roadmap/development-backlog.md#{g['task'].lower()}) "+c["name"],
                        c.get("phase",g["phase"]),c["implementation"],c["evidence"],c["gap"])
                       for g,c in devices if c["status"]==state])])
    yield CAP/"device-list.md", by_status
    for kind, slug in SECTIONS.items():
        selected = [g for g in groups if g["protocol"] == kind]
        counts = Counter(c["status"] for g in selected for c in g["capabilities"])
        print(kind, sum(counts.values()), dict(counts))
        blocks = [f"# {kind} 能力与验收索引", intro,
                  "状态范围见[两轮全量 Mock 报告](../acceptance/full-204.md)、[默认版本历史报告](../acceptance/device-report.md)和[历史基线](../acceptance/baseline.md)。按行查看归属和[开发阶段](../roadmap/implementation-phases.md)，测试与外部行单列。用例按[前置与清理](../acceptance/"+slug+"-cases.md)执行。",
                  table(["当前状态","条数"],[(s,counts[s]) for s in STATES])]
        for g in selected:
            blocks.extend([f"## {g['task']} · {g['name']}",
                           f"主阶段 {g['phase']} · {g['priority']} · [设计](../{g['design']}) · [任务](../roadmap/development-backlog.md#{g['task'].lower()})",
                           table(["编号 / 操作","归属 · 阶段","使用场景","实现位置","状态 / 证据","缺口或适用边界","验收用例与断言"],
                                 [(c["id"]+" "+c["name"]+" · "+c["operation"],assignment(g,c),c["business"],c["implementation"],
                                   c["status"]+" · "+c["evidence"], c["gap"],c["case"]+" "+criterion(c)) for c in g["capabilities"]])])
        yield CAP/(slug+"-matrix.md"), blocks
    blocks = ["# 设备端开发明细", intro,
              "按主阶段与依赖排列，行内阶段决定具体交付顺序。已验证项用于回归，部分项补差距，待确认项先核实。测试行仅属独立工具。平台观察集中在文末，不计入设备任务。",
              "参见[首批工作](README.md)、[实施路线](implementation-phases.md)、[双入口验收](../acceptance/entrypoints.md)与[公共判据](../acceptance/acceptance-standard.md)。"]
    external = []
    for g in groups:
        t = g["task"]
        external.extend((c["id"]+" "+c["name"], c["case"], c["acceptance"])
                        for c in g["capabilities"] if c.get("track") == "外部")
        deps = "、".join(f"[{d}](#{d.lower()})" for d in g["requires"])
        prerequisite = f"依赖 {deps}" if deps else "无前置依赖"
        blocks.extend(["## "+t, f"**主阶段 {g['phase']} · {g['priority']} · [{g['name']}](../{g['design']})** · {prerequisite}",
                       g["scope"]+"。\n\n"+g["done"]+"。",
                       table(["范围","归属 · 阶段","状态与实现","负责模块与改动","依赖或复用点","独立验收"],
                             [(c["id"]+" "+c["name"], assignment(g,c),c["status"]+" · "+c["implementation"],c["module"]+" · "+c["gap"],
                               c["sdk"]+" / "+c["dependency"], c["case"]+" "+criterion(c))
                              for c in g["capabilities"] if c.get("track") != "外部"])])
    blocks.extend(["## 外部观察", "保留原编号，只有另行安排[平台联调](../acceptance/voglander-integration.md)时才观察。",
                   table(["平台或媒体节点职责","对照编号","观察结果"],external)])
    yield DOC/"roadmap/development-backlog.md", blocks


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--write", action="store_true", help="仅重建生成的 Markdown")
    ap.add_argument("--surefire-dir", type=Path, help="OfflineSurefire 产生的 XML 报告目录（须配合 --xml-suffix）")
    ap.add_argument("--xml-suffix", help="OfflineSurefire 指定的报告后缀（匹配 TEST-*-<suffix>.xml）")
    opts = ap.parse_args(argv)
    if opts.surefire_dir is not None and not opts.xml_suffix:
        ap.error("--surefire-dir 必须配合 --xml-suffix 使用")
    data = yaml.load((CAP/"capabilities.yaml").read_text(encoding="utf8"), Loader=Unique)
    methods = check(data)
    check_archive(data["groups"], data["sdk"])
    views = [*render(data["groups"], data["sdk"]), *peer_lab.render(data["peer_lab"], DOC)]
    for path, blocks in views:
        value = "\n\n".join(blocks)+"\n"
        if opts.write:
            path.write_text(value, encoding="utf8")
        else:
            require(path.is_file() and path.read_text(encoding="utf8") == value, f"请重新生成 {path.name}")
    print(f"Peer/Lab: {len(data['peer_lab'])} capabilities, {len(methods)} unique JUnit methods, {sum(methods.values())} invocations")
    if opts.xml_suffix:
        reports_dir = opts.surefire_dir if opts.surefire_dir is not None else DOC.parent / "target" / "surefire-reports"
        summary = peer_lab.audit_xml(methods, reports_dir, opts.xml_suffix)
        print(f"Peer/Lab XML ({opts.xml_suffix}): {summary['methods']} methods, {summary['passed']}/{summary['invocations']} invocations passed across {summary['files']} reports")


if __name__ == "__main__":
    main()
