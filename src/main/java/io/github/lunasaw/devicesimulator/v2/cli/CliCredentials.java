package io.github.lunasaw.devicesimulator.v2.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.OpenApiCatalog;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Per invocation only. Keep aliases, readiness flags and ONVIF profile tokens usable. */
final class CliCredentials {
    private static final String REDACTED = "[redacted]";
    private static final String SECRET_NAME =
            "(?i)(?:password|passwd|pwd|secret|token|authorization|authenticate|cookie|api[-_]?key|credential|密码|口令)";
    private static final Pattern SECRET_KEY = Pattern.compile(SECRET_NAME + "$");
    private static final Pattern SENSITIVE_TEXT = Pattern.compile(SECRET_NAME
            + "[\\\\\"'\\s]*[:=：>]|\\b(?:bearer|basic|digest)\\s+\\S+"
            + "|//[^/\\s]*@|\\bsips?:[^@\\s]+:[^@\\s]+@|://\\S*[?#]");
    private static final Set<String> FIELD_VALUES = Set.of("value", "before", "after");
    private static final Set<String> CONTRACT_FIELDS = contractFields();
    private final List<Pattern> secrets = new ArrayList<>();

    private static Set<String> contractFields() {
        Set<String> names = new HashSet<>();
        OpenApiCatalog.load().root().path("components").path("schemas").findValues("properties")
                .forEach(properties -> properties.fieldNames().forEachRemaining(names::add));
        return Set.copyOf(names);
    }

    void remember(String value) {
        if (value == null || value.isBlank()) return;
        // Match short inputs only as discrete values. A one-character password must not erase "state" or IDs.
        String literal = Pattern.quote(value);
        secrets.add(Pattern.compile(value.length() < 5 ? "(?<![a-zA-Z0-9])" + literal + "(?![a-zA-Z0-9])" : literal));
    }

    private static boolean secretKey(String key) {
        String leaf = key.substring(key.lastIndexOf('/') + 1);
        return !leaf.equalsIgnoreCase("profileToken") && !leaf.equalsIgnoreCase("clearPassword")
                && SECRET_KEY.matcher(leaf).find();
    }

    boolean sensitiveText(String text) {
        if (containsCredentials(text)) return true;
        if (!text.contains("%")) return false;
        try {
            return containsCredentials(URLDecoder.decode(text, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException invalidEncoding) {
            // Keep ordinary percentages in diagnostics, suppress malformed encoded URLs.
            return text.contains("://") || text.toLowerCase(Locale.ROOT).contains("%3a");
        }
    }

    private boolean containsCredentials(String text) {
        if (SENSITIVE_TEXT.matcher(text).find()) return true;
        for (Pattern secret : secrets) {
            if (secret.matcher(text).find()) return true;
        }
        return false;
    }

    // Only the write-only password belongs in a request. No headers, signed URLs or credentials in notes.
    void checkInput(JsonNode node, boolean privateInput) {
        if (node.isTextual() && sensitiveText(node.textValue())) {
            throw new V2Cli.CliArgError("请求中不能携带认证头、带密地址或凭据文本");
        }
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                if ("password".equals(key) && privateInput) {
                    remember(entry.getValue().textValue());
                } else if (secretKey(key)) {
                    throw new V2Cli.CliArgError("口令只能通过 --body - 或私有文件 --body @file 输入");
                } else {
                    checkInput(entry.getValue(), privateInput);
                }
            });
        } else if (node.isArray()) {
            node.forEach(item -> checkInput(item, privateInput));
        }
    }

    /** Filter parsed values at the final output boundary, including errors, waits, changes and evidence. */
    void redact(JsonNode node) {
        if (node instanceof ObjectNode object) {
            boolean sensitiveField = secretKey(object.path("key").asText()) || secretKey(object.path("path").asText())
                    || secretKey(object.path("name").asText());
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (secretKey(key) || (!CONTRACT_FIELDS.contains(key) && sensitiveText(key))) {
                    fields.remove();
                } else if ((sensitiveField && FIELD_VALUES.contains(key))
                        || (value.isTextual() && sensitiveText(value.textValue()))) {
                    if (key.toLowerCase(Locale.ROOT).endsWith("url") || "uri".equals(key)) fields.remove();
                    else object.put(key, REDACTED);
                } else {
                    redact(value);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode value = array.get(i);
                if (value.isTextual() && sensitiveText(value.textValue())) array.set(i, array.textNode(REDACTED));
                else redact(value);
            }
        }
    }
}
