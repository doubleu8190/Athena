package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum GraphVersionStatus {
    DRAFT("DRAFT"),
    PUBLISHED("PUBLISHED"),
    ARCHIVED("ARCHIVED");

    @EnumValue
    private final String value;

    GraphVersionStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
