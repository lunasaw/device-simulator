"""Phase-specific Peer/Lab capability registry validation, Surefire XML audit, and view generation."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
from xml.etree import ElementTree

import yaml

PHASES = ("Phase 1", "Phase 2A", "Phase 2B", "Phase 3", "ONVIF")
PATHS = ("C1", "C2", "C3", "C4", "C5", "C6", "C7a", "C7b", "C8")
STATUSES = ("已实现，待独立 QA", "部分实现，待独立 QA", "待实现")
REQUIRED_FIELDS = (
    "id", "module", "phase", "name", "paths", "source",
    "actions", "status", "positive", "negative", "limit", "tests",
)
OPTIONAL_FIELDS = ("web_tests",)
ALLOWED_FIELDS = frozenset((*REQUIRED_FIELDS, *OPTIONAL_FIELDS))
JAVA_MODIFIERS = frozenset((
    "public", "protected", "private", "abstract", "static", "final",
    "synchronized", "native", "strictfp", "transient", "volatile",
    "default", "sealed", "non-sealed",
))
FQCN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+$")
IDENT_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
SUFFIX_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
INVOCATION_RE = re.compile(r"^(.+)\[([1-9]\d*)\]$")


def _require(ok, msg):
    if not ok:
        raise ValueError(msg)


def _is_non_empty_str(val):
    return isinstance(val, str) and bool(val.strip())


def _safe_file(root_real, rel, label):
    _require(_is_non_empty_str(rel), f"{label} 不能为空")
    _require("\\" not in rel and not rel.startswith("/"), f"{label} 必须为仓内相对路径: {rel}")
    raw = Path(rel)
    _require(not raw.is_absolute() and ".." not in raw.parts and raw.parts, f"{label} 路径越界或非法: {rel}")
    cur = root_real
    for part in raw.parts:
        _require(part not in ("", "."), f"{label} 路径非法: {rel}")
        cur = cur / part
        _require(not cur.is_symlink(), f"{label} 禁止符号链接: {rel}")
    resolved = cur.resolve()
    _require(resolved.is_relative_to(root_real) and resolved != root_real and resolved.is_file(),
             f"{label} 不存在或越出工作树: {rel}")
    return resolved


def _load_operation_ids(root_real):
    spec_file = _safe_file(root_real, "src/main/resources/v2/openapi.json", "OpenAPI 契约")
    spec = json.loads(spec_file.read_text(encoding="utf-8"))
    ops = set()
    for path_item in spec.get("paths", {}).values():
        if not isinstance(path_item, dict):
            continue
        for op in path_item.values():
            if isinstance(op, dict) and _is_non_empty_str(op.get("operationId")):
                ops.add(op["operationId"])
    _require(bool(ops), "OpenAPI 未定义任何 operationId")
    return ops


def _tokenize_java(text, label):
    tokens = []
    n = len(text)
    i = 0
    while i < n:
        ch = text[i]
        if ch.isspace():
            i += 1
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            i = text.find("\n", i + 2)
            if i == -1:
                break
            i += 1
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "*":
            end = text.find("*/", i + 2)
            _require(end != -1, f"{label} 存在未闭合块注释")
            i = end + 2
            continue
        if text.startswith('"""', i):
            i += 3
            buf = []
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    buf.append(text[i:i + 2])
                    i += 2
                    continue
                if text.startswith('"""', i):
                    i += 3
                    break
                buf.append(text[i])
                i += 1
            else:
                raise ValueError(f"{label} 存在未闭合文本块")
            tokens.append(("STR", "".join(buf)))
            continue
        if ch == '"':
            i += 1
            buf = []
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    buf.append(text[i + 1])
                    i += 2
                    continue
                if text[i] == '"':
                    i += 1
                    break
                buf.append(text[i])
                i += 1
            else:
                raise ValueError(f"{label} 存在未闭合字符串")
            tokens.append(("STR", "".join(buf)))
            continue
        if ch == "'":
            i += 1
            buf = []
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    buf.append(text[i + 1])
                    i += 2
                    continue
                if text[i] == "'":
                    i += 1
                    break
                buf.append(text[i])
                i += 1
            else:
                raise ValueError(f"{label} 存在未闭合字符字面量")
            tokens.append(("CHAR", "".join(buf)))
            continue
        if ch.isalpha() or ch in ("_", "$"):
            start = i
            i += 1
            while i < n and (text[i].isalnum() or text[i] in ("_", "$")):
                i += 1
            tokens.append(("IDENT", text[start:i]))
            continue
        if ch.isdigit():
            start = i
            i += 1
            while i < n and (text[i].isalnum() or text[i] in ("_", ".")):
                i += 1
            tokens.append(("NUM", text[start:i]))
            continue
        tokens.append(("SYM", ch))
        i += 1
    return tokens


