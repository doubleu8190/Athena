package com.athena.tool.runtime;

import com.athena.tool.runtime.ToolExecutionBridge.ToolInterceptor;
import java.util.Set;

/**
 * 单次运行工具可见性与拦截运行时选项。
 */
public record ToolOptions(
        Set<String> skillIds,
        Set<String> mcpServerIds,
        Set<String> subagentIds,
        RetrievalOptions retrieval,
        ToolInterceptor interceptor) {

    public static final ToolOptions DEFAULT = new ToolOptions(null, null, null, RetrievalOptions.DEFAULT, null);

    public ToolOptions {
        skillIds = skillIds == null ? null : Set.copyOf(skillIds);
        mcpServerIds = mcpServerIds == null ? null : Set.copyOf(mcpServerIds);
        subagentIds = subagentIds == null ? null : Set.copyOf(subagentIds);
        retrieval = retrieval != null ? retrieval : RetrievalOptions.DEFAULT;
    }

    public boolean allowsSkill(String id) {
        return allows(skillIds, id);
    }

    public boolean allowsMcpServer(String id) {
        return allows(mcpServerIds, id);
    }

    public boolean allowsSubagent(String id) {
        return allows(subagentIds, id);
    }

    private static boolean allows(Set<String> ids, String id) {
        return ids == null || (id != null && ids.contains(id));
    }
}
