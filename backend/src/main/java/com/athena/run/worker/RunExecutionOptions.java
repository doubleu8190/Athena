package com.athena.run.worker;

import com.athena.conversation.context.CompactionPolicy;
import com.athena.llm.enums.ReasoningEffort;
import com.athena.tool.runtime.ToolOptions;
import java.util.Set;
import java.util.function.IntPredicate;

/** Optional parameters supplied by the caller for one execution or resume. */
public record RunExecutionOptions(
        ModelOptions model,
        PromptOptions prompts,
        ToolOptions tools,
        IntPredicate allowToolBatch,
        CompactionPolicy compactionPolicy) {

    public static final RunExecutionOptions DEFAULT = new RunExecutionOptions(
            new ModelOptions(null, null, null, null), PromptOptions.DEFAULT, ToolOptions.DEFAULT, size -> true, null);

    public RunExecutionOptions(
            ModelOptions model,
            PromptOptions prompts,
            ToolOptions tools,
            IntPredicate allowToolBatch) {
        this(model, prompts, tools, allowToolBatch, null);
    }

    public record ModelOptions(Integer maxTokens, Double temperature, Double topP, ReasoningEffort reasoningEffort) {
    }

    public record PromptOptions(String systemPrompt, String projectInstructions, Set<String> skillIds) {
        public static final PromptOptions DEFAULT = new PromptOptions(null, null, null);

        public PromptOptions {
            skillIds = skillIds == null ? null : Set.copyOf(skillIds);
        }

        public boolean allowsSkill(String id) {
            return skillIds == null || (id != null && skillIds.contains(id));
        }
    }
}
