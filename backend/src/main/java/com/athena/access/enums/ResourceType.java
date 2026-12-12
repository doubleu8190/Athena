package com.athena.access.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 接入统一三层可见性授权引擎的四类核心资产类型。
 */
public enum ResourceType implements CodedEnum {
    KNOWLEDGE_BASE("knowledge_base"),
    SKILL("skill"),
    MCP_SERVER("mcp_server"),
    SUBAGENT("subagent");

    @EnumValue
    private final String value;

    ResourceType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    public boolean supportsPersonalScope() {
        return this == KNOWLEDGE_BASE || this == SKILL;
    }

    public boolean isDeptAdminManageable() {
        return this == KNOWLEDGE_BASE || this == SKILL;
    }

    @JsonCreator
    public static ResourceType fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (ResourceType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("resource_type_invalid: " + raw);
    }
}