def _skip_balanced(tokens, i, open_ch, close_ch):
    _require(i < len(tokens) and tokens[i] == ("SYM", open_ch), f"Java 语法解析缺少 {open_ch}")
    depth = 0
    while i < len(tokens):
        if tokens[i] == ("SYM", open_ch):
            depth += 1
        elif tokens[i] == ("SYM", close_ch):
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    raise ValueError(f"Java 语法解析未闭合 {open_ch}")


def _skip_angle(tokens, i):
    depth = 0
    while i < len(tokens):
        if tokens[i] == ("SYM", "<"):
            depth += 1
        elif tokens[i] == ("SYM", ">"):
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    raise ValueError("Java 泛型声明未闭合")


def _read_annotation(tokens, i):
    _require(tokens[i] == ("SYM", "@"), "期望注解 @")
    i += 1
    parts = []
    while i < len(tokens) and tokens[i][0] == "IDENT":
        parts.append(tokens[i][1])
        i += 1
        if i < len(tokens) and tokens[i] == ("SYM", "."):
            i += 1
        else:
            break
    name = parts[-1] if parts else ""
    args = []
    if i < len(tokens) and tokens[i] == ("SYM", "("):
        end = _skip_balanced(tokens, i, "(", ")")
        args = tokens[i + 1:end - 1]
        i = end
    return (name, args), i


def _split_top_level(tokens, sep=","):
    groups = []
    cur = []
    p_depth = b_depth = k_depth = 0
    for tok in tokens:
        if tok == ("SYM", "("):
            p_depth += 1
        elif tok == ("SYM", ")"):
            p_depth -= 1
        elif tok == ("SYM", "{"):
            b_depth += 1
        elif tok == ("SYM", "}"):
            b_depth -= 1
        elif tok == ("SYM", "["):
            k_depth += 1
        elif tok == ("SYM", "]"):
            k_depth -= 1
        elif tok == ("SYM", sep) and p_depth == 0 and b_depth == 0 and k_depth == 0:
            groups.append(cur)
            cur = []
            continue
        cur.append(tok)
    if cur:
        groups.append(cur)
    return groups


def _parse_annotation_args(arg_tokens):
    if not arg_tokens:
        return {}
    result = {}
    for item in _split_top_level(arg_tokens, ","):
        if not item:
            continue
        if len(item) >= 3 and item[0][0] == "IDENT" and item[1] == ("SYM", "="):
            result[item[0][1]] = item[2:]
        else:
            result["value"] = item
    return result


def _array_elements(expr_tokens):
    if not expr_tokens:
        return []
    if expr_tokens[0] == ("SYM", "{") and expr_tokens[-1] == ("SYM", "}"):
        inner = expr_tokens[1:-1]
        if not inner:
            return []
        return [item for item in _split_top_level(inner, ",") if item]
    return [expr_tokens]


def _parse_enum_constants(tokens, start, end):
    constants = []
    i = start
    while i < end:
        if tokens[i] == ("SYM", ";"):
            break
        while i < end and tokens[i] == ("SYM", "@"):
            _, i = _read_annotation(tokens, i)
        if i >= end or tokens[i] == ("SYM", ";"):
            break
        if tokens[i][0] == "IDENT":
            constants.append(tokens[i][1])
            i += 1
        while i < end and tokens[i] not in (("SYM", ","), ("SYM", ";")):
            if tokens[i] == ("SYM", "("):
                i = _skip_balanced(tokens, i, "(", ")")
            elif tokens[i] == ("SYM", "{"):
                i = _skip_balanced(tokens, i, "{", "}")
            else:
                i += 1
        if i < end and tokens[i] == ("SYM", ","):
            i += 1
    return constants


