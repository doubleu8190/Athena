package com.athena.run.graph;

import com.athena.common.BuiltinToolIds;
import com.athena.common.PromptBoundarySanitizer;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.tool.runtime.AthenaToolPolicies;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolRunResolver;
import com.athena.tool.runtime.ToolRunView;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class GraphRunToolRunResolver implements ToolRunResolver {

    private final GraphRunMapper graphRunMapper;

    public GraphRunToolRunResolver(GraphRunMapper graphRunMapper) {
        this.graphRunMapper = graphRunMapper;
    }

    @Override
    public Optional<ToolRunView> resolveByRunId(String runId) {
        if (runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        GraphRunEntity run = graphRunMapper.selectById(runId.trim());
        if (run == null) {
            return Optional.empty();
        }
        return Optional.of(from(run, 0, Set.of(), null));
    }

    @SuppressWarnings("unchecked")
    public static ToolRunView from(
            GraphRunEntity run,
            int depth,
            Set<String> allowedToolIds,
            CapabilityPolicy explicitPolicy) {
        if (run == null) {
            return null;
        }
        Map<String, Object> metadata = run.getMetadata() == null ? Map.of() : run.getMetadata();
        Set<String> selectedSkillIds = readStringSet(metadata.get("selected_skill_ids"));
        List<String> inputFileIds = readStringList(metadata.get("input_file_ids"));
        List<String> knowledgeBaseIds = metadata.containsKey("knowledge_base_ids")
                ? (metadata.get("knowledge_base_ids") == null ? null
                        : readStringList(metadata.get("knowledge_base_ids")))
                : null;
        CapabilityPolicy policy = explicitPolicy != null
                ? explicitPolicy
                : (depth > 0
                        ? AthenaToolPolicies.subagentRestricted(
                                allowedToolIds,
                                BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                                SubagentModels.FORBIDDEN_TOOL_IDS)
                        : AthenaToolPolicies.mainAgentDefault());
        return new ToolRunView(
                run.getOwnerId(),
                run.getSessionId(),
                depth,
                allowedToolIds == null ? Set.of() : allowedToolIds,
                selectedSkillIds,
                inputFileIds,
                knowledgeBaseIds,
                run.getEvalTrialId(),
                policy);
    }

    public static String sanitizeReference(String raw) {
        return raw == null
                ? ""
                : PromptBoundarySanitizer.sanitizeTagContent(
                        PromptBoundarySanitizer.REFERENCE_CONTEXT_TAG, raw);
    }

    private static Set<String> readStringSet(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object item : list) {
            if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
        }
        return Set.copyOf(out);
    }

    private static List<String> readStringList(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        return list.stream()
                .filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(item -> String.valueOf(item).trim())
                .toList();
    }
}
