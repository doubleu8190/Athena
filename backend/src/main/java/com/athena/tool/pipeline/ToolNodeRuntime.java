package com.athena.tool.pipeline;

import com.athena.graph.core.NodeContext;

/**
 * 声明式工具执行节点的运行时依赖载体，封装工具执行流水线与调用构造器。
 *
 * @param toolExecutionPipeline 工具执行流水线。
 * @param toolInvocationBuilder 工具调用对象构造器。
 */
public record ToolNodeRuntime(
        ToolExecutionPipeline toolExecutionPipeline,
        ToolInvocationBuilder toolInvocationBuilder) {

    /**
     * 工具调用输入参数对象。
     *
     * @param callId        工具调用标识。
     * @param toolName      工具名称。
     * @param argumentsJson 工具参数 JSON 字符串。
     * @param seq           工具调用序号。
     */
    public record ToolCallInput(
            String callId,
            String toolName,
            String argumentsJson,
            int seq) {
    }

    /**
     * 将声明式节点输入转换为 {@link ToolInvocation}。
     */
    @FunctionalInterface
    public interface ToolInvocationBuilder {
        /**
         * 根据调用输入与节点上下文构造工具调用对象。
         *
         * @param input 工具调用输入参数。
         * @param ctx   当前节点执行上下文。
         * @return 构造后的工具调用对象。
         */
        ToolInvocation build(ToolCallInput input, NodeContext ctx);
    }
}