def _parse_java_class(root_real, fqcn, cache):
    if fqcn in cache:
        return cache[fqcn]
    pkg, _, simple = fqcn.rpartition(".")
    java_rel = "src/test/java/" + fqcn.replace(".", "/") + ".java"
    path = _safe_file(root_real, java_rel, f"测试源码 {fqcn}")
    tokens = _tokenize_java(path.read_text(encoding="utf-8"), java_rel)

    declared_pkg = ""
    i = 0
    n = len(tokens)
    target_body = None
    super_name = None
    while i < n:
        if tokens[i] == ("IDENT", "package"):
            i += 1
            parts = []
            while i < n and tokens[i] != ("SYM", ";"):
                if tokens[i][0] == "IDENT":
                    parts.append(tokens[i][1])
                i += 1
            declared_pkg = ".".join(parts)
            i += 1
            continue
        if tokens[i] == ("IDENT", "import"):
            while i < n and tokens[i] != ("SYM", ";"):
                i += 1
            i += 1
            continue
        if tokens[i] == ("SYM", "@"):
            if i + 1 < n and tokens[i + 1] == ("IDENT", "interface"):
                i += 2
                while i < n and tokens[i] != ("SYM", "{"):
                    i += 1
                if i < n:
                    i = _skip_balanced(tokens, i, "{", "}")
                continue
            _, i = _read_annotation(tokens, i)
            continue
        if tokens[i][0] == "IDENT" and tokens[i][1] in ("class", "interface", "enum", "record"):
            kind = tokens[i][1]
            i += 1
            type_name = tokens[i][1] if i < n and tokens[i][0] == "IDENT" else ""
            i += 1
            ext = None
            while i < n and tokens[i] != ("SYM", "{"):
                if tokens[i] == ("SYM", "("):
                    i = _skip_balanced(tokens, i, "(", ")")
                elif tokens[i] == ("SYM", "<"):
                    i = _skip_angle(tokens, i)
                elif tokens[i] == ("IDENT", "extends") and i + 1 < n and tokens[i + 1][0] == "IDENT":
                    i += 1
                    ext_parts = [tokens[i][1]]
                    i += 1
                    while i + 1 < n and tokens[i] == ("SYM", ".") and tokens[i + 1][0] == "IDENT":
                        ext_parts.append(tokens[i + 1][1])
                        i += 2
                    ext = ".".join(ext_parts)
                else:
                    i += 1
            if i < n:
                body_start = i
                body_end = _skip_balanced(tokens, i, "{", "}")
                if kind == "class" and type_name == simple:
                    target_body = (body_start + 1, body_end - 1)
                    super_name = ext
                i = body_end
            continue
        i += 1

    _require(declared_pkg == pkg, f"{java_rel} package 声明 {declared_pkg!r} 与 {fqcn} 不一致")
    _require(target_body is not None, f"{java_rel} 未声明顶层类 {simple}")

    methods = {}
    enums = {}
    start, end = target_body
    i = start
    while i < end:
        annotations = []
        modifiers = set()
        while i < end:
            if tokens[i] == ("SYM", "@"):
                if i + 1 < end and tokens[i + 1] == ("IDENT", "interface"):
                    break
                ann, i = _read_annotation(tokens, i)
                annotations.append(ann)
            elif tokens[i][0] == "IDENT" and tokens[i][1] in JAVA_MODIFIERS:
                modifiers.add(tokens[i][1])
                i += 1
            else:
                break
        if i >= end:
            break
        if tokens[i] == ("SYM", ";"):
            i += 1
            continue
        if tokens[i] == ("SYM", "{"):
            i = _skip_balanced(tokens, i, "{", "}")
            continue
        if (tokens[i] == ("SYM", "@") and i + 1 < end and tokens[i + 1] == ("IDENT", "interface")) or (
            tokens[i][0] == "IDENT" and tokens[i][1] in ("class", "interface", "enum", "record")
        ):
            kind = "annotation" if tokens[i] == ("SYM", "@") else tokens[i][1]
            i += 2 if kind == "annotation" else 1
            nested_name = tokens[i][1] if i < end and tokens[i][0] == "IDENT" else ""
            while i < end and tokens[i] not in (("SYM", "{"), ("SYM", ";")):
                if tokens[i] == ("SYM", "("):
                    i = _skip_balanced(tokens, i, "(", ")")
                elif tokens[i] == ("SYM", "<"):
                    i = _skip_angle(tokens, i)
                else:
                    i += 1
            if i < end and tokens[i] == ("SYM", "{"):
                b_start = i
                i = _skip_balanced(tokens, i, "{", "}")
                if kind == "enum" and nested_name:
                    enums[nested_name] = _parse_enum_constants(tokens, b_start + 1, i - 1)
            elif i < end:
                i += 1
            continue

        if tokens[i] == ("SYM", "<"):
            i = _skip_angle(tokens, i)
        header = []
        while i < end and tokens[i] not in (("SYM", "("), ("SYM", ";"), ("SYM", "="), ("SYM", "{")):
            if tokens[i] == ("SYM", "<"):
                i = _skip_angle(tokens, i)
            elif tokens[i] == ("SYM", "["):
                i = _skip_balanced(tokens, i, "[", "]")
            elif tokens[i] == ("SYM", "@"):
                _, i = _read_annotation(tokens, i)
            else:
                header.append(tokens[i])
                i += 1
        if i >= end:
            break
        if tokens[i] == ("SYM", "("):
            method_name = header[-1][1] if len(header) >= 2 and header[-1][0] == "IDENT" else None
            params_end = _skip_balanced(tokens, i, "(", ")")
            params = tokens[i + 1:params_end - 1]
            i = params_end
            while i < end and tokens[i] not in (("SYM", "{"), ("SYM", ";")):
                i += 1
            if i < end and tokens[i] == ("SYM", "{"):
                i = _skip_balanced(tokens, i, "{", "}")
            elif i < end:
                i += 1
            if method_name:
                ann_names = {name for name, _ in annotations}
                junit_kinds = ann_names & {"Test", "ParameterizedTest", "RepeatedTest"}
                if junit_kinds:
                    _require("Disabled" not in ann_names, f"{fqcn}#{method_name} 含 @Disabled，不可登记")
                    _require("private" not in modifiers and "static" not in modifiers,
                             f"{fqcn}#{method_name} 不可为 private 或 static")
                    _require(method_name not in methods, f"{fqcn}#{method_name} 存在重载测试方法")
                    methods[method_name] = (sorted(junit_kinds)[0], annotations, params)
        else:
            while i < end and tokens[i] != ("SYM", ";"):
                if tokens[i] == ("SYM", "{"):
                    i = _skip_balanced(tokens, i, "{", "}")
                elif tokens[i] == ("SYM", "("):
                    i = _skip_balanced(tokens, i, "(", ")")
                else:
                    i += 1
            if i < end:
                i += 1

    info = {"pkg": pkg, "super": super_name, "methods": methods, "enums": enums}
    cache[fqcn] = info
    return info


