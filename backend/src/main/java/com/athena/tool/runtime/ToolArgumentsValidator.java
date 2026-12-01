package com.athena.tool.runtime;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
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
    private static final int MAX_PATTERN_INPUT_LENGTH = 65_536;
    private static final int MAX_UNIQUE_ITEMS_CHECK = 500;
    private static final int MAX_ENUM_DISPLAY = 10;

    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final ObjectReader STRICT_READER =
            JSON_MAPPER.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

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

    public ToolArgumentsValidator() {}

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

        if (schemaMap != null && !schemaMap.isEmpty()) {
            JsonNode rootSchema = JSON_MAPPER.valueToTree(schemaMap);
            List<String> errors = new ArrayList<>();
            validateNode(rootNode, rootSchema, rootSchema, "", errors, 0, new HashSet<>());
            if (!errors.isEmpty()) {
                return ValidationResult.failed(errors);
            }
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

        if (schemaMap != null && !schemaMap.isEmpty()) {
            JsonNode rootSchema = JSON_MAPPER.valueToTree(schemaMap);
            String prefix = rootPathPrefix != null ? rootPathPrefix : "";
            List<String> errors = new ArrayList<>();
            validateNode(rootNode, rootSchema, rootSchema, prefix, errors, 0, new HashSet<>());
            if (!errors.isEmpty()) {
                return ValidationResult.failed(errors);
            }
        }

        Map<String, Object> parsedMap = JSON_MAPPER.convertValue(rootNode, MAP_TYPE_REF);
        return ValidationResult.ok(parsedMap != null ? parsedMap : Map.of());
    }

    private void validateNode(
            JsonNode instance,
            JsonNode schema,
            JsonNode rootSchema,
            String path,
            List<String> errors,
            int depth,
            Set<String> activeRefs) {
        if (errors.size() >= MAX_ERRORS || depth > MAX_DEPTH || schema == null || schema.isMissingNode() || schema.isNull()) {
            return;
        }
        if (schema.isBoolean()) {
            if (!schema.asBoolean()) {
                addError(errors, "参数 \"" + displayPath(path) + "\" 不被允许");
            }
            return;
        }
        if (!schema.isObject()) {
            return;
        }

        // 1. 解析本地 $ref（忽略外部 URL/文件引用，严禁网络或文件访问），并继续评估同级关键字
        JsonNode refNode = schema.get("$ref");
        if (refNode != null && refNode.isTextual()) {
            String ref = refNode.asText();
            if ("#".equals(ref) || ref.startsWith("#/")) {
                String refKey = path + "|" + ref;
                if (activeRefs.add(refKey)) {
                    try {
                        JsonNode target = resolveJsonPointer(rootSchema, ref);
                        if (target != null && !target.isMissingNode()) {
                            validateNode(
                                    instance,
                                    target,
                                    rootSchema,
                                    path,
                                    errors,
                                    depth + 1,
                                    activeRefs);
                        }
                    } finally {
                        activeRefs.remove(refKey);
                    }
                }
            }
        }
        if (errors.size() >= MAX_ERRORS) {
            return;
        }

        boolean nullable = schema.path("nullable").isBoolean() && schema.path("nullable").asBoolean();
        boolean skipNullConstraintChecks = instance.isNull() && nullable;

        // 2. type 校验（类型不匹配时提前返回，避免产生噪声错误）
        if (!skipNullConstraintChecks && schema.has("type")) {
            JsonNode typeNode = schema.get("type");
            List<String> expectedTypes = extractExpectedTypes(typeNode);
            if (!expectedTypes.isEmpty()) {
                boolean matched = false;
                for (String expected : expectedTypes) {
                    if (matchesJsonType(instance, expected)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    String expectedDesc =
                            expectedTypes.size() == 1
                                    ? expectedTypes.get(0)
                                    : String.join(" | ", expectedTypes);
                    addError(
                            errors,
                            "参数 \""
                                    + displayPath(path)
                                    + "\" 类型不匹配：期望 "
                                    + expectedDesc
                                    + "，实际为 "
                                    + describeJsonType(instance));
                    return;
                }
            }
        }

        // 3. const 与 enum 校验
        if (schema.has("const") && !skipNullConstraintChecks) {
            JsonNode constVal = schema.get("const");
            if (!jsonEquals(instance, constVal)) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 必须等于固定值 "
                                + formatJsonPreview(constVal));
            }
        }
        if (!skipNullConstraintChecks && schema.has("enum") && schema.get("enum").isArray()) {
            JsonNode enumNode = schema.get("enum");
            boolean enumMatched = false;
            for (JsonNode option : enumNode) {
                if (jsonEquals(instance, option)) {
                    enumMatched = true;
                    break;
                }
            }
            if (!enumMatched) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 不在允许的枚举值内，可选值："
                                + formatEnumOptions(enumNode));
            }
        }

        // 4. 组合关键字校验：allOf / anyOf / oneOf / not
        validateCombinators(instance, schema, rootSchema, path, errors, depth, activeRefs);
        if (errors.size() >= MAX_ERRORS) {
            return;
        }

        // 5. 按节点实际类型执行专属关键字校验
        if (instance.isObject()) {
            validateObject(instance, schema, rootSchema, path, errors, depth, activeRefs);
        } else if (instance.isTextual()) {
            validateString(instance.asText(), schema, path, errors);
        } else if (instance.isNumber()) {
            validateNumber(instance, schema, path, errors);
        } else if (instance.isArray()) {
            validateArray(instance, schema, rootSchema, path, errors, depth, activeRefs);
        }
    }

    private void validateCombinators(
            JsonNode instance,
            JsonNode schema,
            JsonNode rootSchema,
            String path,
            List<String> errors,
            int depth,
            Set<String> activeRefs) {
        JsonNode allOfNode = schema.get("allOf");
        if (allOfNode != null && allOfNode.isArray()) {
            for (JsonNode sub : allOfNode) {
                validateNode(instance, sub, rootSchema, path, errors, depth + 1, activeRefs);
                if (errors.size() >= MAX_ERRORS) {
                    return;
                }
            }
        }

        JsonNode anyOfNode = schema.get("anyOf");
        if (anyOfNode != null && anyOfNode.isArray() && !anyOfNode.isEmpty()) {
            boolean matched = false;
            List<List<String>> branchErrorLists = new ArrayList<>(anyOfNode.size());
            for (JsonNode sub : anyOfNode) {
                List<String> branchErrors = new ArrayList<>();
                validateNode(instance, sub, rootSchema, path, branchErrors, depth + 1, activeRefs);
                if (branchErrors.isEmpty()) {
                    matched = true;
                    break;
                }
                branchErrorLists.add(branchErrors);
            }
            if (!matched) {
                List<String> nullableSpecific =
                        extractNullableAnyOfErrors(instance, anyOfNode, branchErrorLists);
                if (nullableSpecific != null && !nullableSpecific.isEmpty()) {
                    for (String err : nullableSpecific) {
                        addError(errors, err);
                    }
                } else {
                    addError(errors, "参数 \"" + displayPath(path) + "\" 不符合任一允许的格式（anyOf）");
                }
            }
        }

        JsonNode oneOfNode = schema.get("oneOf");
        if (oneOfNode != null && oneOfNode.isArray() && !oneOfNode.isEmpty()) {
            int matchCount = 0;
            for (JsonNode sub : oneOfNode) {
                List<String> branchErrors = new ArrayList<>();
                validateNode(instance, sub, rootSchema, path, branchErrors, depth + 1, activeRefs);
                if (branchErrors.isEmpty()) {
                    matchCount++;
                }
            }
            if (matchCount == 0) {
                addError(errors, "参数 \"" + displayPath(path) + "\" 不符合任一候选格式（oneOf）");
            } else if (matchCount > 1) {
                addError(errors, "参数 \"" + displayPath(path) + "\" 同时匹配了多个互斥格式（oneOf）");
            }
        }

        if (schema.has("not")) {
            List<String> notErrors = new ArrayList<>();
            validateNode(
                    instance,
                    schema.get("not"),
                    rootSchema,
                    path,
                    notErrors,
                    depth + 1,
                    activeRefs);
            if (notErrors.isEmpty()) {
                addError(errors, "参数 \"" + displayPath(path) + "\" 匹配了被禁止的格式（not）");
            }
        }
    }

    private void validateObject(
            JsonNode instance,
            JsonNode schema,
            JsonNode rootSchema,
            String path,
            List<String> errors,
            int depth,
            Set<String> activeRefs) {
        JsonNode requiredNode = schema.get("required");
        if (requiredNode != null && requiredNode.isArray()) {
            for (JsonNode req : requiredNode) {
                if (req.isTextual()) {
                    String field = req.asText();
                    if (!instance.has(field)) {
                        addError(errors, "缺少必填参数 \"" + joinPath(path, field) + "\"");
                    }
                }
            }
        }

        JsonNode minPropsNode = schema.get("minProperties");
        if (minPropsNode != null && minPropsNode.isIntegralNumber()) {
            int minProps = minPropsNode.asInt();
            if (minProps >= 0 && instance.size() < minProps) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 属性数量不能少于 "
                                + minProps
                                + " 个");
            }
        }

        JsonNode maxPropsNode = schema.get("maxProperties");
        if (maxPropsNode != null && maxPropsNode.isIntegralNumber()) {
            int maxProps = maxPropsNode.asInt();
            if (maxProps >= 0 && instance.size() > maxProps) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 属性数量不能超过 "
                                + maxProps
                                + " 个");
            }
        }

        JsonNode propertiesNode = schema.get("properties");
        JsonNode patternPropsNode = schema.get("patternProperties");
        List<PatternSchemaEntry> compiledPatternProps = compilePatternProperties(patternPropsNode);
        boolean hasAdditionalProps = schema.has("additionalProperties");
        JsonNode additionalPropsNode = hasAdditionalProps ? schema.get("additionalProperties") : null;

        Iterator<Map.Entry<String, JsonNode>> fields = instance.fields();
        while (fields.hasNext() && errors.size() < MAX_ERRORS) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String fieldName = entry.getKey();
            JsonNode fieldValue = entry.getValue();
            String fieldPath = joinPath(path, fieldName);
            boolean matched = false;

            if (propertiesNode != null
                    && propertiesNode.isObject()
                    && propertiesNode.has(fieldName)) {
                matched = true;
                validateNode(
                        fieldValue,
                        propertiesNode.get(fieldName),
                        rootSchema,
                        fieldPath,
                        errors,
                        depth + 1,
                        activeRefs);
            }

            if (!compiledPatternProps.isEmpty() && fieldName.length() <= MAX_PATTERN_INPUT_LENGTH) {
                for (PatternSchemaEntry pse : compiledPatternProps) {
                    if (pse.pattern().matcher(fieldName).find()) {
                        matched = true;
                        validateNode(
                                fieldValue,
                                pse.schema(),
                                rootSchema,
                                fieldPath,
                                errors,
                                depth + 1,
                                activeRefs);
                    }
                }
            }

            if (!matched && hasAdditionalProps && additionalPropsNode != null) {
                if (additionalPropsNode.isBoolean()) {
                    if (!additionalPropsNode.asBoolean()) {
                        addError(errors, "包含未声明的额外参数 \"" + fieldPath + "\"");
                    }
                } else if (additionalPropsNode.isObject()) {
                    validateNode(
                            fieldValue,
                            additionalPropsNode,
                            rootSchema,
                            fieldPath,
                            errors,
                            depth + 1,
                            activeRefs);
                }
            }
        }
    }

    private void validateString(
            String text, JsonNode schema, String path, List<String> errors) {
        int codePoints = text.codePointCount(0, text.length());
        JsonNode minLenNode = schema.get("minLength");
        if (minLenNode != null && minLenNode.isIntegralNumber()) {
            int minLen = minLenNode.asInt();
            if (minLen >= 0 && codePoints < minLen) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 长度不能少于 "
                                + minLen
                                + " 个字符");
            }
        }

        JsonNode maxLenNode = schema.get("maxLength");
        if (maxLenNode != null && maxLenNode.isIntegralNumber()) {
            int maxLen = maxLenNode.asInt();
            if (maxLen >= 0 && codePoints > maxLen) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 长度不能超过 "
                                + maxLen
                                + " 个字符");
            }
        }

        JsonNode patternNode = schema.get("pattern");
        if (patternNode != null && patternNode.isTextual()) {
            String regex = patternNode.asText();
            if (regex.length() <= MAX_PATTERN_LENGTH
                    && text.length() <= MAX_PATTERN_INPUT_LENGTH) {
                try {
                    if (!Pattern.compile(regex).matcher(text).find()) {
                        addError(
                                errors,
                                "参数 \""
                                        + displayPath(path)
                                        + "\" 格式不匹配正则表达式: "
                                        + regex);
                    }
                } catch (PatternSyntaxException ignored) {
                    // 忽略异常 Schema 正则，防止非标准正则导致调用失败
                }
            }
        }
    }

    private void validateNumber(
            JsonNode instance, JsonNode schema, String path, List<String> errors) {
        if ((instance.isDouble() || instance.isFloat())
                && !Double.isFinite(instance.doubleValue())) {
            addError(errors, "参数 \"" + displayPath(path) + "\" 必须是有限数值");
            return;
        }
        BigDecimal value = toBigDecimal(instance);

        JsonNode minNode = schema.get("minimum");
        JsonNode exMinNode = schema.get("exclusiveMinimum");
        if (minNode != null && minNode.isNumber()) {
            BigDecimal minVal = toBigDecimal(minNode);
            boolean exclusive = exMinNode != null && exMinNode.isBoolean() && exMinNode.asBoolean();
            if (exclusive) {
                if (value.compareTo(minVal) <= 0) {
                    addError(
                            errors,
                            "参数 \""
                                    + displayPath(path)
                                    + "\" 必须大于 "
                                    + minVal.toPlainString());
                }
            } else if (value.compareTo(minVal) < 0) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 不能小于 "
                                + minVal.toPlainString());
            }
        }
        if (exMinNode != null && exMinNode.isNumber()) {
            BigDecimal exMinVal = toBigDecimal(exMinNode);
            if (value.compareTo(exMinVal) <= 0) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 必须大于 "
                                + exMinVal.toPlainString());
            }
        }

        JsonNode maxNode = schema.get("maximum");
        JsonNode exMaxNode = schema.get("exclusiveMaximum");
        if (maxNode != null && maxNode.isNumber()) {
            BigDecimal maxVal = toBigDecimal(maxNode);
            boolean exclusive = exMaxNode != null && exMaxNode.isBoolean() && exMaxNode.asBoolean();
            if (exclusive) {
                if (value.compareTo(maxVal) >= 0) {
                    addError(
                            errors,
                            "参数 \""
                                    + displayPath(path)
                                    + "\" 必须小于 "
                                    + maxVal.toPlainString());
                }
            } else if (value.compareTo(maxVal) > 0) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 不能大于 "
                                + maxVal.toPlainString());
            }
        }
        if (exMaxNode != null && exMaxNode.isNumber()) {
            BigDecimal exMaxVal = toBigDecimal(exMaxNode);
            if (value.compareTo(exMaxVal) >= 0) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 必须小于 "
                                + exMaxVal.toPlainString());
            }
        }

        JsonNode multNode = schema.get("multipleOf");
        if (multNode != null && multNode.isNumber()) {
            BigDecimal divisor = toBigDecimal(multNode);
            if (divisor.compareTo(BigDecimal.ZERO) > 0
                    && value.remainder(divisor).compareTo(BigDecimal.ZERO) != 0) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 必须是 "
                                + divisor.toPlainString()
                                + " 的整数倍");
            }
        }
    }

    private void validateArray(
            JsonNode instance,
            JsonNode schema,
            JsonNode rootSchema,
            String path,
            List<String> errors,
            int depth,
            Set<String> activeRefs) {
        int size = instance.size();
        JsonNode minItemsNode = schema.get("minItems");
        if (minItemsNode != null && minItemsNode.isIntegralNumber()) {
            int minItems = minItemsNode.asInt();
            if (minItems >= 0 && size < minItems) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 元素数量不能少于 "
                                + minItems
                                + " 个");
            }
        }

        JsonNode maxItemsNode = schema.get("maxItems");
        if (maxItemsNode != null && maxItemsNode.isIntegralNumber()) {
            int maxItems = maxItemsNode.asInt();
            if (maxItems >= 0 && size > maxItems) {
                addError(
                        errors,
                        "参数 \""
                                + displayPath(path)
                                + "\" 元素数量不能超过 "
                                + maxItems
                                + " 个");
            }
        }

        if (schema.path("uniqueItems").isBoolean()
                && schema.path("uniqueItems").asBoolean()
                && size <= MAX_UNIQUE_ITEMS_CHECK) {
            boolean duplicateFound = false;
            for (int i = 0; i < size && !duplicateFound; i++) {
                JsonNode left = instance.get(i);
                for (int j = i + 1; j < size; j++) {
                    if (jsonEquals(left, instance.get(j))) {
                        duplicateFound = true;
                        break;
                    }
                }
            }
            if (duplicateFound) {
                addError(errors, "参数 \"" + displayPath(path) + "\" 数组元素不能重复");
            }
        }

        JsonNode prefixItemsNode = schema.get("prefixItems");
        JsonNode itemsNode = schema.get("items");
        if (prefixItemsNode != null && prefixItemsNode.isArray()) {
            int prefixLen = Math.min(size, prefixItemsNode.size());
            for (int i = 0; i < prefixLen && errors.size() < MAX_ERRORS; i++) {
                validateNode(
                        instance.get(i),
                        prefixItemsNode.get(i),
                        rootSchema,
                        joinIndexPath(path, i),
                        errors,
                        depth + 1,
                        activeRefs);
            }
            if (itemsNode != null && !itemsNode.isArray()) {
                for (int i = prefixItemsNode.size();
                        i < size && errors.size() < MAX_ERRORS;
                        i++) {
                    validateNode(
                            instance.get(i),
                            itemsNode,
                            rootSchema,
                            joinIndexPath(path, i),
                            errors,
                            depth + 1,
                            activeRefs);
                }
            }
        } else if (itemsNode != null) {
            if (itemsNode.isArray()) {
                int tupleLen = Math.min(size, itemsNode.size());
                for (int i = 0; i < tupleLen && errors.size() < MAX_ERRORS; i++) {
                    validateNode(
                            instance.get(i),
                            itemsNode.get(i),
                            rootSchema,
                            joinIndexPath(path, i),
                            errors,
                            depth + 1,
                            activeRefs);
                }
                if (schema.has("additionalItems")) {
                    JsonNode addItemsNode = schema.get("additionalItems");
                    for (int i = itemsNode.size();
                            i < size && errors.size() < MAX_ERRORS;
                            i++) {
                        validateNode(
                                instance.get(i),
                                addItemsNode,
                                rootSchema,
                                joinIndexPath(path, i),
                                errors,
                                depth + 1,
                                activeRefs);
                    }
                }
            } else {
                for (int i = 0; i < size && errors.size() < MAX_ERRORS; i++) {
                    validateNode(
                            instance.get(i),
                            itemsNode,
                            rootSchema,
                            joinIndexPath(path, i),
                            errors,
                            depth + 1,
                            activeRefs);
                }
            }
        }
    }

    private record PatternSchemaEntry(Pattern pattern, JsonNode schema) {}

    private static List<PatternSchemaEntry> compilePatternProperties(JsonNode patternPropsNode) {
        if (patternPropsNode == null || !patternPropsNode.isObject() || patternPropsNode.isEmpty()) {
            return List.of();
        }
        List<PatternSchemaEntry> result = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = patternPropsNode.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String regex = entry.getKey();
            if (regex == null || regex.length() > MAX_PATTERN_LENGTH) {
                continue;
            }
            try {
                result.add(new PatternSchemaEntry(Pattern.compile(regex), entry.getValue()));
            } catch (PatternSyntaxException ignored) {
                // 忽略非法 patternProperties 正则
            }
        }
        return result;
    }

    private static List<String> extractNullableAnyOfErrors(
            JsonNode instance, JsonNode anyOfNode, List<List<String>> branchErrorLists) {
        if (instance.isNull()
                || anyOfNode.size() != 2
                || branchErrorLists.size() != 2) {
            return null;
        }
        boolean firstIsNullOnly = isNullOnlySchema(anyOfNode.get(0));
        boolean secondIsNullOnly = isNullOnlySchema(anyOfNode.get(1));
        if (firstIsNullOnly && !secondIsNullOnly) {
            return branchErrorLists.get(1);
        }
        if (secondIsNullOnly && !firstIsNullOnly) {
            return branchErrorLists.get(0);
        }
        return null;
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
        String pointer = ref.substring(2);
        String[] segments = pointer.split("/", -1);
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

    private static List<String> extractExpectedTypes(JsonNode typeNode) {
        if (typeNode == null || typeNode.isNull()) {
            return List.of();
        }
        if (typeNode.isTextual()) {
            return List.of(typeNode.asText());
        }
        if (typeNode.isArray()) {
            List<String> list = new ArrayList<>(typeNode.size());
            for (JsonNode item : typeNode) {
                if (item.isTextual()) {
                    list.add(item.asText());
                }
            }
            return list;
        }
        return List.of();
    }

    private static boolean matchesJsonType(JsonNode instance, String expectedType) {
        return switch (expectedType) {
            case "string" -> instance.isTextual();
            case "integer" -> instance.isIntegralNumber();
            case "number" ->
                    instance.isNumber()
                            && (!(instance.isDouble() || instance.isFloat())
                                    || Double.isFinite(instance.doubleValue()));
            case "boolean" -> instance.isBoolean();
            case "object" -> instance.isObject();
            case "array" -> instance.isArray();
            case "null" -> instance.isNull();
            default -> false;
        };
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
        return node.getNodeType().name().toLowerCase();
    }

    private static boolean jsonEquals(JsonNode a, JsonNode b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.isNumber() && b.isNumber()) {
            if (((a.isDouble() || a.isFloat()) && !Double.isFinite(a.doubleValue()))
                    || ((b.isDouble() || b.isFloat()) && !Double.isFinite(b.doubleValue()))) {
                return false;
            }
            return toBigDecimal(a).compareTo(toBigDecimal(b)) == 0;
        }
        if (a.isBoolean() && b.isBoolean()) {
            return a.asBoolean() == b.asBoolean();
        }
        if (a.isTextual() && b.isTextual()) {
            return a.asText().equals(b.asText());
        }
        if (a.isNull() && b.isNull()) {
            return true;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!jsonEquals(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a.isObject() && b.isObject()) {
            if (a.size() != b.size()) {
                return false;
            }
            Iterator<Map.Entry<String, JsonNode>> fields = a.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (!b.has(entry.getKey())
                        || !jsonEquals(entry.getValue(), b.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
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

    private static String formatEnumOptions(JsonNode enumNode) {
        StringBuilder sb = new StringBuilder("[");
        int total = enumNode.size();
        int limit = Math.min(total, MAX_ENUM_DISPLAY);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(formatJsonPreview(enumNode.get(i)));
        }
        if (total > MAX_ENUM_DISPLAY) {
            sb.append(" ... 等共 ").append(total).append(" 项");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String formatJsonPreview(JsonNode node) {
        String raw = node != null ? node.toString() : "null";
        return raw.length() > 80 ? raw.substring(0, 77) + "..." : raw;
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

    private static void addError(List<String> errors, String message) {
        if (errors.size() < MAX_ERRORS) {
            errors.add(message);
        }
    }
}
