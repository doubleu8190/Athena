package com.athena.graph.core;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * 节点执行期只读上下文，组合任务地址、恢复载荷、取消探测、安全边界、外部资源、观测能力与扩展表。
 *
 * @param taskAddress 当前节点任务的逻辑地址与超步坐标
 * @param resumePayloads 中断恢复载荷映射
 * @param cancelProbe 取消状态探测谓词
 * @param security 生效的能力策略与存储访问上下文
 * @param resources 外部存储与幂等作用域端口
 * @param observability 事件流输出汇与遥测收集器
 * @param extensions 注入到执行作用域的节点扩展对象映射
 */
public record NodeContext(
        NodeTaskAddress taskAddress,
        Map<String, Object> resumePayloads,
        BooleanSupplier cancelProbe,
        ExecutionSecurity security,
        ExecutionResources resources,
        ExecutionObservability observability,
        Map<Class<?>, Object> extensions) {

    /** 校验任务地址非空并规范化各子对象与不可变映射视图。 */
    public NodeContext {
        Objects.requireNonNull(taskAddress, "taskAddress");
        resumePayloads =
                resumePayloads == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(resumePayloads));
        cancelProbe = cancelProbe == null ? () -> false : cancelProbe;
        security = security == null ? ExecutionSecurity.DEFAULT : security;
        resources =
                resources == null
                        ? new ExecutionResources(
                                null,
                                null,
                                IdempotencyScope.forTask(
                                        taskAddress.threadId(), taskAddress.taskId()))
                        : resources;
        observability = observability == null ? ExecutionObservability.noop() : observability;
        extensions =
                extensions == null
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(extensions));
    }

    /**
     * 基于运行时上下文派生节点执行上下文。
     *
     * @param runtime 当前作用域绑定的运行时上下文
     * @param taskAddress 节点任务地址
     * @param resumePayloads 中断恢复载荷映射
     * @param effectivePolicy 当前节点生效的能力策略
     * @return 组装完成的节点执行上下文
     */
    public static NodeContext fromRuntime(
            ExecutionRuntimeContext runtime,
            NodeTaskAddress taskAddress,
            Map<String, Object> resumePayloads,
            CapabilityPolicy effectivePolicy) {
        Objects.requireNonNull(runtime, "runtime");
        ExecutionSecurity nodeSecurity =
                new ExecutionSecurity(effectivePolicy, runtime.security().storeAccessContext());
        return new NodeContext(
                taskAddress,
                resumePayloads,
                () -> runtime.lifecycle().cancellationToken().isCancelled(),
                nodeSecurity,
                runtime.resources(),
                runtime.observability(),
                runtime.nodeExtensions());
    }

    public String threadId() {
        return taskAddress.threadId();
    }

    public String runId() {
        return taskAddress.runId();
    }

    public String checkpointNs() {
        return taskAddress.checkpointNs();
    }

    public String checkpointId() {
        return taskAddress.checkpointId();
    }

    public String taskId() {
        return taskAddress.taskId();
    }

    public int superstep() {
        return taskAddress.superstep();
    }

    public CapabilityPolicy effectivePolicy() {
        return security.rootPolicy();
    }

    public GraphStore store() {
        return resources.graphStore();
    }

    public StoreAccessContext storeAccessContext() {
        return security.storeAccessContext();
    }

    public GraphArtifactStore artifactStore() {
        return resources.artifactStore();
    }

    public StepTelemetryCollector telemetryCollector() {
        return observability.telemetryCollector();
    }

    public GraphStreamSink streamSink() {
        return observability.streamSink();
    }

    @SuppressWarnings("unchecked")
    public <T> Optional<T> extension(Class<T> type) {
        if (type == null) {
            return Optional.empty();
        }
        Object val = extensions.get(type);
        return type.isInstance(val) ? Optional.of((T) val) : Optional.empty();
    }

    public boolean isCancelled() {
        return cancelProbe.getAsBoolean();
    }

    public void checkCancelled() {
        ExecutionRuntimeContext runtime = ExecutionRuntimeScope.currentOptional().orElse(null);
        if (runtime != null && runtime.lifecycle().cancellationToken() != null) {
            runtime.lifecycle().cancellationToken().throwIfCancelled();
        }
        if (isCancelled()) {
            throw new GraphCancelledException("Execution cancelled at task " + taskId());
        }
    }

    public Object resumePayloadFor(String interruptId) {
        if (interruptId == null) {
            return null;
        }
        return resumePayloads.get(interruptId);
    }

    /**
     * 获取当前节点执行绑定的幂等键派生作用域。
     *
     * @return 当前任务的 {@link IdempotencyScope}
     */
    public IdempotencyScope idempotencyScope() {
        return resources.idempotencyScope().forTask(taskAddress.taskId());
    }

    public String telemetryTaskKey() {
        return taskAddress.telemetryTaskKey();
    }
}
