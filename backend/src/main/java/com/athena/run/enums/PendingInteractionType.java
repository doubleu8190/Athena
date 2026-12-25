package com.athena.run.enums;

import com.athena.common.enums.CodedEnum;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 待用户处理交互项类型枚举。
 */
public enum PendingInteractionType implements CodedEnum {
    TOOL_APPROVAL("tool_approval"),
    USER_INPUT("user_input");

    private final String value;

    PendingInteractionType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static PendingInteractionType fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (PendingInteractionType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("pending_interaction_type_invalid: " + raw);
    }
}
