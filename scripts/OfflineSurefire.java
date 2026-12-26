import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import org.w3c.dom.Element;

import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

/**
 * From the project root, run java scripts/OfflineSurefire.java to inspect the default JUnit selection.
 * Review new and changed tests (including callees) for real media, load, processes or non-loopback I/O.
 * Then run java scripts/OfflineSurefire.java --run DIGEST [-s settings.xml] with the inspected digest.
 * The digest detects input drift. Verify network isolation separately. This entry point omits live-smoke.
 */
class OfflineSurefire {
    private static final String BASE = "io.github.lunasaw.devicesimulator.";
    private static final String LOOP = BASE + "v2.adapter.V2LoopbackProtocolClosedLoopTest#";
    private static final Map<String, String> EXCLUDE = Map.of(
            BASE + "peer.SipLabPeerTest#authenticatesARealRegisterHeartbeatAndUnregisterInSeparateProcesses", "external JVMs",
            BASE + "v2.adapter.BindAddressSettingsAndPeerTest#settingsBindIpAppliesPersistsRebindsInheritingPeersAndAllowsCrossInstanceLanSip", "LAN SIP",
            BASE + "v2.domain.SceneTemplateProvisioningTest#allElevenSceneTemplatesMatchDescriptionsAndConformToOpenApi", "NVR RTSP probe",
            LOOP + "gb28181MultiUpperRegisterCatalogPtzAlarmManualOffLiveStopTimeoutSignalOnlyAndCascade", "RTP",
            LOOP + "onvifDiscoveryCapabilitiesPtzRtspNvrProbeAndCleanRelease", "RTSP",
            LOOP + "gbTalkAudioOnvifSharedListenerRtspUdpTimedOutPreviewRejectionAndRestart", "RTP/RTSP",
            LOOP + "demoGb28181AndOnvifBindRegisterCatalogPlayAndUnboundQueryFailsHonestly", "RTP/RTSP",
            LOOP + "batches3To8RegistrationWireStepsQueriesPtzAlarmsAudioDownloadAndOnvifHonesty", "RTP/RTSP");

    record Plan(Map<String, Integer> cases, Map<String, String> excluded) {
        String selector() {
            return String.join(",", cases.keySet());
        }

        Audit audit(Path reports, String suffix) throws Exception {
            var missing = new TreeSet<String>();
            cases.forEach((key, count) -> {
                for (int i = 1; i <= count; i++) missing.add(key + "[" + i + "]");
            });
            int expected = missing.size();
            var seen = new HashSet<String>();
            int reported = 0, failed = 0, errors = 0, skipped = 0, duplicates = 0, unexpected = 0;
            var xml = DocumentBuilderFactory.newInstance();
            xml.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var reader = xml.newDocumentBuilder();
            try (var files = Files.newDirectoryStream(reports, "TEST-*-" + suffix + ".xml")) {
                for (var file : files) {
                    var suite = reader.parse(file.toFile()).getDocumentElement();
                    var rows = suite.getElementsByTagName("testcase");
                    int f = 0, e = 0, s = 0;
                    for (int i = 0; i < rows.getLength(); i++) {
                        var row = (Element) rows.item(i);
                        String method = row.getAttribute("name").replaceFirst("\\([^)]*\\)", "");
                        String id = row.getAttribute("classname") + "#" + method;
                        if (!id.endsWith("]")) id += "[1]";
                        if (!seen.add(id)) duplicates++;
                        else if (!missing.remove(id)) unexpected++;
                        if (row.getElementsByTagName("failure").getLength() > 0) f++;
                        if (row.getElementsByTagName("error").getLength() > 0) e++;
                        if (row.getElementsByTagName("skipped").getLength() > 0) s++;
                    }
                    if (rows.getLength() != Integer.parseInt(suite.getAttribute("tests"))
                            || f != Integer.parseInt(suite.getAttribute("failures"))
                            || e != Integer.parseInt(suite.getAttribute("errors"))
                            || s != Integer.parseInt(suite.getAttribute("skipped"))) {
                        System.err.println("Inconsistent suite totals in " + file);
                        unexpected++;
                    }
                    reported += rows.getLength();
                    failed += f;
                    errors += e;
                    skipped += s;
                }
            }
            if (!missing.isEmpty()) System.err.println("Missing " + missing);
            return new Audit(expected, reported - skipped, reported - failed - errors - skipped,
                    failed, errors, skipped, missing.size(), duplicates, unexpected);
        }
    }

    record Audit(int expected, int executed, int passed, int failed, int errors, int skipped,
                 int missing, int duplicates, int unexpected) {
        boolean ok() {
            return expected > 0 && expected == passed && failed + errors + skipped + missing + duplicates + unexpected == 0;
        }
    }