def _resolve_enum_constants(root_real, cls_info, enum_ref, cache):
    simple = enum_ref.rsplit(".", 1)[-1]
    if simple in cls_info["enums"]:
        return cls_info["enums"][simple]
    sup = cls_info["super"]
    visited = set()
    while sup and sup not in visited:
        visited.add(sup)
        sup_fqcn = sup if "." in sup else f"{cls_info['pkg']}.{sup}"
        sup_rel = "src/test/java/" + sup_fqcn.replace(".", "/") + ".java"
        if not (root_real / sup_rel).is_file():
            break
        sup_info = _parse_java_class(root_real, sup_fqcn, cache)
        if simple in sup_info["enums"]:
            return sup_info["enums"][simple]
        sup = sup_info["super"]
    return None


def _static_invocation_count(root_real, cls_info, kind, annotations, params, cache, ref):
    if kind == "Test":
        return 1
    if kind == "RepeatedTest":
        for name, args in annotations:
            if name == "RepeatedTest":
                parsed = _parse_annotation_args(args)
                val = parsed.get("value")
                if val and len(val) == 1 and val[0][0] == "NUM" and val[0][1].isdigit():
                    return int(val[0][1])
        return None
    if kind == "ParameterizedTest":
        ann_names = {name for name, _ in annotations}
        if "MethodSource" in ann_names:
            return None
        total = 0
        saw_source = False
        for name, args in annotations:
            if name == "NullSource":
                saw_source = True
                total += 1
            elif name == "EmptySource":
                saw_source = True
                total += 1
            elif name == "NullAndEmptySource":
                saw_source = True
                total += 2
            elif name in ("ValueSource", "CsvSource"):
                saw_source = True
                parsed = _parse_annotation_args(args)
                if name == "CsvSource" and "textBlock" in parsed:
                    return None
                if name == "CsvSource" and "value" in parsed:
                    expr = parsed["value"]
                else:
                    _require(len(parsed) == 1, f"{ref} 暂不支持复合 @{name} 参数")
                    expr = next(iter(parsed.values()))
                total += len(_array_elements(expr))
            elif name == "EnumSource":
                saw_source = True
                parsed = _parse_annotation_args(args)
                enum_ref = None
                if "value" in parsed:
                    enum_ref = "".join(t[1] for t in parsed["value"]).removesuffix(".class")
                elif params:
                    # First parameter type
                    first_param = _split_top_level(params, ",")[0]
                    idents = [t[1] for t in first_param if t[0] == "IDENT"]
                    if len(idents) >= 2:
                        enum_ref = idents[-2]
                mode = "INCLUDE"
                if "mode" in parsed:
                    mode = parsed["mode"][-1][1]
                names_elems = _array_elements(parsed["names"]) if "names" in parsed else []
                constants = _resolve_enum_constants(root_real, cls_info, enum_ref, cache) if enum_ref else None
                if mode == "INCLUDE" and names_elems:
                    if constants is not None:
                        for elem in names_elems:
                            _require(len(elem) == 1 and elem[0][0] == "STR" and elem[0][1] in constants,
                                     f"{ref} @EnumSource 包含未知常量 {elem}")
                    total += len(names_elems)
                elif mode == "INCLUDE" and constants is not None:
                    total += len(constants)
                elif mode == "EXCLUDE" and constants is not None:
                    total += len(constants) - len(names_elems)
                else:
                    return None
        if saw_source:
            _require(total > 0, f"{ref} 参数源为空")
            return total
    return None


