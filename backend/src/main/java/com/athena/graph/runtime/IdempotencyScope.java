package com.athena.graph.runtime;

import com.athena.common.Hashes;
import java.util.Objects;

public record IdempotencyScope(
        String threadId,
        String runId,
        String checkpointNs,
        String taskId) {

    public IdempotencyScope {
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(runId, "runId");
        checkpointNs = checkpointNs == null ? "" : checkpointNs;
        taskId = taskId == null ? "" : taskId;
    }

    public static IdempotencyScope root(String threadId, String runId) {
        return new IdempotencyScope(threadId, runId, "", "");
    }

    public IdempotencyScope forTask(String targetCheckpointNs, String targetTaskId) {
        return new IdempotencyScope(threadId, runId, targetCheckpointNs, targetTaskId);
    }

    public String deriveKey(String operationKey) {
        String normalizedOp = operationKey == null ? "" : operationKey;
        return Hashes.sha256Hex(
                threadId + "|" + runId + "|" + checkpointNs + "|" + taskId + "|" + normalizedOp);
    }
}
