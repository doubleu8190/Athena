package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.subagent.model.SubagentModels;
import java.util.Set;

/**
 * 主对话 Run 的工具边界。
 *
 * <p>主对话负责对话、长期记忆、会话上下文与子智能体调度，并直接调用需要人工审批的工具与用户输入工具；其余业务工具仍由子智能体执行。
 */
public final class MainAgentToolPolicy {

    private static final Set<String> ALLOWED_TOOL_IDS = Set.of(
            SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
            BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID,
            BuiltinToolIds.MEMORY_SEARCH_TOOL_ID,
            BuiltinToolIds.MEMORY_SAVE_TOOL_ID,
            BuiltinToolIds.MEMORY_UPDATE_TOOL_ID,
            BuiltinToolIds.MEMORY_DELETE_TOOL_ID,
            BuiltinToolIds.SESSION_FILE_LIST_TOOL_ID,
            BuiltinToolIds.SESSION_FILE_READ_TOOL_ID,
            BuiltinToolIds.SESSION_HISTORY_SEARCH_TOOL_ID,
            BuiltinToolIds.TOOL_CALL_RESULT_GET_TOOL_ID);

    private static final Set<String> ALLOWED_FUNCTION_NAMES = Set.of(
            SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
            BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME,
            "memory_search",
            "memory_save",
            "memory_update",
            "memory_delete",
            "list_session_files",
            "read_session_file",
            "search_session_history",
            "get_tool_call_result");

    private MainAgentToolPolicy() {
    }

    public static boolean allows(String toolId, String functionName) {
        return (toolId != null && ALLOWED_TOOL_IDS.contains(toolId))
                || (functionName != null && ALLOWED_FUNCTION_NAMES.contains(functionName));
    }

    public static boolean allowsForMainAgent(
            String toolId,
            String functionName,
            boolean requiresApproval,
            boolean approvalWorkflowAccess) {
        return allows(toolId, functionName) || requiresApproval || approvalWorkflowAccess;
    }

    public static boolean allowsName(String toolName) {
        if (toolName == null) {
            return false;
        }
        String normalized = toolName.trim();
        return ALLOWED_TOOL_IDS.contains(normalized) || ALLOWED_FUNCTION_NAMES.contains(normalized);
    }
}
