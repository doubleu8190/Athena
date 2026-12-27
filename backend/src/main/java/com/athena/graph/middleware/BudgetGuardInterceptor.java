package com.athena.graph.middleware;

import com.athena.common.policy.ExecutionBudget;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.SendBatch;

public final class BudgetGuardInterceptor implements NodeInterceptor {

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        ExecutionBudget budget = invocation.effectivePolicy().budget();
        int superstep = invocation.context().superstep();
        if (superstep >= budget.maxSupersteps()) {
            throw new GraphRecursionLimitException(
                    invocation.graph().graphVersionId(), budget.maxSupersteps());
        }
        StepTelemetryCollector collector = invocation.context().telemetryCollector();
        if (budget.maxTokens() > 0 && collector != null && collector.totalTokens() > budget.maxTokens()) {
            throw new GraphExecutionException(
                    "token_budget_exceeded",
                    "Token budget exceeded: used="
                            + collector.totalTokens()
                            + ", limit="
                            + budget.maxTokens());
        }

        NodeOutcome outcome = next.proceed(invocation);
        if (outcome instanceof SendBatch batch && batch.sends().size() > budget.maxFanOut()) {
            throw new GraphExecutionException(
                    "max_fan_out_exceeded",
                    "Fan-out exceeded: requested="
                            + batch.sends().size()
                            + ", limit="
                            + budget.maxFanOut());
        }
        return outcome;
    }
}
