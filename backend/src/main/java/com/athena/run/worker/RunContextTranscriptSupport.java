package com.athena.run.worker;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.entity.SessionContextSummaryEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.SessionHistoryRecallService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 上下文历史消息格式化与压缩文本拼接辅助组件。
 */
final class RunContextTranscriptSupport {

    private static final int COMPRESS_TOOL_ARGS_PREVIEW_CHARS = 300;
    private static final int COMPRESS_TOOL_RESULT_PREVIEW_CHARS = 500;

    private final ExecutionMessageMapper executionMessageMapper;
    private final RunToolCallMapper runToolCallMapper;

    RunContextTranscriptSupport(
            ExecutionMessageMapper executionMessageMapper,
            RunToolCallMapper runToolCallMapper) {
        this.executionMessageMapper = executionMessageMapper;
        this.runToolCallMapper = runToolCallMapper;
    }

    @SuppressWarnings("null")
    Map<String, List<RunToolCallEntity>> loadToolCallsByRunId(
            List<ConversationMessageEntity> history) {
        if (history == null || history.isEmpty()) {
            return Map.of();
        }
        Set<String> runIds = new LinkedHashSet<>();
        for (ConversationMessageEntity m : history) {
            if (m.getRole() == ConversationMessageRole.ASSISTANT
                    && m.getRunId() != null
                    && !m.getRunId().isBlank()) {
                runIds.add(m.getRunId());
            }
        }
        if (runIds.isEmpty()) {
            return Map.of();
        }
        List<RunToolCallEntity> calls = runToolCallMapper.selectList(
                new LambdaQueryWrapper<RunToolCallEntity>()
                        .in(RunToolCallEntity::getRunId, runIds)
                        .orderByAsc(RunToolCallEntity::getOrdinal));
        if (calls == null || calls.isEmpty()) {
            return Map.of();
        }
        Map<String, List<RunToolCallEntity>> grouped = new LinkedHashMap<>();
        for (RunToolCallEntity call : calls) {
            if (call == null || call.getRunId() == null || SessionHistoryRecallService.isRecallTool(call)) {
                continue;
            }
            grouped.computeIfAbsent(call.getRunId(), k -> new ArrayList<>()).add(call);
        }
        return grouped;
    }

