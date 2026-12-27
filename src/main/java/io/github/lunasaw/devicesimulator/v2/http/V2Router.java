package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Normalized DS2 request context and structured response types. */
public final class V2Router {
    public record RequestContext(
            OpenApiCatalog.OpDef op,
            String method,
            String rawPath,
            String normalizedPathAndQuery,
            Map<String, String> pathParams,
            Map<String, String> queryParams,
            Map<String, String> headers,
            ObjectNode body,
            String runId,
            String requestId,
            String ifMatch,
            String mode,
            String planId,
            boolean confirmed
    ) {
        public String pathParam(String name) { return pathParams.get(name); }
        public String query(String name) { return queryParams.get(name); }
        public int queryInt(String name, int defaultVal) {
            String v = queryParams.get(name);
            return v == null ? defaultVal : Integer.parseInt(v);
        }
        public long queryLong(String name, long defaultVal) {
            String v = queryParams.get(name);
            return v == null ? defaultVal : Long.parseLong(v);
        }
        public Boolean queryBool(String name) {
            String v = queryParams.get(name);
            return v == null ? null : Boolean.parseBoolean(v);
        }
        public boolean isPreview() { return "PREVIEW".equals(mode); }
        public boolean isExecute() { return "EXECUTE".equals(mode); }
        public Long ifMatchRevision() {
            if (ifMatch == null || ifMatch.isEmpty()) return null;
            String unquoted = ifMatch.startsWith("\"") && ifMatch.endsWith("\"")
                    ? ifMatch.substring(1, ifMatch.length() - 1) : ifMatch;
            return Long.parseLong(unquoted);
        }
        public String filterHash() {
            var sorted = new java.util.TreeMap<>(queryParams);
            sorted.remove("cursor");
            sorted.remove("limit");
            return StrictJson.sha256Hex(rawPath + "?" + sorted);
        }
        public String requestFingerprint() {
            return StrictJson.sha256Hex(String.join("\n",
                    method,
                    normalizedPathAndQuery,
                    body == null ? "" : StrictJson.canonical(body),
                    ifMatch == null ? "" : ifMatch,
                    planId == null ? "" : planId,
                    mode == null ? "" : mode,
                    Boolean.toString(confirmed)));
        }
    }

    public record Response(int status, String contentType, byte[] body, Map<String, String> headers) {
        public static Response json(int status, JsonNode node) {
            return new Response(status, "application/json; charset=utf-8", StrictJson.toBytes(Redaction.clean(node)), Map.of());
        }
        public static Response ok(JsonNode node) { return json(200, node); }
        public static Response accepted(JsonNode node) { return json(202, node); }
        public static Response binary(int status, String contentType, byte[] data, Map<String, String> headers) {
            return new Response(status, contentType, data, headers == null ? Map.of() : headers);
        }
    }

    @FunctionalInterface
    public interface EndpointHandler {
        Response handle(RequestContext ctx);
    }

    @FunctionalInterface
    public interface JsonEndpointHandler {
        JsonNode handle(RequestContext ctx);
    }

    private final OpenApiCatalog catalog;
    private final Map<String, EndpointHandler> handlers = new LinkedHashMap<>();

    public V2Router(OpenApiCatalog catalog) {
        this.catalog = catalog;
    }

    public void register(String operationId, JsonEndpointHandler handler) {
        OpenApiCatalog.OpDef op = catalog.operation(operationId);
        if (op == null) throw new IllegalArgumentException("Unknown operationId: " + operationId);
        int defaultStatus = op.responseSchemas().containsKey(202) && !op.supportsPreview() ? 202 : 200;
        handlers.put(operationId, ctx -> {
            JsonNode out = handler.handle(ctx);
            int status = (op.writeOp() && !ctx.isPreview() && out != null && out.has("operationId") && out.has("replayed"))
                    ? 202 : defaultStatus;
            return Response.json(status, out);
        });
    }

    public void registerRaw(String operationId, EndpointHandler handler) {
        if (catalog.operation(operationId) == null) throw new IllegalArgumentException("Unknown operationId: " + operationId);
        handlers.put(operationId, handler);
    }

    public EndpointHandler handler(String operationId) {
        return handlers.get(operationId);
    }

    public Map<String, EndpointHandler> registered() {
        return Collections.unmodifiableMap(handlers);
    }

    public record Match(OpenApiCatalog.OpDef op, Map<String, String> pathParams, boolean methodAllowed) {}

    public Match match(String method, String rawPath) {
        OpenApiCatalog.OpDef pathMatchedOtherMethod = null;
        for (OpenApiCatalog.OpDef op : catalog.orderedOperations()) {
            Map<String, String> params = op.matchPath(rawPath);
            if (params != null) {
                if (op.method().equals(method)) {
                    return new Match(op, params, true);
                }
                if (pathMatchedOtherMethod == null) pathMatchedOtherMethod = op;
            }
        }
        if (pathMatchedOtherMethod != null) {
            return new Match(pathMatchedOtherMethod, Map.of(), false);
        }
        return null;
    }
}
