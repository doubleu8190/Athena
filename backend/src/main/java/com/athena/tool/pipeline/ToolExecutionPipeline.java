package com.athena.tool.pipeline;

import com.athena.common.policy.ApprovalConditionEvaluator;
import com.athena.graph.core.InterruptSpec;
import com.athena.tool.pipeline.ToolPostEditValidator.RevalidationOutcome;

import org.springframework.lang.Nullable;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 工具执行流水线，按固定顺序编排策略校验、身份绑定、审批检查、修订重校验、熔断检查、 幂等账本执行、产物卸载与审计记录。 */
public final class ToolExecutionPipeline {

    private final ToolPolicyGuard policyGuard;
    private final @Nullable IdentityBindingPort identityBindingPort;
    private final ToolApprovalGate approvalGate;
    private final ToolPostEditValidator postEditValidator;
    private final @Nullable ToolCircuitBreaker circuitBreaker;
    private final @Nullable ToolArtifactOffloader artifactOffloader;
    private final ToolAuditRecorder auditRecorder;
    private final @Nullable ToolEffectLedgerSupport effectLedger;
    private final ToolExecutionPort terminalExecutor;

    private ToolExecutionPipeline(Builder builder) {
        this.auditRecorder = new ToolAuditRecorder();
        this.policyGuard = new ToolPolicyGuard(builder.resourceAccessPort);
        this.identityBindingPort = builder.identityBindingPort;
        this.approvalGate = new ToolApprovalGate(builder.conditionEvaluator, this.auditRecorder);
        this.postEditValidator =
                new ToolPostEditValidator(
                        builder.schemaValidationPort,
                        builder.identityBindingPort,
                        builder.resourceAccessPort,
                        builder.conditionEvaluator);
        this.circuitBreaker = builder.circuitBreaker;
        this.artifactOffloader = builder.artifactOffloader;
        this.effectLedger = builder.effectLedger;
        this.terminalExecutor = builder.terminalExecutor;
    }

    /**
     * 创建流水线构建器。
     *
     * @param terminalExecutor 非空的终端工具执行端口
     * @return 流水线构建器实例
     */
    public static Builder builder(ToolExecutionPort terminalExecutor) {
        return new Builder(terminalExecutor);
    }

    /**
     * 按流水线阶段顺序执行单次工具调用。
     *
     * @param invocation 待执行的工具调用上下文
     * @return 密封执行结果，表示已完成（含业务失败或策略拒绝）或需挂起等待外部恢复
     */
    public ToolExecutionOutcome execute(ToolInvocation invocation) {
        ToolInvocationResult policyError = policyGuard.check(invocation);
        if (policyError != null) {
            return ToolExecutionOutcome.completed(policyError);
        }

        ToolInvocation current = invocation;
        if (identityBindingPort != null) {
            BoundArguments bound = identityBindingPort.bind(current);
            if (!bound.ok()) {
                return ToolExecutionOutcome.completed(
                        ToolInvocationResult.error(bound.errorCode(), bound.errorMessage()));
            }
            current = current.withBoundArguments(bound.arguments(), bound.lockedFields());
        }

        InterruptSpec approvalInterrupt = approvalGate.checkApproval(current);
        if (approvalInterrupt != null) {
            return ToolExecutionOutcome.interrupted(approvalInterrupt);
        }

        if (current.resumedAfterEdit()) {
            RevalidationOutcome revalidated = postEditValidator.revalidate(current);
            switch (revalidated) {
                case RevalidationOutcome.Escalated escalated -> {
                    return ToolExecutionOutcome.interrupted(escalated.interruptSpec());
                }
                case RevalidationOutcome.Failed failed -> {
                    return ToolExecutionOutcome.completed(failed.errorResult());
                }
                case RevalidationOutcome.Passed passed -> current = passed.invocation();
            }
        }

        if (circuitBreaker != null) {
            ToolInvocationResult breakerError = circuitBreaker.checkBefore(current);
            if (breakerError != null) {
                return ToolExecutionOutcome.completed(breakerError);
            }
        }

        return executeTerminal(current);
    }

