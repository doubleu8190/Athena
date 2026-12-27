package com.athena.tool.runtime;

import com.athena.common.BuiltinToolIds;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.subagent.model.SubagentModels;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 工具执行层消费的 Run 只读视图，隔离 tool 模块与 run 领域实体。
 */
public record ToolRunView(
        String ownerId,
        String sessionId,
        Integer depth,
        Set<String> allowedToolIds,
        Set<String> selectedSkillIds,
        List<String> inputFileIds,
        List<String> knowledgeBaseIds,
        String evalTrialId,
        CapabilityPolicy capabilityPolicy) {

    public ToolRunView {
        allowedToolIds = normalizeNonBlankSet(allowedToolIds);
        selectedSkillIds = normalizeNonBlankSet(selectedSkillIds);
        inputFileIds = inputFileIds == null ? List.of() : List.copyOf(inputFileIds);
        // 保留 knowledgeBaseIds 的 null（默认检索全部可读库）与 []（显式跳过检索）语义
        knowledgeBaseIds = knowledgeBaseIds == null ? null : List.copyOf(knowledgeBaseIds);
    }

    public ToolRunView(
            String ownerId,
            String sessionId,
            Integer depth,
            Set<String> allowedToolIds,
            Set<String> selectedSkillIds,
            List<String> inputFileIds,
            List<String> knowledgeBaseIds,
            String evalTrialId) {
        this(
                ownerId,
                sessionId,
                depth,
                allowedToolIds,
                selectedSkillIds,
                inputFileIds,
                knowledgeBaseIds,
                evalTrialId,
                null);
    }

    public int effectiveDepth() {
        return depth != null ? depth : 0;
    }

    public boolean isSubagentRun() {
        return effectiveDepth() > 0;
    }

    public CapabilityPolicy effectiveCapabilityPolicy() {
        if (capabilityPolicy != null) {
            return capabilityPolicy;
        }
        if (!isSubagentRun()) {
            return AthenaToolPolicies.mainAgentDefault();
        }
        if (effectiveDepth() < SubagentModels.MAX_SUBAGENT_DEPTH) {
            return AthenaToolPolicies.subagentRestricted(
                    allowedToolIds,
                    BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                    Set.of());
        }
        return AthenaToolPolicies.subagentRestricted(
                allowedToolIds,
                BuiltinToolIds.SUBAGENT_DEFAULT_TOOL_IDS,
                SubagentModels.FORBIDDEN_TOOL_IDS);
    }

    private static Set<String> normalizeNonBlankSet(Set<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String item : values) {
            if (item != null && !item.isBlank()) {
                normalized.add(item.trim());
            }
        }
        return Set.copyOf(normalized);
    }
}
