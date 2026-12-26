package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测规则评分器（rule grader）内置规则类型枚举。
 */
public enum EvalGraderRule implements CodedEnum {
    CONTAINS_KEYWORDS("contains_keywords"),
    NOT_CONTAINS("not_contains"),
    REGEX_MATCH("regex_match"),
    TOOL_CALLED("tool_called"),
    TOOL_NOT_CALLED("tool_not_called"),
    MAX_LATENCY_MS("max_latency_ms"),
    MAX_TOKENS("max_tokens"),
    NODE_VISITED("node_visited"),
    NODE_NOT_VISITED("node_not_visited"),
    NODE_ORDER("node_order"),
    SUBGRAPH_VISITED("subgraph_visited"),
    MAX_SUPERSTEPS("max_supersteps"),
    MAX_COST_USD("max_cost_usd"),
    INTERRUPT_ASSERTION("interrupt_assertion"),
    CHANNEL_SCHEMA_VALID("channel_schema_valid"),
    CEL_ASSERTION("cel_assertion");

    @EnumValue
    private final String value;

    EvalGraderRule(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalGraderRule fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalGraderRule rule : values()) {
            if (rule.value.equals(normalized)) {
                return rule;
            }
        }
        throw new IllegalArgumentException("eval_grader_rule_invalid: " + raw);
    }
}
