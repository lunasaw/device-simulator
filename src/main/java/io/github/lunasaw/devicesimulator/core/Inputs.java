package io.github.lunasaw.devicesimulator.core;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.fasterxml.jackson.core.JsonParser;
import java.util.*;

public final class Inputs {
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public static ObjectNode obj() { return JSON.createObjectNode(); }
    static ArrayNode array() { return JSON.createArrayNode(); }

    public static final class Problem extends IllegalArgumentException {
        public final int status;
        public Problem(int status, String reason) { super(reason); this.status=status; }
    }
    public static void require(boolean valid, String reason) { if(!valid) throw new Problem(400, reason); }
    static void conflict(boolean valid, String reason) { if(!valid) throw new Problem(409, reason); }
    static void allowed(boolean valid, String reason) { if(!valid) throw new Problem(422, reason); }
    public static void fields(JsonNode a, String names) {
        require(a != null && a.isObject(), "expected object");
        Set<String> keys = new HashSet<>(Arrays.asList(names.split(" ")));
        a.fields().forEachRemaining(e -> require(keys.contains(e.getKey()) && !e.getValue().isNull(), "unknown or null field"));
    }
    public static String string(JsonNode a, String key) {
        String s=a.path(key).textValue();
        require(s!=null && !s.isBlank() && s.length()<=100 && s.chars().noneMatch(Character::isISOControl), key);
        return s;
    }
    static String id(JsonNode a, String key) {
        String s=string(a,key);
        require(s.matches("[A-Za-z0-9_-]{1,48}"),key);
        return s;
    }
    static String choice(JsonNode a, String key, String... options) {
        String s=string(a,key);
        require(Arrays.asList(options).contains(s),key);
        return s;
    }
    static long number(JsonNode a, String key, long min, long max) {
        JsonNode v=a.path(key);
        require(v.isIntegralNumber() && v.canConvertToLong() && v.longValue()>=min && v.longValue()<=max, key);
        return v.longValue();
    }
    static int integer(JsonNode a,String key,int min,int max,int fallback) {
        return a.has(key)?(int)number(a,key,min,max):fallback;
    }
    static boolean flag(JsonNode a, String key) {
        require(!a.has(key)||a.path(key).isBoolean(),key);
        return a.path(key).asBoolean();
    }
    static ObjectNode find(JsonNode items,String key,String value) {
        for(JsonNode item:items) if(value.equals(item.path(key).asText())) return (ObjectNode)item;
        throw new Problem(404,"unknown "+key);
    }
    private Inputs() {}
}
