package com.athena.graph.checkpoint.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;

public enum GraphKind {
    CODE("CODE"),
    DECLARATIVE("DECLARATIVE");

    @EnumValue
    private final String value;

    GraphKind(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
