package io.github.lunasaw.devicesimulator.v2.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/** Strict UTF-8 JSON codec: rejects duplicate keys, scalar coercion, malformed UTF-8, and explicit nulls. */
public final class StrictJson {
    public static final ObjectMapper MAPPER = JsonMapper.builder(
                    JsonFactory.builder()
                            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                            .build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, false)
            .build();

    private StrictJson() {}

    public static ObjectNode obj() { return MAPPER.createObjectNode(); }
    public static ArrayNode arr() { return MAPPER.createArrayNode(); }

    public static String nowUtc() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    public static String formatUtc(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    public static String decodeUtf8Strict(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw V2Exception.invalidInput("请求体不是合法 UTF-8 编码", "/");
        }
    }

    public static ObjectNode parseRequestObject(byte[] body, int maxBytes) {
        if (body.length > maxBytes) {
            throw V2Exception.tooLarge("请求体超过上限 " + maxBytes + " 字节");
        }
        String text = decodeUtf8Strict(body);
        if (text.isBlank()) {
            throw V2Exception.invalidInput("请求体不能为空", "/");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (IOException e) {
            String msg = e.getMessage() != null && e.getMessage().contains("Duplicate field")
                    ? "JSON 包含重复键" : "无效 JSON 格式";
            throw V2Exception.invalidInput(msg, "/");
        }
        if (!(root instanceof ObjectNode obj)) {
            throw V2Exception.invalidInput("请求体必须为 JSON 对象", "/");
        }
        rejectNulls(obj, "");
        return obj;
    }

    public static void rejectNulls(JsonNode node, String pointer) {
        if (node.isNull()) {
            throw V2Exception.invalidInput("不允许显式传入 null", pointer.isEmpty() ? "/" : pointer);
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                var e = it.next();
                rejectNulls(e.getValue(), pointer + "/" + escapePointer(e.getKey()));
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                rejectNulls(node.get(i), pointer + "/" + i);
            }
        }
    }

    public static String escapePointer(String segment) {
        return segment.replace("~", "~0").replace("/", "~1");
    }

    /** Canonical JSON string sorting object keys recursively while preserving array element order. */
    public static String canonical(JsonNode node) {
        if (node == null || node.isMissingNode()) return "";
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(e -> sorted.put(e.getKey(), e.getValue()));
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                try {
                    sb.append(MAPPER.writeValueAsString(e.getKey())).append(':').append(canonical(e.getValue()));
                } catch (IOException ex) {
                    throw new IllegalStateException(ex);
                }
            }
            return sb.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonical(node.get(i)));
            }
            return sb.append(']').toString();
        }
        try {
            return MAPPER.writeValueAsString(node);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] toBytes(JsonNode node) {
        try {
            return MAPPER.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
