package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum ThreadBranchStatus {
    ACTIVE("ACTIVE"),
    ARCHIVED("ARCHIVED"),
    EVAL("EVAL");

    @EnumValue
    private final String value;

    ThreadBranchStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
