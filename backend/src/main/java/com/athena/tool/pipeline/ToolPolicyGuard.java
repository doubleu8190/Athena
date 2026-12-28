package com.athena.tool.pipeline;

import org.springframework.lang.Nullable;

/**
 * 工具调用策略守卫，校验当前节点能力策略与发起人资源访问权限。
 */
public final class ToolPolicyGuard {

    private static final String ERROR_POLICY_DENIED = "tool_policy_denied";
    private static final String ERROR_ACCESS_DENIED = "tool_access_denied";

    private final @Nullable ResourceAccessPort resourceAccessPort;

    /**
     * 构造仅执行能力策略校验的守卫实例。
     */
    public ToolPolicyGuard() {
        this(null);
    }

    /**
     * 构造策略守卫实例。
     *
     * @param resourceAccessPort 可选的资源访问鉴权端口；为 {@code null} 时跳过资源级鉴权
     */
    public ToolPolicyGuard(@Nullable ResourceAccessPort resourceAccessPort) {
        this.resourceAccessPort = resourceAccessPort;
    }

    /**
     * 校验工具调用是否被节点能力策略及资源访问端口允许。
     *
     * @param invocation 待校验的工具调用上下文
     * @return 校验失败时返回错误结果；允许执行时返回 {@code null}
     */
    @Nullable
    public ToolInvocationResult check(ToolInvocation invocation) {
        if (!invocation.effectivePolicy().toolPolicy().allowsTool(invocation.toAccessQuery())) {
            return ToolInvocationResult.error(
                    ERROR_POLICY_DENIED,
                    "工具未被当前节点能力策略允许: " + invocation.functionName());
        }
        String actorId = invocation.nodeContext() != null && invocation.nodeContext().storeAccessContext() != null
                ? invocation.nodeContext().storeAccessContext().actorId()
                : null;
        if (resourceAccessPort != null && !resourceAccessPort.canAccess(actorId, invocation)) {
            return ToolInvocationResult.error(
                    ERROR_ACCESS_DENIED,
                    "当前用户无权访问工具资源: " + invocation.functionName());
        }
        return null;
    }
}
