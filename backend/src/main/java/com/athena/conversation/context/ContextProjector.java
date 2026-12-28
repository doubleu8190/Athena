package com.athena.conversation.context;

import com.athena.config.JacksonConfig;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmToolCall;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
            content = "[artifact:"
                    + entry.artifactRef().artifactId()
                    + "] "
                    + entry.artifactRef().summary();
        }
        return switch (role) {
            case "system" -> LlmMessage.ofText(LlmRole.SYSTEM, content);
            case "assistant" -> {
                List<LlmToolCall> toolCalls = extractToolCalls(entry.metadata());
                yield toolCalls.isEmpty()
                        ? LlmMessage.ofText(LlmRole.ASSISTANT, content)
                        : LlmMessage.ofAssistantToolCalls(content, toolCalls);
            }
            case "tool" -> LlmMessage.ofToolResult(
                    entry.toolCallId() == null ? "tool_" + entry.seq() : entry.toolCallId(), content);
            default -> LlmMessage.ofText(LlmRole.USER, content);
        };
    }

    private List<LlmToolCall> extractToolCalls(Map<String, Object> metadata) {
        if (metadata == null) {
            return List.of();
        }
        Object raw = metadata.get("tool_calls");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<LlmToolCall> result = new ArrayList<>(list.size());
        for (Object item : list) {
            LlmToolCall parsed = parseToolCallItem(item);
            if (parsed != null) {
                result.add(parsed);
            }
        }
        return result;
    }

    private LlmToolCall parseToolCallItem(Object item) {
        if (item instanceof LlmToolCall toolCall) {
            return toolCall;
        }
        if (!(item instanceof Map<?, ?> map)) {
            return null;
        }
        String id = map.get("id") instanceof String s ? s : "";
        String name = "";
        String arguments = "";
        if (map.get("function") instanceof Map<?, ?> fn) {
            name = fn.get("name") instanceof String n ? n : "";
            arguments = fn.get("arguments") instanceof String a ? a : "";
        } else {
            name = map.get("name") instanceof String n ? n : "";
            arguments = map.get("arguments") instanceof String a ? a : "";
        }
        return name.isBlank() ? null : new LlmToolCall(id, name, arguments);
    }
}
