package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测用例严重级别枚举。
 */
public enum EvalCaseSeverity implements CodedEnum {
    CRITICAL("critical"),
    NORMAL("normal"),
    SMOKE("smoke");

    @EnumValue
    private final String value;

    EvalCaseSeverity(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalCaseSeverity fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (EvalCaseSeverity severity : values()) {
            if (severity.value.equals(normalized)) {
                return severity;
            }
        }
        throw new IllegalArgumentException("eval_case_severity_invalid: " + raw);
    }
}
