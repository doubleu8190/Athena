package com.athena.web;

import org.springframework.http.HttpStatus;

/**
 * 统一领域业务异常（映射为约定 HTTP 状态码与稳定错误码 detail）。
 */
public class DomainException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String field;
    private final String memberPath;

    public DomainException(HttpStatus status, String code) {
        this(status, code, null, null);
    }

    public DomainException(HttpStatus status, String code, String field, String memberPath) {
        super(code);
        this.status = status;
        this.code = code;
        this.field = field;
        this.memberPath = memberPath;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getField() {
        return field;
    }

    public String getMemberPath() {
        return memberPath;
    }
}
