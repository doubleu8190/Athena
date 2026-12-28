package com.athena.tool.pipeline;

/**
 * 身份参数绑定端口，用于将当前运行身份约束绑定到工具调用参数并锁定不可编辑字段。
 */
@FunctionalInterface
public interface IdentityBindingPort {

    /**
     * 对指定工具调用执行身份参数绑定。
     *
     * @param invocation 待绑定的工具调用上下文
     * @return 绑定结果，成功时包含生效参数与锁定字段集合，失败时包含错误码与错误信息
     */
    BoundArguments bind(ToolInvocation invocation);
}
