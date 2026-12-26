package com.athena.graph.middleware;

import com.athena.common.policy.CapabilityPolicy;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.SendBatch;

public final class BudgetGuardInterceptor implements NodeInterceptor {

    @Override
    public NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next) {
        CapabilityPolicy policy = invocation.effectivePolicy();
        int superstep = invocation.context().superstep();
        if (superstep >= policy.maxSupersteps()) {
            throw new GraphRecursionLimitException(
                    invocation.graph().graphVersionId(), policy.maxSupersteps());
        }
        StepTelemetryCollector collector = invocation.context().telemetryCollector();
        if (policy.maxTokens() > 0 && collector != null && collector.totalTokens() > policy.maxTokens()) {
            throw new GraphExecutionException(
                    "token_budget_exceeded",
                    "Token budget exceeded: used="
                            + collector.totalTokens()
                            + ", limit="
                            + policy.maxTokens());
        }

        NodeOutcome outcome = next.proceed(invocation);
        if (outcome instanceof SendBatch batch && batch.sends().size() > policy.maxFanOut()) {
            throw new GraphExecutionException(
                    "max_fan_out_exceeded",
                    "Fan-out exceeded: requested="
                            + batch.sends().size()
                            + ", limit="
                            + policy.maxFanOut());
        }
        return outcome;
    }
}