def validate(rows, root):
    """Validate top-level peer_lab entries and return expected FQCN#method -> invocation counts."""
    _require(isinstance(rows, list) and bool(rows), "peer_lab 缺少能力登记")
    root_real = Path(root).resolve()
    operations = _load_operation_ids(root_real)
    java_cache = {}
    expected_tests = {}

    for idx, row in enumerate(rows, start=1):
        _require(isinstance(row, dict), f"peer_lab[{idx}] 必须为对象")
        unknown = set(row) - ALLOWED_FIELDS
        _require(not unknown, f"peer_lab[{idx}] 存在未知字段: {sorted(unknown)}")
        expected_id = f"PL-{idx:03d}"
        row_id = row.get("id")
        _require(isinstance(row_id, str) and row_id == expected_id,
                 f"peer_lab 编号须连续且无重复：期望 {expected_id}，实际 {row_id!r}")
        for field in ("module", "name", "positive", "negative", "limit"):
            _require(_is_non_empty_str(row.get(field)), f"{row_id} 缺少或为空字段: {field}")
        _require(row.get("phase") in PHASES, f"{row_id} 阶段非法: {row.get('phase')!r}")
        _require(row.get("status") in STATUSES, f"{row_id} 状态非法或越权: {row.get('status')!r}")

        paths = row.get("paths")
        _require(isinstance(paths, list) and bool(paths), f"{row_id} paths 必须为非空列表")
        _require(len(paths) == len(set(paths)), f"{row_id} paths 存在重复: {paths}")
        for p in paths:
            _require(isinstance(p, str) and p in PATHS, f"{row_id} 路径非法: {p!r}")

        actions = row.get("actions")
        _require(isinstance(actions, list) and bool(actions), f"{row_id} actions 必须为非空列表")
        _require(len(actions) == len(set(actions)), f"{row_id} actions 存在重复: {actions}")
        for action in actions:
            _require(isinstance(action, str) and action in operations,
                     f"{row_id} 操作不存在于 rc.4 OpenAPI: {action!r}")

        _safe_file(root_real, row.get("source"), f"{row_id} source")

        if "web_tests" in row:
            web_tests = row["web_tests"]
            _require(isinstance(web_tests, list) and bool(web_tests), f"{row_id} web_tests 必须为非空列表")
            _require(len(web_tests) == len(set(web_tests)), f"{row_id} web_tests 存在重复")
            for wt in web_tests:
                _safe_file(root_real, wt, f"{row_id} web_tests")

        tests = row.get("tests")
        _require(isinstance(tests, dict) and bool(tests), f"{row_id} tests 必须为非空映射")
        for ref, count in tests.items():
            _require(type(count) is int and count >= 1,
                     f"{row_id} 测试调用次数须为正整数: {ref} -> {count!r}")
            _require(isinstance(ref, str) and ref.count("#") == 1, f"{row_id} 测试引用格式非法: {ref!r}")
            fqcn, method = ref.split("#", 1)
            _require(FQCN_RE.fullmatch(fqcn) is not None and IDENT_RE.fullmatch(method) is not None,
                     f"{row_id} 测试引用非法: {ref!r}")
            cls_info = _parse_java_class(root_real, fqcn, java_cache)
            _require(method in cls_info["methods"],
                     f"{row_id} 未找到带 JUnit 注解的顶层方法: {ref}")
            kind, annotations, params = cls_info["methods"][method]
            static_count = _static_invocation_count(root_real, cls_info, kind, annotations, params, java_cache, ref)
            if static_count is not None:
                _require(count == static_count,
                         f"{row_id} {ref} 登记调用次数 {count} 与源码声明 {static_count} 不一致")
            if ref in expected_tests:
                _require(expected_tests[ref] == count,
                         f"{row_id} {ref} 调用次数 {count} 与先前登记 {expected_tests[ref]} 不一致")
            else:
                expected_tests[ref] = count

    return expected_tests


