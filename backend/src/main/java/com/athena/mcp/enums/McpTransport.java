package com.athena.mcp.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * MCP 服务器传输协议枚举。
 */
public enum McpTransport implements CodedEnum {
    STREAMABLE_HTTP("streamable_http"),
    STDIO("stdio");

    @EnumValue
    private final String value;

    McpTransport(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static McpTransport fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (McpTransport t : values()) {
            if (t.value.equals(normalized)) {
                return t;
            }
        }
        throw new IllegalArgumentException("mcp_transport_invalid: " + raw);
    }
}
