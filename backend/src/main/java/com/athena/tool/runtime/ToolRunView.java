package com.athena.tool.runtime;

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
        String evalTrialId) {

    public ToolRunView {
        allowedToolIds = normalizeNonBlankSet(allowedToolIds);
        selectedSkillIds = normalizeNonBlankSet(selectedSkillIds);
        inputFileIds = inputFileIds == null ? List.of() : List.copyOf(inputFileIds);
        // 保留 knowledgeBaseIds 的 null（默认检索全部可读库）与 []（显式跳过检索）语义
        knowledgeBaseIds = knowledgeBaseIds == null ? null : List.copyOf(knowledgeBaseIds);
    }

    public int effectiveDepth() {
        return depth != null ? depth : 0;
    }

    public boolean isSubagentRun() {
        return effectiveDepth() > 0;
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
