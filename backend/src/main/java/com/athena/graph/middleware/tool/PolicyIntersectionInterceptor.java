package com.athena.graph.middleware.tool;

public final class PolicyIntersectionInterceptor implements ToolInterceptor {

    @FunctionalInterface
    public interface ResourceAccessPort {
        boolean canAccess(String actorId, ToolInvocation invocation);
    }

    private final ResourceAccessPort resourceAccessPort;

    public PolicyIntersectionInterceptor() {
        this(null);
    }

    public PolicyIntersectionInterceptor(ResourceAccessPort resourceAccessPort) {
        this.resourceAccessPort = resourceAccessPort;
    }

    @Override
    public ToolInvocationResult intercept(ToolInvocation invocation, ToolInvocationChain next) {
        if (!invocation.effectivePolicy().toolPolicy().allowsTool(invocation.toAccessQuery())) {
            return ToolInvocationResult.error(
                    "tool_policy_denied",
                    "工具未被当前节点能力策略允许: " + invocation.functionName());
        }
        String actorId = invocation.nodeContext() != null && invocation.nodeContext().storeAccessContext() != null
                ? invocation.nodeContext().storeAccessContext().actorId()
                : null;
        if (resourceAccessPort != null && !resourceAccessPort.canAccess(actorId, invocation)) {
            return ToolInvocationResult.error(
                    "tool_access_denied",
                    "当前用户无权访问工具资源: " + invocation.functionName());
        }
        return next.proceed(invocation);
    }
}
