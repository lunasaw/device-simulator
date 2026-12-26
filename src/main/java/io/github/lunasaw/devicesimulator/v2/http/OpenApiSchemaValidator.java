package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.lunasaw.devicesimulator.v2.Ipv4Literal;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Pure-Java OpenAPI 3.0.3 JSON Schema validator covering all keywords used in DS2 2.0.0-rc.3. */
public final class OpenApiSchemaValidator {
    public record ValidationError(String pointer, String message) {}

    private final OpenApiCatalog catalog;
    private final Map<String, Pattern> regexCache = new ConcurrentHashMap<>();

    public OpenApiSchemaValidator(OpenApiCatalog catalog) {
        this.catalog = catalog;
    }

    public List<ValidationError> validate(JsonNode schemaNode, JsonNode instance) {
        if (schemaNode == null || schemaNode.isMissingNode()) {
            throw new IllegalArgumentException("Schema must not be null or missing");
        }
        List<ValidationError> errors = new ArrayList<>();
        validateNode(schemaNode, instance, "", errors);
        return errors;
    }

    public void validateOrThrow(JsonNode schemaNode, JsonNode instance) {
        List<ValidationError> errors = validate(schemaNode, instance);
        if (!errors.isEmpty()) {
            ValidationError first = errors.get(0);
            String ptr = first.pointer().isEmpty() ? "/" : first.pointer();
            throw V2Exception.invalidInput(first.message(), ptr);
        }
    }

