package com.athena.llm.client;

/**
 * 跨协议统一的 LLM 客户端异常，归一化错误码并可选透传上游请求 ID。
 */
public class LlmClientException extends RuntimeException {

    private final String errorCode;
    private final int statusCode;
    private final String upstreamRequestId;

    public LlmClientException(String errorCode, String message) {
        this(errorCode, 0, message, null, null);
    }

    public LlmClientException(
            String errorCode, int statusCode, String message, Throwable cause) {
        this(errorCode, statusCode, message, null, cause);
    }

    public LlmClientException(
            String errorCode,
            int statusCode,
            String message,
            String upstreamRequestId,
            Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.statusCode = statusCode;
        this.upstreamRequestId = upstreamRequestId;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getUpstreamRequestId() {
        return upstreamRequestId;
    }
}
