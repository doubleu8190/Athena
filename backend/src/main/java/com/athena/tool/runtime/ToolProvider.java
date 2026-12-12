package com.athena.tool.runtime;

import com.athena.run.entity.RunEntity;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.PreparedToolCall;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionContext;
import com.athena.subagent.model.SubagentModels;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具源策略接口：按工具分类内聚 Schema 定义、可用性列举、参数校验与执行逻辑。
 */
public interface ToolProvider {

    record ToolDescriptor(
            String toolId,
            String functionName,
            Map<String, Object> definition) {}

    int order();

    default boolean isFallback() {
        return false;
    }

    List<ToolDescriptor> listTools(RunEntity run, ToolOptions options);

    boolean supports(String toolName);

    PreparedToolCall prepare(
            RunEntity run,
            ToolExecutionContext context,
            boolean isSubagentRun,
            Set<String> subagentAllowedToolIds);

    static Map<String, Object> buildFunctionTool(
            String name, String description, Map<String, Object> parameters) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", description);
        fn.put("parameters", parameters);
        return Map.of("type", "function", "function", fn);
    }

    static boolean isToolAllowedForSubagent(
            Set<String> allowedIds, String toolId, String functionName) {
        if (allowedIds == null || allowedIds.isEmpty()) {
            return false;
        }
        if (SubagentModels.FORBIDDEN_TOOL_IDS.contains(toolId)
                || SubagentModels.FORBIDDEN_TOOL_IDS.contains(functionName)) {
            return false;
        }
        return toolId != null && allowedIds.contains(toolId);
    }
}
