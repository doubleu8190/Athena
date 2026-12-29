package com.athena.graph.projection;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.CheckpointCommitListener;
import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.runtime.ExecutionIdentity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 监听超步检查点提交事件，将节点步骤指标写入持久化投影表。 */
@Component
public class StepMetricProjector implements CheckpointCommitListener {

    private final RunStepMetricMapper runStepMetricMapper;

    @Autowired
    public StepMetricProjector(RunStepMetricMapper runStepMetricMapper) {
        this.runStepMetricMapper =
                Objects.requireNonNull(runStepMetricMapper, "runStepMetricMapper");
    }

    @Override
    public void onSuperstepCommitted(ExecutionIdentity identity, SuperstepCommitRequest request) {
        insertStepMetrics(
                identity,
                request.threadId(),
                request.branchId(),
                request.checkpointId(),
                request.stepMetrics(),
                Instant.now());
    }

    @Override
    public void onInterruptCommitted(ExecutionIdentity identity, InterruptCommitRequest request) {
        insertStepMetrics(
                identity,
                request.threadId(),
                request.branchId(),
                request.checkpointId(),
                request.stepMetrics(),
                Instant.now());
    }

    void insertStepMetrics(
            ExecutionIdentity identity,
            String threadId,
            String branchId,
            String checkpointId,
            List<NodeStepMetricRecord> metrics,
            Instant now) {
        if (metrics == null || metrics.isEmpty()) {
            return;
        }
        long epoch = Math.max(1L, identity.executionEpoch());
        for (NodeStepMetricRecord metric : metrics) {
            RunStepMetricEntity entity = new RunStepMetricEntity();
            entity.setId(Ids.newId("rsm"));
            entity.setThreadId(threadId);
            entity.setBranchId(branchId);
            entity.setRunId(identity.runId());
            entity.setCheckpointNs(metric.checkpointNs());
            entity.setCheckpointId(checkpointId);
            entity.setSuperstep(metric.superstep());
            entity.setNodeId(metric.nodeId());
            entity.setExecutionEpoch(epoch);
            entity.setDurationMs(metric.durationMs());
            entity.setTtftMs(metric.ttftMs());
            entity.setInputTokens(metric.inputTokens());
            entity.setCachedInputTokens(metric.cachedInputTokens());
            entity.setOutputTokens(metric.outputTokens());
            entity.setStatus(metric.status());
            entity.setErrorCode(metric.errorCode());
            entity.setReasoningText(metric.reasoningText());
            entity.setCreatedAt(now);
            runStepMetricMapper.insert(entity);
        }
    }
}
