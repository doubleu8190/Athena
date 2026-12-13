package com.athena.common;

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
