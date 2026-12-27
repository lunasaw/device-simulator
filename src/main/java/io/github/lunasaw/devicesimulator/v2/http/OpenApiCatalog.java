package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable catalog parsed from the frozen OpenAPI 3.0.3 contract (/v2/openapi.json). */
public final class OpenApiCatalog {
    public record ParamDef(String name, String in, boolean required, JsonNode schema) {}

    public record OpDef(
            String operationId,
            String method,
            String pathTemplate,
            String summary,
            String tag,
            Pattern pathPattern,
            List<String> pathParamNames,
            Map<String, ParamDef> pathParams,
            Map<String, ParamDef> queryParams,
            Map<String, ParamDef> headerParams,
            JsonNode requestBodySchema,
            boolean requestBodyRequired,
            Map<Integer, JsonNode> responseSchemas,
            boolean writeOp,
            boolean supportsPreview,
            boolean requiresConfirmHeader,
            boolean supportsIfMatch
    ) {
        public Map<String, String> matchPath(String rawPath) {
            Matcher m = pathPattern.matcher(rawPath);
            if (!m.matches()) return null;
            Map<String, String> out = new LinkedHashMap<>();
            for (int i = 0; i < pathParamNames.size(); i++) {
                out.put(pathParamNames.get(i), m.group(i + 1));
            }
            return out;
        }
    }

    private static volatile OpenApiCatalog INSTANCE;
    private final JsonNode root;
    private final Map<String, JsonNode> schemas;
    private final Map<String, JsonNode> responses;
    private final Map<String, OpDef> byId;
    private final List<OpDef> ordered;
    private final String contractVersion;

    private OpenApiCatalog(JsonNode root) {
        this.root = root;
        this.contractVersion = root.path("info").path("version").asText("");
        if (contractVersion.isBlank()) throw new IllegalStateException("Missing contract version in /v2/openapi.json");
        Map<String, JsonNode> s = new LinkedHashMap<>();
        root.path("components").path("schemas").fields().forEachRemaining(e -> s.put(e.getKey(), e.getValue()));
        this.schemas = Collections.unmodifiableMap(s);
        Map<String, JsonNode> r = new LinkedHashMap<>();
        root.path("components").path("responses").fields().forEachRemaining(e -> r.put(e.getKey(), e.getValue()));
        this.responses = Collections.unmodifiableMap(r);

        Map<String, OpDef> ops = new LinkedHashMap<>();
        List<OpDef> list = new ArrayList<>();
        root.path("paths").fields().forEachRemaining(pathEntry -> {
            String path = pathEntry.getKey();
            List<String> paramNames = new ArrayList<>();
            Pattern compiled = compilePath(path, paramNames);
            pathEntry.getValue().fields().forEachRemaining(methodEntry -> {
                String method = methodEntry.getKey().toUpperCase(Locale.ROOT);
                JsonNode op = methodEntry.getValue();
                String opId = op.path("operationId").asText();
                String summary = op.path("summary").asText("");
                String tag = op.path("tags").size() > 0 ? op.path("tags").get(0).asText("") : "";

                Map<String, ParamDef> pParams = new LinkedHashMap<>();
                Map<String, ParamDef> qParams = new LinkedHashMap<>();
                Map<String, ParamDef> hParams = new LinkedHashMap<>();
                for (JsonNode p : op.path("parameters")) {
                    ParamDef pd = new ParamDef(
                            p.path("name").asText(),
                            p.path("in").asText(),
                            p.path("required").asBoolean(false),
                            p.path("schema"));
                    switch (pd.in()) {
                        case "path" -> pParams.put(pd.name(), pd);
                        case "query" -> qParams.put(pd.name(), pd);
                        case "header" -> hParams.put(pd.name(), pd);
                        default -> {}
                    }
                }
                JsonNode rb = op.path("requestBody");
                JsonNode rbSchema = rb.isMissingNode() ? null : rb.path("content").path("application/json").path("schema");
                if (rbSchema != null && rbSchema.isMissingNode()) rbSchema = null;
                boolean rbRequired = rb.path("required").asBoolean(false);

                Map<Integer, JsonNode> respSchemas = new LinkedHashMap<>();
                op.path("responses").fields().forEachRemaining(re -> {
                    int code = Integer.parseInt(re.getKey());
                    JsonNode respObj = re.getValue();
                    if (respObj.has("$ref")) {
                        String refName = respObj.get("$ref").asText().replace("#/components/responses/", "");
                        respObj = this.responses.getOrDefault(refName, respObj);
                    }
                    JsonNode jsonSchema = respObj.path("content").path("application/json").path("schema");
                    if (!jsonSchema.isMissingNode()) {
                        respSchemas.put(code, jsonSchema);
                    }
                });

                boolean writeOp = !"GET".equals(method) && !"extract".equals(opId);
                boolean supportsPreview = hParams.containsKey("X-DS-Mode");
                boolean requiresConfirm = hParams.containsKey("X-DS-Confirm");
                boolean supportsIfMatch = hParams.containsKey("If-Match");

                OpDef def = new OpDef(opId, method, path, summary, tag, compiled,
                        List.copyOf(paramNames),
                        Collections.unmodifiableMap(pParams),
                        Collections.unmodifiableMap(qParams),
                        Collections.unmodifiableMap(hParams),
                        rbSchema, rbRequired,
                        Collections.unmodifiableMap(respSchemas),
                        writeOp, supportsPreview, requiresConfirm, supportsIfMatch);
                ops.put(opId, def);
                list.add(def);
            });
        });
        // Sort so static path segments match before parameterized ones
        list.sort(Comparator.comparingInt((OpDef d) -> d.pathParamNames().size())
                .thenComparing(OpDef::pathTemplate)
                .thenComparing(OpDef::method));
        this.byId = Collections.unmodifiableMap(ops);
        this.ordered = Collections.unmodifiableList(list);
    }

