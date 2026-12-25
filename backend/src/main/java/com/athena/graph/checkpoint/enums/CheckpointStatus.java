package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum CheckpointStatus {
    COMMITTED("COMMITTED"),
    INTERRUPTED("INTERRUPTED");

    @EnumValue
    private final String value;

    CheckpointStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