    private static String annotation(AnnotationTree a) {
        String name = a.getAnnotationType().toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    // Count invocations independently of the XML. Refuse to guess when a new JUnit style appears.
    private static int invocations(MethodTree method) {
        var annotations = method.getModifiers().getAnnotations();
        for (var a : annotations) {
            switch (annotation(a)) {
                case "Test" -> { return 1; }
                case "TestFactory", "TestTemplate", "RepeatedTest" ->
                        throw new IllegalArgumentException("Review @" + annotation(a) + " on " + method.getName());
                case "ParameterizedTest" -> {
                    int count = 0;
                    for (var source : annotations) {
                        String kind = annotation(source);
                        if (!kind.endsWith("Source")) continue;
                        if (!(kind.equals("ValueSource") || kind.equals("CsvSource")) || source.getArguments().size() != 1)
                            throw new IllegalArgumentException("Review @" + kind + " on " + method.getName());
                        ExpressionTree values = source.getArguments().get(0);
                        if (values instanceof AssignmentTree assign) values = assign.getExpression();
                        count += values instanceof NewArrayTree arr ? arr.getInitializers().size() : 1;
                    }
                    if (count == 0) throw new IllegalArgumentException("Unknown source on " + method.getName());
                    return count;
                }
            }
        }
        return 0;
    }

    static Plan plan(Path sources) throws IOException {
        Map<String, Integer> cases = new TreeMap<>();
        Map<String, String> excluded = new TreeMap<>();
        var javac = ToolProvider.getSystemJavaCompiler();
        try (var paths = Files.walk(sources);
             var manager = javac.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var files = paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            var parser = (JavacTask) javac.getTask(null, manager, null, List.of("-proc:none"), null,
                    manager.getJavaFileObjectsFromPaths(files));
            for (var unit : parser.parse()) {
                for (var decl : unit.getTypeDecls()) {
                    if (!(decl instanceof ClassTree type)) continue;
                    String name = type.getSimpleName().toString();
                    if (name.endsWith("IT") && !name.startsWith("Test")) continue;
                    boolean standard = name.startsWith("Test") || name.endsWith("Test")
                            || name.endsWith("Tests") || name.endsWith("TestCase");
                    String fqcn = (unit.getPackageName() == null ? "" : unit.getPackageName() + ".") + name;
                    if (standard && (name.endsWith("IT") || type.getExtendsClause() != null
                            || !type.getImplementsClause().isEmpty()))
                        throw new IllegalArgumentException("Review integration or inherited tests in " + fqcn);
                    boolean found = false;
                    for (var member : type.getMembers()) {
                        if (member instanceof ClassTree nested && nested.getModifiers().getAnnotations().stream()
                                .anyMatch(a -> annotation(a).equals("Nested")))
                            throw new IllegalArgumentException("Review @Nested in " + fqcn);
                        if (!(member instanceof MethodTree method)) continue;
                        int count = invocations(method);
                        if (count == 0) continue;
                        found = true;
                        String id = fqcn + "#" + method.getName();
                        if (!standard || cases.containsKey(id) || excluded.containsKey(id))
                            throw new IllegalArgumentException("Review non-default or overloaded test " + id);
                        if (EXCLUDE.containsKey(id)) excluded.put(id, EXCLUDE.get(id));
                        else cases.put(id, count);
                    }
                    if (standard && !found) throw new IllegalArgumentException("No recognized tests in " + fqcn);
                }
            }
        }
        if (cases.isEmpty()) throw new IllegalArgumentException("No tests selected");
        return new Plan(cases, excluded);
    }

    private static String digest(Plan plan) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        md.update(plan.selector().getBytes(StandardCharsets.UTF_8));
        var inputs = new ArrayList<>(List.of(Path.of("pom.xml")));
        try (var files = Files.walk(Path.of("src"))) {
            inputs.addAll(files.filter(Files::isRegularFile).sorted().toList());
        }
        for (var file : inputs) {
            md.update((file + "\0" + Files.size(file) + "\0").getBytes(StandardCharsets.UTF_8));
            md.update(Files.readAllBytes(file));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && !((args.length == 2 || args.length == 4 && args[2].equals("-s"))
                && args[0].equals("--run"))) {
            throw new IllegalArgumentException("Usage: java scripts/OfflineSurefire.java [--run DIGEST [-s settings.xml]]");
        }
        var plan = plan(Path.of("src/test/java"));
        var digest = digest(plan);
        plan.cases().forEach((method, count) -> System.out.println("include " + method + " x" + count));
        plan.excluded().forEach((method, reason) -> System.out.println("exclude " + method + " " + reason));
        System.out.printf("Selected %d methods, %d invocations, %d excluded methods, digest=%s%n",
                plan.cases().size(), plan.cases().values().stream().mapToInt(Integer::intValue).sum(),
                plan.excluded().size(), digest);
        if (args.length == 0) {
            System.out.println("Plan only. Review changed tests and callees before --run " + digest);
            return;
        }
        if (!digest.equals(args[1])) throw new IllegalArgumentException("Input changed. Review the new selection.");
        var suffix = "offline-" + UUID.randomUUID();
        var command = new ArrayList<>(List.of("mvn", "-o", "-B", "-ntp", "-Dmaven.compiler.release=17",
                "-DfailIfNoTests=true", "-Dsurefire.failIfNoSpecifiedTests=true",
                "-Dsurefire.reportNameSuffix=" + suffix, "-Dtest=" + plan.selector()));
        if (args.length == 4) command.addAll(List.of("-s", args[3]));
        command.add("test");
        var process = new ProcessBuilder(command).inheritIO();
        var env = process.environment();
        env.keySet().retainAll(Set.of("HOME", "USER", "LANG", "LC_ALL", "PATH", "TMPDIR"));
        env.put("JAVA_HOME", System.getProperty("java.home"));
        env.put("MAVEN_SKIP_RC", "true");
        Path reports = Path.of("target/surefire-reports");
        Files.createDirectories(reports);
        System.out.println("Reports " + reports + "/TEST-*-" + suffix + ".xml");
        int status = process.start().waitFor();
        var audit = plan.audit(reports, suffix);
        System.out.println("Maven exit=" + status + " " + audit);
        if (!digest.equals(digest(plan))) throw new IllegalStateException("Input changed during the run");
        if (status != 0 || !audit.ok()) System.exit(1);
    }
}
