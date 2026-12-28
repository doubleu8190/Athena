package com.athena.tool.runtime;

import com.athena.common.execution.ExecutionControl;
import com.athena.llm.client.LlmToolDefinition;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Map;

/**
 * Run 工具列举、预检与执行桥接接口。
 */
public interface ToolExecutionBridge {

    record ToolExecutionContext(
            String runId,
            String sessionId,
            String ownerId,
            String protocolToolCallId,
            String toolName,
            String argumentsJson,
            String toolCallRecordId,
            ToolOptions options,
            ExecutionControl control,
            String idempotencyKey) {

        public ToolExecutionContext {
            control = control != null ? control : ExecutionControl.NONE;
        }

        public ToolExecutionContext(
                String runId,
                String sessionId,
                String ownerId,
                String protocolToolCallId,
                String toolName,
                String argumentsJson,
                String toolCallRecordId,
                ToolOptions options,
                ExecutionControl control) {
            this(
                    runId,
                    sessionId,
                    ownerId,
                    protocolToolCallId,
                    toolName,
                    argumentsJson,
                    toolCallRecordId,
                    options,
                    control,
                    null);
        }

        public ToolExecutionContext(
                String runId,
                String sessionId,
                String ownerId,
                String protocolToolCallId,
                String toolName,
                String argumentsJson,
                String toolCallRecordId,
                ToolOptions options) {
            this(
                    runId,
                    sessionId,
                    ownerId,
                    protocolToolCallId,
                    toolName,
                    argumentsJson,
                    toolCallRecordId,
                    options,
                    ExecutionControl.NONE,
                    null);
        }
    }

    record ToolInterceptTarget(boolean externalMcp, String sideEffectLevel) {
        public static final ToolInterceptTarget BUILTIN = new ToolInterceptTarget(false, null);
    }

    @FunctionalInterface
    interface ToolInterceptor {
        ToolExecutionResult intercept(String name, Map<String, Object> arguments);

        default ToolExecutionResult intercept(
                String name, Map<String, Object> arguments, ToolInterceptTarget target) {
            return intercept(name, arguments);
        }
    }

    record ToolExecutionResult(
            boolean success,
            String outputText,
            String errorCode,
            Map<String, Object> outcome,
            boolean mocked) {

        public static ToolExecutionResult ok(String outputText, Map<String, Object> outcome) {
            return new ToolExecutionResult(true, outputText, null, outcome, false);
        }

        public static ToolExecutionResult error(String errorCode, String message) {
            return new ToolExecutionResult(
                    false,
                    message,
                    errorCode,
                    Map.of("status", "error", "summary", message, "truncated", false),
                    false);
        }
    }

    @FunctionalInterface
    interface PreparedToolAction {
        ToolExecutionResult invoke(ToolExecutionContext executionContext, Duration remainingTimeout);
    }

    record PreparedToolCall(
            String normalizedName,
            String toolId,
            String toolKind,
            boolean requiresApproval,
            boolean retryable,
            ToolInterceptTarget interceptTarget,
            Map<String, Object> arguments,
            Map<String, Object> safeSkillProjection,
            ToolExecutionResult validationError,
            PreparedToolAction action) {

        public static PreparedToolCall ready(
                String normalizedName,
                String toolId,
                String toolKind,
                boolean requiresApproval,
                boolean retryable,
                ToolInterceptTarget interceptTarget,
                Map<String, Object> arguments,
                Map<String, Object> safeSkillProjection,
                PreparedToolAction action) {
            return new PreparedToolCall(
                    normalizedName,
                    toolId,
                    toolKind,
                    requiresApproval,
                    retryable,
                    interceptTarget,
                    arguments,
                    safeSkillProjection,
                    null,
                    action);
        }

        public static PreparedToolCall failed(
                String toolId,
                String toolKind,
                boolean requiresApproval,
                ToolExecutionResult validationError) {
            return new PreparedToolCall(
                    null,
                    toolId,
                    toolKind,
                    requiresApproval,
                    false,
                    ToolInterceptTarget.BUILTIN,
                    Map.of(),
                    null,
                    validationError,
                    null);
        }

        public boolean isValid() {
            return validationError == null;
        }
    }

    List<LlmToolDefinition> listToolsForRun(ToolRunView run, ToolOptions options);

    default List<ToolProvider.ToolDescriptor> listDescriptorsForRun(ToolRunView run, ToolOptions options) {
        return List.of();
    }

    /**
     * 按函数名查找当前运行上下文可见的工具描述符。
     *
     * @param run 当前运行只读视图
     * @param toolName 模型请求调用的工具函数名
     * @param options 工具解析与过滤选项
     * @return 匹配的工具描述符；未找到或当前运行无权调用时返回 {@link Optional#empty()}
     */
    default Optional<ToolProvider.ToolDescriptor> findDescriptor(
            ToolRunView run, String toolName, ToolOptions options) {
        return Optional.empty();
    }

    PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context);

    ToolExecutionResult executePreparedToolCall(
            PreparedToolCall prepared, ToolExecutionContext executionContext);

    ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context);
}
