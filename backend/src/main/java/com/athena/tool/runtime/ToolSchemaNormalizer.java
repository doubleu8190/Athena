package com.athena.tool.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * JSON Schema 规范化与安全校验辅助类（禁外链 $ref、检测循环引用、兼容 2020-12 关键字）。
 */
final class ToolSchemaNormalizer {

    private static final int MAX_DEPTH = 32;
    private static final int MAX_PATTERN_LENGTH = 512;

    private static final List<String> REF_KEYS = List.of("$ref", "$dynamicRef", "$recursiveRef");
    private static final String[][] EXCLUSIVE_BOUND_PAIRS = {
            { "exclusiveMinimum", "minimum" },
            { "exclusiveMaximum", "maximum" }
    };
    private static final List<String> SINGLE_SUBSCHEMA_KEYS = List.of(
            "additionalProperties",
            "additionalItems",
            "items",
            "contains",
            "not",
            "if",
            "then",
            "else",
            "propertyNames",
            "unevaluatedProperties",
            "unevaluatedItems",
            "contentSchema");
    private static final List<String> ARRAY_SUBSCHEMA_KEYS = List.of("allOf", "anyOf", "oneOf", "prefixItems", "items");
    private static final List<String> MAP_SUBSCHEMA_KEYS = List.of(
            "properties",
            "patternProperties",
            "$defs",
            "definitions",
            "dependentSchemas",
            "dependencies");

    private ToolSchemaNormalizer() {
    }

    static final class ExternalRefBlockedException extends RuntimeException {
        ExternalRefBlockedException(String ref) {
            super(ref);
        }
    }

    static void normalizeWalk(JsonNode node, JsonNode rawRoot, boolean to202012, int depth) {
        if (depth > MAX_DEPTH || node == null) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                normalizeWalk(child, rawRoot, to202012, depth + 1);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        ObjectNode obj = (ObjectNode) node;
        validateAndSanitizeRefs(obj, rawRoot);
        if (to202012) {
            normalizeDraft202012Keywords(obj);
        }
        sanitizePattern(obj);
        walkSubschemas(obj, rawRoot, to202012, depth + 1);
    }

    private static void validateAndSanitizeRefs(ObjectNode obj, JsonNode rawRoot) {
        for (String refKey : REF_KEYS) {
            JsonNode rn = obj.get(refKey);
            if (rn == null || !rn.isTextual()) {
                continue;
            }
            String ref = rn.asText().trim();
            if (!isLocalRef(ref)) {
                throw new ExternalRefBlockedException(ref);
            }
            if ("$ref".equals(refKey) && isRefCycle(rawRoot, ref)) {
                obj.remove("$ref");
            }
        }
    }

    private static void normalizeDraft202012Keywords(ObjectNode obj) {
        normalizeExclusiveBounds(obj);
        normalizeTupleItems(obj);
        normalizeNullableType(obj);
    }

    private static void normalizeExclusiveBounds(ObjectNode obj) {
        for (String[] pair : EXCLUSIVE_BOUND_PAIRS) {
            JsonNode ex = obj.get(pair[0]);
            if (ex == null || !ex.isBoolean()) {
                continue;
            }
            JsonNode bound = obj.get(pair[1]);
            if (ex.asBoolean() && bound != null && bound.isNumber()) {
                obj.set(pair[0], bound);
                obj.remove(pair[1]);
            } else {
                obj.remove(pair[0]);
            }
        }
    }

    private static void normalizeTupleItems(ObjectNode obj) {
        if (obj.has("items") && obj.get("items").isArray() && !obj.has("prefixItems")) {
            obj.set("prefixItems", obj.remove("items"));
            if (obj.has("additionalItems")) {
                obj.set("items", obj.remove("additionalItems"));
            }
        }
    }

    private static void normalizeNullableType(ObjectNode obj) {
        if (!obj.has("nullable")) {
            return;
        }
        boolean isNullable = obj.remove("nullable").asBoolean(false);
        if (!isNullable || !obj.has("type")) {
            return;
        }
        JsonNode typeNode = obj.get("type");
        if (typeNode.isTextual() && !"null".equals(typeNode.asText())) {
            obj.putArray("type").add(typeNode.asText()).add("null");
        } else if (typeNode.isArray()) {
            ((ArrayNode) typeNode).add("null");
        }
    }

    private static void sanitizePattern(ObjectNode obj) {
        JsonNode patternNode = obj.get("pattern");
        if (patternNode != null && patternNode.isTextual()) {
            String pat = patternNode.asText();
            if (pat.length() > MAX_PATTERN_LENGTH || !isValidRegex(pat)) {
                obj.remove("pattern");
            }
        }
    }

    private static void walkSubschemas(
            ObjectNode obj, JsonNode rawRoot, boolean to202012, int nextDepth) {
        for (String key : SINGLE_SUBSCHEMA_KEYS) {
            JsonNode child = obj.get(key);
            if (child != null && child.isObject()) {
                normalizeWalk(child, rawRoot, to202012, nextDepth);
            }
        }
        for (String key : ARRAY_SUBSCHEMA_KEYS) {
            walkArraySubschema(obj.get(key), rawRoot, to202012, nextDepth);
        }
        for (String key : MAP_SUBSCHEMA_KEYS) {
            walkMapSubschema(obj.get(key), rawRoot, to202012, nextDepth);
        }
    }

    private static void walkArraySubschema(
            JsonNode child, JsonNode rawRoot, boolean to202012, int nextDepth) {
        if (child == null || !child.isArray()) {
            return;
        }
        for (JsonNode item : child) {
            if (item != null && item.isObject()) {
                normalizeWalk(item, rawRoot, to202012, nextDepth);
            }
        }
    }

    private static void walkMapSubschema(
            JsonNode child, JsonNode rawRoot, boolean to202012, int nextDepth) {
        if (child == null || !child.isObject()) {
            return;
        }
        child.fields()
                .forEachRemaining(
                        entry -> {
                            JsonNode value = entry.getValue();
                            if (value != null && value.isObject()) {
                                normalizeWalk(value, rawRoot, to202012, nextDepth);
                            }
                        });
    }

    private static boolean isValidRegex(String pat) {
        try {
            Pattern.compile(pat);
            return true;
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    private static boolean isLocalRef(String ref) {
        return "#".equals(ref) || ref.startsWith("#/");
    }

    private static boolean isRefCycle(JsonNode root, String ref) {
        Set<String> seen = new HashSet<>();
        String cur = ref;
        while (cur != null) {
            if (!seen.add(cur) || "#".equals(cur)) {
                return true;
            }
            JsonNode target = resolveJsonPointer(root, cur.substring(2));
            JsonNode next = target != null && target.isObject() ? target.get("$ref") : null;
            if (next == null || !next.isTextual()) {
                return false;
            }
            cur = next.asText().trim();
            if (!isLocalRef(cur)) {
                return false;
            }
        }
        return false;
    }

    private static JsonNode resolveJsonPointer(JsonNode root, String pointerBody) {
        JsonNode target = root;
        for (String part : pointerBody.split("/", -1)) {
            if (target == null) {
                return null;
            }
            target = target.get(part.replace("~1", "/").replace("~0", "~"));
        }
        return target;
    }
}
