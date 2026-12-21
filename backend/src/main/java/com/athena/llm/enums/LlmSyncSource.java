package com.athena.llm.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * LLM 模型配置的来源枚举。
 */
public enum LlmSyncSource implements CodedEnum {
    MANUAL("manual"),
    SYNCED("synced");

    @EnumValue
    private final String value;

    LlmSyncSource(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static LlmSyncSource fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (LlmSyncSource source : values()) {
            if (source.value.equals(normalized)) {
                return source;
            }
        }
        throw new IllegalArgumentException("llm_sync_source_invalid: " + raw);
    }
}
