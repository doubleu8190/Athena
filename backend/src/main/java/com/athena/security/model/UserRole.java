package com.athena.security.model;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 企业分权角色枚举：超级管理员、部门管理员与普通成员。
 */
public enum UserRole {
    SUPER_ADMIN("super_admin"),
    DEPT_ADMIN("dept_admin"),
    MEMBER("member");

    private final String value;

    UserRole(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public static UserRole fromValue(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("user_role_invalid");
        }
        for (UserRole role : values()) {
            if (role.value.equals(raw)) {
                return role;
            }
        }
        throw new IllegalArgumentException("user_role_invalid: " + raw);
    }
}
