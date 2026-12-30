package com.athena.tool.pipeline;

import com.baomidou.mybatisplus.annotation.EnumValue;

/** 工具副作用对账状态：未进入对账、待对账、已解决。 */
public enum ToolEffectReconciliationStatus {
    NONE("NONE"),
    PENDING("PENDING"),
    RESOLVED("RESOLVED");

    @EnumValue private final String value;

    ToolEffectReconciliationStatus(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
