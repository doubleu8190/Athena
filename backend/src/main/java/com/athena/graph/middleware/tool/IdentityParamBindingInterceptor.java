package com.athena.graph.middleware.tool;

import java.util.Map;
import java.util.Set;

public final class IdentityParamBindingInterceptor implements ToolInterceptor {

    public record BoundArguments(
            boolean ok,
            Map<String, Object> arguments,
            Set<String> lockedFields,
            String errorCode,
            String errorMessage) {

        public static BoundArguments ok(Map<String, Object> arguments, Set<String> lockedFields) {
            return new BoundArguments(true, arguments, lockedFields, null, null);
        }

        public static BoundArguments error(String errorCode, String errorMessage) {
            return new BoundArguments(false, Map.of(), Set.of(), errorCode, errorMessage);
        }
    }

    @FunctionalInterface
    public interface IdentityBindingPort {
        BoundArguments bind(ToolInvocation invocation);
    }

    private final IdentityBindingPort bindingPort;

    public IdentityParamBindingInterceptor(IdentityBindingPort bindingPort) {
        this.bindingPort = bindingPort;
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        if (bindingPort == null) {
            return next.proceed(invocation);
        }
        BoundArguments bound = bindingPort.bind(invocation);
        if (!bound.ok()) {
            return ToolInvocationResult.error(bound.errorCode(), bound.errorMessage());
        }
        return next.proceed(invocation.withBoundArguments(bound.arguments(), bound.lockedFields()));
    }
}
