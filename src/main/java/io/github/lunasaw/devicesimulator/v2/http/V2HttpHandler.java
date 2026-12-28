package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Full /sim/v2/* HTTP pipeline: security -> route -> strict JSON -> schema validation -> dispatch -> DS2Error. */
public final class V2HttpHandler {
    private static final int DEFAULT_MAX_BODY = 1024 * 1024; // 1 MiB
    private static final int STAGE_FILE_MAX_BODY = 24 * 1024 * 1024; // 24 MiB JSON wrapper

    private final V2Router router;
    private final OpenApiCatalog catalog;
    private final OpenApiSchemaValidator validator;
    private final SecurityGuard security;
    private final String runId;

    public V2HttpHandler(V2Router router, OpenApiCatalog catalog, String runId,
                         String token, String pageToken, boolean web) {
        this.router = router;
        this.catalog = catalog;
        this.validator = new OpenApiSchemaValidator(catalog);
        this.security = new SecurityGuard(runId, token, pageToken, web);
        this.runId = runId;
    }

    public void handle(HttpExchange exchange, int port) throws IOException {
        handle(exchange, port, false);
    }

    /** The optional local baseline uses the same authenticated LAN page as /sim/v2. */
    public boolean acceptsLanPageRequest(HttpExchange exchange, int port) {
        try {
            security.checkLanOriginAndAuth(exchange, port);
            return true;
        } catch (V2Exception denied) {
            return false;
        }
    }

    public void handleLanPage(HttpExchange exchange, int port) throws IOException {
        handle(exchange, port, true);
    }

