package com.athena.tool.runtime;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BigIntegerNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.InvalidSchemaRefException;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.stereotype.Component;

/**
 * 工具调用统一 JSON 语法解析与 JSON Schema 参数校验器。
 */
@Component
public class ToolArgumentsValidator {

    private static final int MAX_DEPTH = 32;
    private static final int MAX_ERRORS = 10;
    private static final int MAX_PATTERN_LENGTH = 512;
    private static final int MAX_SCHEMA_CACHE_SIZE = 512;
    private static final String EXTERNAL_REF_ERROR =
            "Schema 包含被禁止的外部 $ref 引用，已拒绝执行";

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final ObjectReader STRICT_READER =
            JSON_MAPPER.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

    private static final Set<String> SINGLE_SUBSCHEMA_KEYWORDS =
            Set.of(
                    "additionalProperties",
                    "additionalItems",
                    "contains",
                    "not",
                    "if",
                    "then",
                    "else",
                    "propertyNames",
                    "unevaluatedProperties",
                    "unevaluatedItems",
                    "contentSchema");
    private static final Set<String> ARRAY_SUBSCHEMA_KEYWORDS =
            Set.of("allOf", "anyOf", "oneOf", "prefixItems");
    private static final Set<String> MAP_SUBSCHEMA_KEYWORDS =
            Set.of("properties", "patternProperties", "$defs", "definitions", "dependentSchemas");
    private static final Set<String> METADATA_KEYWORDS =
            Set.of("description", "title", "default", "examples", "$comment");