    private void validateNode(JsonNode rawSchema, JsonNode node, String pointer, List<ValidationError> errors) {
        if (rawSchema == null || rawSchema.isMissingNode()) return;
        JsonNode schema = catalog.resolveRef(rawSchema);
        if (schema == null || schema.isMissingNode()) return;

        if (node == null || node.isNull() || node.isMissingNode()) {
            errors.add(new ValidationError(pointer, "字段值不能为空或 null"));
            return;
        }

        if (schema.has("oneOf")) {
            int matched = 0;
            List<ValidationError> bestBranchErrors = null;
            for (JsonNode branch : schema.get("oneOf")) {
                List<ValidationError> branchErrors = new ArrayList<>();
                validateNode(branch, node, pointer, branchErrors);
                if (branchErrors.isEmpty()) {
                    matched++;
                } else if (bestBranchErrors == null || branchErrors.size() < bestBranchErrors.size()) {
                    bestBranchErrors = branchErrors;
                }
            }
            if (matched != 1) {
                if (matched == 0 && bestBranchErrors != null && !bestBranchErrors.isEmpty()) {
                    errors.add(bestBranchErrors.get(0));
                } else {
                    errors.add(new ValidationError(pointer, "输入未能唯一匹配 oneOf 联合定义 (matched=" + matched + ")"));
                }
                return;
            }
        }

        if (schema.has("type")) {
            String expectedType = schema.get("type").asText();
            if (!matchesType(expectedType, node)) {
                errors.add(new ValidationError(pointer, "类型应为 " + expectedType));
                return;
            }
        }

        if (schema.has("enum")) {
            boolean found = false;
            for (JsonNode allowed : schema.get("enum")) {
                if (allowed.equals(node)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                errors.add(new ValidationError(pointer, "值不在允许的枚举范围内"));
                return;
            }
        }

        if (node.isTextual()) {
            String text = node.asText();
            String format = schema.path("format").asText();
            if ("ipv4".equals(format) && !Ipv4Literal.matches(text)) {
                errors.add(new ValidationError(pointer, "地址必须为合法 IPv4"));
                return;
            }
            int length = text.codePointCount(0, text.length());
            if (schema.has("minLength") && length < schema.get("minLength").asInt()) {
                errors.add(new ValidationError(pointer, "字符串长度不能小于 " + schema.get("minLength").asInt()));
            }
            if (schema.has("maxLength") && length > schema.get("maxLength").asInt()) {
                errors.add(new ValidationError(pointer, "字符串长度不能超过 " + schema.get("maxLength").asInt()));
            }
            if (schema.has("pattern")) {
                String pat = schema.get("pattern").asText();
                Pattern p = regexCache.computeIfAbsent(pat, Pattern::compile);
                if (!p.matcher(text).find()) {
                    errors.add(new ValidationError(pointer, "格式不符合正则约束"));
                }
            }
            if ("date-time".equals(format)) {
                if (!text.endsWith("Z")) {
                    errors.add(new ValidationError(pointer, "时间必须为 UTC RFC 3339 Z 格式"));
                } else {
                    try {
                        Instant.parse(text);
                    } catch (DateTimeParseException e) {
                        errors.add(new ValidationError(pointer, "时间格式不合法"));
                    }
                }
            }
        }

        if (node.isNumber()) {
            BigDecimal val = node.decimalValue();
            if (schema.has("minimum")) {
                BigDecimal min = schema.get("minimum").decimalValue();
                boolean excl = schema.path("exclusiveMinimum").asBoolean(false);
                int cmp = val.compareTo(min);
                if (excl ? cmp <= 0 : cmp < 0) {
                    errors.add(new ValidationError(pointer, "数值小于允许下限 " + min));
                }
            }
            if (schema.has("maximum")) {
                BigDecimal max = schema.get("maximum").decimalValue();
                if (val.compareTo(max) > 0) {
                    errors.add(new ValidationError(pointer, "数值大于允许上限 " + max));
                }
            }
        }

        if (node.isArray()) {
            if (schema.has("minItems") && node.size() < schema.get("minItems").asInt()) {
                errors.add(new ValidationError(pointer, "数组元素数量不能少于 " + schema.get("minItems").asInt()));
            }
            if (schema.has("maxItems") && node.size() > schema.get("maxItems").asInt()) {
                errors.add(new ValidationError(pointer, "数组元素数量不能多于 " + schema.get("maxItems").asInt()));
            }
            if (schema.path("uniqueItems").asBoolean(false)) {
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < node.size(); i++) {
                    if (!seen.add(StrictJson.canonical(node.get(i)))) {
                        errors.add(new ValidationError(pointer + "/" + i, "数组包含重复元素"));
                    }
                }
            }
            if (schema.has("items")) {
                JsonNode itemSchema = schema.get("items");
                for (int i = 0; i < node.size(); i++) {
                    validateNode(itemSchema, node.get(i), pointer + "/" + i, errors);
                }
            }
        }

        if (node.isObject()) {
            if (schema.has("minProperties") && node.size() < schema.get("minProperties").asInt()) {
                errors.add(new ValidationError(pointer, "对象至少需要 " + schema.get("minProperties").asInt() + " 个字段"));
            }
            if (schema.has("required")) {
                for (JsonNode req : schema.get("required")) {
                    String key = req.asText();
                    if (!node.has(key)) {
                        errors.add(new ValidationError(pointer + "/" + StrictJson.escapePointer(key), "缺少必填字段 " + key));
                    }
                }
            }
            JsonNode props = schema.path("properties");
            JsonNode addProps = schema.get("additionalProperties");
            boolean allowAdditional = addProps == null || !addProps.isBoolean() || addProps.asBoolean();
            JsonNode addPropsSchema = addProps != null && addProps.isObject() ? addProps : null;

            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                String key = e.getKey();
                String childPtr = pointer + "/" + StrictJson.escapePointer(key);
                if (props.has(key)) {
                    validateNode(props.get(key), e.getValue(), childPtr, errors);
                } else if (addPropsSchema != null) {
                    validateNode(addPropsSchema, e.getValue(), childPtr, errors);
                } else if (!allowAdditional) {
                    errors.add(new ValidationError(childPtr, "不允许未知字段 " + key));
                }
            }
        }
    }

    private static boolean matchesType(String type, JsonNode node) {
        return switch (type) {
            case "object" -> node.isObject();
            case "array" -> node.isArray();
            case "string" -> node.isTextual();
            case "boolean" -> node.isBoolean();
            case "integer" -> node.isIntegralNumber();
            case "number" -> node.isNumber();
            default -> true;
        };
    }
}
