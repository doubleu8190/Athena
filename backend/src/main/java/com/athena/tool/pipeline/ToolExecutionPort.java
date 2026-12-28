package com.athena.tool.pipeline;

@FunctionalInterface
public interface ToolExecutionPort {
    ToolInvocationResult execute(ToolInvocation invocation);
}
