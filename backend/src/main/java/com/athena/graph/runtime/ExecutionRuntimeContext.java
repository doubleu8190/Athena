package com.athena.graph.runtime;

import com.athena.common.policy.CapabilityPolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 绑定在 {@link ExecutionRuntimeScope} 中的单次图运行只读上下文，按职责聚合身份、生命周期、安全边界、外部资源、观测能力与节点扩展表。
 *
 * @param identity 执行身份与租约围栏信息
 * @param lifecycle 取消令牌与截止时间；为 {@code null} 时按身份创建默认生命周期
 * @param security 根级能力策略与存储访问上下文；为 {@code null} 时使用默认安全边界
 * @param resources 存储端口与幂等作用域；为 {@code null} 时使用空资源集
 * @param observability 事件流输出汇与遥测收集器；为 {@code null} 时新建空观测对象
 * @param nodeExtensions 注入到执行作用域的节点扩展对象映射；为 {@code null} 时视为空映射
 */
public record ExecutionRuntimeContext(
        ExecutionIdentity identity,
        ExecutionLifecycle lifecycle,
        ExecutionSecurity security,
        ExecutionResources resources,
        ExecutionObservability observability,
        Map<Class<?>, Object> nodeExtensions) {

    /** 校验身份非空并规范化可空子上下文与扩展映射为不可变视图。 */
    public ExecutionRuntimeContext {
        Objects.requireNonNull(identity, "identity");
        lifecycle = lifecycle == null ? ExecutionLifecycle.forIdentity(identity, null) : lifecycle;
        security = security == null ? ExecutionSecurity.DEFAULT : security;
        resources = resources == null ? ExecutionResources.empty(identity) : resources;
        observability = observability == null ? ExecutionObservability.noop() : observability;
        nodeExtensions =
                nodeExtensions == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(nodeExtensions));
    }

    /**
     * 派生替换节点扩展映射后的新运行时上下文。
     *
     * @param extensions 新的节点扩展对象映射；为 {@code null} 时视为空映射
     * @return 替换扩展映射后的上下文副本
     */
    public ExecutionRuntimeContext withNodeExtensions(Map<Class<?>, Object> extensions) {
        Map<Class<?>, Object> safe = extensions == null ? Map.of() : extensions;
        return new ExecutionRuntimeContext(
                identity, lifecycle, security, resources, observability, safe);
    }

    /**
     * 派生替换根级能力策略后的新运行时上下文，保留原有存储访问上下文。
     *
     * @param rootPolicy 新的根级能力策略；为 {@code null} 时回退为默认策略
     * @return 替换策略后的上下文副本
     */
    public ExecutionRuntimeContext withRootPolicy(CapabilityPolicy rootPolicy) {
        ExecutionSecurity updatedSecurity =
                new ExecutionSecurity(rootPolicy, security.storeAccessContext());
        return new ExecutionRuntimeContext(
                identity, lifecycle, updatedSecurity, resources, observability, nodeExtensions);
    }
}
