package com.athena.run.scheduler;

import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.runtime.CancellationToken;

import java.util.Objects;

/**
 * 单次已认领图运行执行的租约句柄，聚合运行标识、工作节点、执行纪元与取消令牌。
 *
 * @param runId 图运行标识
 * @param workerId 当前持有租约的工作节点标识
 * @param executionEpoch 单调递增的执行纪元
 * @param cancellationToken 与本次租约绑定的取消令牌
 */
public record RunLease(
        String runId, String workerId, long executionEpoch, CancellationToken cancellationToken) {

    /** 校验租约关键字段非空。 */
    public RunLease {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(workerId, "workerId");
        Objects.requireNonNull(cancellationToken, "cancellationToken");
    }

    /**
     * 基于已认领的图运行实体创建租约句柄。
     *
     * @param run 已认领的图运行实体
     * @param fallbackWorkerId 实体未记录工作节点标识时使用的兜底工作节点标识
     * @return 与本次认领绑定的租约句柄
     */
    public static RunLease fromClaimedRun(GraphRunEntity run, String fallbackWorkerId) {
        long epoch = run.getExecutionEpoch() == null ? 1L : run.getExecutionEpoch();
        String assignedWorker = run.getWorkerId() != null ? run.getWorkerId() : fallbackWorkerId;
        CancellationToken token = new CancellationToken(run.getId(), assignedWorker, epoch);
        return new RunLease(run.getId(), assignedWorker, epoch, token);
    }

    /**
     * 判断当前租约是否属于租约切换后的重试执行。
     *
     * @return 执行纪元大于 1 时返回 {@code true}
     */
    public boolean isRetryAttempt() {
        return executionEpoch > 1L;
    }
}
