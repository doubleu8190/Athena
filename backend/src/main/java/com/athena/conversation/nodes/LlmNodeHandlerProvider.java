package com.athena.conversation.nodes;

import com.athena.graph.core.NodeAction;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeNodeHandlerProvider;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import org.springframework.stereotype.Component;

/**
 * 声明式 {@code llm_node} 节点的处理器提供方。
 */
@Component
public class LlmNodeHandlerProvider implements DeclarativeNodeHandlerProvider {

    public static final String NODE_TYPE = "llm_node";

    @Override
    public String nodeType() {
        return NODE_TYPE;
    }

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        return LlmNodeExecutor.create(spec);
    }
}
