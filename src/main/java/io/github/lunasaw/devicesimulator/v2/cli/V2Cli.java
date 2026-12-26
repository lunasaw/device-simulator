package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiSchemaValidator;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Full OpenAPI-driven `sim v2` CLI supporting all 138 DS2 operations, `wait`, streaming `--output`, and exit codes 0/2/3/4/5/6/7. */
public final class V2Cli {
    private static final Set<String> BOOLEAN_FLAGS = Set.of("json", "preview", "execute", "confirm", "async");
    private static final Set<String> TERMINAL_OP_STATES = Set.of("SUCCEEDED", "FAILED", "PARTIAL", "CANCELLED", "UNCONFIRMED");
    private static final Set<String> STOP_OR_RECOVER_ACTIONS = Set.of("stopSession", "stopTask", "recoverFault", "restore", "resetDemo", "deleteScene");

    private final PrintStream stdout;
    private final PrintStream stderr;
    private final InputStream stdin;
    private final OpenApiCatalog catalog;
    private final CliCredentials credentials = new CliCredentials();

    private V2Cli(PrintStream stdout, PrintStream stderr, InputStream stdin) {
        this.stdout = stdout;
        this.stderr = stderr;
        this.stdin = stdin;
        this.catalog = OpenApiCatalog.load();
    }

    public static int execute(String[] args) {
        return execute(args, System.out, System.err, System.in);
    }

    public static int execute(String[] args, PrintStream stdout, PrintStream stderr, InputStream stdin) {
        return new V2Cli(stdout, stderr, stdin).run(args);
    }

    private int run(String[] args) {
        if (args == null || args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
            stdout.println(StrictJson.obj()
                    .put("contractVersion", catalog.contractVersion())
                    .put("operations", catalog.operations().size())
                    .put("usage", "sim v2 <operationId|wait> --instance <file> --json [options]")
                    .put("body", "口令仅通过 --body - 或私有文件 --body @file 输入，禁止写入命令行"));
            return 0;
        }
        String action = args[0];
        Map<String, String> opts;
        try {
            opts = parseArgs(args);
        } catch (CliArgError e) {
            printLocalError(2, e.getMessage());
            return 2;
        }

        boolean compactJson = opts.remove("json") != null;
        String instancePath = opts.remove("instance");
        if (instancePath == null || instancePath.isBlank()) {
            printLocalError(2, "缺少必填选项 --instance");
            return 2;
        }

        Properties inst;
        try {
            inst = loadInstance(Path.of(instancePath));
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException e) {
            printLocalError(3, "实例不可达");
            return 3;
        }

        String baseUrl = "http://127.0.0.1:" + inst.getProperty("port");
        String token = inst.getProperty("token");
        credentials.remember(token);
        String runId = inst.getProperty("runId");
        HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

        try {
            for (var option : opts.entrySet()) {
                if (!"body".equals(option.getKey()) && credentials.sensitiveText(option.getValue())) {
                    throw new CliArgError("选项值不允许携带凭据");
                }
            }
            if ("wait".equals(action)) {
                return runWait(client, baseUrl, token, runId, opts, compactJson);
            }
            OpenApiCatalog.OpDef op = catalog.operation(action);
            if (op == null) {
                printLocalError(2, "未知 v2 操作，请检查操作名");
                return 2;
            }
            return runOperation(client, baseUrl, token, runId, op, opts, compactJson);
        } catch (CliArgError e) {
            printLocalError(2, e.getMessage());
            return 2;
        } catch (IllegalArgumentException e) {
            printLocalError(2, "参数格式无效，请检查请求标识和选项");
            return 2;
        } catch (HttpTimeoutException e) {
            printLocalError(5, "请求或等待超时");
            return 5;
        } catch (IOException e) {
            printLocalError(3, "实例不可达");
            return 3;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            printLocalError(5, "等待被中断");
            return 5;
        }
    }

