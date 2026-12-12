package com.athena.file.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 会话文件文本提取状态枚举。
 */
public enum FileExtractionStatus implements CodedEnum {
    NONE("none"),
    READY("ready"),
    FAILED("failed");

    @EnumValue
    private final String value;

    FileExtractionStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static FileExtractionStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (FileExtractionStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("file_extraction_status_invalid: " + raw);
    }
}
