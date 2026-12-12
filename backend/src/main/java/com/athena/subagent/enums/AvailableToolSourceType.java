package com.athena.subagent.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 子代理可选工具的来源类型枚举。
 */
public enum AvailableToolSourceType implements CodedEnum {
    BUILTIN("builtin"),
    MCP("mcp");

    @EnumValue
    private final String value;

    AvailableToolSourceType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static AvailableToolSourceType fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (AvailableToolSourceType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("available_tool_source_type_invalid: " + raw);
    }
}
