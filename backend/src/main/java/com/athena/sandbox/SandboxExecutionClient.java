package com.athena.sandbox;

import com.athena.common.execution.ExecutionControl;
import com.athena.sandbox.SandboxModels.SandboxExecutionRequest;
import com.athena.sandbox.SandboxModels.SandboxExecutionResult;

/**
 * 统一沙盒脚本执行客户端抽象（本地进程开发模式与远程容器沙盒网关模式实现同一契约）。
 */
public interface SandboxExecutionClient {

    SandboxExecutionResult execute(SandboxExecutionRequest request);

    default SandboxExecutionResult execute(SandboxExecutionRequest request, ExecutionControl control) {
        return execute(request);
    }

    boolean isRemote();

    /**
     * 当前是否具备可用的强隔离远程沙盒运行时（仅在返回 true 时允许向模型开放即时脚本执行 sandbox_execute）。
     */
    default boolean isIsolatedRuntimeAvailable() {
        return isRemote();
    }
}
