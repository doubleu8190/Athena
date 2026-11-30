package com.athena.common;

/**
 * 秘密集合绑定的业务用途枚举，用于构造不可跨用途复用的 AES-GCM AAD。
 */
public enum SecretPurpose {
    HTTP_HEADERS("http_headers"),
    STDIO_ENVIRONMENT("stdio_environment"),
    LLM_API_KEY("llm_api_key");

    private final String value;

    SecretPurpose(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }
}
