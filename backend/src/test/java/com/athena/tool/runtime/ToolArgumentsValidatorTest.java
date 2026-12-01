package com.athena.tool.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.tool.runtime.ToolArgumentsValidator.ValidationResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolArgumentsValidatorTest {

    private final ToolArgumentsValidator validator = new ToolArgumentsValidator();

    @Test
    void normalizesEmptyInputAndRejectsMalformedTrailingOrNonObjectJson() {
        // 空串 / null 归一化为空对象
        ValidationResult emptyOk =
                validator.parseAndValidate("", Map.of("type", "object", "properties", Map.of()));
        assertTrue(emptyOk.valid());
        assertEquals(Map.of(), emptyOk.arguments());
        assertNull(emptyOk.errorMessage());

        // 空串遇到 required 仍报错
        ValidationResult emptyMissingRequired =
                validator.parseAndValidate(
                        "   ",
                        Map.of(
                                "type", "object",
                                "properties", Map.of("q", Map.of("type", "string")),
                                "required", List.of("q")));
        assertFalse(emptyMissingRequired.valid());
        assertTrue(emptyMissingRequired.errorMessage().contains("缺少必填参数 \"q\""));

        // 非法 JSON 语法
        ValidationResult syntaxErr = validator.parseAndValidate("{\"q\":", Map.of());
        assertFalse(syntaxErr.valid());
        assertTrue(syntaxErr.errorMessage().contains("不是合法的 JSON 对象"));

        // 拼接尾随 token
        ValidationResult trailingErr =
                validator.parseAndValidate("{\"q\":\"a\"}{\"b\":2}", Map.of());
        assertFalse(trailingErr.valid());
        assertTrue(trailingErr.errorMessage().contains("不是合法的 JSON 对象"));

        // 非 object 根节点（数组 / 标量 / null）
        for (String nonObj : List.of("[]", "\"hello\"", "123", "true", "null")) {
            ValidationResult res = validator.parseAndValidate(nonObj, Map.of());
            assertFalse(res.valid(), "应拒绝非 object 根节点: " + nonObj);
            assertTrue(res.errorMessage().contains("参数根节点必须是 JSON 对象（object）"));
        }
    }

    @Test
    void validatesPrimitiveTypesStrictlyIncludingIntegerVsFloatAndBoolean() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "count", Map.of("type", "integer"),
                                        "ratio", Map.of("type", "number"),
                                        "flag", Map.of("type", "boolean"),
                                        "name", Map.of("type", "string"),
                                        "tags", Map.of("type", "array"),
                                        "meta", Map.of("type", "object"),
                                        "empty", Map.of("type", "null")));

        ValidationResult valid =
                validator.parseAndValidate(
                        "{\"count\":3,\"ratio\":1.5,\"flag\":true,\"name\":\"ok\",\"tags\":[],\"meta\":{},\"empty\":null}",
                        schema);
        assertTrue(valid.valid());

        // integer 必须拒绝 1.5、1.0、"1"、true
        assertFalse(validator.parseAndValidate("{\"count\":1.5}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"count\":1.0}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"count\":\"1\"}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"count\":true}", schema).valid());

        // number 拒绝 true 和 "1.5"
        assertFalse(validator.parseAndValidate("{\"ratio\":true}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"ratio\":\"1.5\"}", schema).valid());
    }

    @Test
    void validatesObjectKeywordsRequiredAdditionalAndPatternProperties() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties", Map.of("name", Map.of("type", "string")),
                        "patternProperties", Map.of("^x_", Map.of("type", "integer")),
                        "required", List.of("name"),
                        "additionalProperties", false,
                        "minProperties", 1,
                        "maxProperties", 3);

        assertTrue(
                validator.parseAndValidate("{\"name\":\"a\",\"x_retry\":2}", schema).valid());

        ValidationResult extraErr =
                validator.parseAndValidate("{\"name\":\"a\",\"unknown\":1}", schema);
        assertFalse(extraErr.valid());
        assertTrue(extraErr.errorMessage().contains("包含未声明的额外参数 \"unknown\""));

        ValidationResult patternErr =
                validator.parseAndValidate("{\"name\":\"a\",\"x_retry\":\"bad\"}", schema);
        assertFalse(patternErr.valid());
        assertTrue(patternErr.errorMessage().contains("x_retry"));

        assertFalse(
                validator
                        .parseAndValidate(
                                "{\"name\":\"a\",\"x_1\":1,\"x_2\":2,\"x_3\":3}", schema)
                        .valid());

        // additionalProperties 为对象 Schema
        Map<String, Object> subAdditionalSchema =
                Map.of(
                        "type", "object",
                        "properties", Map.of("id", Map.of("type", "string")),
                        "additionalProperties", Map.of("type", "integer"));
        assertTrue(
                validator.parseAndValidate("{\"id\":\"1\",\"extra\":42}", subAdditionalSchema)
                        .valid());
        assertFalse(
                validator.parseAndValidate("{\"id\":\"1\",\"extra\":\"bad\"}", subAdditionalSchema)
                        .valid());
    }

    @Test
    void validatesStringCodePointLengthAndSafePattern() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "month",
                                                Map.of(
                                                        "type", "string",
                                                        "minLength", 2,
                                                        "maxLength", 7,
                                                        "pattern", "^\\d{4}-\\d{2}$"),
                                        "badRegex",
                                                Map.of("type", "string", "pattern", "[unclosed")));

        // emoji 占用 2 个 UTF-16 char 但只有 1 个 Unicode 码点，应按码点计长
        ValidationResult shortEmoji =
                validator.parseAndValidate("{\"month\":\"😀\"}", schema);
        assertFalse(shortEmoji.valid());
        assertTrue(shortEmoji.errorMessage().contains("长度不能少于 2 个字符"));

        // 2 个 emoji（2 码点）满足 minLength=2 但不匹配月份正则
        ValidationResult twoEmojis =
                validator.parseAndValidate("{\"month\":\"😀😀\"}", schema);
        assertFalse(twoEmojis.valid());
        assertTrue(twoEmojis.errorMessage().contains("正则表达式"));

        assertTrue(
                validator
                        .parseAndValidate("{\"month\":\"2026-11\",\"badRegex\":\"ok\"}", schema)
                        .valid());
    }

    @Test
    void validatesNumberBoundsDraft04AndDraft2020AndMultipleOf() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "modern",
                                                Map.of(
                                                        "type", "number",
                                                        "exclusiveMinimum", 0,
                                                        "exclusiveMaximum", 10,
                                                        "multipleOf", 0.5),
                                        "draft04",
                                                Map.of(
                                                        "type", "integer",
                                                        "minimum", 1,
                                                        "exclusiveMinimum", true,
                                                        "maximum", 5,
                                                        "exclusiveMaximum", true)));

        assertTrue(validator.parseAndValidate("{\"modern\":1.5,\"draft04\":3}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"modern\":0}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"modern\":10}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"modern\":1.3}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"draft04\":1}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"draft04\":5}", schema).valid());
    }

    @Test
    void validatesArraysItemsPrefixItemsTupleAndUniqueItems() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "list",
                                                Map.of(
                                                        "type", "array",
                                                        "minItems", 1,
                                                        "maxItems", 3,
                                                        "uniqueItems", true,
                                                        "items", Map.of("type", "integer")),
                                        "prefix",
                                                Map.of(
                                                        "type", "array",
                                                        "prefixItems",
                                                                List.of(
                                                                        Map.of("type", "string"),
                                                                        Map.of("type", "integer")),
                                                        "items", Map.of("type", "boolean")),
                                        "tuple",
                                                Map.of(
                                                        "type", "array",
                                                        "items",
                                                                List.of(
                                                                        Map.of("type", "string"),
                                                                        Map.of("type", "integer")),
                                                        "additionalItems", false)));

        assertTrue(
                validator
                        .parseAndValidate(
                                "{\"list\":[1,2],\"prefix\":[\"a\",1,true],\"tuple\":[\"x\",9]}",
                                schema)
                        .valid());

        // 1 与 1.0 虽类型不同（但若放宽为 number），按语义相等判断重复；此处 1 与 1 重复
        assertFalse(validator.parseAndValidate("{\"list\":[1,1]}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"list\":[]}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"list\":[1,2,3,4]}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"prefix\":[\"a\",1,\"bad\"]}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"tuple\":[\"x\",9,\"extra\"]}", schema).valid());

        // uniqueItems 区分 boolean true 与 integer 1
        Map<String, Object> mixedUniqueSchema =
                Map.of(
                        "type", "object",
                        "properties", Map.of("arr", Map.of("type", "array", "uniqueItems", true)));
        assertTrue(validator.parseAndValidate("{\"arr\":[true,1]}", mixedUniqueSchema).valid());
        assertFalse(validator.parseAndValidate("{\"arr\":[1,1.0]}", mixedUniqueSchema).valid());
    }

    @Test
    void validatesEnumConstNullableAndCombinatorsIncludingPythonAnyOfNull() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "status", Map.of("enum", List.of("open", "closed")),
                                        "version", Map.of("const", 1),
                                        "note", Map.of("type", "string", "nullable", true),
                                        "employee_no",
                                                Map.of(
                                                        "anyOf",
                                                        List.of(
                                                                Map.of(
                                                                        "type", "string",
                                                                        "minLength", 3),
                                                                Map.of("type", "null"))),
                                        "allChecked",
                                                Map.of(
                                                        "allOf",
                                                        List.of(
                                                                Map.of("type", "integer"),
                                                                Map.of("minimum", 10))),
                                        "choice",
                                                Map.of(
                                                        "oneOf",
                                                        List.of(
                                                                Map.of(
                                                                        "type", "integer",
                                                                        "maximum", 5),
                                                                Map.of(
                                                                        "type", "integer",
                                                                        "minimum", 3))),
                                        "forbidden", Map.of("not", Map.of("const", "secret"))));

        assertTrue(
                validator
                        .parseAndValidate(
                                "{\"status\":\"open\",\"version\":1,\"note\":null,\"employee_no\":null,\"allChecked\":12,\"choice\":1,\"forbidden\":\"ok\"}",
                                schema)
                        .valid());

        // anyOf(["string(minLength:3)", "null"]) 在收到非 null 错误值时应透出非 null 分支的具体错误
        ValidationResult anyOfSpecific =
                validator.parseAndValidate("{\"employee_no\":123}", schema);
        assertFalse(anyOfSpecific.valid());
        assertTrue(anyOfSpecific.errorMessage().contains("employee_no"));
        assertTrue(anyOfSpecific.errorMessage().contains("期望 string"));

        // oneOf 同时命中两个分支（4 <= 5 且 4 >= 3）必须报错
        ValidationResult oneOfOverlap = validator.parseAndValidate("{\"choice\":4}", schema);
        assertFalse(oneOfOverlap.valid());
        assertTrue(oneOfOverlap.errorMessage().contains("oneOf"));

        // enum / const / not 报错
        assertFalse(validator.parseAndValidate("{\"status\":\"pending\"}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"version\":true}", schema).valid());
        assertFalse(validator.parseAndValidate("{\"forbidden\":\"secret\"}", schema).valid());
    }

    @Test
    void resolvesLocalDefsRefsHandlesRecursionAndIgnoresExternalRefs() {
        Map<String, Object> schema =
                Map.of(
                        "type", "object",
                        "$defs",
                                Map.of(
                                        "Node",
                                        Map.of(
                                                "type", "object",
                                                "properties",
                                                        Map.of(
                                                                "val", Map.of("type", "integer"),
                                                                "next",
                                                                        Map.of(
                                                                                "$ref",
                                                                                "#/$defs/Node")),
                                                "required", List.of("val"))),
                        "definitions",
                                Map.of("ExternalSafe", Map.of("$ref", "https://example.com/s.json")),
                        "properties",
                                Map.of(
                                        "head", Map.of("$ref", "#/$defs/Node"),
                                        "ext", Map.of("$ref", "#/definitions/ExternalSafe")));

        assertTrue(
                validator
                        .parseAndValidate(
                                "{\"head\":{\"val\":1,\"next\":{\"val\":2}},\"ext\":\"anything\"}",
                                schema)
                        .valid());

        ValidationResult nestedErr =
                validator.parseAndValidate(
                        "{\"head\":{\"val\":1,\"next\":{\"val\":\"bad\"}}}", schema);
        assertFalse(nestedErr.valid());
        assertTrue(nestedErr.errorMessage().contains("head.next.val"));

        // 同路径自引用死循环保护
        Map<String, Object> selfCycleSchema =
                Map.of("$defs", Map.of("Loop", Map.of("$ref", "#/$defs/Loop")), "$ref", "#/$defs/Loop");
        assertTrue(validator.parseAndValidate("{}", selfCycleSchema).valid());
    }

    @Test
    void validateMapPrefixesNestedPathsCorrectly() {
        Map<String, Object> paramSchema =
                Map.of(
                        "type", "object",
                        "properties", Map.of("month", Map.of("type", "string", "minLength", 7)),
                        "required", List.of("month"));

        ValidationResult res =
                validator.validateMap(Map.of("month", "2026"), paramSchema, "parameters");
        assertFalse(res.valid());
        assertTrue(res.errorMessage().contains("parameters.month"));

        ValidationResult missing = validator.validateMap(Map.of(), paramSchema, "parameters");
        assertFalse(missing.valid());
        assertTrue(missing.errorMessage().contains("parameters.month"));
    }
}