def _suite_totals(suite):
    owner = re.sub(r"\(.*$", "", suite.attrib.get("name", ""))
    all_t = [0, 0, 0, 0]
    dir_t = [0, 0, 0, 0]
    family = bool(owner)
    rows = suite.findall("testcase")
    for row in rows:
        fail = 1 if row.find("failure") is not None else 0
        err = 1 if row.find("error") is not None else 0
        skip = 1 if row.find("skipped") is not None else 0
        all_t[0] += 1
        all_t[1] += fail
        all_t[2] += err
        all_t[3] += skip
        cls = row.attrib.get("classname", "")
        if cls == owner:
            dir_t[0] += 1
            dir_t[1] += fail
            dir_t[2] += err
            dir_t[3] += skip
        elif not cls.startswith(owner + "$"):
            family = False
    header = [
        int(suite.attrib["tests"]),
        int(suite.attrib["failures"]),
        int(suite.attrib["errors"]),
        int(suite.attrib["skipped"]),
    ]
    return all_t == header or (family and dir_t == header), rows


def audit_xml(expected, reports_dir, suffix):
    """Verify every registered JUnit method passed with exact invocation count in TEST-*-<suffix>.xml."""
    _require(isinstance(expected, dict) and bool(expected), "缺少待核对的测试清单")
    _require(isinstance(suffix, str) and SUFFIX_RE.fullmatch(suffix) is not None and ".." not in suffix,
             f"非法 XML 后缀: {suffix!r}")
    reports = Path(reports_dir)
    _require(reports.is_dir(), f"Surefire 报告目录不存在: {reports}")
    files = sorted(reports.glob(f"TEST-*-{suffix}.xml"))
    _require(bool(files), f"目录 {reports} 下未找到 TEST-*-{suffix}.xml")

    seen_invocations = {ref: set() for ref in expected}
    failures = []

    for xml_file in files:
        _require(xml_file.is_file(), f"非法报告文件: {xml_file}")
        raw = xml_file.read_text(encoding="utf-8")
        _require("<!DOCTYPE" not in raw.upper(), f"禁止 XML DOCTYPE: {xml_file.name}")
        try:
            suite = ElementTree.fromstring(raw)
        except ElementTree.ParseError as exc:
            raise ValueError(f"XML 解析失败 {xml_file.name}: {exc}") from exc
        _require(suite.tag == "testsuite", f"根节点非 testsuite: {xml_file.name}")
        try:
            consistent, rows = _suite_totals(suite)
        except (KeyError, ValueError) as exc:
            raise ValueError(f"testsuite 统计属性缺失或非法 {xml_file.name}: {exc}") from exc
        _require(consistent, f"testsuite 头部计数与 testcase 不一致: {xml_file.name}")

        for row in rows:
            cls = row.attrib.get("classname", "")
            raw_name = row.attrib.get("name", "")
            method_part = re.sub(r"\([^)]*\)", "", raw_name, count=1)
            base_method = re.sub(r"\[[^\]]*\]$", "", method_part)
            ref_candidate = f"{cls}#{base_method}"
            if ref_candidate not in expected:
                continue
            full_id = f"{cls}#{method_part}"
            if not full_id.endswith("]"):
                full_id += "[1]"
            match = INVOCATION_RE.fullmatch(full_id)
            if not match or match.group(1) != ref_candidate:
                failures.append(f"调用序号格式异常: {full_id} ({xml_file.name})")
                continue
            idx = int(match.group(2))
            if idx in seen_invocations[ref_candidate]:
                failures.append(f"重复调用: {full_id} ({xml_file.name})")
                continue
            seen_invocations[ref_candidate].add(idx)
            if idx > expected[ref_candidate]:
                failures.append(f"调用次数超出登记: {full_id} > {expected[ref_candidate]} ({xml_file.name})")
            if row.find("failure") is not None:
                failures.append(f"测试失败: {full_id} ({xml_file.name})")
            if row.find("error") is not None:
                failures.append(f"测试错误: {full_id} ({xml_file.name})")
            if row.find("skipped") is not None:
                failures.append(f"测试跳过: {full_id} ({xml_file.name})")

    for ref, want in expected.items():
        got = seen_invocations[ref]
        expected_set = set(range(1, want + 1))
        missing = sorted(expected_set - got)
        if missing:
            failures.append(f"缺失调用: {ref} 期望 1..{want}，缺失 {missing}")

    _require(not failures, "OfflineSurefire XML 核对失败:\n- " + "\n- ".join(failures))
    total_invocations = sum(expected.values())
    return {
        "files": len(files),
        "methods": len(expected),
        "invocations": total_invocations,
        "passed": total_invocations,
    }


