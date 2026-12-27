package com.athena.tool.runtime;

import com.athena.common.JsonSchemaArgumentsValidator;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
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

@Component
public class ToolArgumentsValidator implements JsonSchemaArgumentsValidator {

    private static final int MAX_ERRORS = 10;
    private static final int SCHEMA_CACHE_INITIAL_CAPACITY = 64;
    private static final float SCHEMA_CACHE_LOAD_FACTOR = 0.75f;
    private static final int MAX_SCHEMA_CACHE_SIZE = 512;
    private static final int MAX_NORMALIZE_DEPTH = 32;
    private static final int MAX_PATTERN_LENGTH = 512;
    private static final int MAX_ABBREVIATED_VALUE_LENGTH = 160;
    private static final String ELLIPSIS = "...";
    private static final String ROOT_PATH = "root";
    private static final String REF_KEYWORD = "$ref";
    private static final String EXTERNAL_REF_ERROR = "Schema 包含被禁止的外部 $ref 引用，已拒绝执行";
    private static final Pattern DIGITS_PATTERN = Pattern.compile("\\d+");

    private static final List<String> REF_KEYS = List.of(REF_KEYWORD, "$dynamicRef", "$recursiveRef");
    private static final List<ExclusiveBoundPair> EXCLUSIVE_BOUND_PAIRS = List.of(
            new ExclusiveBoundPair("exclusiveMinimum", "minimum"),
            new ExclusiveBoundPair("exclusiveMaximum", "maximum"));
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

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final ObjectReader STRICT_READER = JSON_MAPPER
            .readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {
    };

    private static final Map<String, String> SIMPLE_ARG0_TEMPLATES = Map.ofEntries(
            Map.entry("minLength", "参数 \"%s\" 长度不能少于 %s 个字符"),
            Map.entry("maxLength", "参数 \"%s\" 长度不能超过 %s 个字符"),
            Map.entry("pattern", "参数 \"%s\" 格式不匹配正则表达式: %s"),
            Map.entry("minimum", "参数 \"%s\" 不能小于 %s"),
            Map.entry("exclusiveMinimum", "参数 \"%s\" 必须大于 %s"),
            Map.entry("maximum", "参数 \"%s\" 不能大于 %s"),
            Map.entry("exclusiveMaximum", "参数 \"%s\" 必须小于 %s"),
            Map.entry("multipleOf", "参数 \"%s\" 必须是 %s 的整数倍"),
            Map.entry("minProperties", "参数 \"%s\" 属性数量不能少于 %s 个"),
            Map.entry("maxProperties", "参数 \"%s\" 属性数量不能超过 %s 个"),
            Map.entry("minItems", "参数 \"%s\" 元素数量不能少于 %s 个"),
            Map.entry("maxItems", "参数 \"%s\" 元素数量不能超过 %s 个"));

