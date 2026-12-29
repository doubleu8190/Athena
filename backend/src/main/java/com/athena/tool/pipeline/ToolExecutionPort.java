package com.athena.tool.pipeline;

public interface ToolExecutionPort {
    ToolInvocationResult execute(ToolInvocation invocation);
}