    String buildHistoryCompressionTranscript(
            SessionContextSummaryEntity parentSummary,
            List<ConversationMessageEntity> toCompress,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        Map<String, ExecutionMessageEntity> execMsgById = loadExecutionMessagesForCompression(
                toCompress, callsByRunId);
        StringBuilder transcript = new StringBuilder();
        if (parentSummary != null && parentSummary.getContent() != null) {
            transcript.append("【既有摘要】\n").append(parentSummary.getContent()).append("\n\n");
        }
        for (ConversationMessageEntity m : toCompress) {
            transcript
                    .append(m.getRole() != null ? m.getRole().value() : null)
                    .append(": ")
                    .append(MessageModels.extractText(m.getParts()))
                    .append("\n");
            appendMessageToolPreviews(transcript, m, callsByRunId, execMsgById);
        }
        return PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.TRANSCRIPT_TO_SUMMARIZE_TAG, transcript.toString());
    }

    static String buildMidRunTranscript(String previousSummary, List<ChatMessage> toSummarize) {
        StringBuilder transcript = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            transcript.append("【既有执行态摘要】\n").append(previousSummary.strip()).append("\n\n");
        }
        for (ChatMessage msg : toSummarize) {
            if (msg == null) {
                continue;
            }
            appendMidRunMessageLine(transcript, msg);
        }
        return PromptBoundarySanitizer.wrapTag(
                PromptBoundarySanitizer.TRANSCRIPT_TO_SUMMARIZE_TAG, transcript.toString());
    }

    static String formatHistoryMessageText(
            ConversationMessageEntity m, Map<String, List<RunToolCallEntity>> callsByRunId) {
        String text = MessageModels.extractText(m.getParts());
        if (m.getRole() != ConversationMessageRole.ASSISTANT
                || m.getRunId() == null
                || callsByRunId == null
                || callsByRunId.isEmpty()) {
            return text;
        }
        List<RunToolCallEntity> calls = callsByRunId.get(m.getRunId());
        if (calls == null || calls.isEmpty()) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        if (text != null && !text.isEmpty()) {
            sb.append(text).append("\n\n");
        }
        sb.append("<tool_call_index>\n");
        for (RunToolCallEntity call : calls) {
            sb.append("- ").append(call.getProtocolToolCallId())
                    .append(" | ").append(resolveToolDisplayName(call))
                    .append(" | ").append(call.getStatus() != null ? call.getStatus().value() : null);
            if (call.getErrorCode() != null && !call.getErrorCode().isBlank()) {
                sb.append(" | error=").append(call.getErrorCode());
            }
            sb.append("\n");
        }
        sb.append("</tool_call_index>");
        return sb.toString();
    }

    @SuppressWarnings("null")
    private Map<String, ExecutionMessageEntity> loadExecutionMessagesForCompression(
            List<ConversationMessageEntity> toCompress,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        if (toCompress == null || toCompress.isEmpty() || callsByRunId == null || callsByRunId.isEmpty()) {
            return Map.of();
        }
        Set<String> msgIds = collectCompressionExecMessageIds(toCompress, callsByRunId);
        if (msgIds.isEmpty()) {
            return Map.of();
        }
        List<ExecutionMessageEntity> rows = executionMessageMapper.selectList(
                new LambdaQueryWrapper<ExecutionMessageEntity>().in(ExecutionMessageEntity::getId, msgIds));
        Map<String, ExecutionMessageEntity> byId = new LinkedHashMap<>();
        if (rows != null) {
            for (ExecutionMessageEntity row : rows) {
                if (row != null && row.getId() != null) {
                    byId.put(row.getId(), row);
                }
            }
        }
        return byId;
    }

    private static Set<String> collectCompressionExecMessageIds(
            List<ConversationMessageEntity> toCompress,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        Set<String> msgIds = new LinkedHashSet<>();
        for (ConversationMessageEntity m : toCompress) {
            if (m.getRole() != ConversationMessageRole.ASSISTANT || m.getRunId() == null) {
                continue;
            }
            List<RunToolCallEntity> calls = callsByRunId.get(m.getRunId());
            if (calls == null) {
                continue;
            }
            for (RunToolCallEntity call : calls) {
                if (call.getCallMessageId() != null && !call.getCallMessageId().isBlank()) {
                    msgIds.add(call.getCallMessageId());
                }
                if (call.getResultMessageId() != null && !call.getResultMessageId().isBlank()) {
                    msgIds.add(call.getResultMessageId());
                }
            }
        }
        return msgIds;
    }

    private static void appendMessageToolPreviews(
            StringBuilder transcript,
            ConversationMessageEntity message,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            Map<String, ExecutionMessageEntity> execMsgById) {
        if (message.getRole() != ConversationMessageRole.ASSISTANT || message.getRunId() == null) {
            return;
        }
        List<RunToolCallEntity> calls = callsByRunId.get(message.getRunId());
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            appendCompressionToolPreview(transcript, call, execMsgById);
        }
    }

    private static void appendCompressionToolPreview(
            StringBuilder transcript,
            RunToolCallEntity call,
            Map<String, ExecutionMessageEntity> execMsgById) {
        transcript
                .append("  [tool_call] tool_call_id=").append(call.getProtocolToolCallId())
                .append(" | tool=").append(resolveToolDisplayName(call))
                .append(" | status=").append(call.getStatus() != null ? call.getStatus().value() : null);
        if (call.getErrorCode() != null && !call.getErrorCode().isBlank()) {
            transcript.append(" | error=").append(call.getErrorCode());
        }
        transcript.append("\n");
        appendPreviewArgs(transcript, call, execMsgById);
        appendPreviewResult(transcript, call, execMsgById);
    }

    private static void appendPreviewArgs(
            StringBuilder transcript, RunToolCallEntity call, Map<String, ExecutionMessageEntity> execMsgById) {
        if (call.getCallMessageId() == null) {
            return;
        }
        ExecutionMessageEntity callMsg = execMsgById.get(call.getCallMessageId());
        if (callMsg == null || callMsg.getParts() == null) {
            return;
        }
        String argsJson = MessageModels.findToolCallArgumentsJson(
                callMsg.getParts(), call.getProtocolToolCallId());
        if (argsJson != null && !argsJson.isBlank()) {
            transcript.append("    args: ")
                    .append(truncatePreview(argsJson, COMPRESS_TOOL_ARGS_PREVIEW_CHARS))
                    .append("\n");
        }
    }

    private static void appendPreviewResult(
            StringBuilder transcript, RunToolCallEntity call, Map<String, ExecutionMessageEntity> execMsgById) {
        if (call.getResultMessageId() == null) {
            return;
        }
        ExecutionMessageEntity resMsg = execMsgById.get(call.getResultMessageId());
        if (resMsg == null || resMsg.getParts() == null) {
            return;
        }
        String resText = MessageModels.extractText(resMsg.getParts());
        if (!resText.isBlank()) {
            transcript.append("    result: ")
                    .append(truncatePreview(resText, COMPRESS_TOOL_RESULT_PREVIEW_CHARS))
                    .append("\n");
        }
    }

    private static void appendMidRunMessageLine(StringBuilder transcript, ChatMessage msg) {
        transcript.append(msg.role()).append(": ");
        String msgText = ContextBudgetCalculator.extractContentText(msg.content());
        if (!msgText.isBlank()) {
            transcript.append(truncatePreview(msgText, COMPRESS_TOOL_RESULT_PREVIEW_CHARS));
        }
        if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
            for (Map<String, Object> tc : msg.toolCalls()) {
                appendMidRunToolCallTag(transcript, tc);
            }
        }
        if (msg.toolCallId() != null && !msg.toolCallId().isBlank()) {
            transcript.append(" [tool_call_id=").append(msg.toolCallId()).append("]");
        }
        transcript.append("\n");
    }

    private static void appendMidRunToolCallTag(StringBuilder transcript, Map<String, Object> tc) {
        Object id = tc.get("id");
        String name = "";
        String args = "";
        if (tc.get("function") instanceof Map<?, ?> fn) {
            name = String.valueOf(fn.get("name"));
            Object a = fn.get("arguments");
            if (a != null) {
                args = truncatePreview(String.valueOf(a), COMPRESS_TOOL_ARGS_PREVIEW_CHARS);
            }
        }
        transcript.append(" [tool_call id=").append(id)
                .append(" tool=").append(name)
                .append(" args=").append(args).append("]");
    }

    private static String resolveToolDisplayName(RunToolCallEntity call) {
        if (call.getFunctionName() != null && !call.getFunctionName().isBlank()) {
            return call.getFunctionName();
        }
        return call.getToolId() != null ? call.getToolId() : "";
    }

    private static String truncatePreview(String raw, int maxChars) {
        String compact = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (compact.length() <= maxChars) {
            return compact;
        }
        return compact.substring(0, maxChars) + "...";
    }
}
