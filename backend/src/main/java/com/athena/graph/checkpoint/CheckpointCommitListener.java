package com.athena.graph.checkpoint;

import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.runtime.ExecutionIdentity;

/** 检查点事务提交后的监听 SPI，用于解耦核心检查点存储与消息视图、指标、审计等下游投影逻辑。 */
public interface CheckpointCommitListener {

    /**
     * 超步检查点提交成功后触发。
     *
     * @param identity 当前执行的身份与租约围栏信息
     * @param request 超步检查点提交请求
     */
    default void onSuperstepCommitted(ExecutionIdentity identity, SuperstepCommitRequest request) {}

    /**
     * 中断检查点提交成功后触发。
     *
     * @param identity 当前执行的身份与租约围栏信息
     * @param request 中断检查点提交请求
     */
    default void onInterruptCommitted(ExecutionIdentity identity, InterruptCommitRequest request) {}
}
