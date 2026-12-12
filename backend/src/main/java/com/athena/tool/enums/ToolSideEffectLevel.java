package com.athena.tool.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 工具副作用等级枚举：只读、写操作或未知。
 */
public enum ToolSideEffectLevel implements CodedEnum {
    READ_ONLY("READ_ONLY"),
    WRITE("WRITE"),
    UNKNOWN("UNKNOWN");

    @EnumValue
    private final String value;

    ToolSideEffectLevel(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ToolSideEffectLevel fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (ToolSideEffectLevel level : values()) {
            if (level.value.equals(normalized)) {
                return level;
            }
        }
        throw new IllegalArgumentException("tool_side_effect_level_invalid: " + raw);
    }
}
