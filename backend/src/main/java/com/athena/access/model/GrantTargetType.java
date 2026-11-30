package com.athena.access.model;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * resource_visibility_grants 支持的授权对象类型。
 */
public enum GrantTargetType {
    DEPARTMENT("department"),
    ROLE("role");

    private final String value;

    GrantTargetType(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public static GrantTargetType fromValue(String raw) {
        for (GrantTargetType type : values()) {
            if (type.value.equals(raw)) {
                return type;
            }
        }
        throw new IllegalArgumentException("grant_target_type_invalid: " + raw);
    }
}
