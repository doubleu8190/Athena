package com.athena.graph.middleware;

import com.athena.graph.core.NodeOutcome;

@FunctionalInterface
public interface NodeInterceptor {

    @FunctionalInterface
    interface NodeInvocationChain {
        NodeOutcome proceed(NodeInvocation invocation);
    }

    NodeOutcome intercept(NodeInvocation invocation, NodeInvocationChain next);
}
