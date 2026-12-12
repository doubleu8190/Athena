package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 工具来源类型枚举：内置工具或 MCP 工具。
 */
public enum ToolKind implements CodedEnum {
    BUILTIN("builtin"),
    MCP("mcp");

    @EnumValue
    private final String value;

    ToolKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ToolKind fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (ToolKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("tool_kind_invalid: " + raw);
    }
}
