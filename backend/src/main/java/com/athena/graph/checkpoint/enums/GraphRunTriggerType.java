package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum GraphRunTriggerType {
    USER_MESSAGE("USER_MESSAGE"),
    RESUME_INTERRUPT("RESUME_INTERRUPT"),
    FORK_RETRY("FORK_RETRY");

    @EnumValue
    private final String value;

    GraphRunTriggerType(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
