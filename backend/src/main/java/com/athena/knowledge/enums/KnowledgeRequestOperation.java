package com.athena.knowledge.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 知识库导入幂等请求操作类型枚举。
 */
public enum KnowledgeRequestOperation implements CodedEnum {
    CREATE("create"),
    REPLACE("replace");

    @EnumValue
    private final String value;

    KnowledgeRequestOperation(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static KnowledgeRequestOperation fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (KnowledgeRequestOperation op : values()) {
            if (op.value.equals(normalized)) {
                return op;
            }
        }
        throw new IllegalArgumentException("knowledge_request_operation_invalid: " + raw);
    }
}
