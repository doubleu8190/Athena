package com.athena.subagent.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import org.springframework.lang.Nullable;

import java.util.Locale;

/**
 * 子智能体执行模式：标准 ReAct 循环或绑定的声明式图。
 */
public enum SubagentExecutionMode implements CodedEnum {
    REACT("REACT"),
    DECLARATIVE_GRAPH("DECLARATIVE_GRAPH");

    @EnumValue
    private final String value;

    SubagentExecutionMode(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    /**
     * 解析外部传入的执行模式值；空白输入返回 {@code null}，由上层显式决定默认模式。
     */
    @Nullable
    @JsonCreator
    public static SubagentExecutionMode fromValue(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (SubagentExecutionMode mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("subagent_execution_mode_invalid");
    }
}