    private static Pattern compilePath(String path, List<String> names) {
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < path.length()) {
            int open = path.indexOf('{', i);
            if (open < 0) {
                regex.append(Pattern.quote(path.substring(i)));
                break;
            }
            if (open > i) regex.append(Pattern.quote(path.substring(i, open)));
            int close = path.indexOf('}', open);
            String name = path.substring(open + 1, close);
            names.add(name);
            regex.append("([^/]+)");
            i = close + 1;
        }
        return Pattern.compile(regex.append('$').toString());
    }

    public static OpenApiCatalog load() {
        OpenApiCatalog cached = INSTANCE;
        if (cached != null) return cached;
        synchronized (OpenApiCatalog.class) {
            if (INSTANCE == null) {
                try (InputStream in = OpenApiCatalog.class.getResourceAsStream("/v2/openapi.json")) {
                    if (in == null) throw new IllegalStateException("Missing classpath resource /v2/openapi.json");
                    INSTANCE = new OpenApiCatalog(StrictJson.MAPPER.readTree(in));
                } catch (IOException e) {
                    throw new IllegalStateException("Failed to load /v2/openapi.json", e);
                }
            }
            return INSTANCE;
        }
    }

    public String contractVersion() { return contractVersion; }
    public JsonNode root() { return root; }
    public Map<String, OpDef> operations() { return byId; }
    public List<OpDef> orderedOperations() { return ordered; }
    public OpDef operation(String operationId) { return byId.get(operationId); }
    public JsonNode schema(String name) { return schemas.get(name); }

    public JsonNode resolveRef(JsonNode schema) {
        JsonNode cur = schema;
        int depth = 0;
        while (cur != null && cur.has("$ref") && depth++ < 32) {
            String ref = cur.get("$ref").asText();
            if (ref.startsWith("#/components/schemas/")) {
                cur = schemas.get(ref.substring("#/components/schemas/".length()));
            } else {
                break;
            }
        }
        return cur;
    }

    public JsonNode responseSchema(String operationId, int statusCode) {
        OpDef op = byId.get(operationId);
        return op == null ? null : op.responseSchemas().get(statusCode);
    }

    public List<String> allOperationIds() {
        return List.copyOf(byId.keySet());
    }
}
