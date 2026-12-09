package com.athena.preference.model;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 显式记忆的创建来源。
 */
public enum UserMemorySource {
    MANUAL("manual"),
    CHAT_EXPLICIT("chat_explicit"),
    CHAT_AUTO("chat_auto");

    private final String value;

    UserMemorySource(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public static UserMemorySource fromValue(String raw) {
        for (UserMemorySource source : values()) {
            if (source.value.equals(raw)) {
                return source;
            }
        }
        throw new IllegalArgumentException("user_memory_source_invalid: " + raw);
    }
}
