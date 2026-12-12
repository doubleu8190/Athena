package com.athena.eval.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 评测运行时的工具执行隔离模式枚举。
 */
public enum EvalToolExecutionMode implements CodedEnum {
    MOCK_EXTERNAL("MOCK_EXTERNAL"),
    READ_ONLY_LIVE("READ_ONLY_LIVE"),
    LIVE_WITH_MOCK("LIVE_WITH_MOCK");

    @EnumValue
    private final String value;

    EvalToolExecutionMode(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static EvalToolExecutionMode fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (EvalToolExecutionMode mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("eval_tool_execution_mode_invalid: " + raw);
    }
}
