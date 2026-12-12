package com.athena.message.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 会话消息中工具执行结果内容块（tool_result）的状态枚举。
 */
public enum ToolResultStatus implements CodedEnum {
    OK("ok"),
    SUCCESS("success"),
    COMPLETED("completed"),
    FAILED("failed"),
    ERROR("error"),
    CANCELLED("cancelled"),
    UNKNOWN("unknown");

    @EnumValue
    private final String value;

    ToolResultStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ToolResultStatus fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ToolResultStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("tool_result_status_invalid: " + raw);
    }
}
