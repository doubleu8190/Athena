package com.athena.graph.core;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum InterruptType {
    TOOL_APPROVAL("TOOL_APPROVAL"),
    USER_INPUT("USER_INPUT"),
    PLAN_REVIEW("PLAN_REVIEW"),
    HUMAN_TASK("HUMAN_TASK"),
    UNKNOWN_SIDE_EFFECT_CONFIRM("UNKNOWN_SIDE_EFFECT_CONFIRM");

    @EnumValue
    private final String value;

    InterruptType(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static InterruptType fromValue(String raw) {
        for (InterruptType item : values()) {
            if (item.value.equals(raw)) {
                return item;
            }
        }
        throw new IllegalArgumentException("Unknown InterruptType: " + raw);
    }
}
