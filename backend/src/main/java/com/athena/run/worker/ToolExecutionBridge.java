package com.athena.run.worker;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.athena.run.entity.RunEntity;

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
            String callId,
            String toolName,
            String argumentsJson) {}

    /**
     * 工具执行结果。
     */
    record ToolExecutionResult(
            boolean success,
            String outputText,
            String errorCode,
            Map<String, Object> outcome,
            boolean requiresApproval) {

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

    /**
     * 工具元信息（持久化工具 ID 与来源类型：builtin / mcp）。
     */
    record ToolMetadata(String toolId, String toolKind) {}

    /**
     * 为当前 Run 列举可用的 OpenAI tools 定义列表。
     */
    List<Map<String, Object>> listToolsForRun(RunEntity run);

    /**
     * 解析指定模型工具名称对应的真实 toolId 与 toolKind。
     */
    default ToolMetadata resolveToolMetadata(RunEntity run, String toolName) {
        return new ToolMetadata(null, "builtin");
    }

    /**
     * 判断指定工具是否需要人工审批。
     */
    default boolean requiresApproval(RunEntity run, String toolName) {
        return false;
    }

    /**
     * 校验单次工具调用的参数是否合法（用于审批拦截前置检查；返回 Optional.empty() 表示通过，否则返回可直接回传模型的失败结果）。
     */
    default Optional<ToolExecutionResult> validateToolCallArguments(ToolExecutionContext context) {
        return Optional.empty();
    }

    /**
     * 执行单次工具调用。
     */
    ToolExecutionResult executeToolCall(ToolExecutionContext context);
}
