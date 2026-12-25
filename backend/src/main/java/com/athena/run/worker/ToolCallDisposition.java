package com.athena.run.worker;

import com.athena.llm.client.LlmMessage;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.ToolBatchExecutor.RunnableToolTask;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.run.worker.UserInteractionSuspender.PendingUserInputCall;

/**
 * 统一工具调用处置协议：将同步完成、人工交互挂起、普通批处理与异步子智能体派发收口为统一代数类型。
 */
sealed interface ToolCallDisposition {

    /** 已在预检阶段同步闭合（如熔断、参数校验失败、被拦截器模拟或预检拒绝）。 */
    record Completed(LlmMessage message) implements ToolCallDisposition {
    }

    /** 需要等待用户审批后继续执行。 */
    record WaitUserApproval(RunToolCallEntity entity) implements ToolCallDisposition {
    }

    /** 需要等待用户补充输入后继续执行。 */
    record WaitUserInput(PendingUserInputCall inputCall) implements ToolCallDisposition {
    }

    /** 可直接进入同步/并发批处理执行的普通工具。 */
    record SyncRunnable(RunnableToolTask task) implements ToolCallDisposition {
    }

    /** 可异步派发并等待外部信号闭合的任务（如子智能体委派）。 */
    record AsyncDispatch(PendingSubagentDispatch dispatch) implements ToolCallDisposition {
    }

    /** 租约丢失或已被取消，需立即中止当前轮次。 */
    record Aborted(ToolRoundOutcome outcome) implements ToolCallDisposition {
    }
}
