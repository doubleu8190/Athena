package com.athena.preference.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 显式记忆的创建来源。
 */
public enum UserMemorySource implements CodedEnum {
    MANUAL("manual"),
    CHAT_EXPLICIT("chat_explicit"),
    CHAT_AUTO("chat_auto");

    @EnumValue
    private final String value;

    UserMemorySource(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static UserMemorySource fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (UserMemorySource source : values()) {
            if (source.value.equals(normalized)) {
                return source;
            }
        }
        throw new IllegalArgumentException("user_memory_source_invalid: " + raw);
    }
}
