import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Standalone checks. Compile both OfflineSurefire*.java files into target and run this class. */
class OfflineSurefireTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void requireRejected(Path dir, Map<String, Integer> counts, String message) throws Exception {
        try {
            OfflineSurefire.plan(dir, counts);
            throw new AssertionError("accepted " + message);
        } catch (IllegalArgumentException expected) {
            require(expected.getMessage().contains(message), expected.getMessage());
        }
    }

    private static void parameterizedAndNested(Path dir) throws Exception {
        Files.writeString(dir.resolve("Shared.java"), """
                package demo;
                abstract class Shared {
                    enum Direction {
                        UP(1), DOWN(2), LEFT(3), RIGHT(4);
                        Direction(int code) {}
                        static final Direction ALIAS = UP;
                    }
                    @BeforeEach void prepare() {}
                    @Test void inherited() {}
                }
                """);
        var test = dir.resolve("VariousTest.java");
        Files.writeString(test, """
                package demo;
                class VariousTest extends Shared {
                    @ParameterizedTest @EnumSource(Direction.class) void all(Direction side) {}
                    @ParameterizedTest @EnumSource(value=Direction.class, names={"UP","LEFT"})
                    void some(Direction side) {}
                    @Nested class First {
                        @ParameterizedTest @EnumSource(names="UP", mode=EnumSource.Mode.EXCLUDE)
                        void other(Direction side) {}
                        @Nested class Second { @Test void leaf() {} }
                    }
                    @Nested class Another { @Test void leaf() {} }
                }
                """);
        var expected = Map.of("demo.VariousTest#all", 4, "demo.VariousTest#some", 2,
                "demo.VariousTest#inherited", 1, "demo.VariousTest$First#other", 3,
                "demo.VariousTest$First$Second#leaf", 1, "demo.VariousTest$Another#leaf", 1);
        var plan = OfflineSurefire.plan(dir);
        require(plan.cases().equals(expected), "wrong inherited/enum/nested selection " + plan.cases());
        require(plan.selector().contains("demo.VariousTest$First$Second#leaf"), "nested selector widened");
        Files.writeString(test, Files.readString(test).replace("\"LEFT\"", "\"UNKNOWN\""));
        requireRejected(dir, Map.of(), "UNKNOWN");
        Files.writeString(test, """
                package demo;
                class VariousTest {
                    @ParameterizedTest @CsvSource(textBlock="a,b\\nc,d\\n")
                    void csv(String one, String two) {}
                }
                """);
        requireRejected(dir, Map.of(), "CsvSource");
        Files.writeString(test, """
                package demo;
                class VariousTest {
                    @ParameterizedTest @NullAndEmptySource @ValueSource(strings={" ", "stale"})
                    void token(String token) {}
                    @ParameterizedTest @NullSource @EmptySource void both(String token) {}
                }
                """);
        require(OfflineSurefire.plan(dir).cases().equals(Map.of("demo.VariousTest#token", 4,
                "demo.VariousTest#both", 2)), "missing null or empty source cases");
        Files.writeString(test, """
                package demo;
                class VariousTest {
                    @Nested class First {
                        @ParameterizedTest @MethodSource("inputs") void dynamic(String item) {}
                        static Stream<String> inputs() { throw new AssertionError("must never run during planning"); }
                    }
                }
                """);
        String id = "demo.VariousTest$First#dynamic";
        requireRejected(dir, Map.of(), id);
        requireRejected(dir, Map.of(id, 0), id);
        requireRejected(dir, Map.of(id, 2, "demo.StaleTest#stale", 1), "stale");
        String counts = "# reviewed provider\n\n" + id + "=2\n";
        var dynamic = OfflineSurefire.plan(dir, OfflineSurefire.parseCounts(counts));
        require(dynamic.cases().equals(Map.of(id, 2)), "provider cardinality differs from the reviewed input");
        for (String invalid : List.of(id + "=0", id + "=-1", id + "=2x", id, counts + id + "=2")) {
            try {
                OfflineSurefire.parseCounts(invalid);
                throw new AssertionError("accepted invalid count " + invalid);
            } catch (IllegalArgumentException expectedError) {
                require(expectedError.getMessage().contains(id), "error must identify invalid count");
            }
        }

        // Surefire 3.5.4 puts nested rows in the outer XML with only the outer count in its header.
        String row = "<testcase classname=\"demo.VariousTest$First\" name=\"dynamic(String)[%d]\"/>";
        String xml = "<testsuite name=\"demo.VariousTest(run)\" tests=\"0\" failures=\"0\" errors=\"0\" skipped=\"0\">%s</testsuite>";
        var file = dir.resolve("TEST-demo.VariousTest-run.xml");
        Files.writeString(file, xml.formatted(row.formatted(1) + row.formatted(2)));
        var complete = dynamic.audit(dir, "run");
        require(complete.ok(), "merged nested XML rejected");
        require(complete.matchesSummary("[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0"), "wrong overall count");
        require(!complete.matchesSummary("[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0"),
                "Maven and XML mismatch undetected");
        require(!complete.matchesSummary("[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.1 s"),
                "class totals mistaken for overall summary");
        Files.writeString(file, xml.replace("tests=\"0\"", "tests=\"1\"").formatted(row.formatted(1) + row.formatted(2)));
        require(!dynamic.audit(dir, "run").ok(), "arbitrary nested header accepted");
        Files.writeString(file, xml.formatted(row.formatted(1) + row.formatted(2) + row.formatted(3)));
        require(dynamic.audit(dir, "run").unexpected() == 1, "unexpected provider row undetected");
        Files.writeString(file, xml.formatted(row.formatted(1) + row.formatted(1)));
        require(!dynamic.audit(dir, "run").ok(), "nested duplicate concealed a missing parameter");
        Files.writeString(file, xml.formatted(row.formatted(1)));
        require(dynamic.audit(dir, "run").missing() == 1, "missing provider row undetected");
        try {
            new OfflineSurefire.Plan(Map.of(id, Integer.MAX_VALUE, "demo.Extra#one", 1), Map.of()).expected();
            throw new AssertionError("integer overflow in expected totals");
        } catch (ArithmeticException expectedOverflow) {
            // Reject oversized manifests before launching Maven.
        }
        var huge = new OfflineSurefire.Plan(Map.of(id, Integer.MAX_VALUE), Map.of());
        require(huge.audit(dir, "run").missing() == Integer.MAX_VALUE - 1, "large manifest miscounted");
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
            for (String fixture : List.of("OtherTest.java", "NewTests.java", "V2LoopbackProtocolClosedLoopTest.java"))
                Files.delete(temp.resolve(fixture));
            parameterizedAndNested(temp);
            System.out.println("PASS: selection, isolation, parameter counts, incomplete, duplicate and failed reports");
        } finally {
            try (var files = Files.list(temp)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(temp);
        }
    }
}
