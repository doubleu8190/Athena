package com.athena.memory.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.service.MemoryService.MemoryPromptSections;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

@Component
public class MemoryPromptRenderer {

    private static final DateTimeFormatter PROMPT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    public MemoryPromptSections render(
            List<UserMemoryEntity> pinnedRows,
            Map<String, String> projectNames,
            Supplier<List<UserMemoryResponse>> recalledSupplier) {
        Set<String> injectedIds = new HashSet<>();
        List<String> pinnedLines = buildPinnedLines(pinnedRows, projectNames, injectedIds);
        List<UserMemoryResponse> recalledItems = recalledSupplier != null ? recalledSupplier.get() : List.of();
        List<String> recalledLines = buildRecalledLines(recalledItems, injectedIds);
        return new MemoryPromptSections(
                wrapSection(PromptBoundarySanitizer.USER_PINNED_MEMORIES_TAG, pinnedLines),
                wrapSection(PromptBoundarySanitizer.USER_RECALLED_MEMORIES_TAG, recalledLines));
    }

    private static List<String> buildPinnedLines(
            List<UserMemoryEntity> pinnedRows,
            Map<String, String> projectNames,
            Set<String> injectedIds) {
        return collectLines(
                pinnedRows,
                UserMemoryEntity::getId,
                row -> formatPromptMemoryLine(
                        row, MemoryRepository.lookupProjectName(projectNames, row.getProjectId())),
                Integer.MAX_VALUE,
                MemoryModels.PINNED_TOKEN_BUDGET,
                true,
                false,
                injectedIds);
    }

    private static List<String> buildRecalledLines(
            List<UserMemoryResponse> recalledItems, Set<String> injectedIds) {
        return collectLines(
                recalledItems,
                UserMemoryResponse::id,
                MemoryPromptRenderer::formatPromptMemoryLine,
                MemoryModels.AUTO_RECALL_MAX_ITEMS,
                MemoryModels.AUTO_RECALL_TOKEN_BUDGET,
                false,
                true,
                injectedIds);
    }

    private static <T> List<String> collectLines(
            List<T> items,
            Function<T, String> idExtractor,
            Function<T, String> lineFormatter,
            int maxItems,
            int tokenBudget,
            boolean breakOnOverflow,
            boolean skipAlreadyInjected,
            Set<String> injectedIds) {
        List<String> lines = new ArrayList<>();
        int usedTokens = 0;
        for (T item : items) {
            if (lines.size() >= maxItems) {
                break;
            }
            String id = idExtractor.apply(item);
            if (skipAlreadyInjected && injectedIds.contains(id)) {
                continue;
            }
            String line = lineFormatter.apply(item);
            if (line == null) {
                continue;
            }
            int cost = estimateTokens(lines.isEmpty() ? line : "\n" + line);
            if (usedTokens + cost > tokenBudget) {
                if (breakOnOverflow) {
                    break;
                }
                continue;
            }
            lines.add(line);
            injectedIds.add(id);
            usedTokens += cost;
        }
        return lines;
    }

    private static String wrapSection(String tag, List<String> lines) {
        if (lines.isEmpty()) {
            return null;
        }
        String wrapped = PromptBoundarySanitizer.wrapTag(tag, String.join("\n", lines));
        return wrapped.isEmpty() ? null : wrapped;
    }

    private static int estimateTokens(String text) {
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
