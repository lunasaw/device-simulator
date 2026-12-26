"""Offline regression for the peer/lab registry, with no Java execution."""
import contextlib
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from xml.sax.saxutils import escape

import yaml

import matrix
import peer_lab


class PeerLabTest(unittest.TestCase):
    def test_missing_register_is_not_an_empty_success(self):
        data = yaml.load((matrix.CAP / "capabilities.yaml").read_text(encoding="utf-8"), Loader=matrix.Unique)
        data.pop("peer_lab", None)
        with self.assertRaisesRegex(ValueError, "peer_lab"):
            matrix.check(data)

    def test_repository_registry_and_views_are_consistent(self):
        data = yaml.load((matrix.CAP / "capabilities.yaml").read_text(encoding="utf-8"), Loader=matrix.Unique)
        methods = peer_lab.validate(data.get("peer_lab"), matrix.DOC.parent)
        self.assertGreater(len(methods), 0)
        for path, blocks in peer_lab.render(data["peer_lab"], matrix.DOC):
            expected = "\n\n".join(blocks) + "\n"
            self.assertTrue(path.is_file(), f"missing generated view {path}")
            self.assertEqual(path.read_text(encoding="utf-8"), expected)

    def test_matrix_xml_audit_passes_and_does_not_mutate_capabilities_yaml(self):
        cap_file = matrix.CAP / "capabilities.yaml"
        before_sha = hashlib.sha256(cap_file.read_bytes()).hexdigest()
        data = yaml.load(cap_file.read_text(encoding="utf-8"), Loader=matrix.Unique)
        methods = peer_lab.validate(data["peer_lab"], matrix.DOC.parent)
        by_class = {}
        for ref, count in methods.items():
            cls, method = ref.split("#", 1)
            by_class.setdefault(cls, []).append((method, count))
        with tempfile.TemporaryDirectory(dir=Path(__file__).parent) as tmp:
            reports = Path(tmp)
            for cls, items in by_class.items():
                cases = []
                for method, count in items:
                    if count == 1:
                        cases.append(f'<testcase name="{escape(method)}" classname="{escape(cls)}" time="0.001"/>')
                    else:
                        for idx in range(1, count + 1):
                            cases.append(f'<testcase name="{escape(method)}(String)[{idx}]" classname="{escape(cls)}" time="0.001"/>')
                xml = (
                    f'<?xml version="1.0" encoding="UTF-8"?>\n'
                    f'<testsuite name="{escape(cls)}" tests="{len(cases)}" failures="0" errors="0" skipped="0">\n'
                    + "\n".join(cases) + "\n</testsuite>\n"
                )
                (reports / f"TEST-{cls}-offline-e2e.xml").write_text(xml, encoding="utf-8")
            stdout = io.StringIO()
            with contextlib.redirect_stdout(stdout):
                matrix.main(["--surefire-dir", str(reports), "--xml-suffix", "offline-e2e"])
            self.assertIn("Peer/Lab XML (offline-e2e):", stdout.getvalue())
            self.assertEqual(hashlib.sha256(cap_file.read_bytes()).hexdigest(), before_sha)
            # Removing one suite must cause XML audit to fail
            first_xml = sorted(reports.glob("TEST-*-offline-e2e.xml"))[0]
            first_xml.unlink()
            with contextlib.redirect_stdout(io.StringIO()), self.assertRaisesRegex(ValueError, "缺失调用"):
                matrix.main(["--surefire-dir", str(reports), "--xml-suffix", "offline-e2e"])


class RegistryTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir=Path(__file__).parent)
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = "src/main/java/demo/Lab.java"
        self.put(self.source, "package demo; class Lab {}")
        self.put("src/main/resources/v2/openapi.json", '{"paths":{"/lab":{"post":{"operationId":"openLab"}}}}')
        self.put("src/test/java/demo/LabFixture.java", """package demo;
            abstract class LabFixture {
                enum Route { C1, C2, C3 }
            }""")
        self.put("src/test/java/demo/LabTest.java", """package demo;
            class LabTest extends LabFixture {
                private final Object holder = new Object() {
                    @Test void anon() {}
                };
                private static final String FAKE = "@Test void quoted() {} { }";
                @Test void opens() {}
                @org.junit.jupiter.api.Test void qualified() {}
                @ParameterizedTest @ValueSource(ints = {1,2}) void rejects(int i) {}
                @ParameterizedTest @CsvSource({"a,1", "b,2", "c,3"}) void matrixCases(String k, int v) {}
                @ParameterizedTest @EnumSource(Route.class) void allRoutes(Route r) {}
                @ParameterizedTest @EnumSource(value = Route.class, names = {"C1", "C3"}) void someRoutes(Route r) {}
                @ParameterizedTest @MethodSource("cases") void dynamicCases(String s) {}
                @RepeatedTest(3) void repeated() {}
                void helper() {}
                // @Test void old() {}
                /* @Test void blocked() {} */
                @Nested class Inner { @Test void inner() {} }
            }""")
        self.row = dict(id="PL-001", module="PAIR", phase="Phase 1", name="配对", paths=["C1"],
                        source=self.source, actions=["openLab"], status="已实现，待独立 QA",
                        positive="可打开", negative="反向拒绝", limit="仅观察",
                        tests={"demo.LabTest#opens": 1, "demo.LabTest#rejects": 2})

    def put(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text, encoding="utf-8")
        return file

    def test_rejects_gaps_duplicates_blank_criteria_and_invalid_selections(self):
        for change in (dict(id=""), dict(id="PL-002"), dict(phase="Phase 2"), dict(paths=["C7"]),
                       dict(paths=[]), dict(paths=["C1", "C1"]), dict(actions=[]), dict(actions=["badAction"]),
                       dict(actions=["openLab", "openLab"]), dict(module=" "), dict(name=""),
                       dict(positive=" "), dict(negative=None), dict(limit=""),
                       dict(tests={}), dict(status="已签收"), dict(status="已实现且已验证")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                peer_lab.validate([self.row | change], self.root)
        with self.assertRaises(ValueError):
            peer_lab.validate([self.row, self.row], self.root)
        later = self.row | dict(id="PL-002", phase="Phase 2A")
        self.assertEqual(peer_lab.validate([self.row, later], self.root), self.row["tests"])

    def test_only_real_junit_methods_and_consistent_invocation_counts(self):
        for ref in ("demo.LabTest#helper", "demo.LabTest#old", "demo.LabTest#blocked",
                    "demo.LabTest#quoted", "demo.LabTest#anon", "demo.LabTest#inner",
                    "demo.LabTest#typo", "missing.LabTest#opens", "../demo.LabTest#opens",
                    "LabTest#opens", "demo.LabTest#opens#extra"):
            with self.subTest(ref=ref), self.assertRaises(ValueError):
                peer_lab.validate([self.row | dict(tests={ref: 1})], self.root)
        for n in (0, -1, True, 2, "1"):
            with self.subTest(n=n), self.assertRaises(ValueError):
                peer_lab.validate([self.row | dict(tests={"demo.LabTest#opens": n})], self.root)
        # Parameterized / Repeated static counts must match source
        for ref, bad_n in (("demo.LabTest#rejects", 3), ("demo.LabTest#matrixCases", 2),
                           ("demo.LabTest#allRoutes", 2), ("demo.LabTest#someRoutes", 3),
                           ("demo.LabTest#repeated", 2), ("demo.LabTest#dynamicCases", 0)):
            with self.subTest(ref=ref, bad_n=bad_n), self.assertRaises(ValueError):
                peer_lab.validate([self.row | dict(tests={ref: bad_n})], self.root)
        # Valid parameterized, enum, repeated, qualified and method-source tests succeed
        valid_tests = {
            "demo.LabTest#opens": 1,
            "demo.LabTest#qualified": 1,
            "demo.LabTest#rejects": 2,
            "demo.LabTest#matrixCases": 3,
            "demo.LabTest#allRoutes": 3,
            "demo.LabTest#someRoutes": 2,
            "demo.LabTest#dynamicCases": 4,
            "demo.LabTest#repeated": 3,
        }
        self.assertEqual(peer_lab.validate([self.row | dict(tests=valid_tests)], self.root), valid_tests)
        # Cross-row inconsistent invocation counts for the same method must fail
        r1 = self.row | dict(id="PL-001", tests={"demo.LabTest#dynamicCases": 2})
        r2 = self.row | dict(id="PL-002", tests={"demo.LabTest#dynamicCases": 3})
        with self.assertRaises(ValueError):
            peer_lab.validate([r1, r2], self.root)
        # Package mismatch inside Java file must fail
        self.put("src/test/java/demo/WrongPkgTest.java", "package other; class WrongPkgTest { @Test void ok() {} }")
        with self.assertRaises(ValueError):
            peer_lab.validate([self.row | dict(tests={"demo.WrongPkgTest#ok": 1})], self.root)

    def test_source_must_stay_in_the_worktree(self):
        link = self.root / "src/main/java/demo/Other.java"
        link.symlink_to(Path(__file__).resolve())
        dir_link = self.root / "src/main/java/escaped"
        dir_link.symlink_to(Path(__file__).resolve().parent)
        for path in (str(self.root / self.source), "../" + self.source,
                     "src/main/java/demo/Other.java", "src/main/java/escaped/matrix.py",
                     "src/main/java/demo/Missing.java", "src/main/java/demo"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                peer_lab.validate([self.row | dict(source=path)], self.root)

    def test_optional_web_tests_must_stay_in_worktree(self):
        self.put("web/tests/unit/sample.spec.ts", "test('ok', () => {})")
        row = self.row | dict(web_tests=["web/tests/unit/sample.spec.ts"])
        self.assertEqual(peer_lab.validate([row], self.root), self.row["tests"])
        for bad in (["../outside.spec.ts"], ["web/tests/unit/missing.spec.ts"],
                    ["web/tests/unit/sample.spec.ts", "web/tests/unit/sample.spec.ts"], "web/tests/unit/sample.spec.ts"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                peer_lab.validate([self.row | dict(web_tests=bad)], self.root)


class XmlAuditTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir=Path(__file__).parent)
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.expected = {"demo.LabTest#opens": 1, "demo.LabTest#rejects": 2}

    def write_xml(self, name, body):
        path = self.dir / name
        path.write_text(body, encoding="utf-8")
        return path

    def test_passing_surefire_xml_with_suffix_and_unrelated_suites(self):
        self.write_xml("TEST-demo.LabTest-offline-run1.xml", """<?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="0">
                <testcase name="opens(Path)" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/>
            </testsuite>""")
        # Unrelated passing suite in the same OfflineSurefire run is allowed
        self.write_xml("TEST-demo.OtherTest-offline-run1.xml", """<?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="demo.OtherTest" tests="1" failures="0" errors="0" skipped="0">
                <testcase name="unrelated" classname="demo.OtherTest" time="0.01"/>
            </testsuite>""")
        # Different suffix with failures must NOT be picked up
        self.write_xml("TEST-demo.LabTest-stale-run0.xml", """<?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="demo.LabTest" tests="1" failures="1" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"><failure message="old"/></testcase>
            </testsuite>""")
        summary = peer_lab.audit_xml(self.expected, self.dir, "offline-run1")
        self.assertEqual(summary, {"files": 2, "methods": 2, "invocations": 3, "passed": 3})

    def test_rejects_missing_suffix_files_and_unsafe_suffix(self):
        self.write_xml("TEST-demo.LabTest-other.xml", """<testsuite name="demo.LabTest" tests="1" failures="0" errors="0" skipped="0">
            <testcase name="opens" classname="demo.LabTest" time="0.01"/></testsuite>""")
        with self.assertRaises(ValueError):
            peer_lab.audit_xml(self.expected, self.dir, "offline-missing")
        for bad_suffix in ("", " ", "../evil", "a/b", "off*"):
            with self.subTest(bad_suffix=bad_suffix), self.assertRaises(ValueError):
                peer_lab.audit_xml(self.expected, self.dir, bad_suffix)
        with self.assertRaises(ValueError):
            peer_lab.audit_xml(self.expected, self.dir / "no-such-dir", "offline-run1")

    def test_rejects_missing_method_and_invocation_count_mismatches(self):
        cases = {
            "missing_method": """<testsuite name="demo.LabTest" tests="1" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "missing_invocation": """<testsuite name="demo.LabTest" tests="2" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "extra_invocation": """<testsuite name="demo.LabTest" tests="4" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[3]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "gap_invocation_index": """<testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[3]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "duplicate_invocation": """<testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "skipped": """<testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="1">
                <testcase name="opens" classname="demo.LabTest" time="0.01"><skipped/></testcase>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "failure": """<testsuite name="demo.LabTest" tests="3" failures="1" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"><failure message="boom"/></testcase>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "error": """<testsuite name="demo.LabTest" tests="3" failures="0" errors="1" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"><error message="npe"/></testcase></testsuite>""",
            "inconsistent_header": """<testsuite name="demo.LabTest" tests="2" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/></testsuite>""",
            "doctype_rejected": """<!DOCTYPE testsuite [<!ENTITY x "y">]>
                <testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="0">
                <testcase name="opens" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
                <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/></testsuite>""",
        }
        for label, xml_body in cases.items():
            sub = self.dir / label
            sub.mkdir()
            (sub / "TEST-demo.LabTest-s1.xml").write_text(xml_body, encoding="utf-8")
            with self.subTest(label=label), self.assertRaises(ValueError):
                peer_lab.audit_xml(self.expected, sub, "s1")

    def test_rejects_duplicate_across_two_xml_files(self):
        self.write_xml("TEST-demo.LabTestA-dup.xml", """<testsuite name="demo.LabTest" tests="3" failures="0" errors="0" skipped="0">
            <testcase name="opens" classname="demo.LabTest" time="0.01"/>
            <testcase name="rejects(int)[1]" classname="demo.LabTest" time="0.01"/>
            <testcase name="rejects(int)[2]" classname="demo.LabTest" time="0.01"/></testsuite>""")
        self.write_xml("TEST-demo.LabTestB-dup.xml", """<testsuite name="demo.LabTest" tests="1" failures="0" errors="0" skipped="0">
            <testcase name="opens" classname="demo.LabTest" time="0.01"/></testsuite>""")
        with self.assertRaises(ValueError):
            peer_lab.audit_xml(self.expected, self.dir, "dup")

    def test_surefire_dir_requires_xml_suffix_in_matrix_cli(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err), self.assertRaises(SystemExit) as cm:
            matrix.main(["--surefire-dir", str(self.dir)])
        self.assertNotEqual(cm.exception.code, 0)
        self.assertIn("--xml-suffix", err.getvalue())


if __name__ == "__main__":
    unittest.main()
