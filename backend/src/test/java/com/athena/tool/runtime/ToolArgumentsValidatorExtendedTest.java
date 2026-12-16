package com.athena.tool.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.common.JsonSchemaArgumentsValidator.ValidationOutcome;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolArgumentsValidatorExtendedTest {

    private final ToolArgumentsValidator validator = new ToolArgumentsValidator();

    @Test
    void parseAndValidate_nonObjectRootsAndSyntaxErrors() {
        assertThat(validator.parseAndValidate("{bad json", Map.of("type", "object")).valid()).isFalse();
        assertThat(validator.parseAndValidate("[]", Map.of("type", "object")).errorMessage()).contains("array");
        assertThat(validator.parseAndValidate("\"str\"", Map.of("type", "object")).errorMessage()).contains("string");
        assertThat(validator.parseAndValidate("true", Map.of("type", "object")).errorMessage()).contains("boolean");
        assertThat(validator.parseAndValidate("42", Map.of("type", "object")).errorMessage()).contains("integer");
        assertThat(validator.parseAndValidate("3.14", Map.of("type", "object")).errorMessage()).contains("number");
        assertThat(validator.parseAndValidate("null", Map.of("type", "object")).errorMessage()).contains("null");
        assertThat(validator.parseAndValidate("   ", Map.of()).valid()).isTrue();
    }

    @Test
    void validateMap_coversAllTranslatedConstraintTypesAndNumbers() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("reqField"));
        schema.put("dependentRequired", Map.of("trigger", List.of("depField")));
        schema.put("additionalProperties", false);
        schema.put("minProperties", 2);
        schema.put("maxProperties", 15);
        schema.put("properties", Map.ofEntries(
                Map.entry("reqField", Map.of("type", "string")),
                Map.entry("trigger", Map.of("type", "string")),
                Map.entry("depField", Map.of("type", "string")),
                Map.entry("strMin", Map.of("type", "string", "minLength", 3)),
                Map.entry("strMax", Map.of("type", "string", "maxLength", 2)),
                Map.entry("strPat", Map.of("type", "string", "pattern", "^[a-z]+$")),
                Map.entry("numMin", Map.of("type", "number", "minimum", 10)),
                Map.entry("numExMin", Map.of("type", "number", "exclusiveMinimum", 10)),
                Map.entry("numMax", Map.of("type", "number", "maximum", 5)),
                Map.entry("numExMax", Map.of("type", "number", "exclusiveMaximum", 5)),
                Map.entry("numMul", Map.of("type", "number", "multipleOf", 5)),
                Map.entry("arrMin", Map.of("type", "array", "minItems", 2)),
                Map.entry("arrMax", Map.of("type", "array", "maxItems", 1)),
                Map.entry("arrUniq", Map.of("type", "array", "uniqueItems", true)),
                Map.entry("arrContains", Map.of("type", "array", "contains", Map.of("type", "integer"))),
                Map.entry("enumVal", Map.of("type", "string", "enum", List.of("a", "b"))),
                Map.entry("constVal", Map.of("const", "fixed")),
                Map.entry("anyVal", Map.of("anyOf", List.of(Map.of("type", "string"), Map.of("type", "integer")))),
                Map.entry("oneVal0", Map.of("oneOf", List.of(Map.of("type", "string"), Map.of("type", "integer")))),
                Map.entry("oneVal2", Map.of("oneOf", List.of(Map.of("type", "number"), Map.of("minimum", 0)))),
                Map.entry("notVal", Map.of("not", Map.of("type", "string"))),
                Map.entry("objSmall", Map.of("type", "object", "minProperties", 2)),
                Map.entry("objBig", Map.of("type", "object", "maxProperties", 1))
        ));

        Map<String, Object> bad1 = new LinkedHashMap<>();
        bad1.put("trigger", "on");
        bad1.put("extra", 1);
        bad1.put("strMin", "a");
        bad1.put("strMax", "abc");
        bad1.put("strPat", "123");
        bad1.put("numMin", 5);
        bad1.put("numExMin", 10);
        bad1.put("numMax", 9);
        bad1.put("numExMax", 5);
        bad1.put("numMul", 7);
        ValidationOutcome r1 = validator.validateMap(bad1, schema, "params");
        assertThat(r1.valid()).isFalse();
        assertThat(r1.errors()).isNotEmpty();

        Map<String, Object> bad2 = new LinkedHashMap<>();
        bad2.put("reqField", "ok");
        bad2.put("arrMin", List.of(1));
        bad2.put("arrMax", List.of(1, 2));
        bad2.put("arrUniq", List.of(1, 1.0));
        bad2.put("arrContains", List.of("x"));
        bad2.put("enumVal", "z");
        bad2.put("constVal", "other");
        bad2.put("anyVal", true);
        bad2.put("oneVal0", true);
        bad2.put("oneVal2", 5);
        bad2.put("notVal", "forbidden");
        bad2.put("objSmall", Map.of("k", 1));
        bad2.put("objBig", Map.of("a", 1, "b", 2));
        ValidationOutcome r2 = validator.validateMap(bad2, schema, "");
        assertThat(r2.valid()).isFalse();
        assertThat(r2.errors()).hasSizeLessThanOrEqualTo(10);

        // Non-finite float/double and BigDecimal/BigInteger canonicalization
        Map<String, Object> nonFinite = new LinkedHashMap<>();
        nonFinite.put("x", Double.NaN);
        ValidationOutcome rNaN = validator.validateMap(nonFinite, Map.of("type", "object"), "p");
        assertThat(rNaN.valid()).isFalse();
        assertThat(rNaN.errorMessage()).contains("有限数值");

        Map<String, Object> bigNums = new LinkedHashMap<>();
        bigNums.put("bi", BigInteger.valueOf(10));
        bigNums.put("bd", new BigDecimal("0.00"));
        bigNums.put("dec", new BigDecimal("2.50"));
        assertThat(validator.validateMap(bigNums, Map.of("type", "object"), "").valid()).isTrue();
    }

    @Test
    void schemaNormalization_refsCyclesTuplesDraft04AndRegexSanitization() {
        // External $ref blocked
        Map<String, Object> externalRef = Map.of("$ref", "https://example.com/schema.json");
        assertThat(validator.validateMap(Map.of(), externalRef, "").errorMessage()).contains("外部 $ref");

        // Unproductive $ref cycle (#/$defs/a -> #/$defs/b -> #/$defs/a) + escaped pointer
        Map<String, Object> cyclicRef = Map.of(
                "type", "object",
                "$defs", Map.of(
                        "a", Map.of("$ref", "#/$defs/b"),
                        "b", Map.of("$ref", "#/$defs/a"),
                        "arr", List.of(Map.of("type", "string"))),
                "properties", Map.of(
                        "x", Map.of("$ref", "#/$defs/a"),
                        "y", Map.of("$ref", "#/$defs/arr/0"),
                        "badIdx", Map.of("$ref", "#/$defs/arr/notanumber")));
        ValidationOutcome cycRes = validator.validateMap(Map.of("x", "hi"), cyclicRef, "");
        assertThat(cycRes).isNotNull();

        // Draft-04 boolean exclusiveMinimum/exclusiveMaximum + Draft-07 tuple items + dependencies + invalid regex
        Map<String, Object> legacySchema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "n", Map.of("type", "number", "minimum", 1, "exclusiveMinimum", true, "maximum", 10, "exclusiveMaximum", false),
                        "tuple", Map.of("type", "array", "items", List.of(Map.of("type", "string")), "additionalItems", false),
                        "badRegex", Map.of("type", "string", "pattern", "[unclosed")),
                "patternProperties", Map.of("[invalid", Map.of("type", "string")),
                "dependencies", Map.of("n", Map.of("required", List.of("tuple"))));
        ValidationOutcome legBad = validator.validateMap(Map.of("n", 1, "tuple", List.of("a", "extra")), legacySchema, "");
        assertThat(legBad.valid()).isFalse();

        // Unresolvable local ref
        Map<String, Object> brokenRef = Map.of(
                "type", "object",
                "properties", Map.of("x", Map.of("$ref", "#/$defs/missing")));
        ValidationOutcome brokenRes = validator.validateMap(Map.of("x", 1), brokenRef, "");
        assertThat(brokenRes.valid()).isFalse();
    }
}
