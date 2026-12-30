package com.athena.graph.middleware;

import com.athena.common.policy.ExecutionBudget;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.SendBatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 节点执行预算守卫，在节点执行前校验超步数与 Token 预算，在执行后校验动态扇出上限。 */
public final class NodeBudgetGuard {

    private static final Logger log = LoggerFactory.getLogger(NodeBudgetGuard.class);

    private static final String ERROR_RECURSION_LIMIT = "recursion_limit_exceeded";
    private static final String ERROR_TOKEN_BUDGET_EXCEEDED = "token_budget_exceeded";
    private static final String ERROR_MAX_FAN_OUT_EXCEEDED = "max_fan_out_exceeded";

    /**
     * 在节点执行前校验超步数上限与 Token 预算上限。
     *
     * @param invocation 当前节点调用上下文
     * @throws GraphRecursionLimitException 当前超步数达到或超过 {@code maxSupersteps} 时抛出
     * @throws GraphExecutionException 累计 Token 消耗超过 {@code maxTokens} 时抛出，错误码为 {@code
     *     token_budget_exceeded}
     */
    public void checkBefore(NodeInvocation invocation) {
        ExecutionBudget budget = invocation.effectivePolicy().budget();
        int superstep = invocation.context().superstep();
        if (superstep >= budget.maxSupersteps()) {
            log.warn(
                    "node_budget_blocked error_code={} node_id={} superstep={} limit={}",
                    ERROR_RECURSION_LIMIT,
                    invocation.node().id(),
                    superstep,
                    budget.maxSupersteps());
            throw new GraphRecursionLimitException(
                    invocation.graph().graphVersionId(), budget.maxSupersteps());
        }
        StepTelemetryCollector collector = invocation.context().telemetryCollector();
        if (budget.maxTokens() > 0
                && collector != null
                && collector.totalTokens() > budget.maxTokens()) {
            log.warn(
                    "node_budget_blocked error_code={} node_id={} used={} limit={}",
                    ERROR_TOKEN_BUDGET_EXCEEDED,
                    invocation.node().id(),
                    collector.totalTokens(),
                    budget.maxTokens());
            throw new GraphExecutionException(
                    ERROR_TOKEN_BUDGET_EXCEEDED,
                    "Token budget exceeded: used="
                            + collector.totalTokens()
                            + ", limit="
                            + budget.maxTokens());
        }
    }

    /**
     * 在节点执行后校验 {@link SendBatch} 的动态扇出数量上限。
     *
     * @param invocation 当前节点调用上下文
     * @param outcome 节点执行结果（或降级结果）
     * @throws GraphExecutionException 扇出任务数超过 {@code maxFanOut} 时抛出，错误码为 {@code
     *     max_fan_out_exceeded}
     */
    public void checkAfter(NodeInvocation invocation, NodeOutcome outcome) {
        if (!(outcome instanceof SendBatch batch)) {
            return;
        }
        ExecutionBudget budget = invocation.effectivePolicy().budget();
        if (batch.sends().size() > budget.maxFanOut()) {
            log.warn(
                    "node_budget_blocked error_code={} node_id={} requested={} limit={}",
                    ERROR_MAX_FAN_OUT_EXCEEDED,
                    invocation.node().id(),
                    batch.sends().size(),
                    budget.maxFanOut());
            throw new GraphExecutionException(
                    ERROR_MAX_FAN_OUT_EXCEEDED,
                    "Fan-out exceeded: requested="
                            + batch.sends().size()
                            + ", limit="
                            + budget.maxFanOut());
        }
    }
}
