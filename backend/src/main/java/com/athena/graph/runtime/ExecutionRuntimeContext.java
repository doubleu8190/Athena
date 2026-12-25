package com.athena.graph.runtime;

import java.time.Instant;
import java.util.Objects;

public record ExecutionRuntimeContext(
        String runId,
        String threadId,
        String branchId,
        String workerId,
        long executionEpoch,
        CancellationToken cancellationToken,
        GraphStreamSink streamSink,
        Instant deadlineAt) {

    public ExecutionRuntimeContext {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(workerId, "workerId");
        cancellationToken = cancellationToken == null
                ? new CancellationToken(runId, workerId, executionEpoch)
                : cancellationToken;
        streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
    }
}
