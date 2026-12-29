package com.athena.tool.pipeline;

import com.athena.graph.core.NodeContext;

/**
 * 工具调用解析器 SPI，负责将节点输入参数与执行上下文解析为初始 {@link ToolInvocation}。
 */
public interface ToolInvocationResolver {

    /**
     * 根据工具调用输入与当前节点上下文解析工具调用对象。
     *
     * @param input   工具调用输入参数
     * @param context 当前节点执行上下文
     * @return 解析后的工具调用对象
     */
    ToolInvocation resolve(ToolNodeRuntime.ToolCallInput input, NodeContext context);
}
