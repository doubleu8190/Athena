package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测评分器类型枚举（规则评分、LLM 裁判或人工复核）。
 */
public enum EvalGraderType implements CodedEnum {
    RULE("rule"),
    LLM_JUDGE("llm_judge"),
    HUMAN("human");

    @EnumValue
    private final String value;

    EvalGraderType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalGraderType fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalGraderType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("eval_grader_type_invalid: " + raw);
    }
}
