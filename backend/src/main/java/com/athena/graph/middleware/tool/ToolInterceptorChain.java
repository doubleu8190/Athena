package com.athena.graph.middleware.tool;

import java.util.List;
import java.util.Objects;

public final class ToolInterceptorChain {

    private final List<ToolInterceptor> interceptors;
    private final ToolExecutionPort terminalExecutor;

    public ToolInterceptorChain(
            List<ToolInterceptor> interceptors, ToolExecutionPort terminalExecutor) {
        this.interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        this.terminalExecutor = Objects.requireNonNull(terminalExecutor, "terminalExecutor");
    }

    public static ToolInterceptorChain standard(
            PolicyIntersectionInterceptor.ResourceAccessPort accessPort,
            IdentityParamBindingInterceptor.IdentityBindingPort identityPort,
            PostEditRevalidationInterceptor.SchemaValidationPort schemaValidator,
            CircuitBreakerInterceptor circuitBreaker,
            ArtifactOffloadInterceptor artifactOffload,
            ToolExecutionPort terminalExecutor) {
        return new ToolInterceptorChain(
                List.of(
                        new PolicyIntersectionInterceptor(accessPort),
                        new IdentityParamBindingInterceptor(identityPort),
                        new ApprovalRoutingInterceptor(),
                        new PostEditRevalidationInterceptor(schemaValidator, identityPort, accessPort),
                        circuitBreaker == null ? new CircuitBreakerInterceptor() : circuitBreaker,
                        artifactOffload == null ? new ArtifactOffloadInterceptor() : artifactOffload),
                terminalExecutor);
    }

    public ToolInvocationResult execute(ToolInvocation invocation) {
        return proceed(invocation, 0);
    }

    private ToolInvocationResult proceed(ToolInvocation invocation, int index) {
        if (index >= interceptors.size()) {
            return terminalExecutor.execute(invocation);
        }
        ToolInterceptor current = interceptors.get(index);
        return current.intercept(invocation, next -> proceed(next, index + 1));
    }
}
