package com.athena.graph.projection;

import com.athena.graph.checkpoint.model.InterruptCommitRequest;
import com.athena.graph.checkpoint.model.SuperstepCommitRequest;
import com.athena.graph.runtime.ExecutionIdentity;

/** CQRS 投影回调接口，在检查点提交后驱动读模型更新。 */
public interface CqrsProjectionHook {

    /** 空操作投影钩子实现。 */
    CqrsProjectionHook NOOP =
            new CqrsProjectionHook() {
                @Override
                public void projectSuperstep(
                        ExecutionIdentity identity, SuperstepCommitRequest request) {}

                @Override
                public void projectInterrupt(
                        ExecutionIdentity identity, InterruptCommitRequest request) {}
            };

    /**
     * 投影已提交的超步检查点。
     *
     * @param identity 当前执行的身份与租约围栏信息
     * @param request 超步检查点提交请求
     */
    void projectSuperstep(ExecutionIdentity identity, SuperstepCommitRequest request);

    /**
     * 投影已提交的中断检查点。
     *
     * @param identity 当前执行的身份与租约围栏信息
     * @param request 中断检查点提交请求
     */
    void projectInterrupt(ExecutionIdentity identity, InterruptCommitRequest request);
}
