package com.athena.message.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 会话展示消息角色枚举：用户或助手。
 */
public enum ConversationMessageRole implements CodedEnum {
    USER("user"),
    ASSISTANT("assistant");

    @EnumValue
    private final String value;

    ConversationMessageRole(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ConversationMessageRole fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (ConversationMessageRole role : values()) {
            if (role.value.equals(normalized)) {
                return role;
            }
        }
        throw new IllegalArgumentException("conversation_message_role_invalid: " + raw);
    }
}
