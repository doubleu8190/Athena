package com.athena.session.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 会话与运行任务来源枚举。
 */
public enum SessionOrigin implements CodedEnum {
    USER("user");

    @EnumValue
    private final String value;

    SessionOrigin(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SessionOrigin fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SessionOrigin origin : values()) {
            if (origin.value.equals(normalized)) {
                return origin;
            }
        }
        throw new IllegalArgumentException("session_origin_invalid: " + raw);
    }
}
