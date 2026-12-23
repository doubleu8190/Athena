package com.athena.access.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 资产可见层级：公司全局、部门协作或个人私有。
 */
public enum VisibilityScope implements CodedEnum {
    COMPANY("company"),
    DEPARTMENT("department"),
    PERSONAL("personal"),
    RESTRICTED("restricted");

    @EnumValue
    private final String value;

    VisibilityScope(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static VisibilityScope fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip();
        for (VisibilityScope scope : values()) {
            if (scope.value.equals(normalized)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("visibility_scope_invalid: " + raw);
    }
}
