package com.athena.graph.middleware.tool;

@FunctionalInterface
public interface ToolInterceptor {

    @FunctionalInterface
    interface ToolInvocationChain {
        ToolInvocationResult proceed(ToolInvocation invocation);
    }

    ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next);
}
