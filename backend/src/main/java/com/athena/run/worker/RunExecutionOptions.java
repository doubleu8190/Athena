package com.athena.run.worker;

import com.athena.llm.enums.ReasoningEffort;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import java.util.Set;
import java.util.function.IntPredicate;

/** Optional parameters supplied by the caller for one execution or resume. */
public record RunExecutionOptions(
        ModelOptions model,
        PromptOptions prompts,
        ToolOptions tools,
        IntPredicate allowToolBatch) {

    public static final RunExecutionOptions DEFAULT = new RunExecutionOptions(
            new ModelOptions(null, null, null, null), PromptOptions.DEFAULT, ToolOptions.DEFAULT, size -> true);

    public record ModelOptions(Integer maxTokens, Double temperature, Double topP, ReasoningEffort reasoningEffort) {}

    public record PromptOptions(String systemPrompt, String projectInstructions, Set<String> skillIds) {
        public static final PromptOptions DEFAULT = new PromptOptions(null, null, null);

        public PromptOptions {
            skillIds = skillIds == null ? null : Set.copyOf(skillIds);
        }

        public boolean allowsSkill(String id) {
            return allows(skillIds, id);
        }
    }

    public record RetrievalOptions(Integer topK, Boolean rerankEnabled, Double scoreThreshold) {
        public static final RetrievalOptions DEFAULT = new RetrievalOptions(null, null, null);
    }

    public record ToolOptions(Set<String> skillIds, Set<String> mcpServerIds, Set<String> subagentIds,
            RetrievalOptions retrieval, ToolInterceptor interceptor) {
        public static final ToolOptions DEFAULT = new ToolOptions(null, null, null, RetrievalOptions.DEFAULT, null);

        public ToolOptions {
            skillIds = skillIds == null ? null : Set.copyOf(skillIds);
            mcpServerIds = mcpServerIds == null ? null : Set.copyOf(mcpServerIds);
            subagentIds = subagentIds == null ? null : Set.copyOf(subagentIds);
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
    }

    private static boolean allows(Set<String> ids, String id) {
        return ids == null || (id != null && ids.contains(id));
    }
}
