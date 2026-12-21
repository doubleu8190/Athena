package com.athena.common.enums;

import com.baomidou.mybatisplus.annotation.EnumValue;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 秘密集合绑定的业务用途枚举，用于构造不可跨用途复用的 AES-GCM AAD。
 */
public enum SecretPurpose implements CodedEnum {
    HTTP_HEADERS("http_headers"),
    STDIO_ENVIRONMENT("stdio_environment"),
    LLM_PROVIDER_API_KEY("llm_provider_api_key");

    @EnumValue
    private final String value;

    SecretPurpose(String value) {
        this.value = value;
    }

    @JsonValue
    @Override
    public String value() {
        return value;
    }

    @JsonCreator
    public static SecretPurpose fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim();
        for (SecretPurpose purpose : values()) {
            if (purpose.value.equals(normalized)) {
                return purpose;
            }
        }
        throw new IllegalArgumentException("secret_purpose_invalid: " + raw);
    }
}
