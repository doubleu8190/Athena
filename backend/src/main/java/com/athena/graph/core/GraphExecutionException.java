package com.athena.graph.core;

public class GraphExecutionException extends RuntimeException {

    private final String errorCode;

    public GraphExecutionException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public GraphExecutionException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
