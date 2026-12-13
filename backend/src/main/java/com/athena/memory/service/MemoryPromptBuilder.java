package com.athena.memory.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.memory.model.MemoryModels;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 记忆提示词上下文组装与 Token 预算裁剪辅助类。
 */
final class MemoryPromptBuilder {

    private static final DateTimeFormatter PROMPT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private MemoryPromptBuilder() {
    }

    static List<String> buildPinnedLines(
            List<UserMemoryEntity> pinnedRows,
            Map<String, String> projectNames,
            Set<String> injectedIds) {
        List<String> lines = new ArrayList<>();
        int usedTokens = 0;
        for (UserMemoryEntity row : pinnedRows) {
            String line = formatPromptMemoryLine(
                    row, MemoryQuerySupport.lookupProjectName(projectNames, row.getProjectId()));
            if (line == null) {
                continue;
            }
            int cost = estimateTokens(lines.isEmpty() ? line : "\n" + line);
            if (usedTokens + cost > MemoryModels.PINNED_TOKEN_BUDGET) {
                break;
            }
            lines.add(line);
            injectedIds.add(row.getId());
            usedTokens += cost;
        }
        return lines;
    }

    static List<String> buildRecalledLines(
            List<UserMemoryResponse> recalledItems, Set<String> injectedIds) {
        List<String> lines = new ArrayList<>();
        int usedTokens = 0;
        for (UserMemoryResponse item : recalledItems) {
            if (lines.size() >= MemoryModels.AUTO_RECALL_MAX_ITEMS) {
                break;
            }
            if (injectedIds.contains(item.id())) {
                continue;
            }
            String line = formatPromptMemoryLine(item);
            if (line == null) {
                continue;
            }
            int cost = estimateTokens(lines.isEmpty() ? line : "\n" + line);
            if (usedTokens + cost > MemoryModels.AUTO_RECALL_TOKEN_BUDGET) {
                continue;
            }
            lines.add(line);
            injectedIds.add(item.id());
            usedTokens += cost;
        }
        return lines;
    }

    static String wrapSection(String tag, List<String> lines) {
        if (lines.isEmpty()) {
            return null;
        }
        String wrapped = PromptBoundarySanitizer.wrapTag(tag, String.join("\n", lines));
        return wrapped.isEmpty() ? null : wrapped;
    }

    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double total = 0.0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            total += Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN ? 1.5 : 0.35;
            i += Character.charCount(cp);
        }
        return Math.max(1, (int) Math.ceil(total));
    }

    private static String formatPromptMemoryLine(UserMemoryEntity row, String projectName) {
        if (row == null) {
            return null;
        }
        return formatLine(
                row.getId(),
                row.getUpdatedAt(),
                row.getScope(),
                projectName,
                row.getCategory(),
                row.getContent());
    }

    private static String formatPromptMemoryLine(UserMemoryResponse item) {
        if (item == null) {
            return null;
        }
        return formatLine(
                item.id(),
                item.updatedAt(),
                item.scope(),
                item.projectName(),
                item.category(),
                item.content());
    }

    private static String formatLine(
            String id,
            Instant updatedAt,
            MemoryScope scope,
            String projectName,
            MemoryCategory category,
            String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String safeText = PromptBoundarySanitizer.sanitizeInlineField(content, 500);
        if (safeText.isEmpty()) {
            return null;
        }
        String scopeLabel = formatScopeLabel(scope, projectName);
        String catLabel = (category != null ? category : MemoryCategory.FACT).label();
        String idTag = formatPromptIdTag(id, updatedAt);
        return "- [" + idTag + "] (" + scopeLabel + "/" + catLabel + ") " + safeText;
    }

    private static String formatScopeLabel(MemoryScope scope, String projectName) {
        if (scope != MemoryScope.PROJECT) {
            return "个人";
        }
        return projectName != null && !projectName.isBlank() ? "项目:" + projectName : "项目";
    }

    private static String formatPromptIdTag(String id, Instant updatedAt) {
        if (updatedAt == null) {
            return id;
        }
        return id + " | " + PROMPT_DATE_FORMATTER.format(updatedAt);
    }
}
