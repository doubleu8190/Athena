package com.athena.graph.core;

import java.util.Optional;

/**
 * 子图编译产物解析 SPI，供子图节点在运行时按引用标识获取已编译子图。
 */
@FunctionalInterface
public interface SubgraphLookup {
    /**
     * 按引用标识解析对应的已编译子图。
     */
    Optional<CompiledGraph> resolve(String targetRef);
}
