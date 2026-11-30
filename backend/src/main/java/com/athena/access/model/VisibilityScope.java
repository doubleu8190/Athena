package com.athena.access.model;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 资产可见层级：公司全局、部门协作或个人私有。
 */
public enum VisibilityScope {
    COMPANY("company"),
    DEPARTMENT("department"),
    PERSONAL("personal");

    private final String value;

    VisibilityScope(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public static VisibilityScope fromValue(String raw) {
        for (VisibilityScope scope : values()) {
            if (scope.value.equals(raw)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("visibility_scope_invalid: " + raw);
    }
}
