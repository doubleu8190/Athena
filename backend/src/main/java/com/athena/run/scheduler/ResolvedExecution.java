package com.athena.run.scheduler;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.runtime.GraphStreamSink;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.lang.Nullable;

/**
 * 图运行调度器解析后的可执行上下文描述。
 *
 * @param graph              已编译的图定义
 * @param streamSink         实时流事件输出汇；为 {@code null} 时回退为 {@link GraphStreamSink#NOOP}
 * @param rootPolicy         根级能力策略；为 {@code null} 时回退为 {@link CapabilityPolicy#defaults()}
 * @param storeAccessContext 记忆存储访问上下文
 * @param sessionId          关联会话标识
 * @param suppressRealtime   是否抑制实时事件推送
 * @param nodeExtensions     注入到执行作用域的节点扩展对象映射；为 {@code null} 时视为空映射
 */
public record ResolvedExecution(
        CompiledGraph graph,
        @Nullable GraphStreamSink streamSink,
        @Nullable CapabilityPolicy rootPolicy,
        StoreAccessContext storeAccessContext,
        String sessionId,
        boolean suppressRealtime,
        @Nullable Map<Class<?>, Object> nodeExtensions) {

    /**
     * 规范化可空默认对象并拷贝节点扩展映射为不可变视图。
     */
    public ResolvedExecution {
        streamSink = streamSink == null ? GraphStreamSink.NOOP : streamSink;
        rootPolicy = rootPolicy == null ? CapabilityPolicy.defaults() : rootPolicy;
        nodeExtensions = nodeExtensions == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(nodeExtensions));
    }

    /**
     * 构造不含节点扩展映射的可执行上下文。
     *
     * @param graph              已编译的图定义
     * @param streamSink         实时流事件输出汇；可为 {@code null}
     * @param rootPolicy         根级能力策略；可为 {@code null}
     * @param storeAccessContext 记忆存储访问上下文
     * @param sessionId          关联会话标识
     * @param suppressRealtime   是否抑制实时事件推送
     */
    public ResolvedExecution(
            CompiledGraph graph,
            @Nullable GraphStreamSink streamSink,
            @Nullable CapabilityPolicy rootPolicy,
            StoreAccessContext storeAccessContext,
            String sessionId,
            boolean suppressRealtime) {
        this(graph, streamSink, rootPolicy, storeAccessContext, sessionId, suppressRealtime, Map.of());
    }
}
