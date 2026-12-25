package com.athena.graph.context;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ContextProjector {

    // 四段 Append-Only 投影布局：系统提示、冻结参考上下文、稳定前缀 Episode/账本、活跃增量窗口。
    public List<LlmMessage> project(
            String systemPrompt,
            String frozenReferenceContext,
            WorkingContextView workingContext,
            List<CanonicalHistoryEntry> canonicalHistory) {
        WorkingContextView view = workingContext == null ? WorkingContextView.empty() : workingContext;
        List<CanonicalHistoryEntry> history = canonicalHistory == null ? List.of() : canonicalHistory;
        List<LlmMessage> messages = new ArrayList<>();

        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, systemPrompt));
        }
        if (frozenReferenceContext != null && !frozenReferenceContext.isBlank()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, frozenReferenceContext));
        }

        String stablePrefix = buildStablePrefix(view);
        if (!stablePrefix.isBlank()) {
            messages.add(LlmMessage.ofText(LlmRole.SYSTEM, stablePrefix));
        }

        for (CanonicalHistoryEntry entry : history) {
            if (entry.seq() < view.activeWindowStartSeq()) {
                continue;
            }
            messages.add(toLlmMessage(entry));
        }
        return messages;
    }

    private String buildStablePrefix(WorkingContextView view) {
        StringBuilder sb = new StringBuilder();
        if (!view.episodes().isEmpty()) {
            sb.append("[episodes anchor=").append(view.promptCacheAnchorSeq()).append("]\n");
            for (ContextEpisode episode : view.episodes()) {
                sb.append("- ").append(episode.episodeId())
                        .append(" (seq ").append(episode.startSeq()).append('-').append(episode.endSeq()).append("): ")
                        .append(episode.summary())
                        .append('\n');
            }
        }
        if (!view.workingLedger().isEmpty()) {
            try {
                sb.append("[working_ledger]\n")
                        .append(JacksonConfig.sharedJsonMapper().writeValueAsString(view.workingLedger()));
            } catch (JsonProcessingException ignored) {
                sb.append("[working_ledger]\n").append(view.workingLedger());
            }
        }
        return sb.toString().trim();
    }

    private LlmMessage toLlmMessage(CanonicalHistoryEntry entry) {
        String role = entry.role() == null ? "user" : entry.role().toLowerCase();
        String content = entry.content() == null ? "" : entry.content();
        if (entry.isOffloaded() && entry.artifactRef() != null) {
            content =
                    "[artifact:"
                            + entry.artifactRef().artifactId()
                            + "] "
                            + entry.artifactRef().summary();
        }
        return switch (role) {
            case "system" -> LlmMessage.ofText(LlmRole.SYSTEM, content);
            case "assistant" -> LlmMessage.ofText(LlmRole.ASSISTANT, content);
            case "tool" -> LlmMessage.ofToolResult(
                    entry.toolCallId() == null ? "tool_" + entry.seq() : entry.toolCallId(), content);
            default -> LlmMessage.ofText(LlmRole.USER, content);
        };
    }
}
