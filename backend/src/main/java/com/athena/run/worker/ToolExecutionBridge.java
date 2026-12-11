package com.athena.run.worker;

import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import java.util.List;
import java.util.Map;

/**
 * Run 工具列举与执行扩展点接口（供 M3/M4 接入 MCP、内置工具、Skill、Subagent 与知识库检索）。
 */
public interface ToolExecutionBridge {

    /**
     * 工具执行请求上下文。
     */
    record ToolExecutionContext(
            String runId,
            String sessionId,
            String ownerId,
            String protocolToolCallId,
            String toolName,
            String argumentsJson,
            String toolCallRecordId,
            String approvedPayloadSha256,
            ToolOptions options) {

        public ToolExecutionContext(String runId, String sessionId, String ownerId,
                String protocolToolCallId, String toolName, String argumentsJson,
                String toolCallRecordId, String approvedPayloadSha256) {
            this(runId, sessionId, ownerId, protocolToolCallId, toolName, argumentsJson,
                    toolCallRecordId, approvedPayloadSha256, ToolOptions.DEFAULT);
        }

        public ToolExecutionContext(
                String runId,
                String sessionId,
                String ownerId,
                String protocolToolCallId,
                String toolName,
                String argumentsJson) {
            this(runId, sessionId, ownerId, protocolToolCallId, toolName, argumentsJson, null, null);
        }

        public ToolExecutionContext(
                String runId,
                String sessionId,
                String ownerId,
                String protocolToolCallId,
                String toolName,
                String argumentsJson,
                String toolCallRecordId) {
            this(
                    runId,
                    sessionId,
                    ownerId,
                    protocolToolCallId,
                    toolName,
                    argumentsJson,
                    toolCallRecordId,
                    null);
        }
    }

    record ToolInterceptTarget(boolean externalMcp, String sideEffectLevel) {
        public static final ToolInterceptTarget BUILTIN = new ToolInterceptTarget(false, null);
    }

    @FunctionalInterface
    interface ToolInterceptor {
        /** Returns null when the validated call should execute normally. */
        ToolExecutionResult intercept(String name, Map<String, Object> arguments);

        /**
         * Target-aware interception hook used by eval/isolation layers to distinguish
         * built-in/isolated tools from external MCP tools and inspect side-effect metadata.
         */
        default ToolExecutionResult intercept(
                String name, Map<String, Object> arguments, ToolInterceptTarget target) {
            return intercept(name, arguments);
        }
    }

    /**
     * 工具执行结果。
     */
    record ToolExecutionResult(
            boolean success,
            String outputText,
            String errorCode,
            Map<String, Object> outcome,
            boolean mocked) {

        public ToolExecutionResult(boolean success, String outputText, String errorCode, Map<String, Object> outcome) {
            this(success, outputText, errorCode, outcome, false);
        }

        public static ToolExecutionResult ok(String outputText, Map<String, Object> outcome) {
            return new ToolExecutionResult(true, outputText, null, outcome);
        }

        public static ToolExecutionResult error(String errorCode, String message) {
            return new ToolExecutionResult(
                    false,
                    message,
                    errorCode,
                    Map.of("status", "error", "summary", message, "truncated", false));
        }
    }

    /**
     * 工具调用单次预检结果：合并 toolId/toolKind、是否需要审批、参数/权限校验失败结果与技能安全投影。
     */
    record ToolCallInspection(
            String toolId,
            String toolKind,
            boolean requiresApproval,
            ToolExecutionResult validationError,
            Map<String, Object> safeSkillProjection) {

        public ToolCallInspection(
                String toolId,
                String toolKind,
                boolean requiresApproval,
                ToolExecutionResult validationError) {
            this(toolId, toolKind, requiresApproval, validationError, null);
        }

        public static ToolCallInspection ok(
                String toolId, String toolKind, boolean requiresApproval) {
            return new ToolCallInspection(toolId, toolKind, requiresApproval, null, null);
        }

        public static ToolCallInspection ok(
                String toolId,
                String toolKind,
                boolean requiresApproval,
                Map<String, Object> safeSkillProjection) {
            return new ToolCallInspection(
                    toolId, toolKind, requiresApproval, null, safeSkillProjection);
        }

        public static ToolCallInspection failed(
                String toolId,
                String toolKind,
                boolean requiresApproval,
                ToolExecutionResult validationError) {
            return new ToolCallInspection(
                    toolId, toolKind, requiresApproval, validationError, null);
        }

        public boolean isValid() {
            return validationError == null;
        }
    }

    /**
     * 为当前 Run 列举可用的 OpenAI tools 定义列表。
     */
    List<Map<String, Object>> listToolsForRun(RunEntity run);

    default List<Map<String, Object>> listToolsForRun(RunEntity run, ToolOptions options) {
        return listToolsForRun(run);
    }

    /**
     * 单次完成工具元数据解析、审批判定与参数/权限校验。
     */
    default ToolCallInspection inspectToolCall(RunEntity run, ToolExecutionContext context) {
        return ToolCallInspection.ok(null, "builtin", false);
    }

    /**
     * 执行单次工具调用。
     */
    ToolExecutionResult executeToolCall(ToolExecutionContext context);
}
