package com.athena.tool.pipeline;

/**
 * 声明式工具执行节点的运行时依赖载体，封装工具执行流水线与调用解析器。
 *
 * @param toolExecutionPipeline  工具执行流水线。
 * @param toolInvocationResolver 工具调用对象解析器。
 */
public record ToolNodeRuntime(
        ToolExecutionPipeline toolExecutionPipeline,
        ToolInvocationResolver toolInvocationResolver) {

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
}
