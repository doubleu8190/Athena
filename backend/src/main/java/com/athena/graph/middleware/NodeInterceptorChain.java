package com.athena.graph.middleware;

import com.athena.graph.core.NodeOutcome;
import java.util.List;

public final class NodeInterceptorChain {

    private final List<NodeInterceptor> interceptors;

    public NodeInterceptorChain(List<NodeInterceptor> interceptors) {
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
    }

    public static NodeInterceptorChain defaults() {
        return new NodeInterceptorChain(
                List.of(
                        new BudgetGuardInterceptor(),
                        RetryAndFallbackInterceptor.defaults(),
                        new TelemetryTraceInterceptor()));
    }

    public NodeOutcome execute(NodeInvocation invocation) {
        return proceed(invocation, 0);
    }

    private NodeOutcome proceed(NodeInvocation invocation, int index) {
        if (index >= interceptors.size()) {
            return invocation.node().action().execute(invocation.state(), invocation.context());
        }
        NodeInterceptor interceptor = interceptors.get(index);
        return interceptor.intercept(invocation, next -> proceed(next, index + 1));
    }
}