    private final JsonSchemaFactory schemaFactory;
    private final SchemaValidatorsConfig validatorConfig;
    private final Map<String, CompiledSchema> schemaCache = Collections.synchronizedMap(
            new LinkedHashMap<>(SCHEMA_CACHE_INITIAL_CAPACITY, SCHEMA_CACHE_LOAD_FACTOR, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CompiledSchema> eldest) {
                    return size() > MAX_SCHEMA_CACHE_SIZE;
                }
            });

    private record CompiledSchema(JsonSchema schema, String compileError) {
    }

    private record ExclusiveBoundPair(String exclusiveKey, String boundKey) {
    }

    private record MessageContext(
            String type,
            ValidationMessage message,
            JsonNodePath location,
            String prefix,
            String path,
            String firstArg,
            String secondArg) {
    }

    private static final class ExternalRefBlockedException extends RuntimeException {
        ExternalRefBlockedException(String ref) {
            super(ref);
        }
    }

    public ToolArgumentsValidator() {
        // 拒绝任何外部 IRI 解析，防止校验期间触发外部资源访问。
        this.schemaFactory = JsonSchemaFactory.getInstance(
                SpecVersion.VersionFlag.V202012,
                builder -> builder.schemaLoaders(
                        loaders -> loaders.schemas(iri -> {
                            throw new ExternalRefBlockedException(iri);
                        })));
        this.validatorConfig = SchemaValidatorsConfig.builder()
                .pathType(PathType.JSON_POINTER)
                .typeLoose(false)
                .failFast(false)
                .build();
    }

    public ValidationOutcome parseAndValidate(
            String rawArgumentsJson, Map<String, Object> schemaMap) {
        String normalized = rawArgumentsJson == null ? "" : rawArgumentsJson.trim();
        if (normalized.isEmpty()) {
            return validateMap(Map.of(), schemaMap, "");
        }
        JsonNode root;
        try {
            root = STRICT_READER.readTree(normalized);
        } catch (JsonProcessingException e) {
            return ValidationOutcome.failed(List.of("工具参数不是合法的 JSON 对象: " + e.getMessage()));
        }
        if (root == null || !root.isObject()) {
            return ValidationOutcome.failed(
                    List.of("工具参数根节点必须是 JSON 对象（object），实际为 " + describeJsonType(root)));
        }
        return validateJsonNode(canonicalizeJsonNode(root), schemaMap, "");
    }

    private static JsonNode canonicalizeJsonNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return JSON_MAPPER.nullNode();
        }
        if (node.isFloatingPointNumber()) {
            return canonicalDecimal(node.decimalValue());
        }
        if (node.isObject()) {
            ObjectNode result = JSON_MAPPER.createObjectNode();
            node.fields()
                    .forEachRemaining(entry -> result.set(entry.getKey(), canonicalizeJsonNode(entry.getValue())));
            return result;
        }
        if (node.isArray()) {
            ArrayNode array = JSON_MAPPER.createArrayNode();
            node.forEach(element -> array.add(canonicalizeJsonNode(element)));
            return array;
        }
        return node;
    }

    @Override
    public ValidationOutcome validateMapArguments(
            Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix) {
        return validateMap(arguments, schemaMap, rootPathPrefix);
    }

    public ValidationOutcome validateMap(
            Map<String, Object> arguments, Map<String, Object> schemaMap, String rootPathPrefix) {
        List<String> errors = new ArrayList<>();
        JsonNode rootNode = toCanonicalJsonNode(
                arguments != null ? arguments : Map.of(),
                rootPathPrefix != null ? rootPathPrefix : "",
                errors);
        if (!errors.isEmpty()) {
            return ValidationOutcome.failed(errors);
        }
        return validateJsonNode(rootNode, schemaMap, rootPathPrefix);
    }

    private ValidationOutcome validateJsonNode(
            JsonNode rootNode, Map<String, Object> schemaMap, String rootPathPrefix) {
        Map<String, Object> effectiveSchema = schemaMap != null ? schemaMap : Map.of();
        CompiledSchema compiled = getOrCompileSchema(effectiveSchema);
        if (compiled.compileError() != null) {
            return ValidationOutcome.failed(List.of(compiled.compileError()));
        }
        try {
            Set<ValidationMessage> rawMessages = compiled.schema().validate(rootNode);
            if (rawMessages != null && !rawMessages.isEmpty()) {
                return ValidationOutcome.failed(collectTranslatedErrors(rawMessages, rootPathPrefix));
            }
        } catch (ExternalRefBlockedException e) {
            return ValidationOutcome.failed(List.of(EXTERNAL_REF_ERROR));
        } catch (JsonSchemaException e) {
            return ValidationOutcome.failed(List.of(resolveSchemaExceptionMessage(e, "参数校验失败：")));
        }
        Map<String, Object> converted = JSON_MAPPER.convertValue(rootNode, MAP_TYPE_REF);
        return ValidationOutcome.ok(converted != null ? converted : Map.of());
    }

    private static List<String> collectTranslatedErrors(
            Set<ValidationMessage> rawMessages, String rootPathPrefix) {
        List<String> errors = new ArrayList<>(Math.min(MAX_ERRORS, rawMessages.size()));
        for (ValidationMessage message : rawMessages) {
            if (errors.size() >= MAX_ERRORS) {
                break;
            }
            errors.add(translateSingleMessage(message, rootPathPrefix));
        }
        return errors;
    }

    private CompiledSchema getOrCompileSchema(Map<String, Object> schemaMap) {
        String cacheKey;
        try {
            cacheKey = JSON_MAPPER.writeValueAsString(schemaMap);
        } catch (JsonProcessingException e) {
            // 仅在缓存键序列化失败时跳过缓存，避免吞掉 Schema 编译异常。
            return compileSchema(schemaMap);
        }
        CompiledSchema cached = schemaCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        CompiledSchema compiled = compileSchema(schemaMap);
        schemaCache.put(cacheKey, compiled);
        return compiled;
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
            return new CompiledSchema(null, resolveSchemaExceptionMessage(e, "工具 Schema 无效："));
        }
    }

    private static String resolveSchemaExceptionMessage(JsonSchemaException exception, String fallbackPrefix) {
        return containsCause(exception, ExternalRefBlockedException.class)
                ? EXTERNAL_REF_ERROR
                : fallbackPrefix + exception.getMessage();
    }

    private static void normalizeWalk(JsonNode node, JsonNode rawRoot, boolean to202012, int depth) {
        if (depth > MAX_NORMALIZE_DEPTH || node == null) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                normalizeWalk(child, rawRoot, to202012, depth + 1);
            }
            return;
        }
        if (!(node instanceof ObjectNode objectNode)) {
            return;
        }
        validateAndSanitizeRefs(objectNode, rawRoot);
        if (to202012) {
            normalizeDraft202012Keywords(objectNode);
        }
        sanitizePattern(objectNode);
        walkSubschemas(objectNode, rawRoot, to202012, depth + 1);
    }

    private static void validateAndSanitizeRefs(ObjectNode objectNode, JsonNode rawRoot) {
        for (String refKey : REF_KEYS) {
            JsonNode refNode = objectNode.get(refKey);
            if (refNode == null || !refNode.isTextual()) {
                continue;
            }
            String ref = refNode.asText().trim();
            if (!isLocalRef(ref)) {
                throw new ExternalRefBlockedException(ref);
            }
            if (REF_KEYWORD.equals(refKey) && isRefCycle(rawRoot, ref)) {
                objectNode.remove(REF_KEYWORD);
            }
        }
    }

    private static void normalizeDraft202012Keywords(ObjectNode objectNode) {
        normalizeExclusiveBounds(objectNode);
        normalizeTupleItems(objectNode);
        normalizeNullableType(objectNode);
    }

    private static void normalizeExclusiveBounds(ObjectNode objectNode) {
        for (ExclusiveBoundPair pair : EXCLUSIVE_BOUND_PAIRS) {
            JsonNode exclusiveNode = objectNode.get(pair.exclusiveKey());
            if (exclusiveNode == null || !exclusiveNode.isBoolean()) {
                continue;
            }
            JsonNode boundNode = objectNode.get(pair.boundKey());
            if (exclusiveNode.asBoolean() && boundNode != null && boundNode.isNumber()) {
                objectNode.set(pair.exclusiveKey(), boundNode);
                objectNode.remove(pair.boundKey());
            } else {
                objectNode.remove(pair.exclusiveKey());
            }
        }
    }

    private static void normalizeTupleItems(ObjectNode objectNode) {
        if (objectNode.has("items") && objectNode.get("items").isArray() && !objectNode.has("prefixItems")) {
            objectNode.set("prefixItems", objectNode.remove("items"));
            if (objectNode.has("additionalItems")) {
                objectNode.set("items", objectNode.remove("additionalItems"));
            }
        }
    }

    private static void normalizeNullableType(ObjectNode objectNode) {
        if (!objectNode.has("nullable")) {
            return;
        }
        boolean isNullable = objectNode.remove("nullable").asBoolean(false);
        if (!isNullable || !objectNode.has("type")) {
            return;
        }
        JsonNode typeNode = objectNode.get("type");
        if (typeNode.isTextual() && !"null".equals(typeNode.asText())) {
            objectNode.putArray("type").add(typeNode.asText()).add("null");
        } else if (typeNode instanceof ArrayNode typeArray) {
            typeArray.add("null");
        }
    }

    private static void sanitizePattern(ObjectNode objectNode) {
        JsonNode patternNode = objectNode.get("pattern");
        if (patternNode != null && patternNode.isTextual()) {
            String patternText = patternNode.asText();
            if (patternText.length() > MAX_PATTERN_LENGTH || !isValidRegex(patternText)) {
                objectNode.remove("pattern");
            }
        }
    }

    private static void walkSubschemas(
            ObjectNode objectNode, JsonNode rawRoot, boolean to202012, int nextDepth) {
        for (String key : SINGLE_SUBSCHEMA_KEYS) {
            if (objectNode.get(key) instanceof ObjectNode childObject) {
                normalizeWalk(childObject, rawRoot, to202012, nextDepth);
            }
        }
        for (String key : ARRAY_SUBSCHEMA_KEYS) {
            walkArraySubschema(objectNode.get(key), rawRoot, to202012, nextDepth);
        }
        for (String key : MAP_SUBSCHEMA_KEYS) {
            walkMapSubschema(objectNode.get(key), rawRoot, to202012, nextDepth);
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
                .forEachRemaining(entry -> {
                    JsonNode value = entry.getValue();
                    if (value != null && value.isObject()) {
                        normalizeWalk(value, rawRoot, to202012, nextDepth);
                    }
                });
    }

    private static boolean isValidRegex(String patternText) {
        try {
            Pattern.compile(patternText);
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
        String currentRef = ref;
        while (currentRef != null) {
            if (!seen.add(currentRef) || "#".equals(currentRef)) {
                return true;
            }
            JsonNode target = resolveJsonPointer(root, currentRef.substring(2));
            JsonNode next = target != null && target.isObject() ? target.get(REF_KEYWORD) : null;
            if (next == null || !next.isTextual()) {
                return false;
            }
            currentRef = next.asText().trim();
            if (!isLocalRef(currentRef)) {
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

    private static JsonNode toCanonicalJsonNode(Object value, String path, List<String> errors) {
        if (value == null) {
            return JSON_MAPPER.nullNode();
        }
        if (value instanceof Double doubleValue) {
            return canonicalFiniteNumber(doubleValue, path, errors);
        }
        if (value instanceof Float floatValue) {
            return canonicalFiniteNumber(floatValue.doubleValue(), path, errors);
        }
        if (value instanceof BigDecimal decimalValue) {
            return canonicalDecimal(decimalValue);
        }
        if (value instanceof BigInteger integerValue) {
            return JSON_MAPPER.getNodeFactory().numberNode(integerValue);
        }
        if (value instanceof Map<?, ?> map) {
            return mapToJsonNode(map, path, errors);
        }
        if (value instanceof List<?> list) {
            return listToJsonNode(list, path, errors);
        }
        return JSON_MAPPER.valueToTree(value);
    }

    private static JsonNode canonicalFiniteNumber(double value, String path, List<String> errors) {
        if (!Double.isFinite(value)) {
            errors.add("参数 \"" + (path.isEmpty() ? ROOT_PATH : path) + "\" 必须是有限数值");
            return JSON_MAPPER.nullNode();
        }
        return canonicalDecimal(BigDecimal.valueOf(value));
    }

    private static ObjectNode mapToJsonNode(Map<?, ?> map, String path, List<String> errors) {
        ObjectNode objectNode = JSON_MAPPER.createObjectNode();
        map.forEach((key, entryValue) -> objectNode.set(
                String.valueOf(key),
                toCanonicalJsonNode(
                        entryValue,
                        path.isEmpty() ? String.valueOf(key) : path + "." + key,
                        errors)));
        return objectNode;
    }

    private static JsonNode listToJsonNode(List<?> list, String path, List<String> errors) {
        ArrayNode array = JSON_MAPPER.createArrayNode();
        for (int i = 0; i < list.size(); i++) {
            array.add(toCanonicalJsonNode(list.get(i), path + "[" + i + "]", errors));
        }
        return array;
    }

    private static JsonNode canonicalDecimal(BigDecimal decimal) {
        BigDecimal stripped = decimal.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            BigInteger integerValue = stripped.toBigIntegerExact();
            if (integerValue.bitLength() < Integer.SIZE) {
                return JSON_MAPPER.getNodeFactory().numberNode(integerValue.intValue());
            }
            if (integerValue.bitLength() < Long.SIZE) {
                return JSON_MAPPER.getNodeFactory().numberNode(integerValue.longValue());
            }
            return JSON_MAPPER.getNodeFactory().numberNode(integerValue);
        }
        return new DecimalNode(stripped);
    }

    private static String translateSingleMessage(ValidationMessage message, String prefix) {
        String type = message.getType() != null ? message.getType() : "";
        JsonNodePath location = message.getInstanceLocation();
        String path = formatPath(location, prefix, null);
        String firstArg = arg(message, 0);
        String secondArg = arg(message, 1);

        String simpleTemplate = SIMPLE_ARG0_TEMPLATES.get(type);
        if (simpleTemplate != null) {
            return String.format(simpleTemplate, path, firstArg);
        }
        MessageContext context = new MessageContext(type, message, location, prefix, path, firstArg, secondArg);
        String structural = translateStructuralMessage(context);
        if (structural != null) {
            return structural;
        }
        return translateConstraintMessage(context);
    }

    private static String translateStructuralMessage(MessageContext context) {
        return switch (context.type()) {
            case "required" ->
                "缺少必填参数 \""
                        + formatPath(
                                context.location(),
                                context.prefix(),
                                nonEmpty(context.message().getProperty(), context.firstArg()))
                        + "\"";
            case "dependentRequired" ->
                "缺少必填参数 \""
                        + formatPath(
                                context.location(),
                                context.prefix(),
                                nonEmpty(context.firstArg(), context.message().getProperty()))
                        + "\""
                        + (!context.secondArg().isEmpty() ? "（因存在参数 \"" + context.secondArg() + "\"）" : "");
            case "additionalProperties", "unevaluatedProperties", "notAllowed" ->
                "包含未声明的额外参数 \""
                        + formatPath(
                                context.location(),
                                context.prefix(),
                                nonEmpty(context.message().getProperty(), context.firstArg()))
                        + "\"";
            case "type", "unionType" ->
                "参数 \"" + context.path() + "\" 类型不匹配：期望 " + context.secondArg() + "，实际为 " + context.firstArg();
            case "false", "additionalItems", "items", "unevaluatedItems" ->
                "参数 \"" + formatDisallowedItemPath(context.type(), context.path(), context.firstArg()) + "\" 不被允许";
            default -> null;
        };
    }

    private static String translateConstraintMessage(MessageContext context) {
        String path = context.path();
        String firstArg = context.firstArg();
        return switch (context.type()) {
            case "uniqueItems" -> "参数 \"" + path + "\" 数组元素不能重复";
            case "enum" -> "参数 \"" + path + "\" 不在允许的枚举值内，可选值：" + abbreviate(firstArg);
            case "const" -> "参数 \"" + path + "\" 必须等于固定值 " + abbreviate(firstArg);
            case "anyOf" -> "参数 \"" + path + "\" 不符合任一允许的格式（anyOf）";
            case "oneOf" ->
                parseInt(firstArg) > 1
                        ? "参数 \"" + path + "\" 同时匹配了多个互斥格式（oneOf）"
                        : "参数 \"" + path + "\" 不符合任一候选格式（oneOf）";
            case "not" -> "参数 \"" + path + "\" 匹配了被禁止的格式（not）";
            case "contains", "minContains", "maxContains" ->
                "参数 \"" + path + "\" 数组内容不符合包含约束（" + context.type() + "）";
            case "format" -> {
                String formatName = nonEmpty(firstArg, context.secondArg());
                yield "参数 \"" + path + "\" 格式不符合要求" + (!formatName.isEmpty() ? "（" + formatName + "）" : "");
            }
            default -> "参数 \"" + path + "\" 校验失败（" + context.type() + "）：" + context.message().getMessage();
        };
    }

    private static String formatDisallowedItemPath(String type, String path, String firstArg) {
        if (!"false".equals(type) && DIGITS_PATTERN.matcher(firstArg).matches()
                && !path.endsWith("[" + firstArg + "]")) {
            return ROOT_PATH.equals(path) ? "[" + firstArg + "]" : path + "[" + firstArg + "]";
        }
        return path;
    }

    private static String abbreviate(String value) {
        return value.length() > MAX_ABBREVIATED_VALUE_LENGTH
                ? value.substring(0, MAX_ABBREVIATED_VALUE_LENGTH - ELLIPSIS.length()) + ELLIPSIS
                : value;
    }

    private static String formatPath(JsonNodePath location, String prefix, String property) {
        StringBuilder builder = new StringBuilder(prefix != null ? prefix : "");
        if (location != null) {
            for (int i = 0; i < location.getNameCount(); i++) {
                Object element = location.getElement(i);
                if (element instanceof Integer index) {
                    builder.append('[').append(index).append(']');
                } else if (element != null) {
                    builder.append(builder.isEmpty() ? "" : ".").append(element);
                }
            }
        }
        if (property != null && !property.isEmpty()) {
            builder.append(builder.isEmpty() ? "" : ".").append(property);
        }
        return builder.isEmpty() ? ROOT_PATH : builder.toString();
    }

    private static String arg(ValidationMessage message, int index) {
        Object[] arguments = message.getArguments();
        return arguments != null && index >= 0 && index < arguments.length && arguments[index] != null
                ? String.valueOf(arguments[index])
                : "";
    }

    private static String nonEmpty(String primary, String fallback) {
        return primary != null && !primary.isEmpty() ? primary : fallback;
    }

    private static int parseInt(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean containsCause(Throwable exception, Class<? extends Throwable> target) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (target.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private static String describeJsonType(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            return "object";
        }
        if (node.isArray()) {
            return "array";
        }
        if (node.isTextual()) {
            return "string";
        }
        if (node.isBoolean()) {
            return "boolean";
        }
        if (node.isIntegralNumber()) {
            return "integer";
        }
        if (node.isNumber()) {
            return "number";
        }
        return node.getNodeType().name().toLowerCase(Locale.ROOT);
    }
}