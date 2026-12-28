package com.athena.tool.pipeline;

@FunctionalInterface
public interface ToolInterceptor {

    @FunctionalInterface
    interface ToolInvocationChain {
        ToolInvocationResult proceed(ToolInvocation invocation);
    }

    ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next);
}