    private ToolExecutionOutcome executeTerminal(ToolInvocation invocation) {
        long startNs = System.nanoTime();
        boolean ledgerEnabled =
                effectLedger != null
                        && !ToolSideEffectLevels.isReadOnly(invocation.sideEffectLevel());
        ToolExecutionOutcome execOutcome =
                ledgerEnabled
                        ? effectLedger.executeWithLedger(invocation, terminalExecutor)
                        : ToolExecutionOutcome.completed(terminalExecutor.execute(invocation));
        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
        return switch (execOutcome) {
            case ToolExecutionOutcome.Interrupted interrupted -> interrupted;
            case ToolExecutionOutcome.Completed completed ->
                    finalizeCompletedResult(invocation, completed.result(), durationMs);
        };
    }

    private ToolExecutionOutcome finalizeCompletedResult(
            ToolInvocation invocation, ToolInvocationResult rawResult, long durationMs) {
        ToolInvocationResult result = rawResult.withDurationMs(durationMs);
        if (artifactOffloader != null) {
            result = artifactOffloader.maybeOffload(invocation, result);
        }
        auditRecorder.recordCompleted(invocation, result);
        if (circuitBreaker != null) {
            result = circuitBreaker.attachDelta(invocation, result);
        }
        return ToolExecutionOutcome.completed(result);
    }

    /** {@link ToolExecutionPipeline} 构建器。未配置的熔断器与产物卸载器将跳过对应阶段。 */
    public static final class Builder {

        private final ToolExecutionPort terminalExecutor;
        private @Nullable ResourceAccessPort resourceAccessPort;
        private @Nullable IdentityBindingPort identityBindingPort;
        private @Nullable SchemaValidationPort schemaValidationPort;
        private @Nullable ToolCircuitBreaker circuitBreaker;
        private @Nullable ToolArtifactOffloader artifactOffloader;
        private @Nullable ApprovalConditionEvaluator conditionEvaluator;
        private @Nullable ToolEffectLedgerSupport effectLedger;

        private Builder(ToolExecutionPort terminalExecutor) {
            this.terminalExecutor = Objects.requireNonNull(terminalExecutor, "terminalExecutor");
        }

        /**
         * 配置资源访问鉴权端口。
         *
         * @param resourceAccessPort 可选的资源访问鉴权端口
         * @return 当前构建器
         */
        public Builder resourceAccessPort(@Nullable ResourceAccessPort resourceAccessPort) {
            this.resourceAccessPort = resourceAccessPort;
            return this;
        }

        /**
         * 配置身份参数绑定端口。
         *
         * @param identityBindingPort 可选的身份参数绑定端口
         * @return 当前构建器
         */
        public Builder identityBindingPort(@Nullable IdentityBindingPort identityBindingPort) {
            this.identityBindingPort = identityBindingPort;
            return this;
        }

        /**
         * 配置参数 Schema 校验端口。
         *
         * @param schemaValidationPort 可选的参数 Schema 校验端口
         * @return 当前构建器
         */
        public Builder schemaValidationPort(@Nullable SchemaValidationPort schemaValidationPort) {
            this.schemaValidationPort = schemaValidationPort;
            return this;
        }

        /**
         * 配置连续失败熔断器；为 {@code null} 时跳过熔断检查与增量记录。
         *
         * @param circuitBreaker 可选的工具熔断器
         * @return 当前构建器
         */
        public Builder circuitBreaker(@Nullable ToolCircuitBreaker circuitBreaker) {
            this.circuitBreaker = circuitBreaker;
            return this;
        }

        /**
         * 配置大输出产物卸载器；为 {@code null} 时跳过产物卸载。
         *
         * @param artifactOffloader 可选的产物卸载器
         * @return 当前构建器
         */
        public Builder artifactOffloader(@Nullable ToolArtifactOffloader artifactOffloader) {
            this.artifactOffloader = artifactOffloader;
            return this;
        }

        /**
         * 配置审批条件求值器。
         *
         * @param conditionEvaluator 可选的审批条件求值器
         * @return 当前构建器
         */
        public Builder conditionEvaluator(@Nullable ApprovalConditionEvaluator conditionEvaluator) {
            this.conditionEvaluator = conditionEvaluator;
            return this;
        }

        /**
         * 配置副作用幂等账本支持组件。
         *
         * @param effectLedger 可选的副作用账本组件
         * @return 当前构建器
         */
        public Builder effectLedger(@Nullable ToolEffectLedgerSupport effectLedger) {
            this.effectLedger = effectLedger;
            return this;
        }

        /**
         * 构建不可变的 {@link ToolExecutionPipeline} 实例。
         *
         * @return 构建完成的流水线实例
         */
        public ToolExecutionPipeline build() {
            return new ToolExecutionPipeline(this);
        }
    }
}
