package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum ToolEffectStatus {
    IN_FLIGHT("IN_FLIGHT"),
    COMMITTED("COMMITTED"),
    FAILED("FAILED"),
    UNKNOWN("UNKNOWN");

    @EnumValue
    private final String value;

    ToolEffectStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
