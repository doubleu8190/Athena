package com.athena.tool.pipeline;

import com.athena.graph.core.InterruptSpec;
import java.util.Objects;

/**
 * 工具执行流水线的密封返回结果，显式区分已完成结果与需暂停等待外部恢复的中断信号。
 */
public sealed interface ToolExecutionOutcome
        permits ToolExecutionOutcome.Completed, ToolExecutionOutcome.Interrupted {

    /**
     * 工具调用已完成（含业务成功、策略拒绝或执行失败）的结果分支。
     *
     * @param result 非空工具调用结果
     */
    record Completed(ToolInvocationResult result) implements ToolExecutionOutcome {
        public Completed {
            Objects.requireNonNull(result, "result");
        }
    }

    /**
     * 工具调用被挂起并需要外部审批或人工确认的中断分支。
     *
     * @param interruptSpec 非空中断规范
     */
    record Interrupted(InterruptSpec interruptSpec) implements ToolExecutionOutcome {
        public Interrupted {
            Objects.requireNonNull(interruptSpec, "interruptSpec");
        }
    }

    /**
     * 构造已完成分支结果。
     *
     * @param result 非空工具调用结果
     * @return {@link Completed} 实例
     */
    static ToolExecutionOutcome completed(ToolInvocationResult result) {
        return new Completed(result);
    }

    /**
     * 构造中断分支结果。
     *
     * @param interruptSpec 非空中断规范
     * @return {@link Interrupted} 实例
     */
    static ToolExecutionOutcome interrupted(InterruptSpec interruptSpec) {
        return new Interrupted(interruptSpec);
    }
}