def _table(head, rows):
    def fmt(cells):
        return "| " + " | ".join(str(x).replace("|", "\\|").replace("\n", " ") for x in cells) + " |"
    return "\n".join([fmt(head), fmt(["---"] * len(head)), *map(fmt, rows)])


def render(rows, doc_dir):
    """Build read-only Peer/Lab matrix and acceptance case index without touching the 204 device views."""
    doc = Path(doc_dir)
    cap = doc / "capabilities"
    acc = doc / "acceptance"

    intro = (
        "由 [capabilities.yaml](../capabilities/capabilities.yaml) 顶层 `peer_lab` 生成，修改源后请重新生成。"
        "本视图与原 204 条设备 Mock 归档、27 组设备矩阵相互独立，不代表协议联调或独立 QA 签收。"
    )

    by_status = Counter(r["status"] for r in rows)
    by_phase = Counter(r["phase"] for r in rows)
    by_path = Counter(p for r in rows for p in r["paths"])
    unique_methods = {}
    for r in rows:
        unique_methods.update(r["tests"])
    total_invocations = sum(unique_methods.values())

    matrix_blocks = [
        "# 模拟端角色与协议实验室能力矩阵（Peer / Lab）",
        intro,
        f"当前共登记 **{len(rows)}** 项分阶段能力，关联 **{len(unique_methods)}** 个去重 JUnit 测试方法（共 **{total_invocations}** 次离线调用）。"
        "验收任务与离线 XML 核对见[Peer/Lab 验收用例索引](../acceptance/peer-lab-cases.md)。",
        _table(["当前状态", "条数"], [(s, by_status[s]) for s in STATUSES if by_status[s]]),
        _table(["阶段", "条数"], [(p, by_phase[p]) for p in PHASES if by_phase[p]]),
        _table(["路径", "覆盖能力数"], [(p, by_path[p]) for p in PATHS if by_path[p]]),
    ]

    for phase in PHASES:
        phase_rows = [r for r in rows if r["phase"] == phase]
        if not phase_rows:
            continue
        matrix_blocks.append(f"## {phase} · {len(phase_rows)} 项")
        table_rows = []
        for r in phase_rows:
            test_count = len(r["tests"])
            inv_count = sum(r["tests"].values())
            actions_text = "、".join(f"`{a}`" for a in r["actions"])
            paths_text = "、".join(r["paths"])
            case_link = f"[TC-{r['id']}](../acceptance/peer-lab-cases.md#tc-{r['id'].lower()})"
            table_rows.append((
                f"`{r['id']}` {r['name']}",
                r["module"],
                paths_text,
                actions_text,
                f"`{r['source']}`",
                r["status"],
                f"{case_link}（{test_count} 方法 / {inv_count} 次）",
            ))
        matrix_blocks.append(_table(
            ["编号与能力", "模块", "路径", "rc.4 操作", "主要实现位置", "状态", "验收用例"],
            table_rows,
        ))

    cases_blocks = [
        "# 模拟端角色与协议实验室验收用例索引（Peer / Lab）",
        intro,
        "离线校验命令（不修改 `capabilities.yaml` 状态，独立 QA 另行签收）：\n\n"
        "```sh\n"
        "python3 -B docs/capabilities/matrix.py\n"
        "python3 -B docs/capabilities/matrix.py --surefire-dir target/surefire-reports --xml-suffix <offline-suffix>\n"
        "```",
        _table(
            ["汇总项", "数值"],
            [
                ("登记能力项", len(rows)),
                ("去重 JUnit 方法数", len(unique_methods)),
                ("JUnit 总调用次数", total_invocations),
                ("当前状态分布", "；".join(f"{s} {by_status[s]}" for s in STATUSES if by_status[s])),
            ],
        ),
    ]

    for phase in PHASES:
        phase_rows = [r for r in rows if r["phase"] == phase]
        if not phase_rows:
            continue
        cases_blocks.append(f"## {phase}")
        for r in phase_rows:
            test_lines = [f"`{ref}` ×{cnt}" for ref, cnt in r["tests"].items()]
            if r.get("web_tests"):
                test_lines.append("前端单测（独立 Vitest）：" + "、".join(f"`{w}`" for w in r["web_tests"]))
            cases_blocks.append(f"<a id=\"tc-{r['id'].lower()}\"></a>\n\n### TC-{r['id']} · {r['name']}")
            cases_blocks.append(
                f"- **模块 / 阶段 / 状态**：`{r['module']}` · {r['phase']} · {r['status']}\n"
                f"- **适用路径**：{'、'.join(r['paths'])}\n"
                f"- **rc.4 操作**：{'、'.join(f'`{a}`' for a in r['actions'])}\n"
                f"- **主要实现**：`{r['source']}`\n"
                f"- **正向验收**：{r['positive']}\n"
                f"- **反向拒绝**：{r['negative']}\n"
                f"- **适用边界**：{r['limit']}\n"
                f"- **关联 JUnit 证据**：{'；'.join(test_lines)}"
            )

    return [
        (cap / "peer-lab-matrix.md", matrix_blocks),
        (acc / "peer-lab-cases.md", cases_blocks),
    ]


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--write", action="store_true", help="重建 Peer/Lab 派生 Markdown")
    ap.add_argument("--surefire-dir", type=Path, help="OfflineSurefire 产生的 XML 目录（须配合 --xml-suffix）")
    ap.add_argument("--xml-suffix", help="OfflineSurefire 报告后缀（匹配 TEST-*-<suffix>.xml）")
    opts = ap.parse_args(argv)
    if opts.surefire_dir is not None and not opts.xml_suffix:
        ap.error("--surefire-dir 必须配合 --xml-suffix 使用")
    doc = Path(__file__).resolve().parents[1]
    root = doc.parent
    data = yaml.safe_load((doc / "capabilities" / "capabilities.yaml").read_text(encoding="utf-8"))
    methods = validate(data.get("peer_lab"), root)
    for path, blocks in render(data["peer_lab"], doc):
        value = "\n\n".join(blocks) + "\n"
        if opts.write:
            path.write_text(value, encoding="utf-8")
        else:
            _require(path.is_file() and path.read_text(encoding="utf-8") == value, f"请重新生成 {path.name}")
    print(f"Peer/Lab: {len(data['peer_lab'])} capabilities, {len(methods)} unique JUnit methods, {sum(methods.values())} invocations")
    if opts.xml_suffix:
        reports_dir = opts.surefire_dir if opts.surefire_dir is not None else root / "target" / "surefire-reports"
        summary = audit_xml(methods, reports_dir, opts.xml_suffix)
        print(f"Peer/Lab XML ({opts.xml_suffix}): {summary['methods']} methods, {summary['passed']}/{summary['invocations']} invocations passed across {summary['files']} reports")


if __name__ == "__main__":
    main()
