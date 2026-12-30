package com.athena.graph.runtime;

import com.athena.common.Hashes;
import com.athena.graph.core.GraphConstants;

import java.util.Objects;

public final class DeterministicIds {

    private DeterministicIds() {}

    public static String checkpointId(
            String runId, String checkpointNs, String parentCheckpointId, int superstep) {
        String parent =
                parentCheckpointId == null || parentCheckpointId.isBlank()
                        ? GraphConstants.ROOT_PARENT_SENTINEL
                        : parentCheckpointId;
        String raw = runId + "|" + checkpointNs + "|" + parent + "|" + superstep;
        return "ckpt_" + Hashes.sha256Hex(raw).substring(0, 32);
    }

    // taskId 包含 threadId 保障全局唯一，不包含 runId 确保跨 Run 恢复中断时子图 checkpoint_ns 与挂起前一致。
    public static String taskId(
            String threadId, String checkpointNs, int superstep, String nodeId, int taskOrdinal) {
        Objects.requireNonNull(threadId, "threadId");
        String ns = checkpointNs == null ? "" : checkpointNs;
        String raw = threadId + "|" + ns + "|" + superstep + "|" + nodeId + "|" + taskOrdinal;
        return "task_" + Hashes.sha256Hex(raw).substring(0, 32);
    }

    public static String childNamespace(String parentNs, String nodeId, String taskId) {
        String segment = nodeId + ":" + taskId;
        return parentNs == null || parentNs.isEmpty() ? segment : parentNs + "|" + segment;
    }
}
