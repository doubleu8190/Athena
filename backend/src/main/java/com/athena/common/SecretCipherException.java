package com.athena.common;

/**
 * 秘密封装、密钥配置或解封失败异常（异常消息仅包含固定安全错误码，绝不泄露密钥或明文）。
 */
public class SecretCipherException extends RuntimeException {

    private final String code;

    public SecretCipherException(String code) {
        super(code);
        this.code = code;
    }

    public SecretCipherException(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
