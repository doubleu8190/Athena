package com.athena.access.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * resource_visibility_grants 支持的授权对象类型。
 */
public enum GrantTargetType implements CodedEnum {
    DEPARTMENT("department"),
    ROLE("role"),
    USER("user");

    @EnumValue
    private final String value;

    GrantTargetType(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static GrantTargetType fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (GrantTargetType type : values()) {
            if (type.value.equals(normalized)) {
                return type;
            }
        }
        throw new IllegalArgumentException("grant_target_type_invalid: " + raw);
    }
}
