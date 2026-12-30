package com.athena.tool.runtime;

import com.athena.common.policy.ToolAccessQuery;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 工具源策略接口：按工具分类内聚 Schema 定义、可用性列举、参数校验与执行逻辑。 */
public interface ToolProvider {

    record ToolDescriptor(
            String toolId,
            String functionName,
            LlmToolDefinition definition,
            boolean requiresApproval,
            boolean approvalWorkflowAccess,
            String serverId,
            Set<String> tags,
            String sideEffectLevel,
            Map<String, Object> inputSchema) {

        public ToolDescriptor {
            tags = tags == null ? Set.of() : Set.copyOf(tags);
            sideEffectLevel =
                    sideEffectLevel == null || sideEffectLevel.isBlank() ? "read" : sideEffectLevel;
            inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
        }

        public ToolDescriptor(String toolId, String functionName, LlmToolDefinition definition) {
            this(toolId, functionName, definition, false, false, null, Set.of(), "read", Map.of());
        }

        public ToolDescriptor(
                String toolId,
                String functionName,
                LlmToolDefinition definition,
                boolean requiresApproval,
                boolean approvalWorkflowAccess) {
            this(
                    toolId,
                    functionName,
                    definition,
                    requiresApproval,
                    approvalWorkflowAccess,
                    null,
                    Set.of(),
                    "read",
                    definition != null && definition.inputSchema() != null
                            ? definition.inputSchema()
                            : Map.of());
        }

        public ToolDescriptor(
                String toolId,
                String functionName,
                LlmToolDefinition definition,
                boolean requiresApproval,
                boolean approvalWorkflowAccess,
                String serverId,
                Set<String> tags) {
            this(
                    toolId,
                    functionName,
                    definition,
                    requiresApproval,
                    approvalWorkflowAccess,
                    serverId,
                    tags,
                    "read",
                    definition != null && definition.inputSchema() != null
                            ? definition.inputSchema()
                            : Map.of());
        }

        public ToolDescriptor(
                String toolId,
                String functionName,
                LlmToolDefinition definition,
                boolean requiresApproval,
                boolean approvalWorkflowAccess,
                String sideEffectLevel) {
            this(
                    toolId,
                    functionName,
                    definition,
                    requiresApproval,
                    approvalWorkflowAccess,
                    null,
                    Set.of(),
                    sideEffectLevel,
                    definition != null && definition.inputSchema() != null
                            ? definition.inputSchema()
                            : Map.of());
        }

        public ToolAccessQuery toAccessQuery() {
            return new ToolAccessQuery(
                    toolId,
                    functionName,
                    serverId,
                    tags,
                    requiresApproval,
                    approvalWorkflowAccess,
                    sideEffectLevel);
        }
    }

    int order();

    List<ToolDescriptor> listTools(ToolRunView run, ToolOptions options);

    boolean supports(String toolName);

    PreparedToolCall prepare(ToolRunView run, ToolExecutionContext context);

    static String truncateHint(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace('\n', ' ').replace('\r', ' ').trim();
        return normalized.length() <= maxLen ? normalized : normalized.substring(0, maxLen) + "...";
    }
}
