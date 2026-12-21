package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * LLM 模型配置与上游目录的同步状态枚举。
 */
public enum LlmSyncStatus implements CodedEnum {
    ACTIVE("active"),
    MISSING_UPSTREAM("missing_upstream");

    @EnumValue
    private final String value;

    LlmSyncStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static LlmSyncStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (LlmSyncStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("llm_sync_status_invalid: " + raw);
    }
}
