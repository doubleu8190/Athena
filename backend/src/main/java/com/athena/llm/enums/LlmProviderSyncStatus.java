package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * LLM 供应商最近一次模型同步的结果状态枚举。
 */
public enum LlmProviderSyncStatus implements CodedEnum {
    SUCCESS("success"),
    FAILED("failed");

    @EnumValue
    private final String value;

    LlmProviderSyncStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static LlmProviderSyncStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (LlmProviderSyncStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("llm_provider_sync_status_invalid: " + raw);
    }
}
