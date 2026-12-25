package com.athena.graph.core;

public class GraphCheckpointException extends RuntimeException {

    public GraphCheckpointException(String message) {
        super(message);
    }

    public GraphCheckpointException(String message, Throwable cause) {
        super(message, cause);
    }
}
