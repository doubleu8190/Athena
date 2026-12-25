package com.athena.graph.middleware.tool;

@FunctionalInterface
public interface ToolExecutionPort {
    ToolInvocationResult execute(ToolInvocation invocation);
}
