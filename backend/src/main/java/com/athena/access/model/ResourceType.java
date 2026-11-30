package com.athena.access.model;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 接入统一三层可见性授权引擎的四类核心资产类型。
 */
public enum ResourceType {
    KNOWLEDGE_BASE("knowledge_base"),
    SKILL("skill"),
    MCP_SERVER("mcp_server"),
    SUBAGENT("subagent");

    private final String value;

    ResourceType(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public boolean supportsPersonalScope() {
        return this == KNOWLEDGE_BASE || this == SKILL;
    }

    public boolean isDeptAdminManageable() {
        return this == KNOWLEDGE_BASE || this == SKILL;
    }

    public static ResourceType fromValue(String raw) {
        for (ResourceType type : values()) {
            if (type.value.equals(raw)) {
                return type;
            }
        }
        throw new IllegalArgumentException("resource_type_invalid: " + raw);
    }
}
