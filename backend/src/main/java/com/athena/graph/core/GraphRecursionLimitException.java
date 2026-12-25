package com.athena.graph.core;

public class GraphRecursionLimitException extends RuntimeException {

    private final int recursionLimit;

    public GraphRecursionLimitException(String graphVersionId, int recursionLimit) {
        super(
                "Graph '"
                        + graphVersionId
                        + "' exceeded recursion limit of "
                        + recursionLimit
                        + " supersteps");
        this.recursionLimit = recursionLimit;
    }

    public int recursionLimit() {
        return recursionLimit;
    }
}
