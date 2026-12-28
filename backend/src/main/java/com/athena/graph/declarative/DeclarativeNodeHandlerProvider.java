package com.athena.graph.declarative;

import com.athena.graph.core.NodeAction;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;

/**
 * 声明式节点处理器扩展 SPI，各业务域通过注册实现类向图引擎贡献节点类型。
 */
public interface DeclarativeNodeHandlerProvider {

    /**
     * 返回当前提供方支持的声明式节点类型标识。
     */
    String nodeType();

    /**
     * 根据节点规格与表达式引擎创建可执行的 {@link NodeAction}。
     */
    NodeAction create(NodeSpec spec, CelExpressionEngine celEngine);
}
