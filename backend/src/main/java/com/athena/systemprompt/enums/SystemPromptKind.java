package com.athena.systemprompt.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 系统提示词类型枚举：主对话提示词与上下文压缩提示词。
 */
public enum SystemPromptKind implements CodedEnum {
    MAIN("main"),
    COMPRESSION("compression");

    @EnumValue
    private final String value;

    SystemPromptKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SystemPromptKind fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SystemPromptKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("system_prompt_kind_invalid: " + raw);
    }
}
