package com.athena.graph.runtime;

import com.athena.common.Hashes;
import com.athena.graph.core.GraphConstants;

public final class DeterministicIds {

    private DeterministicIds() {
    }

    public static String checkpointId(
            String runId, String checkpointNs, String parentCheckpointId, int superstep) {
        String parent =
                parentCheckpointId == null || parentCheckpointId.isBlank()
                        ? GraphConstants.ROOT_PARENT_SENTINEL
                        : parentCheckpointId;
        String raw = runId + "|" + checkpointNs + "|" + parent + "|" + superstep;
        return "ckpt_" + Hashes.sha256Hex(raw).substring(0, 32);
    }

    // taskId 不包含 runId，确保跨 Run 恢复中断时父任务导出的子图 checkpoint_ns 与挂起前一致。
    public static String taskId(
            String checkpointNs, int superstep, String nodeId, int taskOrdinal) {
        String raw = checkpointNs + "|" + superstep + "|" + nodeId + "|" + taskOrdinal;
        return "task_" + Hashes.sha256Hex(raw).substring(0, 32);
    }

    public static String childNamespace(String parentNs, String nodeId, String taskId) {
        String segment = nodeId + ":" + taskId;
        return parentNs == null || parentNs.isEmpty() ? segment : parentNs + "|" + segment;
    }
}
