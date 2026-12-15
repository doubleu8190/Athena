package com.athena.run.worker;

import com.athena.llm.client.TokenCounter;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.compression.CompressionModels.ProtocolToolRecord;
import com.athena.run.worker.compression.CompressionModels.SideEffectRecord;
import com.athena.run.worker.compression.ContextEpisodeEngine.SourceItem;
import com.athena.run.worker.compression.ContextEpisodeEngine.TurnSlice;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 上下文历史消息格式化与 v2 轮次切片构建辅助组件。
 */
final class RunContextTranscriptSupport {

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

    /** 将完整对话轮次列表转换为 v2 压缩引擎所需的 TurnSlice 列表（直读原始工具输出并聚合协议台账）。 */
    List<TurnSlice> buildTurnSlices(
            List<List<ConversationMessageEntity>> turns,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            TokenCounter tokenCounter,
            String encoding) {
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }
        List<ConversationMessageEntity> flat = new ArrayList<>();
        turns.forEach(flat::addAll);
        Map<String, ExecutionMessageEntity> execById = loadExecutionMessagesForCompression(flat, callsByRunId);

        List<TurnSlice> slices = new ArrayList<>(turns.size());
        for (List<ConversationMessageEntity> turn : turns) {
            if (turn == null || turn.isEmpty()) {
                continue;
            }
            slices.add(buildSingleTurnSlice(turn, callsByRunId, execById, tokenCounter, encoding));
        }
        return slices;
    }

    private TurnSlice buildSingleTurnSlice(
            List<ConversationMessageEntity> turn,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            Map<String, ExecutionMessageEntity> execById,
            TokenCounter tokenCounter,
            String encoding) {
        long startSeq = turn.get(0).getSequence() != null ? turn.get(0).getSequence() : 1L;
        long endSeq = turn.get(turn.size() - 1).getSequence() != null ? turn.get(turn.size() - 1).getSequence() : startSeq;
        List<SourceItem> items = new ArrayList<>();
        List<ProtocolToolRecord> toolRecords = new ArrayList<>();
        List<SideEffectRecord> sideEffects = new ArrayList<>();
        int tokens = 0;

        for (ConversationMessageEntity m : turn) {
            String role = m.getRole() != null ? m.getRole().value() : "user";
            String text = MessageModels.extractText(m.getParts());
            String ref = "msg_seq:" + m.getSequence();
            items.add(new SourceItem(ref, role, text));
            tokens += tokenCounter.countMessageTokens(role, text, encoding);
            if (m.getRole() == ConversationMessageRole.ASSISTANT && m.getRunId() != null) {
                tokens += collectAssistantTools(m.getRunId(), callsByRunId, execById, items, toolRecords, sideEffects, tokenCounter, encoding);
            }
        }
        return new TurnSlice(startSeq, endSeq, items, toolRecords, sideEffects, Math.max(1, tokens));
    }

    private int collectAssistantTools(
            String runId,
            Map<String, List<RunToolCallEntity>> callsByRunId,
            Map<String, ExecutionMessageEntity> execById,
            List<SourceItem> items,
            List<ProtocolToolRecord> toolRecords,
            List<SideEffectRecord> sideEffects,
            TokenCounter tokenCounter,
            String encoding) {
        List<RunToolCallEntity> calls = callsByRunId != null ? callsByRunId.get(runId) : null;
        if (calls == null || calls.isEmpty()) {
            return 0;
        }
        int tokens = 0;
        for (RunToolCallEntity call : calls) {
            String toolName = resolveToolDisplayName(call);
            String status = call.getStatus() != null ? call.getStatus().value() : "";
            toolRecords.add(new ProtocolToolRecord(call.getProtocolToolCallId(), toolName, status, call.getErrorCode()));
            if (isSideEffectToolCall(call)) {
                sideEffects.add(buildSideEffectRecord(call, toolName, status));
            }
            String rawResult = extractRawToolResult(call, execById);
            if (!rawResult.isBlank()) {
                String ref = "tool_call_id:" + call.getProtocolToolCallId();
                items.add(new SourceItem(ref, "tool:" + toolName, rawResult));
                tokens += tokenCounter.countTokens(rawResult, encoding);
            }
        }
        return tokens;
    }

    private static boolean isSideEffectToolCall(RunToolCallEntity call) {
        return Boolean.TRUE.equals(call.getRequiresApproval())
                || call.getApprovalDecision() != null
                || call.getStatus() == RunToolCallStatus.CANCELLED
                || call.getStatus() == RunToolCallStatus.FAILED;
    }

    private static SideEffectRecord buildSideEffectRecord(RunToolCallEntity call, String toolName, String status) {
        String approval = call.getApprovalDecision() != null ? call.getApprovalDecision().value() : null;
        String level = Boolean.TRUE.equals(call.getRequiresApproval()) ? "write_approval" : "standard";
        return new SideEffectRecord(
                call.getProtocolToolCallId(),
                toolName,
                status,
                call.getErrorCode(),
                approval,
                level,
                null);
    }

    private static String extractRawToolResult(RunToolCallEntity call, Map<String, ExecutionMessageEntity> execById) {
        if (call.getResultMessageId() == null) {
            return "";
        }
        ExecutionMessageEntity resMsg = execById.get(call.getResultMessageId());
        if (resMsg == null || resMsg.getParts() == null) {
            return "";
        }
        return MessageModels.extractText(resMsg.getParts());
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
        Set<String> msgIds = collectResultMessageIds(toCompress, callsByRunId);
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

    private static Set<String> collectResultMessageIds(
            List<ConversationMessageEntity> toCompress,
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        if (toCompress == null || toCompress.isEmpty() || callsByRunId == null || callsByRunId.isEmpty()) {
            return Set.of();
        }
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
                if (call.getResultMessageId() != null && !call.getResultMessageId().isBlank()) {
                    msgIds.add(call.getResultMessageId());
                }
            }
        }
        return msgIds;
    }

    static String resolveToolDisplayName(RunToolCallEntity call) {
        if (call.getFunctionName() != null && !call.getFunctionName().isBlank()) {
            return call.getFunctionName();
        }
        return call.getToolId() != null ? call.getToolId() : "";
    }
}
