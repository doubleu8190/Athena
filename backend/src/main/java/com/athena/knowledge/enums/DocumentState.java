package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 文档版本处理状态枚举。
 */
public enum DocumentState implements CodedEnum {
    QUEUED("queued"),
    PROCESSING("processing"),
    READY("ready"),
    FAILED("failed");

    @EnumValue
    private final String value;

    DocumentState(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static DocumentState fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (DocumentState s : values()) {
            if (s.value.equals(normalized)) {
                return s;
            }
        }
        return QUEUED;
    }
}
