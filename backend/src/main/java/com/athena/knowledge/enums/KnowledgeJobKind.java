package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 知识库异步任务类型枚举。
 */
public enum KnowledgeJobKind implements CodedEnum {
    INGEST("ingest"),
    REINDEX("reindex"),
    CLEANUP("cleanup"),
    INDEX_CLEANUP("index_cleanup");

    @EnumValue
    private final String value;

    KnowledgeJobKind(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static KnowledgeJobKind fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (KnowledgeJobKind kind : values()) {
            if (kind.value.equals(normalized)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("knowledge_job_kind_invalid: " + raw);
    }
}
