package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Output boundary only. Never apply to a command, live configuration or fingerprint input. */
public final class Redaction {
    private static final String MASK = "***";
    private static final Set<String> PRIVATE = Set.of("pass", "pwd", "密码", "口令", "credential", "credentials",
            "cookie", "setcookie", "jsessionid", "wwwauthenticate", "proxyauthenticate", "authenticationinfo",
            "proxyauthenticationinfo", "nonce", "cnonce", "passwordfile", "privatekey");
    private static final Set<String> IDENTIFIERS = Set.of("token", "profileToken", "credentialRef", "sessionId");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,95}");
    private static final Set<String> QUERY_AUTH = Set.of("token", "auth", "key", "sig", "sign", "signature",
            "sessionid", "session", "ticket", "authkey", "accesskey");
    private static final Pattern HEADER = Pattern.compile(
            "(?i)(?<![?&;])\\b(?:(?:proxy-)?(?:authorization|authentication-info)|(?:www|proxy)-authenticate"
                    + "|(?:set-)?cookie|x-ds-token|x-api-key)[ \\t]*[:=][^\\r\\n]*+(?:\\r?\\n[ \\t]++[^\\r\\n]*+)*+");
    private static final Pattern USER_INFO = Pattern.compile(
            "(?i)\\b([a-z][a-z0-9+.-]*+://)[^\\s/?#<>\"']+@");
    private static final Pattern SIP_PASSWORD = Pattern.compile("(?i)\\b(sips?:)[^\\s:@<>]+:[^\\s@<>]*@");
    // Raw evidence may carry opaque credentials in the path or SIP parameters after userinfo.
    private static final Pattern RAW_PRIVATE_URI = Pattern.compile(
            "(?:" + USER_INFO.pattern() + "|" + SIP_PASSWORD.pattern() + ")[^\\s<>\"']*+");
    private static final Pattern WS_PASSWORD = Pattern.compile(
            "(?is)<(?:\\w+:)?(?:password|nonce)\\b[^>]*>.*?(?:</(?:\\w+:)?(?:password|nonce)\\s*>|\\z)");
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?:[?&;]([^=?&#;\\s\"'<>]++)=|(?<![\\w.-])([\\w.-]++|密码|口令)(?:\\\\?[\"'])?[ \\t]*[=:：][ \\t]*)");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bBearer[ \\t]+[^\\s,;\"']+");

    private Redaction() {}

    private static String normalized(String key) {
        return key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "").replace(".", "");
    }

    private static boolean privateKey(String name) {
        String k = normalized(name);
        // token, profileToken, sessionId and credentialRef identify business objects in DS2.
        return PRIVATE.contains(k) || k.endsWith("password") || k.endsWith("passwd") || k.endsWith("secret") || k.endsWith("secretkey")
                || k.endsWith("apikey") || k.endsWith("authorization") || k.endsWith("accesstoken")
                || k.endsWith("refreshtoken") || k.endsWith("authtoken") || k.endsWith("dstoken")
                || k.endsWith("pagetoken") || k.endsWith("bearertoken");
    }

    public static boolean privatePath(String path) {
        if (path == null || path.isEmpty()) return false;
        for (String part : path.split("/")) {
            if (privateKey(part) || "contentBase64".equalsIgnoreCase(part)) return true;
        }
        return false;
    }

    public static ObjectNode clean(ObjectNode source) {
        return (ObjectNode) clean((JsonNode) source);
    }

    /** Detached copy. A DS2Change or DS2Field may describe the secret in a sibling field. */
    public static JsonNode clean(JsonNode source) {
        return clean(source, false);
    }

    private static JsonNode clean(JsonNode source, boolean transport) {
        if (source == null) return null;
        if (source.isArray()) {
            var result = StrictJson.arr();
            source.forEach(item -> result.add(clean(item, transport)));
            return result;
        }
        if (source.isTextual()) return TextNode.valueOf(fieldText(source.textValue()));
        if (!source.isObject()) return source;
        ObjectNode result = StrictJson.obj();
        boolean change = privatePath(source.path("path").asText());
        String label = source.path("key").asText();
        boolean field = privatePath(label) || ((transport || "QUERY".equals(source.path("location").asText()))
                && QUERY_AUTH.contains(normalized(label.replace("/", ""))));
        source.properties().forEach(entry -> {
            String key = entry.getKey();
            if (privateKey(key) || (transport && QUERY_AUTH.contains(normalized(key)))) return;
            if ((field && "value".equals(key)) || (change && ("before".equals(key) || "after".equals(key)))) {
                result.put(key, MASK);
            } else if ("raw".equals(key) && entry.getValue().isTextual()) {
                result.put(key, text(entry.getValue().textValue()));
            } else if (IDENTIFIERS.contains(key) && entry.getValue().isTextual()
                    && ID.matcher(entry.getValue().textValue()).matches()) {
                result.set(key, entry.getValue());
            } else {
                result.set(key, clean(entry.getValue(), "headers".equalsIgnoreCase(key) || "query".equalsIgnoreCase(key)));
            }
        });
        return result;
    }

    /** Sanitize protocol text before truncation. Folded authentication headers count as one line. */
    public static String text(String raw) {
        if (raw != null && raw.indexOf('@') >= 0) raw = RAW_PRIVATE_URI.matcher(raw).replaceAll(MASK);
        return fieldText(raw);
    }

    // Structured address fields retain the endpoint and public query parameters for diagnostics.
    private static String fieldText(String raw) {
        if (raw == null) return "";
        if (raw.indexOf(':') < 0 && raw.indexOf('=') < 0 && raw.indexOf('：') < 0
                && raw.indexOf('<') < 0 && raw.indexOf(' ') < 0) return raw;
        String s = HEADER.matcher(raw).replaceAll(MASK);
        if (s.indexOf('<') >= 0) s = WS_PASSWORD.matcher(s).replaceAll(MASK);
        if (s.indexOf('@') >= 0) {
            s = USER_INFO.matcher(s).replaceAll("$1");
            s = SIP_PASSWORD.matcher(s).replaceAll("$1");
        }
        return assignments(BEARER.matcher(s).replaceAll("Bearer ***"));
    }

    // Quoted values can contain whitespace, delimiters and escaped quotes, including JSON inside a log line.
    private static String assignments(String input) {
        Matcher match = ASSIGNMENT.matcher(input);
        StringBuilder out = new StringBuilder();
        int copied = 0;
        while (match.find()) {
            if (match.start() < copied) continue;
            boolean query = match.group(1) != null;
            String key = query ? queryName(match.group(1)) : match.group(2);
            if (!privateKey(key) && !"token".equalsIgnoreCase(key) && !"sessionId".equalsIgnoreCase(key)
                    && !(query && QUERY_AUTH.contains(normalized(key)))) continue;
            int start = match.end();
            out.append(input, copied, start).append(MASK);
            copied = endOfValue(input, start, query);
        }
        return copied == 0 ? input : out.append(input, copied, input.length()).toString();
    }

    private static String queryName(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidEncoding) {
            return "secret";
        }
    }

    private static int endOfValue(String s, int start, boolean query) {
        if (s.startsWith("{", start) || s.startsWith("[", start)) {
            // Raw diagnostic fragments may be incomplete. Discard the rest of this line for a compound value.
            int newline = s.indexOf('\n', start);
            return newline < 0 ? s.length() : newline;
        }
        if (s.startsWith("\\\"", start)) {
            int end = s.indexOf("\\\"", start + 2);
            return end < 0 ? s.length() : end + 2;
        }
        if (start < s.length() && (s.charAt(start) == '"' || s.charAt(start) == '\'')) {
            for (int i = start + 1; i < s.length(); i++) {
                if (s.charAt(i) == '\\') i++;
                else if (s.charAt(i) == s.charAt(start)) return i + 1;
            }
            return s.length();
        }
        int end = start;
        String delimiters = query ? "&#;\"'<>" : ",;\"'<>";
        while (end < s.length() && !Character.isWhitespace(s.charAt(end)) && delimiters.indexOf(s.charAt(end)) < 0) end++;
        return end;
    }
}