    private void handle(HttpExchange exchange, int port, boolean lanPage) throws IOException {
        Headers respHeaders = exchange.getResponseHeaders();
        respHeaders.set("Cache-Control", "no-store");
        respHeaders.set("X-Content-Type-Options", "nosniff");
        respHeaders.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");

        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        String rawPath = exchange.getRequestURI().getRawPath();
        String suppliedIdem = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        String fallbackRequestId = (!"GET".equals(method) && suppliedIdem != null && !suppliedIdem.isBlank())
                ? suppliedIdem : "err-" + UUID.randomUUID().toString().substring(0, 12);

        try {
            if (lanPage) security.checkLanOriginAndAuth(exchange, port);
            else security.checkLocalOriginAndAuth(exchange, port);
            boolean isInstanceGet = "GET".equals(method) && "/sim/v2/instance".equals(rawPath);
            security.checkRunId(exchange, !isInstanceGet);

            V2Router.Match match = router.match(method, rawPath);
            if (match == null) {
                throw V2Exception.notFound("未找到接口路径: " + rawPath);
            }
            if (!match.methodAllowed()) {
                throw V2Exception.invalidMethod("接口不支持 HTTP 方法 " + method);
            }
            OpenApiCatalog.OpDef op = match.op();
            V2Router.EndpointHandler handler = router.handler(op.operationId());
            if (handler == null) {
                throw V2Exception.unprocessable("UNSUPPORTED", "操作尚未启用: " + op.operationId(), "检查当前实例支持的操作列表");
            }

            // Decode path params & validate against schema
            Map<String, String> pathParams = new LinkedHashMap<>();
            for (var e : match.pathParams().entrySet()) {
                String decoded = URLDecoder.decode(e.getValue(), StandardCharsets.UTF_8);
                validateParam(op.pathParams().get(e.getKey()), decoded, "/" + e.getKey());
                pathParams.put(e.getKey(), decoded);
            }

            // Parse & validate query params
            Map<String, String> queryParams = parseQuery(exchange.getRequestURI().getRawQuery(), op);
            for (var e : op.queryParams().entrySet()) {
                if (e.getValue().required() && !queryParams.containsKey(e.getKey())) {
                    throw V2Exception.invalidInput("缺少必填查询参数 " + e.getKey(), "/" + e.getKey());
                }
            }

            // Parse & validate control headers
            Headers reqHeaders = exchange.getRequestHeaders();
            Map<String, String> headersMap = new LinkedHashMap<>();
            for (String hName : List.of("X-DS-Run", "Idempotency-Key", "If-Match", "X-DS-Mode", "X-DS-Plan", "X-DS-Confirm")) {
                String val = reqHeaders.getFirst(hName);
                if (val != null) headersMap.put(hName, val);
            }
            String requestId = fallbackRequestId;
            if (op.writeOp()) {
                if (suppliedIdem == null || suppliedIdem.isBlank()) {
                    throw V2Exception.invalidInput("写操作必须传入 Idempotency-Key", "/Idempotency-Key");
                }
                validateParam(op.headerParams().get("Idempotency-Key"), suppliedIdem, "/Idempotency-Key");
                requestId = suppliedIdem;
            }
            String ifMatch = headersMap.get("If-Match");
            if (ifMatch != null) {
                if (!ifMatch.matches("^\"[0-9]+\"$")) {
                    throw V2Exception.invalidInput("If-Match 必须为带双引号的整数版本号，如 \"7\"", "/If-Match");
                }
            } else if (op.headerParams().containsKey("If-Match") && op.headerParams().get("If-Match").required()) {
                throw V2Exception.invalidInput("缺少必填请求头 If-Match", "/If-Match");
            }
            String mode = headersMap.get("X-DS-Mode");
            if (mode != null && !Set.of("PREVIEW", "EXECUTE").contains(mode)) {
                throw V2Exception.invalidInput("X-DS-Mode 必须为 PREVIEW 或 EXECUTE", "/X-DS-Mode");
            }
            String planId = headersMap.get("X-DS-Plan");
            String confirmHeader = headersMap.get("X-DS-Confirm");
            if (confirmHeader != null && !"YES".equals(confirmHeader)) {
                throw V2Exception.invalidInput("X-DS-Confirm 仅允许传入 YES", "/X-DS-Confirm");
            }
            boolean confirmed = "YES".equals(confirmHeader);

            // Parse & validate JSON body for non-GET
            ObjectNode body = null;
            if (!"GET".equals(method)) {
                String contentType = reqHeaders.getFirst("Content-Type");
                if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
                    throw V2Exception.unsupportedMedia("Content-Type 必须为 application/json");
                }
                int maxBytes = "stageFile".equals(op.operationId()) ? STAGE_FILE_MAX_BODY : DEFAULT_MAX_BODY;
                byte[] rawBody = exchange.getRequestBody().readNBytes(maxBytes + 1);
                body = StrictJson.parseRequestObject(rawBody, maxBytes);
                if (op.requestBodySchema() != null) {
                    validator.validateOrThrow(op.requestBodySchema(), body);
                }
            }

            // Build normalized path + sorted query string for fingerprinting
            String normPathQuery = buildNormalizedPathAndQuery(rawPath, queryParams);

            V2Router.RequestContext ctx = new V2Router.RequestContext(
                    op, method, rawPath, normPathQuery,
                    Collections.unmodifiableMap(pathParams),
                    Collections.unmodifiableMap(queryParams),
                    Collections.unmodifiableMap(headersMap),
                    body, runId, requestId, ifMatch, mode, planId, confirmed);

            io.github.lunasaw.devicesimulator.v2.engine.PlanEngine.setHttpBodyFingerprint(
                    StrictJson.sha256Hex(method + "\n" + rawPath + "\n" + StrictJson.canonical(body)));
            V2Router.Response response = handler.handle(ctx);
            respHeaders.set("Content-Type", response.contentType());
            for (var h : response.headers().entrySet()) {
                respHeaders.set(h.getKey(), h.getValue());
            }
            byte[] out = response.body();
            exchange.sendResponseHeaders(response.status(), out.length);
            exchange.getResponseBody().write(out);
        } catch (V2Exception ex) {
            sendError(exchange, ex, fallbackRequestId);
        } catch (RuntimeException ex) {
            sendError(exchange, V2Exception.internal("内部处理错误: " + ex.getClass().getSimpleName()), fallbackRequestId);
        } finally {
            io.github.lunasaw.devicesimulator.v2.engine.PlanEngine.clearHttpBodyFingerprint();
            exchange.close();
        }
    }

    private void sendError(HttpExchange exchange, V2Exception ex, String requestId) throws IOException {
        ObjectNode body = ex.toErrorBody(runId, requestId, StrictJson.nowUtc());
        byte[] bytes = StrictJson.toBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(ex.httpStatus, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private Map<String, String> parseQuery(String rawQuery, OpenApiCatalog.OpDef op) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return out;
        for (String item : rawQuery.split("&", -1)) {
            if (item.isEmpty()) throw V2Exception.invalidInput("空查询参数项", "/");
            String[] pair = item.split("=", 2);
            if (pair.length != 2) throw V2Exception.invalidInput("查询参数必须为 key=value 格式", "/" + pair[0]);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String val = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            if (out.containsKey(key)) {
                throw V2Exception.invalidInput("重复的查询参数: " + key, "/" + key);
            }
            OpenApiCatalog.ParamDef def = op.queryParams().get(key);
            if (def == null) {
                throw V2Exception.invalidInput("未知查询参数: " + key, "/" + key);
            }
            validateParam(def, val, "/" + key);
            out.put(key, val);
        }
        return out;
    }

    private void validateParam(OpenApiCatalog.ParamDef def, String rawVal, String pointer) {
        if (def == null || def.schema() == null || def.schema().isMissingNode()) return;
        JsonNode schema = catalog.resolveRef(def.schema());
        String type = schema.path("type").asText("string");
        JsonNode typed;
        try {
            typed = switch (type) {
                case "integer" -> {
                    if (!rawVal.matches("-?[0-9]+")) throw new NumberFormatException();
                    yield StrictJson.MAPPER.getNodeFactory().numberNode(Long.parseLong(rawVal));
                }
                case "number" -> {
                    double d = Double.parseDouble(rawVal);
                    if (!Double.isFinite(d)) throw new NumberFormatException();
                    yield StrictJson.MAPPER.getNodeFactory().numberNode(d);
                }
                case "boolean" -> {
                    if (!"true".equals(rawVal) && !"false".equals(rawVal)) {
                        throw V2Exception.invalidInput("布尔参数必须为 true 或 false", pointer);
                    }
                    yield StrictJson.MAPPER.getNodeFactory().booleanNode(Boolean.parseBoolean(rawVal));
                }
                default -> StrictJson.MAPPER.getNodeFactory().textNode(rawVal);
            };
        } catch (NumberFormatException e) {
            throw V2Exception.invalidInput("参数数值格式无效: " + rawVal, pointer);
        }
        validator.validateOrThrow(schema, typed);
    }

    private static String buildNormalizedPathAndQuery(String rawPath, Map<String, String> query) {
        if (query.isEmpty()) return rawPath;
        TreeMap<String, String> sorted = new TreeMap<>(query);
        StringBuilder sb = new StringBuilder(rawPath).append('?');
        boolean first = true;
        for (var e : sorted.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }
}
