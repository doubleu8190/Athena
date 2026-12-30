package com.athena.graph.middleware;

import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.core.NodeOutcome;

import org.springframework.lang.Nullable;

import java.util.Objects;

/**
 * 节点执行流水线，按固定阶段顺序线性编排节点调用：前置预算校验（{@link NodeBudgetGuard#checkBefore}） → 重试与降级（{@link
 * NodeRetryExecutor}） → 遥测与追踪（{@link NodeTelemetryTracer}） → 节点动作 → 后置扇出预算校验（{@link
 * NodeBudgetGuard#checkAfter}）。
 */
public final class NodeExecutionPipeline {

    private final @Nullable NodeBudgetGuard budgetGuard;
    private final @Nullable NodeRetryExecutor retryExecutor;
    private final @Nullable NodeTelemetryTracer telemetryTracer;

    private NodeExecutionPipeline(Builder builder) {
        this.budgetGuard = builder.budgetGuard;
        this.retryExecutor = builder.retryExecutor;
        this.telemetryTracer = builder.telemetryTracer;
    }

    /**
     * 依据 {@link GraphWorkerProperties} 配置边界创建包含完整阶段的默认执行流水线。
     *
     * @param properties 图 Worker 配置属性
     * @return 装配预算守卫、重试执行器与遥测追踪器的流水线实例
     */
    public static NodeExecutionPipeline fromProperties(GraphWorkerProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        return builder()
                .budgetGuard(new NodeBudgetGuard())
                .retryExecutor(NodeRetryExecutor.fromProperties(properties))
                .telemetryTracer(new NodeTelemetryTracer())
                .build();
    }

    /**
     * 返回基于 {@link GraphWorkerProperties#defaults()} 的默认执行流水线。
     *
     * @return 默认执行流水线实例
     */
    public static NodeExecutionPipeline defaults() {
        return fromProperties(GraphWorkerProperties.defaults());
    }

    /**
     * 创建流水线构建器。
     *
     * @return 空构建器实例
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 返回配置的预算守卫。
     *
     * @return 预算守卫实例，未配置时返回 {@code null}
     */
    @Nullable
    public NodeBudgetGuard budgetGuard() {
        return budgetGuard;
    }

    /**
     * 返回配置的重试执行器。
     *
     * @return 重试执行器实例，未配置时返回 {@code null}
     */
    @Nullable
    public NodeRetryExecutor retryExecutor() {
        return retryExecutor;
    }

    /**
     * 返回配置的遥测追踪器。
     *
     * @return 遥测追踪器实例，未配置时返回 {@code null}
     */
    @Nullable
    public NodeTelemetryTracer telemetryTracer() {
        return telemetryTracer;
    }

    /**
     * 按固定阶段顺序执行节点调用。
     *
     * @param invocation 当前节点调用上下文
     * @return 节点执行结果（或降级结果）
     */
    public NodeOutcome execute(NodeInvocation invocation) {
        if (budgetGuard != null) {
            budgetGuard.checkBefore(invocation);
        }
        NodeOutcome outcome = executeWithRetry(invocation);
        if (budgetGuard != null) {
            budgetGuard.checkAfter(invocation, outcome);
        }
        return outcome;
    }

    private NodeOutcome executeWithRetry(NodeInvocation invocation) {
        if (retryExecutor == null) {
            return executeAttempt(invocation);
        }
        return retryExecutor.execute(
                invocation,
                () -> executeAttempt(invocation),
                telemetryTracer != null ? telemetryTracer::traceFallback : null);
    }

    private NodeOutcome executeAttempt(NodeInvocation invocation) {
        if (telemetryTracer == null) {
            return invokeAction(invocation);
        }
        return telemetryTracer.trace(invocation, () -> invokeAction(invocation));
    }

    private NodeOutcome invokeAction(NodeInvocation invocation) {
        return invocation.node().action().execute(invocation.state(), invocation.context());
    }

    /** {@link NodeExecutionPipeline} 的显式构建器，未设置的阶段在执行时跳过。 */
    public static final class Builder {

        private @Nullable NodeBudgetGuard budgetGuard;
        private @Nullable NodeRetryExecutor retryExecutor;
        private @Nullable NodeTelemetryTracer telemetryTracer;

        private Builder() {}

        /**
         * 设置预算守卫阶段。
         *
         * @param budgetGuard 预算守卫实例，允许为 {@code null}
         * @return 当前构建器
         */
        public Builder budgetGuard(@Nullable NodeBudgetGuard budgetGuard) {
            this.budgetGuard = budgetGuard;
            return this;
        }

        /**
         * 设置重试与降级阶段。
         *
         * @param retryExecutor 重试执行器实例，允许为 {@code null}
         * @return 当前构建器
         */
        public Builder retryExecutor(@Nullable NodeRetryExecutor retryExecutor) {
            this.retryExecutor = retryExecutor;
            return this;
        }

        /**
         * 设置遥测与追踪阶段。
         *
         * @param telemetryTracer 遥测追踪器实例，允许为 {@code null}
         * @return 当前构建器
         */
        public Builder telemetryTracer(@Nullable NodeTelemetryTracer telemetryTracer) {
            this.telemetryTracer = telemetryTracer;
            return this;
        }

        /**
         * 构建不可变的 {@link NodeExecutionPipeline} 实例。
         *
         * @return 新建的流水线实例
         */
        public NodeExecutionPipeline build() {
            return new NodeExecutionPipeline(this);
        }
    }
}