    private int runOperation(HttpClient client, String baseUrl, String token, String runId,
                             OpenApiCatalog.OpDef op, Map<String, String> opts, boolean compactJson)
            throws IOException, InterruptedException {
        boolean preview = opts.remove("preview") != null;
        boolean execute = opts.remove("execute") != null;
        boolean confirm = opts.remove("confirm") != null;
        boolean async = opts.remove("async") != null;
        String revision = opts.remove("revision");
        String bodyArg = opts.remove("body");
        String outputArg = opts.remove("output");
        long timeoutMs = opts.containsKey("timeout") ? parseDurationMs(opts.remove("timeout")) : 30_000L;

        // Sending PREVIEW to an ordinary write handler would execute the action.
        if (preview && !op.supportsPreview()) throw new CliArgError("此操作不支持 --preview");
        if (preview && execute) throw new CliArgError("--preview 与 --execute 互斥");
        if (preview && confirm) throw new CliArgError("--preview 不能与 --confirm 同时使用");
        if (preview && async) throw new CliArgError("--preview 不能与 --async 同时使用");

        String lookupKey = opts.get("requestId");
        // Resolve path params
        String resolvedPath = op.pathTemplate();
        for (String pName : op.pathParamNames()) {
            String val = opts.remove(pName);
            if (val == null || val.isBlank()) throw new CliArgError("缺少路径参数 --" + pName);
            resolvedPath = resolvedPath.replace("{" + pName + "}", URLEncoder.encode(val, StandardCharsets.UTF_8));
        }

        // byRequest and allocations use these names in their paths, not as control headers.
        String requestId = op.writeOp() ? opts.remove("requestId") : null;
        String planId = op.supportsPreview() ? opts.remove("planId") : null;
        if ("GET".equals(op.method()) && bodyArg != null) throw new CliArgError("读取操作不接受 --body");

        // Resolve query params
        StringBuilder qs = new StringBuilder();
        for (var e : op.queryParams().entrySet()) {
            String qName = e.getKey();
            String val = opts.remove(qName);
            if (val == null) {
                if (e.getValue().required()) throw new CliArgError("缺少必填查询参数 --" + qName);
                continue;
            }
            JsonNode qSchema = catalog.resolveRef(e.getValue().schema());
            if ("boolean".equals(qSchema.path("type").asText()) && !"true".equals(val) && !"false".equals(val)) {
                throw new CliArgError("布尔查询参数 --" + qName + " 必须显式传 true 或 false");
            }
            qs.append(qs.isEmpty() ? '?' : '&')
                    .append(URLEncoder.encode(qName, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(val, StandardCharsets.UTF_8));
        }

        if (!opts.isEmpty()) {
            throw new CliArgError("未知选项，请检查操作参数");
        }

        // Streaming binary previewContent requires --output
        if ("previewContent".equals(op.operationId())) {
            if (outputArg == null || outputArg.isBlank()) throw new CliArgError("previewContent 必须指定 --output <file>");
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + resolvedPath + qs))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("X-DS-Token", token)
                    .header("X-DS-Run", runId)
                    .GET().build();
            HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() != 200) {
                JsonNode errNode = readObject(new String(resp.body(), StandardCharsets.UTF_8));
                emit(errNode, compactJson);
                return mapHttpErrorExitCode(resp.statusCode(), errNode);
            }
            String cType = resp.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
            JsonNode formats = catalog.root().path("paths").path(op.pathTemplate()).path("get")
                    .path("responses").path("200").path("content");
            if (!formats.has(cType.toLowerCase(Locale.ROOT))) throw new IOException("非预期的预览格式");
            Path outFile = Path.of(outputArg);
            if (outFile.getParent() != null) Files.createDirectories(outFile.getParent());
            Files.write(outFile, resp.body());
            String previewId = resolvedPath.substring(resolvedPath.indexOf("/previews/") + 10, resolvedPath.lastIndexOf("/content"));
            ObjectNode summary = StrictJson.obj()
                    .put("previewId", previewId)
                    .put("contentType", cType)
                    .put("bytesWritten", resp.body().length);
            emit(summary, compactJson);
            return 0;
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + resolvedPath + qs))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("X-DS-Token", token);
        if (!"instance".equals(op.operationId())) {
            builder.header("X-DS-Run", runId);
        }
        if (requestId != null) builder.header("Idempotency-Key", requestId);
        if (revision != null) {
            if (!revision.matches("[0-9]+")) throw new CliArgError("--revision 必须为非负整数");
            builder.header("If-Match", "\"" + revision + "\"");
        }
        if (preview) builder.header("X-DS-Mode", "PREVIEW");
        else if (execute || (op.supportsPreview() && op.writeOp())) builder.header("X-DS-Mode", "EXECUTE");
        if (planId != null) builder.header("X-DS-Plan", planId);
        if (confirm) builder.header("X-DS-Confirm", "YES");

        if ("GET".equals(op.method())) {
            builder.GET();
        } else {
            String jsonBody = resolveBody(bodyArg);
            builder.header("Content-Type", "application/json");
            builder.method(op.method(), HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        }

        HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode node = readObject(resp.body());

        if (resp.statusCode() >= 400) {
            emit(node, compactJson);
            return mapHttpErrorExitCode(resp.statusCode(), node);
        }
        if ("byRequest".equals(op.operationId()) && !lookupKey.equals(node.path("requestId").textValue())) {
            throw new IOException("请求标识不匹配");
        }
        if (!op.responseSchemas().containsKey(resp.statusCode())
                || (preview && resp.statusCode() != 200)
                || (!preview && op.responseSchemas().containsKey(202) && resp.statusCode() != 202)) {
            throw new IOException("操作返回了非预期状态码");
        }
        if (preview) {
            emit(node, compactJson);
            return node.path("executable").asBoolean(false) ? 0 : 4;
        }
        if (resp.statusCode() == 202) {
            JsonNode receipt = op.responseSchemas().get(202);
            if (receipt == null || !new OpenApiSchemaValidator(catalog).validate(receipt, node).isEmpty()
                    || !op.operationId().equals(node.path("action").textValue())
                    || !runId.equals(node.path("runId").textValue()) || requestId == null
                    || !requestId.equals(node.path("requestId").textValue())) {
                throw new IOException("回执不匹配");
            }
            String opId = node.path("operationId").textValue();
            if (async) {
                int exit = TERMINAL_OP_STATES.contains(node.path("state").textValue()) ? mapTerminalOpExitCode(node) : 7;
                emit(node, compactJson);
                return exit;
            }
            return waitForOperation(client, baseUrl, token, runId, opId, timeoutMs, compactJson, node);
        }
        emit(node, compactJson);
        return 0;
    }

    private int runWait(HttpClient client, String baseUrl, String token, String runId,
                        Map<String, String> opts, boolean compactJson) throws IOException, InterruptedException {
        String targetCond = opts.remove("for");
        if (targetCond == null || targetCond.isBlank()) throw new CliArgError("wait 缺少 --for");
        long timeoutMs = opts.containsKey("timeout") ? parseDurationMs(opts.remove("timeout")) : 30_000L;
        String opId = opts.remove("operationId");
        String sceneId = opts.remove("sceneId");
        String sessionId = opts.remove("sessionId");
        String taskId = opts.remove("taskId");
        if (!opts.isEmpty()) throw new CliArgError("wait 未知选项");

        if (opId != null && sessionId == null && taskId == null && "terminal".equals(targetCond)) {
            return waitForOperation(client, baseUrl, token, runId, opId, timeoutMs, compactJson, null);
        }
        if (sessionId != null && sceneId != null && opId == null && taskId == null) {
            return waitForSession(client, baseUrl, token, runId, sceneId, sessionId, targetCond, timeoutMs, compactJson);
        }
        if (taskId != null && sceneId != null && opId == null && sessionId == null && "terminal".equals(targetCond)) {
            return waitForTask(client, baseUrl, token, runId, sceneId, taskId, timeoutMs, compactJson);
        }
        throw new CliArgError("wait 需要 --operationId，或 --sceneId 加 --sessionId / --taskId");
    }

    private int waitForOperation(HttpClient client, String baseUrl, String token, String runId,
                                 String opId, long timeoutMs, boolean compactJson, JsonNode receipt)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        JsonNode last = null;
        while (true) {
            HttpResponse<String> r = sendGet(client, baseUrl + "/sim/v2/operations/" + URLEncoder.encode(opId, StandardCharsets.UTF_8), token, runId, deadline);
            last = readObject(r.body());
            if (r.statusCode() >= 400) {
                emit(last, compactJson);
                return mapHttpErrorExitCode(r.statusCode(), last);
            }
            if (r.statusCode() != 200 || !opId.equals(last.path("operationId").textValue())
                    || !runId.equals(last.path("runId").textValue())
                    || (receipt != null && (!receipt.get("requestId").equals(last.path("requestId"))
                    || !receipt.get("action").equals(last.path("action"))))) {
                throw new IOException("操作结果与请求或运行代不匹配");
            }
            String state = last.path("state").asText();
            if (TERMINAL_OP_STATES.contains(state)) {
                emit(last, compactJson);
                return mapTerminalOpExitCode(last);
            }
            if (System.nanoTime() >= deadline) {
                emit(last, compactJson);
                return 5;
            }
            Thread.sleep(50);
        }
    }

    private int waitForSession(HttpClient client, String baseUrl, String token, String runId,
                               String sceneId, String sessionId, String cond, long timeoutMs, boolean compactJson)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        String url = baseUrl + "/sim/v2/scenes/" + URLEncoder.encode(sceneId, StandardCharsets.UTF_8)
                + "/sessions/" + URLEncoder.encode(sessionId, StandardCharsets.UTF_8);
        while (true) {
            HttpResponse<String> r = sendGet(client, url, token, runId, deadline);
            JsonNode last = readObject(r.body());
            if (r.statusCode() >= 400) {
                emit(last, compactJson);
                return mapHttpErrorExitCode(r.statusCode(), last);
            }
            if ("RELEASE".equals(cond) && "RELEASED".equals(last.path("state").asText())) {
                emit(last, compactJson);
                return hasCleanupResidual(last.path("cleanup")) ? 6 : 0;
            }
            for (JsonNode st : last.path("stages")) {
                if (cond.equals(st.path("phase").asText())) {
                    String s = st.path("state").asText();
                    if ("SUCCEEDED".equals(s)) { emit(last, compactJson); return 0; }
                    if ("TIMEOUT".equals(s) || "UNCONFIRMED".equals(s)) { emit(last, compactJson); return 5; }
                    if ("FAILED".equals(s)) { emit(last, compactJson); return 4; }
                }
            }
            if (System.nanoTime() >= deadline) {
                emit(last, compactJson);
                return 5;
            }
            Thread.sleep(50);
        }
    }

    private int waitForTask(HttpClient client, String baseUrl, String token, String runId,
                            String sceneId, String taskId, long timeoutMs, boolean compactJson)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        String url = baseUrl + "/sim/v2/scenes/" + URLEncoder.encode(sceneId, StandardCharsets.UTF_8)
                + "/tasks/" + URLEncoder.encode(taskId, StandardCharsets.UTF_8);
        while (true) {
            HttpResponse<String> r = sendGet(client, url, token, runId, deadline);
            JsonNode last = readObject(r.body());
            if (r.statusCode() >= 400) {
                emit(last, compactJson);
                return mapHttpErrorExitCode(r.statusCode(), last);
            }
            String state = last.path("state").asText();
            if (TERMINAL_OP_STATES.contains(state)) {
                emit(last, compactJson);
                if ("SUCCEEDED".equals(state)) return hasCleanupResidual(last.path("cleanup")) ? 6 : 0;
                if ("UNCONFIRMED".equals(state)) return 5;
                return 4;
            }
            if (System.nanoTime() >= deadline) {
                emit(last, compactJson);
                return 5;
            }
            Thread.sleep(50);
        }
    }

    private static HttpResponse<String> sendGet(HttpClient client, String url, String token, String runId, long deadlineNanos)
            throws IOException, InterruptedException {
        long remainMs = Math.max(100, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(remainMs))
                .header("X-DS-Token", token)
                .header("X-DS-Run", runId)
                .GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static int mapHttpErrorExitCode(int status, JsonNode body) {
        String code = body == null ? "" : body.path("error").path("code").asText("");
        if (status == 403 && "INSTANCE_MISMATCH".equals(code)) return 3;
        if (status == 503) return 3;
        if (status == 400 || status == 405 || status == 413 || status == 415 || status == 422) return 2;
        return 4;
    }

    private static int mapTerminalOpExitCode(JsonNode op) {
        String state = op.path("state").asText();
        String action = op.path("action").asText();
        if ("SUCCEEDED".equals(state)) {
            if (STOP_OR_RECOVER_ACTIONS.contains(action) && hasCleanupResidual(op.path("cleanup"))) return 6;
            return 0;
        }
        if ("UNCONFIRMED".equals(state)) return 5;
        String issueCode = op.path("issue").path("code").asText("");
        if ("TIMEOUT".equals(issueCode) || "OBSERVATION_MISSING".equals(issueCode)) return 5;
        if (STOP_OR_RECOVER_ACTIONS.contains(action) &&
                ("RELEASE_PENDING".equals(issueCode) || "RESTORE_FAILED".equals(issueCode) || hasCleanupResidual(op.path("cleanup")))) {
            return 6;
        }
        return 4;
    }

    private static boolean hasCleanupResidual(JsonNode cleanup) {
        if (cleanup == null || cleanup.isMissingNode() || cleanup.isNull()) return false;
        if (cleanup.path("remaining").size() > 0) return true;
        String local = cleanup.path("local").asText("");
        String remote = cleanup.path("remote").asText("");
        String restored = cleanup.path("restored").asText("");
        return "FAILED".equals(local) || "PENDING".equals(local) || "UNCONFIRMED".equals(remote)
                || "FAILED".equals(restored) || "PARTIAL".equals(restored);
    }

    private static JsonNode readObject(String json) throws IOException {
        JsonNode node = StrictJson.MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
        if (node == null || !node.isObject()) throw new IOException("无效 JSON 对象");
        return node;
    }

    private String resolveBody(String bodyArg) {
        if (bodyArg == null) return "{}";
        boolean privateInput = "-".equals(bodyArg);
        String json = bodyArg;
        try {
            if (privateInput) {
                json = readUtf8(stdin);
            } else if (bodyArg.startsWith("@")) {
                Path file = Path.of(bodyArg.substring(1));
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new CliArgError("请使用普通请求文件");
                var permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
                privateInput = PosixFilePermissions.fromString("rw-------").containsAll(permissions);
                try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    json = readUtf8(in);
                }
            }
            credentials.checkInput(readObject(json), privateInput);
            return json;
        } catch (IOException | UnsupportedOperationException e) {
            throw new CliArgError("无法读取请求体，请检查文件权限和 UTF-8 JSON 对象格式");
        }
    }

    private static String readUtf8(InputStream input) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input.readAllBytes())).toString();
    }

    private Map<String, String> parseArgs(String[] args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String raw = args[i];
            if (!raw.startsWith("--") || raw.length() <= 2) {
                throw new CliArgError("期望长选项 --<name>");
            }
            String key = raw.substring(2);
            if (BOOLEAN_FLAGS.contains(key)) {
                if (opts.putIfAbsent(key, "true") != null) throw new CliArgError("请勿重复指定选项");
            } else {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw new CliArgError("选项缺少值，请使用 --<name> <value>");
                }
                if (opts.putIfAbsent(key, args[++i]) != null) throw new CliArgError("请勿重复指定选项");
            }
        }
        return opts;
    }

    private static long parseDurationMs(String raw) {
        if (raw == null || !raw.matches("[0-9]{1,8}(ms|s|m|h)")) {
            throw new CliArgError("无效 --timeout 格式，请指定 ms、s、m 或 h");
        }
        long mult = raw.endsWith("ms") ? 1 : raw.endsWith("s") ? 1000 : raw.endsWith("m") ? 60_000 : 3_600_000;
        long n = Long.parseLong(raw.replaceAll("[a-z]+$", "")) * mult;
        if (n < 1 || n > 3_600_000L) throw new CliArgError("--timeout 必须在 1ms 至 1h 之间");
        return n;
    }

    private static Properties loadInstance(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException("instance file missing");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(file).equals(PosixFilePermissions.fromString("rw-------"))) {
            throw new IOException("instance file requires rw------- permissions");
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) { p.load(in); }
        String port = p.getProperty("port", "");
        if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535
                || !p.getProperty("token", "").matches("[!-~]+") || !p.getProperty("runId", "").matches("[!-~]+")) {
            throw new IOException("invalid instance descriptor");
        }
        return p;
    }

    private void emit(JsonNode node, boolean compact) {
        JsonNode output = node.deepCopy();
        credentials.redact(output);
        stdout.println(compact ? output.toString() : output.toPrettyString());
    }

    private void printLocalError(int code, String message) {
        stdout.println(StrictJson.obj().put("exitCode", code).put("message", message).toString());
    }

    static final class CliArgError extends RuntimeException {
        CliArgError(String msg) { super(msg); }
    }
}
