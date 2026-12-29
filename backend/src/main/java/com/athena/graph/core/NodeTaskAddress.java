package com.athena.graph.core;

import java.util.Objects;

/**
 * 单次节点任务执行的逻辑地址与超步坐标。
 *
 * @param threadId 线程标识
 * @param runId 图运行标识
 * @param checkpointNs 检查点命名空间
 * @param checkpointId 当前目标检查点标识；可为空
 * @param taskId 任务标识
 * @param superstep 超步序号
 */
public record NodeTaskAddress(
        String threadId,
        String runId,
        String checkpointNs,
        String checkpointId,
        String taskId,
        int superstep) {

    /** 校验任务地址的必需坐标字段非空。 */
    public NodeTaskAddress {
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(checkpointNs, "checkpointNs");
        Objects.requireNonNull(taskId, "taskId");
    }

    /**
     * 生成遥测聚合使用的任务键。
     *
     * @return 由命名空间与任务标识拼接而成的键
     */
    public String telemetryTaskKey() {
        return checkpointNs + "|" + taskId;
    }
}
