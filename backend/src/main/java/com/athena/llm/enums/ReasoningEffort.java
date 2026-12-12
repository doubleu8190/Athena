package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 大模型推理强度（reasoning_effort）枚举。
 */
public enum ReasoningEffort implements CodedEnum {
    NONE("none"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh");

    @EnumValue
    private final String value;

    ReasoningEffort(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static ReasoningEffort fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (ReasoningEffort effort : values()) {
            if (effort.value.equals(normalized)) {
                return effort;
            }
        }
        throw new IllegalArgumentException("reasoning_effort_invalid: " + raw);
    }
}
