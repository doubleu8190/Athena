package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import java.util.List;
import java.util.Set;

/**
 * 工具源策略接口：按工具分类内聚 Schema 定义、可用性列举、参数校验与执行逻辑。
 */
public interface ToolProvider {

    record ToolDescriptor(
            String toolId,
            String functionName,
            LlmToolDefinition definition,
            boolean requiresApproval,
            boolean approvalWorkflowAccess) {

        public ToolDescriptor(String toolId, String functionName, LlmToolDefinition definition) {
            this(toolId, functionName, definition, false, false);
        }
    }

    int order();

    List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options);

    boolean supports(String toolName);

    default PreparedToolCall prepare(
            ToolRunView run,
            ToolExecutionContext context,
            boolean isSubagentRun,
            Set<String> subagentAllowedToolIds) {
        return prepare(run, context, isSubagentRun, subagentAllowedToolIds, true);
    }

    PreparedToolCall prepare(
            ToolRunView run,
            ToolExecutionContext context,
            boolean isSubagentRun,
            Set<String> subagentAllowedToolIds,
            boolean enforceRunPolicy);

    static boolean isToolAllowedForSubagent(
            Set<String> allowedIds, String toolId, String functionName) {
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)
                || SubagentModels.FORBIDDEN_TOOL_IDS.contains(functionName)) {
            return false;
        }
        if (BuiltinToolIds.isDefaultSubagentTool(toolId)) {
            return true;
        }
        if (allowedIds == null || allowedIds.isEmpty()) {
            return false;
        }
        return toolId != null && allowedIds.contains(toolId);
    }

    static PreparedToolCall subagentForbidden(
            String toolId, String sourceType, boolean requiresApproval, String name) {
        return PreparedToolCall.failed(
                toolId,
                sourceType,
                requiresApproval,
                ToolExecutionBridge.ToolExecutionResult.error(
                        "subagent_tool_forbidden", "子智能体无权调用未授权工具: " + name));
    }

    static PreparedToolCall mainAgentForbidden(
            String toolId, String sourceType, boolean requiresApproval, String name) {
        return PreparedToolCall.failed(
                toolId,
                sourceType,
                requiresApproval,
                ToolExecutionBridge.ToolExecutionResult.error(
                        "main_agent_business_tool_forbidden",
                        "主对话仅可直接调用需要人工审批或用户输入的工具，其余业务工具请委派子智能体执行: " + name));
    }

    static String truncateHint(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\n', ' ').replace('\r', ' ').trim();
        return normalized.length() <= maxLen ? normalized : normalized.substring(0, maxLen) + "...";
    }
}
