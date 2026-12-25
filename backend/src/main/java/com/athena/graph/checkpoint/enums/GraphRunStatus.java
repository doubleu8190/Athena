package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum GraphRunStatus {
    QUEUED("QUEUED"),
    RUNNING("RUNNING"),
    WAITING_FOR_INTERACTION("WAITING_FOR_INTERACTION"),
    CANCELLING("CANCELLING"),
    COMPLETED("COMPLETED"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED");

    @EnumValue
    private final String value;

    GraphRunStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
