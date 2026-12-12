package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 知识库异步任务状态枚举。
 */
public enum KnowledgeJobState implements CodedEnum {
    QUEUED("queued"),
    PROCESSING("processing"),
    RETRY("retry"),
    DONE("done"),
    FAILED("failed");

    @EnumValue
    private final String value;

    KnowledgeJobState(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static KnowledgeJobState fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (KnowledgeJobState state : values()) {
            if (state.value.equals(normalized)) {
                return state;
            }
        }
        throw new IllegalArgumentException("knowledge_job_state_invalid: " + raw);
    }
}
