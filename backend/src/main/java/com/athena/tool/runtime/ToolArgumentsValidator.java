package com.athena.tool.runtime;

import com.athena.common.JsonSchemaArgumentsValidator;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonNodePath;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaException;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.PathType;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.stereotype.Component;

/**
 * 工具调用统一 JSON 语法解析与 JSON Schema 参数校验器（基于 networknt json-schema-validator + 自定义
 * ResourceLoader 禁外链 $ref）。
 */
@Component
public class ToolArgumentsValidator implements JsonSchemaArgumentsValidator {

    private static final int MAX_DEPTH = 32;
    private static final int MAX_ERRORS = 10;
    private static final int MAX_PATTERN_LENGTH = 512;
    private static final int MAX_SCHEMA_CACHE_SIZE = 512;
    private static final String EXTERNAL_REF_ERROR = "Schema 包含被禁止的外部 $ref 引用，已拒绝执行";

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final ObjectReader STRICT_READER = JSON_MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {
    };

    private final JsonSchemaFactory schemaFactory;
    private final SchemaValidatorsConfig validatorConfig;
    private final Map<String, CompiledSchema> schemaCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CompiledSchema> eldest) {
                    return size() > MAX_SCHEMA_CACHE_SIZE;
                }
            });

    private record CompiledSchema(JsonSchema schema, String compileError) {
    }

    private static final class ExternalRefBlockedException extends RuntimeException {
        ExternalRefBlockedException(String ref) {
            super(ref);
        }
    }

    public record ValidationResult(
            boolean valid, Map<String, Object> arguments, List<String> errors, String errorMessage) {

        public static ValidationResult ok(Map<String, Object> arguments) {
            return new ValidationResult(true, arguments, List.of(), null);
        }

        public static ValidationResult failed(List<String> errors) {
            List<String> safe = errors != null && !errors.isEmpty() ? List.copyOf(errors) : List.of("参数校验失败");
            return new ValidationResult(false, Map.of(), safe, String.join("; ", safe));
        }
    }

    public ToolArgumentsValidator() {
        this.schemaFactory = JsonSchemaFactory.getInstance(
                SpecVersion.VersionFlag.V202012,
                builder -> builder.schemaLoaders(
                        loaders -> loaders.schemas(
                                iri -> {
                                    throw new ExternalRefBlockedException(iri);
                                })));
        this.validatorConfig = SchemaValidatorsConfig.builder()
                .pathType(PathType.JSON_POINTER)
                .typeLoose(false)
                .failFast(false)
                .build();
    }

    public ValidationResult parseAndValidate(String rawArgumentsJson, Map<String, Object> schemaMap) {
        String normalized = rawArgumentsJson == null ? "" : rawArgumentsJson.trim();
        if (normalized.isEmpty()) {
            return validateMap(Map.of(), schemaMap, "");
        }
        JsonNode root;
        try {
            root = STRICT_READER.readTree(normalized);
        } catch (Exception e) {
            return ValidationResult.failed(List.of("工具参数不是合法的 JSON 对象: " + e.getMessage()));
        }
        if (root == null || !root.isObject()) {
            return ValidationResult.failed(
                    List.of("工具参数根节点必须是 JSON 对象（object），实际为 " + describeJsonType(root)));
        }
        return validateJsonNode(canonicalizeJsonNode(root), schemaMap, "");
    }

    private static JsonNode canonicalizeJsonNode(JsonNode node) {
        if (node == null || node.isNull())
            return JSON_MAPPER.nullNode();
        if (node.isFloatingPointNumber())
            return canonicalDecimal(node.decimalValue());
        if (node.isObject()) {
            ObjectNode out = JSON_MAPPER.createObjectNode();
            node.fields().forEachRemaining(e -> out.set(e.getKey(), canonicalizeJsonNode(e.getValue())));
            return out;
        }
        if (node.isArray()) {
            var arr = JSON_MAPPER.createArrayNode();
            node.forEach(c -> arr.add(canonicalizeJsonNode(c)));
            return arr;
        }
        return node;
    }

    @Override
    public ValidationOutcome validateMapArguments(
            Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix) {
        ValidationResult result = validateMap(arguments, schemaMap, rootPathPrefix);
        return new ValidationOutcome(
                result.valid(), result.arguments(), result.errors(), result.errorMessage());
    }

    public ValidationResult validateMap(
            Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix) {
        List<String> errors = new ArrayList<>();
        JsonNode rootNode = toCanonicalJsonNode(arguments != null ? arguments : Map.of(),
                rootPathPrefix != null ? rootPathPrefix : "", errors);
        if (!errors.isEmpty()) {
            return ValidationResult.failed(errors);
        }
        return validateJsonNode(rootNode, schemaMap, rootPathPrefix);
    }

    private ValidationResult validateJsonNode(
            JsonNode rootNode, Map<String, Object> schemaMap, String rootPathPrefix) {
        Map<String, Object> effectiveSchema = schemaMap != null ? schemaMap : Map.of();
        CompiledSchema compiled = getOrCompileSchema(effectiveSchema);
        if (compiled.compileError() != null) {
            return ValidationResult.failed(List.of(compiled.compileError()));
        }
        try {
            Set<ValidationMessage> rawMessages = compiled.schema().validate(rootNode);
            if (rawMessages != null && !rawMessages.isEmpty()) {
                List<String> errors = new ArrayList<>(Math.min(MAX_ERRORS, rawMessages.size()));
                for (ValidationMessage msg : rawMessages) {
                    if (errors.size() >= MAX_ERRORS)
                        break;
                    errors.add(translateSingleMessage(msg, rootPathPrefix));
                }
                return ValidationResult.failed(errors);
            }
        } catch (ExternalRefBlockedException e) {
            return ValidationResult.failed(List.of(EXTERNAL_REF_ERROR));
        } catch (JsonSchemaException e) {
            return ValidationResult.failed(
                    List.of(containsCause(e, ExternalRefBlockedException.class) ? EXTERNAL_REF_ERROR
                            : "参数校验失败：" + e.getMessage()));
        }
        Map<String, Object> converted = JSON_MAPPER.convertValue(rootNode, MAP_TYPE_REF);
        return ValidationResult.ok(converted != null ? converted : Map.of());
    }

    private CompiledSchema getOrCompileSchema(Map<String, Object> schemaMap) {
        try {
            String key = JSON_MAPPER.writeValueAsString(schemaMap);
            CompiledSchema cached = schemaCache.get(key);
            if (cached != null)
                return cached;
            CompiledSchema compiled = compileSchema(schemaMap);
            schemaCache.put(key, compiled);
            return compiled;
        } catch (Exception e) {
            return compileSchema(schemaMap);
        }
    }

    private CompiledSchema compileSchema(Map<String, Object> schemaMap) {
        try {
            JsonNode raw = JSON_MAPPER.valueToTree(schemaMap);
            JsonNode normalized = raw.deepCopy();
            String meta = raw.path("$schema").asText("");
            normalizeWalk(normalized, raw, meta.isEmpty() || meta.contains("2020-12"), 0);
            return new CompiledSchema(schemaFactory.getSchema(normalized, validatorConfig), null);
        } catch (ExternalRefBlockedException e) {
            return new CompiledSchema(null, EXTERNAL_REF_ERROR);
        } catch (JsonSchemaException e) {
            return new CompiledSchema(
                    null,
                    containsCause(e, ExternalRefBlockedException.class)
                            ? EXTERNAL_REF_ERROR
                            : "工具 Schema 无效：" + e.getMessage());
        }
    }

    private static void normalizeWalk(JsonNode node, JsonNode rawRoot, boolean to202012, int depth) {
        if (depth > MAX_DEPTH || node == null)
            return;
        if (node.isArray()) {
            for (JsonNode child : node)
                normalizeWalk(child, rawRoot, to202012, depth + 1);
            return;
        }
        if (!node.isObject())
            return;
        ObjectNode obj = (ObjectNode) node;
        for (String refKey : List.of("$ref", "$dynamicRef", "$recursiveRef")) {
            JsonNode rn = obj.get(refKey);
            if (rn != null && rn.isTextual()) {
                String ref = rn.asText().trim();
                if (!"#".equals(ref) && !ref.startsWith("#/"))
                    throw new ExternalRefBlockedException(ref);
                if ("$ref".equals(refKey) && isRefCycle(rawRoot, ref))
                    obj.remove("$ref");
            }
        }
        if (to202012) {
            for (String[] pair : new String[][] { { "exclusiveMinimum", "minimum" },
                    { "exclusiveMaximum", "maximum" } }) {
                JsonNode ex = obj.get(pair[0]);
                if (ex != null && ex.isBoolean()) {
                    JsonNode b = obj.get(pair[1]);
                    if (ex.asBoolean() && b != null && b.isNumber()) {
                        obj.set(pair[0], b);
                        obj.remove(pair[1]);
                    } else
                        obj.remove(pair[0]);
                }
            }
            if (obj.has("items") && obj.get("items").isArray() && !obj.has("prefixItems")) {
                obj.set("prefixItems", obj.remove("items"));
                if (obj.has("additionalItems")) {
                    obj.set("items", obj.remove("additionalItems"));
                }
            }
            if (obj.has("nullable")) {
                boolean isNullable = obj.remove("nullable").asBoolean(false);
                if (isNullable && obj.has("type")) {
                    JsonNode t = obj.get("type");
                    if (t.isTextual() && !"null".equals(t.asText())) {
                        obj.putArray("type").add(t.asText()).add("null");
                    } else if (t.isArray()) {
                        ((com.fasterxml.jackson.databind.node.ArrayNode) t).add("null");
                    }
                }
            }
        }
        if (obj.has("pattern") && obj.get("pattern").isTextual()) {
            String pat = obj.get("pattern").asText();
            if (pat.length() > MAX_PATTERN_LENGTH || !isValidRegex(pat))
                obj.remove("pattern");
        }
        for (String key : SINGLE_SUBSCHEMA_KEYS) {
            JsonNode child = obj.get(key);
            if (child != null && child.isObject()) {
                normalizeWalk(child, rawRoot, to202012, depth + 1);
            }
        }
        for (String key : ARRAY_SUBSCHEMA_KEYS) {
            JsonNode child = obj.get(key);
            if (child != null && child.isArray()) {
                for (JsonNode item : child) {
                    if (item != null && item.isObject()) {
                        normalizeWalk(item, rawRoot, to202012, depth + 1);
                    }
                }
            }
        }
        for (String key : MAP_SUBSCHEMA_KEYS) {
            JsonNode child = obj.get(key);
            if (child != null && child.isObject()) {
                child.fields()
                        .forEachRemaining(
                                e -> {
                                    JsonNode v = e.getValue();
                                    if (v != null && v.isObject()) {
                                        normalizeWalk(v, rawRoot, to202012, depth + 1);
                                    }
                                });
            }
        }
    }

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
    private static final List<String> MAP_SUBSCHEMA_KEYS = List.of("properties", "patternProperties", "$defs",
            "definitions", "dependentSchemas", "dependencies");

    private static boolean isValidRegex(String pat) {
        try {
            Pattern.compile(pat);
            return true;
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    private static boolean isRefCycle(JsonNode root, String ref) {
        Set<String> seen = new HashSet<>();
        String cur = ref;
        while (cur != null) {
            if (!seen.add(cur))
                return true;
            if ("#".equals(cur))
                return true;
            JsonNode target = root;
            for (String part : cur.substring(2).split("/", -1)) {
                if (target == null)
                    break;
                target = target.get(part.replace("~1", "/").replace("~0", "~"));
            }
            JsonNode next = target != null && target.isObject() ? target.get("$ref") : null;
            if (next == null || !next.isTextual())
                return false;
            cur = next.asText().trim();
            if (!"#".equals(cur) && !cur.startsWith("#/"))
                return false;
        }
        return false;
    }

    private static JsonNode toCanonicalJsonNode(Object val, String path, List<String> errors) {
        if (val == null)
            return JSON_MAPPER.nullNode();
        if (val instanceof Double d) {
            if (!Double.isFinite(d)) {
                errors.add("参数 \"" + (path.isEmpty() ? "root" : path) + "\" 必须是有限数值");
                return JSON_MAPPER.nullNode();
            }
            return canonicalDecimal(BigDecimal.valueOf(d));
        }
        if (val instanceof Float f) {
            if (!Float.isFinite(f)) {
                errors.add("参数 \"" + (path.isEmpty() ? "root" : path) + "\" 必须是有限数值");
                return JSON_MAPPER.nullNode();
            }
            return canonicalDecimal(BigDecimal.valueOf(f.doubleValue()));
        }
        if (val instanceof BigDecimal bd)
            return canonicalDecimal(bd);
        if (val instanceof BigInteger bi)
            return JSON_MAPPER.getNodeFactory().numberNode(bi);
        if (val instanceof Map<?, ?> map) {
            ObjectNode obj = JSON_MAPPER.createObjectNode();
            map.forEach((k, v) -> obj.set(String.valueOf(k),
                    toCanonicalJsonNode(v, path.isEmpty() ? String.valueOf(k) : path + "." + k, errors)));
            return obj;
        }
        if (val instanceof List<?> list) {
            var arr = JSON_MAPPER.createArrayNode();
            for (int i = 0; i < list.size(); i++)
                arr.add(toCanonicalJsonNode(list.get(i), path + "[" + i + "]", errors));
            return arr;
        }
        return JSON_MAPPER.valueToTree(val);
    }

    private static JsonNode canonicalDecimal(BigDecimal bd) {
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            BigInteger bi = stripped.toBigIntegerExact();
            if (bi.bitLength() < 32)
                return JSON_MAPPER.getNodeFactory().numberNode(bi.intValue());
            if (bi.bitLength() < 64)
                return JSON_MAPPER.getNodeFactory().numberNode(bi.longValue());
            return JSON_MAPPER.getNodeFactory().numberNode(bi);
        }
        return new DecimalNode(stripped);
    }

    private static String translateSingleMessage(ValidationMessage msg, String prefix) {
        String type = msg.getType() != null ? msg.getType() : "";
        JsonNodePath loc = msg.getInstanceLocation();
        String path = formatPath(loc, prefix, null);
        String a0 = arg(msg, 0), a1 = arg(msg, 1);
        return switch (type) {
            case "required" -> "缺少必填参数 \"" + formatPath(loc, prefix, nonEmpty(msg.getProperty(), a0)) + "\"";
            case "dependentRequired" -> "缺少必填参数 \"" + formatPath(loc, prefix, nonEmpty(a0, msg.getProperty())) + "\""
                    + (!a1.isEmpty() ? "（因存在参数 \"" + a1 + "\"）" : "");
            case "additionalProperties", "unevaluatedProperties", "notAllowed" ->
                "包含未声明的额外参数 \"" + formatPath(loc, prefix, nonEmpty(msg.getProperty(), a0)) + "\"";
            case "type", "unionType" -> "参数 \"" + path + "\" 类型不匹配：期望 " + a1 + "，实际为 " + a0;
            case "minLength" -> "参数 \"" + path + "\" 长度不能少于 " + a0 + " 个字符";
            case "maxLength" -> "参数 \"" + path + "\" 长度不能超过 " + a0 + " 个字符";
            case "pattern" -> "参数 \"" + path + "\" 格式不匹配正则表达式: " + a0;
            case "minimum" -> "参数 \"" + path + "\" 不能小于 " + a0;
            case "exclusiveMinimum" -> "参数 \"" + path + "\" 必须大于 " + a0;
            case "maximum" -> "参数 \"" + path + "\" 不能大于 " + a0;
            case "exclusiveMaximum" -> "参数 \"" + path + "\" 必须小于 " + a0;
            case "multipleOf" -> "参数 \"" + path + "\" 必须是 " + a0 + " 的整数倍";
            case "minProperties" -> "参数 \"" + path + "\" 属性数量不能少于 " + a0 + " 个";
            case "maxProperties" -> "参数 \"" + path + "\" 属性数量不能超过 " + a0 + " 个";
            case "minItems" -> "参数 \"" + path + "\" 元素数量不能少于 " + a0 + " 个";
            case "maxItems" -> "参数 \"" + path + "\" 元素数量不能超过 " + a0 + " 个";
            case "uniqueItems" -> "参数 \"" + path + "\" 数组元素不能重复";
            case "enum" ->
                "参数 \"" + path + "\" 不在允许的枚举值内，可选值：" + (a0.length() > 160 ? a0.substring(0, 157) + "..." : a0);
            case "const" -> "参数 \"" + path + "\" 必须等于固定值 " + (a0.length() > 160 ? a0.substring(0, 157) + "..." : a0);
            case "anyOf" -> "参数 \"" + path + "\" 不符合任一允许的格式（anyOf）";
            case "oneOf" ->
                parseInt(a0) > 1 ? "参数 \"" + path + "\" 同时匹配了多个互斥格式（oneOf）" : "参数 \"" + path + "\" 不符合任一候选格式（oneOf）";
            case "not" -> "参数 \"" + path + "\" 匹配了被禁止的格式（not）";
            case "false", "additionalItems", "items", "unevaluatedItems" -> {
                String p = (!"false".equals(type) && a0.matches("\\d+") && !path.endsWith("[" + a0 + "]"))
                        ? ("root".equals(path) ? "[" + a0 + "]" : path + "[" + a0 + "]")
                        : path;
                yield "参数 \"" + p + "\" 不被允许";
            }
            case "contains", "minContains", "maxContains" -> "参数 \"" + path + "\" 数组内容不符合包含约束（" + type + "）";
            case "format" ->
                "参数 \"" + path + "\" 格式不符合要求" + (!nonEmpty(a0, a1).isEmpty() ? "（" + nonEmpty(a0, a1) + "）" : "");
            default -> "参数 \"" + path + "\" 校验失败（" + type + "）：" + msg.getMessage();
        };
    }

    private static String formatPath(JsonNodePath loc, String prefix, String prop) {
        StringBuilder sb = new StringBuilder(prefix != null ? prefix : "");
        if (loc != null) {
            for (int i = 0; i < loc.getNameCount(); i++) {
                Object el = loc.getElement(i);
                if (el instanceof Integer idx)
                    sb.append('[').append(idx).append(']');
                else if (el != null)
                    sb.append(sb.isEmpty() ? "" : ".").append(el);
            }
        }
        if (prop != null && !prop.isEmpty())
            sb.append(sb.isEmpty() ? "" : ".").append(prop);
        return sb.isEmpty() ? "root" : sb.toString();
    }

    private static String arg(ValidationMessage m, int i) {
        Object[] a = m.getArguments();
        return a != null && i >= 0 && i < a.length && a[i] != null ? String.valueOf(a[i]) : "";
    }

    private static String nonEmpty(String a, String b) {
        return a != null && !a.isEmpty() ? a : b;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean containsCause(Throwable ex, Class<? extends Throwable> target) {
        for (Throwable c = ex; c != null; c = c.getCause())
            if (target.isInstance(c))
                return true;
        return false;
    }

    private static String describeJsonType(JsonNode n) {
        if (n == null || n.isNull())
            return "null";
        if (n.isObject())
            return "object";
        if (n.isArray())
            return "array";
        if (n.isTextual())
            return "string";
        if (n.isBoolean())
            return "boolean";
        if (n.isIntegralNumber())
            return "integer";
        if (n.isNumber())
            return "number";
        return n.getNodeType().name().toLowerCase(Locale.ROOT);
    }
}
