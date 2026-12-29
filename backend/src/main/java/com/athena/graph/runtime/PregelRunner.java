package com.athena.graph.runtime;

import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.core.CompiledGraph;

/** Pregel 图执行引擎入口接口。运行期基础设施端口与安全策略统一通过 {@link ExecutionRuntimeScope} 绑定获取。 */
public interface PregelRunner {

    /**
     * 在入口命名空间执行已编译的图。
     *
     * @param graph 已编译的图定义
     * @param trigger 本次执行的触发载荷
     * @param checkpointer 检查点持久化端口
     * @return 图执行结果
     */
    RunExecutionResult execute(CompiledGraph graph, RunTrigger trigger, Checkpointer checkpointer);

    /**
     * 在指定检查点命名空间执行已编译的图。
     *
     * @param graph 已编译的图定义
     * @param checkpointNs 检查点命名空间
     * @param trigger 本次执行的触发载荷
     * @param checkpointer 检查点持久化端口
     * @return 图执行结果
     */
    RunExecutionResult executeInNamespace(
            CompiledGraph graph,
            String checkpointNs,
            RunTrigger trigger,
            Checkpointer checkpointer);
}
