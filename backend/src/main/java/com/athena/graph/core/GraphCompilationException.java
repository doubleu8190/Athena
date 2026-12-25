package com.athena.graph.core;

public class GraphCompilationException extends RuntimeException {

    public GraphCompilationException(String message) {
        super(message);
    }

    public GraphCompilationException(String message, Throwable cause) {
        super(message, cause);
    }
}