    private final JsonSchemaFactory schemaFactory;
    private final SchemaValidatorsConfig validatorConfig;
    private final Map<String, CompiledSchema> schemaCache =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(64, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, CompiledSchema> eldest) {
                            return size() > MAX_SCHEMA_CACHE_SIZE;
                        }
                    });

    /**
     * 参数解析与 Schema 校验结果。
     */
    public record ValidationResult(
            boolean valid,
            Map<String, Object> arguments,
            List<String> errors,
            String errorMessage) {

        public static ValidationResult ok(Map<String, Object> arguments) {
            return new ValidationResult(
                    true, arguments != null ? arguments : Map.of(), List.of(), null);
        }

        public static ValidationResult failed(List<String> errors) {
            List<String> safeErrors = errors != null ? List.copyOf(errors) : List.of();
            String message =
                    "工具参数校验失败：" + String.join("；", safeErrors) + "。请修正参数后重试。";
            return new ValidationResult(false, Map.of(), safeErrors, message);
        }
    }

    private record CompiledSchema(JsonSchema schema, String schemaError) {}

    private static final class ExternalRefBlockedException extends RuntimeException {
        ExternalRefBlockedException(String ref) {
            super(ref);
        }
    }

    public ToolArgumentsValidator() {
        this.schemaFactory =
                JsonSchemaFactory.getInstance(
                        SpecVersion.VersionFlag.V202012,
                        builder ->
                                builder.schemaLoaders(
                                        loaders -> {
                                            loaders.values(List::clear);
                                            loaders.add(
                                                    iri -> {
                                                        throw new ExternalRefBlockedException(
                                                                iri.toString());
                                                    });
                                        }));
        this.validatorConfig =
                SchemaValidatorsConfig.builder()
                        .nullableKeywordEnabled(true)
                        .typeLoose(false)
                        .pathType(PathType.JSON_POINTER)
                        .locale(Locale.ENGLISH)
                        .failFast(false)
                        .build();
    }

    /**
     * 严格解析模型输出的 arguments JSON 字符串并按 JSON Schema 校验。
     */
    public ValidationResult parseAndValidate(
            String argumentsJson, Map<String, Object> schemaMap) {
        JsonNode rootNode;
        if (argumentsJson == null || argumentsJson.isBlank()) {
            rootNode = JSON_MAPPER.createObjectNode();
        } else {
            try {
                rootNode = STRICT_READER.readValue(argumentsJson);
            } catch (JsonProcessingException e) {
                return ValidationResult.failed(
                        List.of("参数不是合法的 JSON 对象，请检查 JSON 语法后重试"));
            } catch (Exception e) {
                return ValidationResult.failed(
                        List.of("参数不是合法的 JSON 对象，请检查 JSON 语法后重试"));
            }
            if (rootNode == null || !rootNode.isObject()) {
                return ValidationResult.failed(
                        List.of(
                                "参数根节点必须是 JSON 对象（object），实际为 "
                                        + describeJsonType(rootNode)));
            }
        }

        List<String> errors = validateJsonNode(rootNode, schemaMap, "");
        if (!errors.isEmpty()) {
            return ValidationResult.failed(errors);
        }
        Map<String, Object> parsedMap = JSON_MAPPER.convertValue(rootNode, MAP_TYPE_REF);
        return ValidationResult.ok(parsedMap != null ? parsedMap : Map.of());
    }

    /**
     * 对已反序列化的 Map 参数按 JSON Schema 执行校验（供嵌套参数如 skill_execute.parameters 使用）。
     */
    public ValidationResult validateMap(
            Map<String, Object> argumentsMap,
            Map<String, Object> schemaMap,
            String rootPathPrefix) {
        JsonNode rootNode =
                JSON_MAPPER.valueToTree(argumentsMap != null ? argumentsMap : Map.of());
        if (rootNode == null || !rootNode.isObject()) {
            return ValidationResult.failed(
                    List.of(
                            "参数根节点必须是 JSON 对象（object），实际为 "
                                    + describeJsonType(rootNode)));
        }

        String prefix = rootPathPrefix != null ? rootPathPrefix : "";
        List<String> errors = validateJsonNode(rootNode, schemaMap, prefix);
        if (!errors.isEmpty()) {
            return ValidationResult.failed(errors);
        }
        Map<String, Object> parsedMap = JSON_MAPPER.convertValue(rootNode, MAP_TYPE_REF);
        return ValidationResult.ok(parsedMap != null ? parsedMap : Map.of());
    }

    private List<String> validateJsonNode(
            JsonNode rootNode, Map<String, Object> schemaMap, String rootPathPrefix) {
        if (schemaMap == null || schemaMap.isEmpty()) {
            return List.of();
        }
        List<String> errors = new ArrayList<>();
        JsonNode canonicalInput =
                canonicalizeNumbersForValidation(
                        rootNode, rootPathPrefix != null ? rootPathPrefix : "", errors);
        if (!errors.isEmpty()) {
            return errors;
        }

        CompiledSchema compiled = getOrCompileSchema(schemaMap);
        if (compiled.schemaError() != null) {
            return List.of(compiled.schemaError());
        }

        try {
            Set<ValidationMessage> rawMessages = compiled.schema().validate(canonicalInput);
            return translateValidationMessages(rawMessages, rootPathPrefix);
        } catch (ExternalRefBlockedException e) {
            return List.of(EXTERNAL_REF_ERROR);
        } catch (InvalidSchemaRefException e) {
            return List.of("Schema 引用无法解析，已拒绝执行");
        } catch (JsonSchemaException e) {
            if (containsCause(e, ExternalRefBlockedException.class)) {
                return List.of(EXTERNAL_REF_ERROR);
            }
            return List.of("参数校验异常：" + e.getMessage());
        }
    }

    private CompiledSchema getOrCompileSchema(Map<String, Object> schemaMap) {
        String cacheKey = null;
        try {
            cacheKey = JSON_MAPPER.writeValueAsString(schemaMap);
            CompiledSchema cached = schemaCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
        } catch (JsonProcessingException ignored) {
            // 不可缓存时直接编译
        }

        CompiledSchema compiled = compileSchema(schemaMap);
        if (cacheKey != null) {
            schemaCache.put(cacheKey, compiled);
        }
        return compiled;
    }

    private CompiledSchema compileSchema(Map<String, Object> schemaMap) {
        try {
            JsonNode rawSchema = JSON_MAPPER.valueToTree(schemaMap);
            JsonNode normalized = rawSchema.deepCopy();
            String declaredMeta = rawSchema.path("$schema").asText("");
            boolean targetIs202012 =
                    declaredMeta.isEmpty() || declaredMeta.contains("2020-12");
            normalizeAndGuardSchema(normalized, rawSchema, targetIs202012, 0);
            JsonSchema compiled = schemaFactory.getSchema(normalized, validatorConfig);
            return new CompiledSchema(compiled, null);
        } catch (ExternalRefBlockedException e) {
            return new CompiledSchema(null, EXTERNAL_REF_ERROR);
        } catch (JsonSchemaException e) {
            if (containsCause(e, ExternalRefBlockedException.class)) {
                return new CompiledSchema(null, EXTERNAL_REF_ERROR);
            }
            return new CompiledSchema(null, "工具 Schema 无效：" + e.getMessage());
        }
    }

    private void normalizeAndGuardSchema(
            JsonNode node, JsonNode rawRoot, boolean targetIs202012, int depth) {
        if (depth > MAX_DEPTH || node == null || !node.isObject()) {
            return;
        }
        ObjectNode obj = (ObjectNode) node;

        guardAndNormalizeRefs(obj, rawRoot);

        if (targetIs202012) {
            normalizeDraft04Bounds(obj);
            normalizeDraft07TupleItems(obj);
        }

        sanitizeRegexKeywords(obj);

        for (String kw : SINGLE_SUBSCHEMA_KEYWORDS) {
            if (obj.has(kw)) {
                normalizeAndGuardSchema(obj.get(kw), rawRoot, targetIs202012, depth + 1);
            }
        }
        if (obj.has("items")) {
            JsonNode items = obj.get("items");
            if (items.isArray()) {
                for (JsonNode sub : items) {
                    normalizeAndGuardSchema(sub, rawRoot, targetIs202012, depth + 1);
                }
            } else {
                normalizeAndGuardSchema(items, rawRoot, targetIs202012, depth + 1);
            }
        }
        for (String kw : ARRAY_SUBSCHEMA_KEYWORDS) {
            JsonNode arr = obj.get(kw);
            if (arr != null && arr.isArray()) {
                for (JsonNode sub : arr) {
                    normalizeAndGuardSchema(sub, rawRoot, targetIs202012, depth + 1);
                }
            }
        }
        for (String kw : MAP_SUBSCHEMA_KEYWORDS) {
            normalizeSchemaMapEntries(obj.get(kw), rawRoot, targetIs202012, depth + 1);
        }
        JsonNode dependencies = obj.get("dependencies");
        if (dependencies != null && dependencies.isObject()) {
            Iterator<JsonNode> values = dependencies.elements();
            while (values.hasNext()) {
                JsonNode dep = values.next();
                if (dep.isObject() || dep.isBoolean()) {
                    normalizeAndGuardSchema(dep, rawRoot, targetIs202012, depth + 1);
                }
            }
        }

        liftPythonNullableAnyOf(obj);
    }

    private void normalizeSchemaMapEntries(
            JsonNode mapNode, JsonNode rawRoot, boolean targetIs202012, int depth) {
        if (mapNode == null || !mapNode.isObject()) {
            return;
        }
        Iterator<JsonNode> values = mapNode.elements();
        while (values.hasNext()) {
            normalizeAndGuardSchema(values.next(), rawRoot, targetIs202012, depth);
        }
    }

    private static void guardAndNormalizeRefs(ObjectNode obj, JsonNode rawRoot) {
        for (String refKey : List.of("$ref", "$dynamicRef", "$recursiveRef")) {
            JsonNode refNode = obj.get(refKey);
            if (refNode != null && refNode.isTextual()) {
                String ref = refNode.asText().trim();
                if (!isLocalJsonPointerRef(ref)) {
                    throw new ExternalRefBlockedException(ref);
                }
                if ("$ref".equals(refKey) && isUnproductiveRefCycle(rawRoot, ref)) {
                    obj.remove("$ref");
                }
            }
        }
    }

    private static boolean isLocalJsonPointerRef(String ref) {
        return "#".equals(ref) || ref.startsWith("#/");
    }

    private static boolean isUnproductiveRefCycle(JsonNode rootSchema, String initialRef) {
        Set<String> visited = new HashSet<>();
        String currentRef = initialRef;
        while (currentRef != null) {
            if (!visited.add(currentRef)) {
                return true;
            }
            JsonNode target = resolveJsonPointer(rootSchema, currentRef);
            if (target == null || !target.isObject()) {
                return false;
            }
            JsonNode nextRefNode = target.get("$ref");
            if (nextRefNode == null || !nextRefNode.isTextual()) {
                return false;
            }
            String nextRef = nextRefNode.asText().trim();
            if (!isLocalJsonPointerRef(nextRef)) {
                return false;
            }
            currentRef = nextRef;
        }
        return false;
    }

    private static void normalizeDraft04Bounds(ObjectNode obj) {
        JsonNode exMin = obj.get("exclusiveMinimum");
        if (exMin != null && exMin.isBoolean()) {
            JsonNode min = obj.get("minimum");
            if (exMin.asBoolean() && min != null && min.isNumber()) {
                obj.set("exclusiveMinimum", min);
                obj.remove("minimum");
            } else {
                obj.remove("exclusiveMinimum");
            }
        }
        JsonNode exMax = obj.get("exclusiveMaximum");
        if (exMax != null && exMax.isBoolean()) {
            JsonNode max = obj.get("maximum");
            if (exMax.asBoolean() && max != null && max.isNumber()) {
                obj.set("exclusiveMaximum", max);
                obj.remove("maximum");
            } else {
                obj.remove("exclusiveMaximum");
            }
        }
    }

    private static void normalizeDraft07TupleItems(ObjectNode obj) {
        JsonNode items = obj.get("items");
        if (items != null && items.isArray() && !obj.has("prefixItems")) {
            obj.set("prefixItems", items);
            if (obj.has("additionalItems")) {
                obj.set("items", obj.get("additionalItems"));
                obj.remove("additionalItems");
            } else {
                obj.remove("items");
            }
        }
    }

    private static void sanitizeRegexKeywords(ObjectNode obj) {
        JsonNode patternNode = obj.get("pattern");
        if (patternNode != null && patternNode.isTextual() && !isValidRegex(patternNode.asText())) {
            obj.remove("pattern");
        }
        JsonNode patternProps = obj.get("patternProperties");
        if (patternProps != null && patternProps.isObject()) {
            ObjectNode patternObj = (ObjectNode) patternProps;
            List<String> invalidKeys = new ArrayList<>();
            Iterator<String> fieldNames = patternObj.fieldNames();
            while (fieldNames.hasNext()) {
                String regex = fieldNames.next();
                if (!isValidRegex(regex)) {
                    invalidKeys.add(regex);
                }
            }
            invalidKeys.forEach(patternObj::remove);
        }
    }

    private static boolean isValidRegex(String regex) {
        if (regex == null || regex.length() > MAX_PATTERN_LENGTH) {
            return false;
        }
        try {
            Pattern.compile(regex);
            return true;
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    private static void liftPythonNullableAnyOf(ObjectNode obj) {
        JsonNode anyOfNode = obj.get("anyOf");
        if (anyOfNode == null || !anyOfNode.isArray() || anyOfNode.size() != 2) {
            return;
        }
        JsonNode first = anyOfNode.get(0);
        JsonNode second = anyOfNode.get(1);
        ObjectNode branch = null;
        if (isNullOnlySchema(first) && second.isObject()) {
            branch = (ObjectNode) second;
        } else if (isNullOnlySchema(second) && first.isObject()) {
            branch = (ObjectNode) first;
        }
        if (branch == null
                || !branch.path("type").isTextual()
                || "null".equals(branch.path("type").asText())
                || branch.has("$ref")
                || branch.has("$dynamicRef")
                || branch.has("$recursiveRef")
                || branch.has("const")
                || branch.has("enum")
                || branch.has("if")
                || branch.has("anyOf")
                || branch.has("oneOf")
                || branch.has("allOf")
                || branch.has("not")) {
            return;
        }

        Iterator<Map.Entry<String, JsonNode>> fields = branch.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!METADATA_KEYWORDS.contains(key) && obj.has(key)) {
                return;
            }
        }

        fields = branch.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!obj.has(entry.getKey())) {
                obj.set(entry.getKey(), entry.getValue().deepCopy());
            }
        }
        obj.put("nullable", true);
        obj.remove("anyOf");
    }

    private static boolean isNullOnlySchema(JsonNode subSchema) {
        return subSchema != null
                && subSchema.isObject()
                && subSchema.size() == 1
                && "null".equals(subSchema.path("type").asText());
    }

    private static JsonNode resolveJsonPointer(JsonNode rootSchema, String ref) {
        if ("#".equals(ref)) {
            return rootSchema;
        }
        if (rootSchema == null || !ref.startsWith("#/")) {
            return null;
        }
        String[] segments = ref.substring(2).split("/", -1);
        JsonNode current = rootSchema;
        for (String rawSeg : segments) {
            if (current == null || current.isMissingNode()) {
                return null;
            }
            String decoded = rawSeg.replace("~1", "/").replace("~0", "~");
            if (current.isObject()) {
                current = current.get(decoded);
            } else if (current.isArray()) {
                try {
                    int idx = Integer.parseInt(decoded);
                    current = (idx >= 0 && idx < current.size()) ? current.get(idx) : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return current;
    }

    /**
     * 归一化实例树中的有限数值（例如将 1.0 归一化为整数 1，2.50 归一化为 2.5），
     * 使得 networknt 的 uniqueItems 集合比较符合 JSON Schema 数值等价语义。
     */
    private static JsonNode canonicalizeNumbersForValidation(
            JsonNode node, String path, List<String> errors) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isNumber()) {
            if ((node.isDouble() || node.isFloat()) && !Double.isFinite(node.doubleValue())) {
                if (errors.size() < MAX_ERRORS) {
                    errors.add("参数 \"" + displayPath(path) + "\" 必须是有限数值");
                }
                return node;
            }
            BigDecimal bd = toBigDecimal(node).stripTrailingZeros();
            if (bd.compareTo(BigDecimal.ZERO) == 0) {
                return BigIntegerNode.valueOf(BigInteger.ZERO);
            }
            if (bd.scale() <= 0) {
                return BigIntegerNode.valueOf(bd.toBigIntegerExact());
            }
            return DecimalNode.valueOf(bd);
        }
        if (node.isArray()) {
            ArrayNode copy = JSON_MAPPER.createArrayNode();
            for (int i = 0; i < node.size(); i++) {
                copy.add(
                        canonicalizeNumbersForValidation(
                                node.get(i), joinIndexPath(path, i), errors));
            }
            return copy;
        }
        if (node.isObject()) {
            ObjectNode copy = JSON_MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                copy.set(
                        entry.getKey(),
                        canonicalizeNumbersForValidation(
                                entry.getValue(), joinPath(path, entry.getKey()), errors));
            }
            return copy;
        }
        return node;
    }

    private static List<String> translateValidationMessages(
            Set<ValidationMessage> rawMessages, String rootPathPrefix) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            return List.of();
        }
        Set<String> translated = new LinkedHashSet<>();
        for (ValidationMessage msg : rawMessages) {
            translated.add(translateSingleMessage(msg, rootPathPrefix));
            if (translated.size() >= MAX_ERRORS) {
                break;
            }
        }
        return List.copyOf(translated);
    }

    private static String translateSingleMessage(
            ValidationMessage msg, String rootPathPrefix) {
        String type = msg.getType() != null ? msg.getType() : "";
        JsonNodePath loc = msg.getInstanceLocation();
        String path = formatPath(loc, rootPathPrefix, null);
        String arg0 = argAsString(msg, 0);
        String arg1 = argAsString(msg, 1);

        return switch (type) {
            case "required" -> {
                String prop = nonBlankOrElse(msg.getProperty(), arg0);
                yield "缺少必填参数 \"" + formatPath(loc, rootPathPrefix, prop) + "\"";
            }
            case "dependentRequired" -> {
                String missingProp = nonBlankOrElse(arg0, msg.getProperty());
                String fieldPath = formatPath(loc, rootPathPrefix, missingProp);
                yield !arg1.isEmpty()
                        ? "缺少必填参数 \"" + fieldPath + "\"（因存在参数 \"" + arg1 + "\"）"
                        : "缺少必填参数 \"" + fieldPath + "\"";
            }
            case "additionalProperties", "unevaluatedProperties", "notAllowed" -> {
                String prop = nonBlankOrElse(msg.getProperty(), arg0);
                yield "包含未声明的额外参数 \"" + formatPath(loc, rootPathPrefix, prop) + "\"";
            }
            case "type", "unionType" ->
                    "参数 \"" + path + "\" 类型不匹配：期望 " + arg1 + "，实际为 " + arg0;
            case "minLength" -> "参数 \"" + path + "\" 长度不能少于 " + arg0 + " 个字符";
            case "maxLength" -> "参数 \"" + path + "\" 长度不能超过 " + arg0 + " 个字符";
            case "pattern" -> "参数 \"" + path + "\" 格式不匹配正则表达式: " + arg0;
            case "minimum" -> "参数 \"" + path + "\" 不能小于 " + arg0;
            case "exclusiveMinimum" -> "参数 \"" + path + "\" 必须大于 " + arg0;
            case "maximum" -> "参数 \"" + path + "\" 不能大于 " + arg0;
            case "exclusiveMaximum" -> "参数 \"" + path + "\" 必须小于 " + arg0;
            case "multipleOf" -> "参数 \"" + path + "\" 必须是 " + arg0 + " 的整数倍";
            case "minProperties" -> "参数 \"" + path + "\" 属性数量不能少于 " + arg0 + " 个";
            case "maxProperties" -> "参数 \"" + path + "\" 属性数量不能超过 " + arg0 + " 个";
            case "minItems" -> "参数 \"" + path + "\" 元素数量不能少于 " + arg0 + " 个";
            case "maxItems" -> "参数 \"" + path + "\" 元素数量不能超过 " + arg0 + " 个";
            case "uniqueItems" -> "参数 \"" + path + "\" 数组元素不能重复";
            case "enum" -> "参数 \"" + path + "\" 不在允许的枚举值内，可选值：" + truncatePreview(arg0);
            case "const" -> "参数 \"" + path + "\" 必须等于固定值 " + truncatePreview(arg0);
            case "anyOf" -> "参数 \"" + path + "\" 不符合任一允许的格式（anyOf）";
            case "oneOf" -> parseIntSafe(arg0) > 1
                    ? "参数 \"" + path + "\" 同时匹配了多个互斥格式（oneOf）"
                    : "参数 \"" + path + "\" 不符合任一候选格式（oneOf）";
            case "not" -> "参数 \"" + path + "\" 匹配了被禁止的格式（not）";
            case "false", "additionalItems", "items", "unevaluatedItems" -> {
                String targetPath = path;
                if (!"false".equals(type)
                        && arg0.matches("\\d+")
                        && !targetPath.endsWith("[" + arg0 + "]")) {
                    targetPath =
                            joinIndexPath(
                                    "root".equals(targetPath) ? "" : targetPath,
                                    Integer.parseInt(arg0));
                }
                yield "参数 \"" + targetPath + "\" 不被允许";
            }
            case "contains", "minContains", "maxContains" ->
                    "参数 \"" + path + "\" 数组内容不符合包含约束（" + type + "）";
            case "format" -> {
                String detail = !arg0.isEmpty() ? arg0 : arg1;
                yield detail.isEmpty()
                        ? "参数 \"" + path + "\" 格式不符合要求"
                        : "参数 \"" + path + "\" 格式不符合要求（" + detail + "）";
            }
            default -> "参数 \"" + path + "\" 校验失败（" + type + "）：" + msg.getMessage();
        };
    }

    private static String formatPath(
            JsonNodePath location, String rootPrefix, String trailingProperty) {
        StringBuilder sb = new StringBuilder();
        if (rootPrefix != null && !rootPrefix.isEmpty()) {
            sb.append(rootPrefix);
        }
        if (location != null) {
            int count = location.getNameCount();
            for (int i = 0; i < count; i++) {
                Object el = location.getElement(i);
                if (el instanceof Integer index) {
                    sb.append('[').append(index).append(']');
                } else if (el != null) {
                    if (!sb.isEmpty()) {
                        sb.append('.');
                    }
                    sb.append(el);
                }
            }
        }
        if (trailingProperty != null && !trailingProperty.isEmpty()) {
            if (!sb.isEmpty()) {
                sb.append('.');
            }
            sb.append(trailingProperty);
        }
        return sb.isEmpty() ? "root" : sb.toString();
    }

    private static String argAsString(ValidationMessage msg, int idx) {
        Object[] args = msg.getArguments();
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) {
            return "";
        }
        return String.valueOf(args[idx]);
    }

    private static String nonBlankOrElse(String primary, String fallback) {
        return primary != null && !primary.isEmpty() ? primary : fallback;
    }

    private static int parseIntSafe(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String truncatePreview(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.length() > 160 ? raw.substring(0, 157) + "..." : raw;
    }

    private static boolean containsCause(Throwable ex, Class<? extends Throwable> target) {
        Throwable cur = ex;
        while (cur != null) {
            if (target.isInstance(cur)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static BigDecimal toBigDecimal(JsonNode numberNode) {
        if (numberNode.isBigDecimal()) {
            return numberNode.decimalValue();
        }
        if (numberNode.isBigInteger()) {
            return new BigDecimal(numberNode.bigIntegerValue());
        }
        if (numberNode.isIntegralNumber()) {
            return BigDecimal.valueOf(numberNode.longValue());
        }
        return BigDecimal.valueOf(numberNode.doubleValue());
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

    private static String joinPath(String parent, String field) {
        if (parent == null || parent.isEmpty()) {
            return field;
        }
        return parent + "." + field;
    }

    private static String joinIndexPath(String parent, int index) {
        if (parent == null || parent.isEmpty()) {
            return "[" + index + "]";
        }
        return parent + "[" + index + "]";
    }

    private static String displayPath(String path) {
        return (path == null || path.isEmpty()) ? "root" : path;
    }
}
