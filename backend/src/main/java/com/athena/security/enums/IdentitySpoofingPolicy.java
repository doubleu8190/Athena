package com.athena.security.enums;

import com.athena.common.enums.CodedEnum;
import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * MCP 工具操作人身份参数伪造处置策略枚举。
 */
public enum IdentitySpoofingPolicy implements CodedEnum {
    OVERRIDE("override"),
    REJECT("reject");

    @EnumValue
    private final String value;

    IdentitySpoofingPolicy(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static IdentitySpoofingPolicy fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (IdentitySpoofingPolicy policy : values()) {
            if (policy.value.equals(normalized)) {
                return policy;
            }
        }
        throw new IllegalArgumentException("identity_spoofing_policy_invalid: " + raw);
    }
}
