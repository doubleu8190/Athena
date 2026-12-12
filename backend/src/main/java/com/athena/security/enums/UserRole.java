package com.athena.security.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 企业分权角色枚举：超级管理员、部门管理员与普通成员。
 */
public enum UserRole implements CodedEnum {
    SUPER_ADMIN("super_admin"),
    DEPT_ADMIN("dept_admin"),
    MEMBER("member");

    @EnumValue
    private final String value;

    UserRole(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static UserRole fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (UserRole role : values()) {
            if (role.value.equals(normalized)) {
                return role;
            }
        }
        throw new IllegalArgumentException("user_role_invalid: " + raw);
    }
}
