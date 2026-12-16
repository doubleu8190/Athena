package com.athena.security.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 用户身份认证来源枚举。
 */
public enum AuthProvider implements CodedEnum {
    LOCAL("local"),
    FEISHU("feishu"),
    MOCK("mock");

    @EnumValue
    private final String value;

    AuthProvider(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static AuthProvider fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (AuthProvider provider : values()) {
            if (provider.value.equals(normalized)) {
                return provider;
            }
        }
        throw new IllegalArgumentException("auth_provider_invalid: " + raw);
    }
}
