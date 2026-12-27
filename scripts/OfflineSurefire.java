import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import org.w3c.dom.Element;

import javax.lang.model.element.Modifier;
import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * From the project root, run java scripts/OfflineSurefire.java to inspect the default JUnit selection.
 * Review new and changed tests (including callees) for real media, load, processes or non-loopback I/O.
 * Then run java scripts/OfflineSurefire.java --run DIGEST [-s settings.xml] with the inspected digest.
 * For @MethodSource, put --counts FILE before --run and use it for both planning and execution.
 * Each non-comment line declares one reviewed total, e.g. demo.ApiTest$Requests#accepts=4.
 * The digest detects input drift. Verify network isolation separately. This entry point omits live-smoke.
 */
class OfflineSurefire {
    private static final String BASE = "io.github.lunasaw.devicesimulator.";
    private static final Map<String, String> EXCLUDE = loadExcludes(Path.of("scripts/offline-excludes.txt"));

    /** Shared with CI via scripts/ci-test-excludes.sh: one "Class#method<TAB>reason" per line. */
    static Map<String, String> loadExcludes(Path file) {
        try {
            var out = new TreeMap<String, String>();
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int tab = line.indexOf('\t');
                if (tab <= 0 || !line.substring(0, tab).contains("#"))
                    throw new IllegalArgumentException("Invalid exclude line " + raw);
                if (out.putIfAbsent(line.substring(0, tab), line.substring(tab + 1).strip()) != null)
                    throw new IllegalArgumentException("Duplicate exclude " + raw);
            }
            return Map.copyOf(out);
        } catch (IOException e) {
            throw new IllegalStateException("Run from the project root; cannot read " + file, e);
        }
    }

    private record Totals(int tests, int failures, int errors, int skipped) {
        Totals add(Element row) {
            return new Totals(tests + 1, failures + present(row, "failure"), errors + present(row, "error"),
                    skipped + present(row, "skipped"));
        }

        private static int present(Element row, String tag) {
            return row.getElementsByTagName(tag).getLength() == 0 ? 0 : 1;
        }

        boolean matches(Element suite) {
            return tests == Integer.parseInt(suite.getAttribute("tests"))
                    && failures == Integer.parseInt(suite.getAttribute("failures"))
                    && errors == Integer.parseInt(suite.getAttribute("errors"))
                    && skipped == Integer.parseInt(suite.getAttribute("skipped"));
        }
    }

    record Plan(Map<String, Integer> cases, Map<String, String> excluded) {
        private static final Pattern INVOCATION = Pattern.compile("(.+)\\[([1-9]\\d*)]$");

        int expected() {
            return cases.values().stream().reduce(0, Math::addExact);
        }

        String selector() {
            return String.join(",", cases.keySet());
        }

        Audit audit(Path reports, String suffix) throws Exception {
            int expected = expected();
            var matched = new TreeMap<String, Integer>();
            var seen = new HashSet<String>();
            int reported = 0, failed = 0, errors = 0, skipped = 0, duplicates = 0, unexpected = 0;
            var xml = DocumentBuilderFactory.newInstance();
            xml.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var reader = xml.newDocumentBuilder();
            try (var files = Files.newDirectoryStream(reports, "TEST-*-" + suffix + ".xml")) {
                for (var file : files) {
                    var suite = reader.parse(file.toFile()).getDocumentElement();
                    var rows = suite.getElementsByTagName("testcase");
                    String owner = suite.getAttribute("name").replaceFirst("\\(.*$", "");
                    var all = new Totals(0, 0, 0, 0);
                    var direct = all;
                    boolean family = !owner.isEmpty();
                    for (int i = 0; i < rows.getLength(); i++) {
                        var row = (Element) rows.item(i);
                        String method = row.getAttribute("name").replaceFirst("\\([^)]*\\)", "");
                        String type = row.getAttribute("classname");
                        String id = type + "#" + method;
                        if (!id.endsWith("]")) id += "[1]";
                        var invocation = INVOCATION.matcher(id);
                        if (!seen.add(id)) {
                            System.err.println("Duplicate " + id);
                            duplicates++;
                        } else if (!invocation.matches() || Integer.parseInt(invocation.group(2)) >
                                cases.getOrDefault(invocation.group(1), 0)) {
                            System.err.println("Unexpected " + id);
                            unexpected++;
                        } else {
                            matched.merge(invocation.group(1), 1, Integer::sum);
                        }
                        all = all.add(row);
                        if (type.equals(owner)) direct = direct.add(row);
                        else if (!type.startsWith(owner + "$")) family = false;
                    }
                    // Surefire 3.5.4 merges @Nested rows into the outer XML but can report only
                    // its direct counts in the header. Every row still has to match the plan and Maven.
                    if (!all.matches(suite) && !(family && direct.matches(suite))) {
                        System.err.println("Inconsistent suite totals in " + file);
                        unexpected++;
                    }
                    reported += all.tests();
                    failed += all.failures();
                    errors += all.errors();
                    skipped += all.skipped();
                }
            }
            int missing = 0;
            for (var entry : cases.entrySet()) {
                String key = entry.getKey();
                int deficit = entry.getValue() - matched.getOrDefault(key, 0);
                if (deficit == 0) continue;
                missing += deficit;
                int first = 1;
                while (seen.contains(key + "[" + first + "]")) first++;
                System.err.println("Missing " + deficit + " starting at " + key + "[" + first + "]");
            }
            return new Audit(expected, reported - skipped, reported - failed - errors - skipped,
                    failed, errors, skipped, missing, duplicates, unexpected);
        }
    }

    record Audit(int expected, int executed, int passed, int failed, int errors, int skipped,
                 int missing, int duplicates, int unexpected) {
        private static final Pattern SUMMARY = Pattern.compile(
                "\\[(?:INFO|WARNING|ERROR)] Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)");

        boolean matchesSummary(String line) {
            var match = SUMMARY.matcher(line);
            return match.matches() && Integer.parseInt(match.group(1)) == executed + skipped
                    && Integer.parseInt(match.group(2)) == failed && Integer.parseInt(match.group(3)) == errors
                    && Integer.parseInt(match.group(4)) == skipped;
        }

        boolean ok() {
            return expected > 0 && expected == passed && failed + errors + skipped + missing + duplicates + unexpected == 0;
        }
    }

    private static String annotation(AnnotationTree a) {
        String name = a.getAnnotationType().toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static List<? extends ExpressionTree> values(ExpressionTree value) {
        return value instanceof NewArrayTree arr ? arr.getInitializers() : List.of(value);
    }

    /** Resolve only source declarations. Loading a test class or its provider could itself perform I/O. */
    private static final class Discovery {
        final Map<String, ClassTree> types = new TreeMap<>();
        final Map<String, Integer> cases = new TreeMap<>();
        final Map<String, String> excluded = new TreeMap<>();
        final Map<String, Integer> counts;
        final Set<String> missingCounts = new TreeSet<>();

        Discovery(Map<String, Integer> counts) {
            this.counts = new TreeMap<>(counts);
        }

        private int enumCount(String pkg, List<ClassTree> scope, MethodTree method, AnnotationTree source) {
            String ref = method.getParameters().get(0).getType().toString();
            String mode = "INCLUDE";
            Set<String> names = new LinkedHashSet<>();
            for (var arg : source.getArguments()) {
                var key = arg instanceof AssignmentTree a ? a.getVariable().toString() : "value";
                var value = arg instanceof AssignmentTree a ? a.getExpression() : arg;
                switch (key) {
                    case "value" -> ref = value.toString().replaceFirst("\\.class$", "");
                    case "mode" -> mode = value.toString().substring(value.toString().lastIndexOf('.') + 1);
                    case "names" -> {
                        for (var item : values(value)) {
                            if (!(item instanceof LiteralTree literal && literal.getValue() instanceof String name)
                                    || !names.add(name))
                                throw new IllegalArgumentException("Invalid or duplicate enum name " + item);
                        }
                    }
                    default -> throw new IllegalArgumentException("Review @EnumSource option " + arg);
                }
            }
            ClassTree definition = null;
            for (var outer : scope) {
                for (var member : outer.getMembers()) {
                    if (member instanceof ClassTree nested && nested.getKind() == Tree.Kind.ENUM
                            && (ref.equals(nested.getSimpleName().toString())
                            || ref.equals(outer.getSimpleName() + "." + nested.getSimpleName()))) {
                        definition = nested;
                        break;
                    }
                }
                if (definition != null) break;
            }
            if (definition == null) definition = types.get(pkg + ref);
            if (definition == null || definition.getKind() != Tree.Kind.ENUM)
                throw new IllegalArgumentException("Unresolved @EnumSource " + ref + " on " + method.getName());
            var constants = new LinkedHashSet<String>();
            for (var member : definition.getMembers()) {
                if (member instanceof VariableTree var && var.getInitializer() instanceof NewClassTree creation
                        && creation.getIdentifier().toString().equals(definition.getSimpleName().toString()))
                    constants.add(var.getName().toString());
            }
            if (!constants.containsAll(names))
                throw new IllegalArgumentException("Unknown enum names " + names + " in " + ref);
            return switch (mode) {
                case "INCLUDE" -> names.isEmpty() ? constants.size() : names.size();
                case "EXCLUDE" -> constants.size() - names.size();
                default -> throw new IllegalArgumentException("Review @EnumSource mode " + mode);
            };
        }

        private int invocations(String pkg, List<ClassTree> scope, MethodTree method, String id) {
            var annotations = method.getModifiers().getAnnotations();
            for (var a : annotations) {
                switch (annotation(a)) {
                    case "Test" -> { return 1; }
                    case "TestFactory", "TestTemplate", "RepeatedTest" ->
                            throw new IllegalArgumentException("Review @" + annotation(a) + " on " + id);
                    case "ParameterizedTest" -> {
                        if (annotations.stream().anyMatch(s -> annotation(s).equals("MethodSource"))) {
                            var count = counts.remove(id);
                            if (count == null) {
                                missingCounts.add(id);
                                return 0;
                            }
                            if (count < 1) throw new IllegalArgumentException("Invalid invocation count for " + id);
                            return count;
                        }
                        int count = 0;
                        for (var source : annotations) {
                            String kind = annotation(source);
                            if (!kind.endsWith("Source")) continue;
                            if (Set.of("NullSource", "EmptySource", "NullAndEmptySource").contains(kind)
                                    && source.getArguments().isEmpty()) {
                                count += kind.equals("NullAndEmptySource") ? 2 : 1;
                                continue;
                            }
                            if (kind.equals("EnumSource")) {
                                count += enumCount(pkg, scope, method, source);
                                continue;
                            }
                            if (!(kind.equals("ValueSource") || kind.equals("CsvSource")) || source.getArguments().size() != 1)
                                throw new IllegalArgumentException("Review @" + kind + " on " + id);
                            ExpressionTree value = source.getArguments().get(0);
                            if (value instanceof AssignmentTree assign) {
                                if (kind.equals("CsvSource") && !assign.getVariable().toString().equals("value"))
                                    throw new IllegalArgumentException("Review @CsvSource " + assign.getVariable() + " on " + id);
                                value = assign.getExpression();
                            }
                            count += values(value).size();
                        }
                        if (count == 0) throw new IllegalArgumentException("Empty or unknown parameter source on " + id);
                        return count;
                    }
                }
            }
            return 0;
        }

        private void collect(String pkg, String fqcn, ClassTree type, List<ClassTree> enclosing) {
            var lineage = new ArrayList<ClassTree>();
            for (var current = type; current != null; ) {
                if (lineage.contains(current) || !current.getImplementsClause().isEmpty())
                    throw new IllegalArgumentException("Review cyclic or interface inheritance in " + fqcn);
                lineage.add(current);
                if (current.getExtendsClause() == null) break;
                current = types.get(pkg + current.getExtendsClause());
                if (current == null || !current.getModifiers().getFlags().contains(Modifier.ABSTRACT))
                    throw new IllegalArgumentException("Expected a same-package abstract fixture for " + fqcn);
            }
            var scope = new ArrayList<>(lineage);
            scope.addAll(enclosing);
            var descendants = new HashSet<String>();
            for (var declaring : lineage) {
                for (var member : declaring.getMembers()) {
                    if (member instanceof ClassTree nested && nested.getModifiers().getAnnotations().stream()
                            .anyMatch(a -> annotation(a).equals("Nested"))) {
                        collect(pkg, fqcn + "$" + nested.getSimpleName(), nested, scope);
                    }
                    if (!(member instanceof MethodTree method)) continue;
                    String id = fqcn + "#" + method.getName();
                    int count = invocations(pkg, scope, method, id);
                    if (count == 0) continue;
                    if (descendants.contains(method.getName().toString()) || cases.containsKey(id) || excluded.containsKey(id))
                        throw new IllegalArgumentException("Review overridden or overloaded test " + id);
                    if (EXCLUDE.containsKey(id)) excluded.put(id, EXCLUDE.get(id));
                    else cases.put(id, count);
                }
                for (var member : declaring.getMembers())
                    if (member instanceof MethodTree method) descendants.add(method.getName().toString());
            }
        }

        Plan build() {
            for (var entry : types.entrySet()) {
                ClassTree type = entry.getValue();
                if (type.getModifiers().getFlags().contains(Modifier.ABSTRACT)) continue;
                String name = type.getSimpleName().toString();
                if (name.endsWith("IT") && !name.startsWith("Test")) continue;
                boolean standard = name.startsWith("Test") || name.endsWith("Test")
                        || name.endsWith("Tests") || name.endsWith("TestCase");
                String fqcn = entry.getKey();
                if (!standard) {
                    for (var member : type.getMembers())
                        if (member instanceof MethodTree m && m.getModifiers().getAnnotations().stream()
                                .anyMatch(a -> annotation(a).endsWith("Test")))
                            throw new IllegalArgumentException("Review non-default test " + fqcn);
                    continue;
                }
                if (name.endsWith("IT")) throw new IllegalArgumentException("Ambiguous integration test " + fqcn);
                int before = cases.size() + excluded.size() + missingCounts.size();
                collect(fqcn.substring(0, fqcn.lastIndexOf('.') + 1), fqcn, type, List.of());
                if (cases.size() + excluded.size() + missingCounts.size() == before)
                    throw new IllegalArgumentException("No recognized tests in " + fqcn);
            }
            if (!missingCounts.isEmpty())
                throw new IllegalArgumentException("Use --counts FILE with reviewed @MethodSource counts for " + missingCounts);
            if (!counts.isEmpty()) throw new IllegalArgumentException("Unused invocation counts " + counts.keySet());
            if (cases.isEmpty()) throw new IllegalArgumentException("No tests selected");
            return new Plan(cases, excluded);
        }
    }

    static Plan plan(Path sources) throws IOException {
        return plan(sources, Map.of());
    }

    static Plan plan(Path sources, Map<String, Integer> counts) throws IOException {
        var discovery = new Discovery(counts);
        var javac = ToolProvider.getSystemJavaCompiler();
        try (var paths = Files.walk(sources);
             var manager = javac.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var files = paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            var parser = (JavacTask) javac.getTask(null, manager, null, List.of("-proc:none"), null,
                    manager.getJavaFileObjectsFromPaths(files));
            for (var unit : parser.parse()) {
                String pkg = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
                for (var decl : unit.getTypeDecls()) {
                    if (!(decl instanceof ClassTree type)) continue;
                    String key = pkg + type.getSimpleName();
                    if (discovery.types.putIfAbsent(key, type) != null)
                        throw new IllegalArgumentException("Duplicate type " + key);
                }
            }
        }
        return discovery.build();
    }

    static Map<String, Integer> parseCounts(String contents) {
        var counts = new TreeMap<String, Integer>();
        for (String raw : contents.lines().toList()) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            int equals = line.indexOf('=');
            if (equals <= 0 || !line.substring(equals + 1).matches("[1-9][0-9]*"))
                throw new IllegalArgumentException("Invalid @MethodSource count " + line);
            String id = line.substring(0, equals);
            if (counts.putIfAbsent(id, Integer.parseInt(line.substring(equals + 1))) != null)
                throw new IllegalArgumentException("Duplicate @MethodSource count " + id);
        }
        return counts;
    }

    private static String digest(Plan plan, String counts) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        md.update(plan.selector().getBytes(StandardCharsets.UTF_8));
        if (counts != null) md.update(("\0--counts\0" + counts + "\0").getBytes(StandardCharsets.UTF_8));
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
        Path manifest = null;
        if (args.length >= 2 && args[0].equals("--counts")) {
            manifest = Path.of(args[1]);
            args = Arrays.copyOfRange(args, 2, args.length);
        }
        if (args.length != 0 && !((args.length == 2 || args.length == 4 && args[2].equals("-s"))
                && args[0].equals("--run"))) {
            throw new IllegalArgumentException("Usage: java scripts/OfflineSurefire.java [--counts FILE] [--run DIGEST [-s settings.xml]]");
        }
        String contents = manifest == null ? null : Files.readString(manifest);
        var counts = contents == null ? Map.<String, Integer>of() : parseCounts(contents);
        var plan = plan(Path.of("src/test/java"), counts);
        var digest = digest(plan, contents);
        counts.forEach((method, count) -> System.out.println("declared @MethodSource " + method + " x" + count));
        plan.cases().forEach((method, count) -> System.out.println("include " + method + " x" + count));
        plan.excluded().forEach((method, reason) -> System.out.println("exclude " + method + " " + reason));
        System.out.printf("Selected %d methods, %d invocations, %d excluded methods, digest=%s%n",
                plan.cases().size(), plan.expected(),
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
        var process = new ProcessBuilder(command).redirectErrorStream(true);
        var env = process.environment();
        env.keySet().retainAll(Set.of("HOME", "USER", "LANG", "LC_ALL", "PATH", "TMPDIR"));
        env.put("JAVA_HOME", System.getProperty("java.home"));
        env.put("MAVEN_SKIP_RC", "true");
        Path reports = Path.of("target/surefire-reports");
        Files.createDirectories(reports);
        System.out.println("Reports " + reports + "/TEST-*-" + suffix + ".xml");
        var child = process.start();
        String summary = "";
        try (var output = child.inputReader(StandardCharsets.UTF_8)) {
            for (String line; (line = output.readLine()) != null; ) {
                System.out.println(line);
                if (Audit.SUMMARY.matcher(line).matches()) summary = line;
            }
        }
        int status = child.waitFor();
        var audit = plan.audit(reports, suffix);
        System.out.println("Maven exit=" + status + " " + audit);
        if (!digest.equals(digest(plan, manifest == null ? null : Files.readString(manifest))))
            throw new IllegalStateException("Input changed during the run");
        if (!audit.matchesSummary(summary)) throw new IllegalStateException("Missing or inconsistent Maven totals: " + summary);
        if (status != 0 || !audit.ok()) System.exit(1);
    }
}
