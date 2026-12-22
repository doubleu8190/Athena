package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * LLM 模型协议类型枚举。
 */
public enum LlmProtocol implements CodedEnum {
    CHAT_COMPLETIONS("chat_completions"),
    ANTHROPIC_MESSAGES("anthropic_messages");

    @EnumValue
    private final String value;

    LlmProtocol(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static LlmProtocol fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (LlmProtocol protocol : values()) {
            if (protocol.value.equals(normalized)) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("llm_protocol_invalid: " + raw);
    }
}
