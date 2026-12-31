package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Map;

/**
 * 动态子图解析结果，封装子图定义、初始输入、能力策略与节点扩展映射。
 *
 * @param graph 解析得到的编译图；未命中时为 {@code null}
 * @param input 子图初始输入载荷；为 {@code null} 时回退为空映射
 * @param policy 子图能力策略；为 {@code null} 时回退为 {@link CapabilityPolicy#defaults()}
 * @param nodeExtensions 合并注入子图执行作用域的节点扩展映射；为 {@code null} 时回退为空映射
 */
public record ResolvedSubgraph(
        CompiledGraph graph,
        Map<String, Object> input,
        CapabilityPolicy policy,
        Map<Class<?>, Object> nodeExtensions,
        boolean independentToolAllowlist) {

    public ResolvedSubgraph {
        input = input == null ? Map.of() : Map.copyOf(input);
        policy = policy == null ? CapabilityPolicy.defaults() : policy;
        nodeExtensions = nodeExtensions == null ? Map.of() : Map.copyOf(nodeExtensions);
    }

    public ResolvedSubgraph(
            CompiledGraph graph,
            Map<String, Object> input,
            CapabilityPolicy policy,
            Map<Class<?>, Object> nodeExtensions) {
        this(graph, input, policy, nodeExtensions, false);
    }

    public ResolvedSubgraph(
            CompiledGraph graph, Map<String, Object> input, CapabilityPolicy policy) {
        this(graph, input, policy, Map.of(), false);
    }

    public static ResolvedSubgraph notFound() {
        return new ResolvedSubgraph(null, Map.of(), CapabilityPolicy.defaults(), Map.of(), false);
    }
}
