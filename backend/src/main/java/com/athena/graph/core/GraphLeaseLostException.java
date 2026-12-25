package com.athena.graph.core;

public class GraphLeaseLostException extends RuntimeException {

    private final String runId;
    private final String workerId;
    private final long executionEpoch;

    public GraphLeaseLostException(String runId, String workerId, long executionEpoch) {
        super(
                "Lease lost for graph run '"
                        + runId
                        + "' (workerId="
                        + workerId
                        + ", epoch="
                        + executionEpoch
                        + ")");
        this.runId = runId;
        this.workerId = workerId;
        this.executionEpoch = executionEpoch;
    }

    public String runId() {
        return runId;
    }

    public String workerId() {
        return workerId;
    }

    public long executionEpoch() {
        return executionEpoch;
    }
}
