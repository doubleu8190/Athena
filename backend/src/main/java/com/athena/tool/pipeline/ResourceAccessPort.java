package com.athena.tool.pipeline;

import org.springframework.lang.Nullable;

/**
 * 工具资源访问鉴权端口，用于校验发起人是否有权访问工具调用所涉及的目标资源。
 */
@FunctionalInterface
public interface ResourceAccessPort {

    /**
     * 判断指定操作者是否有权执行该工具调用。
     *
     * @param actorId    操作者标识；无显式主体上下文时为 {@code null}
     * @param invocation 待鉴权的工具调用上下文
     * @return 允许访问返回 {@code true}，拒绝访问返回 {@code false}
     */
    boolean canAccess(@Nullable String actorId, ToolInvocation invocation);
}
