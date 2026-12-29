package com.athena.graph.runtime;

import java.util.Objects;

/**
 * 图运行执行的身份与租约围栏信息。
 *
 * @param runId 图运行标识
 * @param threadId 线程标识
 * @param branchId 分支标识
 * @param workerId 当前执行工作节点标识
 * @param executionEpoch 单调递增的执行纪元
 * @param sessionId 关联业务会话标识；可为空
 * @param rootGraphVersionId 根图版本标识；可为空
 */
public record ExecutionIdentity(
        String runId,
        String threadId,
        String branchId,
        String workerId,
        long executionEpoch,
        String sessionId,
        String rootGraphVersionId) {

    /** 校验执行身份的核心字段非空。 */
    public ExecutionIdentity {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(workerId, "workerId");
    }
}
