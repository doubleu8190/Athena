package com.athena.common.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum EvalToolExecutionMode implements CodedEnum {
    MOCK_EXTERNAL("MOCK_EXTERNAL"),
    READ_ONLY_LIVE("READ_ONLY_LIVE"),
    LIVE_WITH_MOCK("LIVE_WITH_MOCK"),
    ISOLATED_LIVE("ISOLATED_LIVE");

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
