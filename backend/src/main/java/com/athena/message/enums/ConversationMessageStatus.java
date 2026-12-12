package com.athena.message.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 会话展示消息状态枚举。
 */
public enum ConversationMessageStatus implements CodedEnum {
    PENDING("pending"),
    STREAMING("streaming"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    @EnumValue
    private final String value;

    ConversationMessageStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ConversationMessageStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (ConversationMessageStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("conversation_message_status_invalid: " + raw);
    }
}
