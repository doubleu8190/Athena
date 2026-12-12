package com.athena.memory.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 记忆写入结果状态枚举。
 */
public enum SaveMemoryStatus implements CodedEnum {
    CREATED("created"),
    UNCHANGED("unchanged");

    @EnumValue
    private final String value;

    SaveMemoryStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SaveMemoryStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SaveMemoryStatus s : values()) {
            if (s.value.equals(normalized)) {
                return s;
            }
        }
        throw new IllegalArgumentException("save_memory_status_invalid: " + raw);
    }
}
