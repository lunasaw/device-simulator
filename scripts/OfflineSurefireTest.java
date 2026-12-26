import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Standalone checks. Compile both OfflineSurefire*.java files into target and run this class. */
class OfflineSurefireTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var temp = Files.createTempDirectory(Path.of("target"), "offline-gate-unit-");
        try {
            var partial = "io.github.lunasaw.devicesimulator.v2.adapter.V2LoopbackProtocolClosedLoopTest";
            Files.writeString(temp.resolve("V2LoopbackProtocolClosedLoopTest.java"), """
                package io.github.lunasaw.devicesimulator.v2.adapter;
                class V2LoopbackProtocolClosedLoopTest {
                    @Test void onvifDiscoveryCapabilitiesPtzRtspNvrProbeAndCleanRelease() {}
                    @Test void newMock(@TempDir Path dir) {}
                }
                """);
            Files.writeString(temp.resolve("NewTests.java"), """
                package demo;
                class NewTests {
                    // @Test void phantom() {}
                    @ParameterizedTest @CsvSource({"a,b", "c,d"}) void pair(String a, String b) {}
                }
                class ExternalIT { @Test void network() {} }
                """);
            var plan = OfflineSurefire.plan(temp);
            require(plan.cases().equals(Map.of(partial + "#newMock", 1, "demo.NewTests#pair", 2)),
                    "unsafe/IT method selected, comment counted, or new test dropped");
            require(plan.selector().contains(partial + "#newMock") && plan.selector().contains("demo.NewTests#pair")
                    && !plan.selector().contains("Rtsp") && !plan.selector().contains("ExternalIT"), "wrong Maven selector");
            require(plan.excluded().size() == 1, "must report the excluded Surefire method separately");

            var one = "<testcase classname=\"" + partial + "\" name=\"newMock(Path)\"/>";
            var two = "<testcase classname=\"demo.NewTests\" name=\"pair(String, String)[1]\"/>";
            var three = two.replace("[1]", "[2]");
            var report = temp.resolve("TEST-demo-fresh.xml");
            String xml = "<testsuite tests=\"3\" failures=\"0\" errors=\"0\" skipped=\"0\">%s</testsuite>";
            Files.writeString(temp.resolve("TEST-demo-stale.xml"), xml.formatted(one + two + three));
            require(!plan.audit(temp, "fresh").ok(), "a stale report counted as this run");
            Files.writeString(report, xml.formatted(one + two + three));
            require(plan.audit(temp, "fresh").ok(), "all three expected invocations must count exactly once");
            Files.writeString(report, xml.formatted(one + two + two));
            var duplicate = plan.audit(temp, "fresh");
            require(!duplicate.ok() && duplicate.duplicates() == 1 && duplicate.missing() == 1,
                    "a repeated parameter concealed a missing invocation");
            Files.writeString(report, xml.formatted(one + two + three.replace("pair", "other")));
            var extra = plan.audit(temp, "fresh");
            require(!extra.ok() && extra.unexpected() == 1 && extra.missing() == 1, "an unrelated result was accepted");
            for (var tag : List.of("failure", "error", "skipped")) {
                String attr = tag.equals("skipped") ? tag : tag + "s";
                String suite = xml.replace(attr + "=\"0\"", attr + "=\"1\"");
                Files.writeString(report, suite.formatted(one + two + three.replace("/>", "><" + tag + "/></testcase>")));
                var result = plan.audit(temp, "fresh");
                require(!result.ok() && result.passed() == 2 && result.unexpected() == 0
                        && result.executed() == (tag.equals("skipped") ? 2 : 3), "miscounted " + tag);
            }
            Files.writeString(report, xml.replace("tests=\"3\"", "tests=\"4\"").formatted(one + two + three));
            require(!plan.audit(temp, "fresh").ok(), "inconsistent suite totals were accepted");
            Files.writeString(temp.resolve("OtherTest.java"), "class OtherTest { @TestFactory Object dynamic() { return null; } }");
            try {
                OfflineSurefire.plan(temp);
                throw new AssertionError("unsupported discovery must require review");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("TestFactory"), "did not identify unsupported test type");
            }
            Files.writeString(temp.resolve("OtherTest.java"), "class OtherTest extends SharedCases { @Test void local() {} }");
            try {
                OfflineSurefire.plan(temp);
                throw new AssertionError("inherited tests could be silently dropped");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().contains("OtherTest"), "did not identify inherited tests");
            }
            System.out.println("PASS: selection, isolation, parameter counts, incomplete, duplicate and failed reports");
        } finally {
            try (var files = Files.list(temp)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(temp);
        }
    }
}
