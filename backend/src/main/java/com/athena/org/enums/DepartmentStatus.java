package com.athena.org.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 部门状态枚举。
 */
public enum DepartmentStatus implements CodedEnum {
    ACTIVE("active"),
    ARCHIVED("archived");

    @EnumValue
    private final String value;

    DepartmentStatus(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static DepartmentStatus fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (DepartmentStatus status : values()) {
            if (status.value.equals(normalized)) {
                return status;
            }
        }
        throw new IllegalArgumentException("department_status_invalid: " + raw);
    }
}
