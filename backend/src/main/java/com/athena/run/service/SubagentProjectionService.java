package com.athena.run.service;

import com.athena.mcp.entity.McpToolEntity;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.PendingSubagentApprovalResponse;
import com.athena.run.model.RunModels.PendingSubagentInputResponse;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.run.model.RunModels.RunPendingInteractionResponse;
import com.athena.run.model.RunModels.RunPendingToolApprovalResponse;
import com.athena.run.model.RunModels.SubagentTaskResponse;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 父 Run 视角下的子智能体进度、待补充输入、待审批卡片及问答交互记录投影服务。
 */
@Service
public class SubagentProjectionService {

    /**
     * 父 Run 投影打包结果。
     */
    public record SubagentProjectionBundle(
            List<SubagentTaskResponse> subagentTasks,
            List<PendingSubagentInputResponse> pendingSubagentInputs,
            List<PendingSubagentApprovalResponse> pendingSubagentApprovals) {

        public static final SubagentProjectionBundle EMPTY = new SubagentProjectionBundle(List.of(), List.of(),
                List.of());
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ToolCallProjectionHelper toolCallProjectionHelper;
    private final RunSnapshotService runSnapshotService;
    private final RunReasoningMapper runReasoningMapper;
    private final ExecutionMessageMapper executionMessageMapper;

    public SubagentProjectionService(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ConversationMessageMapper conversationMessageMapper,
            ToolCallProjectionHelper toolCallProjectionHelper,
            RunSnapshotService runSnapshotService,
            RunReasoningMapper runReasoningMapper,
            ExecutionMessageMapper executionMessageMapper) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.toolCallProjectionHelper = toolCallProjectionHelper;
        this.runSnapshotService = runSnapshotService;
        this.runReasoningMapper = runReasoningMapper;
        this.executionMessageMapper = executionMessageMapper;
    }

    /**
     * 为主 Run 聚合并投影子智能体任务清单、待回复提问与待审批操作卡片。
     */
    public SubagentProjectionBundle projectForParentRun(RunEntity run) {
        if (run == null || run.getId() == null || run.isSubagent()) {
            return SubagentProjectionBundle.EMPTY;
        }
        List<RunEntity> children = runMapper.listByParentRunId(run.getId());
        if (children == null || children.isEmpty()) {
            return SubagentProjectionBundle.EMPTY;
        }
        runSnapshotService.hydrateAll(children);

        List<String> childIds = children.stream()
                .map(RunEntity::getId)
                .filter(id -> id != null && !id.isBlank())
                .toList();
        Map<String, List<RunToolCallEntity>> callsByRunId = loadToolCallsByRunId(childIds);
        Set<String> runIdsWithReasoning = loadRunIdsWithReasoning(childIds);
        Map<String, McpToolEntity> activeMcpMeta = loadActiveMcpMeta(callsByRunId);

        List<SubagentTaskResponse> tasks = new ArrayList<>(children.size());
        List<PendingSubagentInputResponse> pendingInputs = new ArrayList<>();
        List<PendingSubagentApprovalResponse> pendingApprovals = new ArrayList<>();

        for (int i = 0; i < children.size(); i++) {
            RunEntity child = children.get(i);
            SubagentContext ctx = SubagentContext.from(child, i + 1);
            List<RunToolCallEntity> childCalls = callsByRunId.getOrDefault(child.getId(), List.of());
            boolean hasReasoning = runIdsWithReasoning.contains(child.getId());
            List<RunPendingInteractionResponse> childInteractions = new ArrayList<>();
            if (child.getStatus() == RunStatus.WAITING_FOR_USER_ACTION) {
                collectPendingApprovals(child, ctx, pendingApprovals, childInteractions);
                collectPendingInputs(child, ctx, pendingInputs, childInteractions);
            }
            tasks.add(buildTaskResponse(child, ctx, childCalls, activeMcpMeta, hasReasoning, childInteractions));
        }
        tasks.sort(Comparator.comparingInt(SubagentTaskResponse::taskIndex)
                .thenComparing(SubagentTaskResponse::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(SubagentTaskResponse::subRunId, Comparator.nullsLast(Comparator.naturalOrder())));
        pendingInputs.sort(Comparator.comparingInt(PendingSubagentInputResponse::taskIndex)
                .thenComparing(PendingSubagentInputResponse::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingSubagentInputResponse::subRunId, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingSubagentInputResponse::inputRequestId, Comparator.nullsLast(Comparator.naturalOrder())));
        pendingApprovals.sort(Comparator.comparingInt(PendingSubagentApprovalResponse::taskIndex)
                .thenComparing(
                        PendingSubagentApprovalResponse::approvalRequestedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingSubagentApprovalResponse::subRunId, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(PendingSubagentApprovalResponse::callId, Comparator.nullsLast(Comparator.naturalOrder())));

        return new SubagentProjectionBundle(
                List.copyOf(tasks), List.copyOf(pendingInputs), List.copyOf(pendingApprovals));
    }

    /**
     * 按需提取已完成子 Run 的最终助手输出正文（来源为 execution_messages）。
     * 主 Run 或非完成态固定返回 null，避免冗余查询与快照膨胀。
     */
    @SuppressWarnings("null")
    public String resolveSubagentFinalOutputText(RunEntity run) {
        if (run == null
                || !run.isSubagent()
                || run.getStatus() != RunStatus.COMPLETED
                || run.getId() == null
                || run.getId().isBlank()) {
            return null;
        }
        ExecutionMessageEntity lastAssistant = executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, run.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.ASSISTANT)
                        .orderByDesc(ExecutionMessageEntity::getSequence)
                        .last("LIMIT 1"));
        if (lastAssistant == null) {
            return null;
        }
        String text = MessageModels.extractText(lastAssistant.getParts());
        return text != null && !text.isBlank() ? text : null;
    }

    private Map<String, List<RunToolCallEntity>> loadToolCallsByRunId(List<String> childIds) {
        if (childIds.isEmpty() || runToolCallMapper == null) {
            return Map.of();
        }
        List<RunToolCallEntity> rows = runToolCallMapper.listByRunIds(childIds);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<String, List<RunToolCallEntity>> grouped = new HashMap<>();
        for (RunToolCallEntity row : rows) {
            if (row != null && row.getRunId() != null) {
                grouped.computeIfAbsent(row.getRunId(), k -> new ArrayList<>()).add(row);
            }
        }
        return grouped;
    }

    private Set<String> loadRunIdsWithReasoning(List<String> childIds) {
        if (childIds.isEmpty()) {
            return Set.of();
        }
        List<String> ids = runReasoningMapper.listRunIdsWithReasoning(childIds);
        return ids != null && !ids.isEmpty() ? new HashSet<>(ids) : Set.of();
    }

    private Map<String, McpToolEntity> loadActiveMcpMeta(
            Map<String, List<RunToolCallEntity>> callsByRunId) {
        if (callsByRunId.isEmpty() || toolCallProjectionHelper == null) {
            return Map.of();
        }
        Set<String> mcpToolIds = new LinkedHashSet<>();
        for (List<RunToolCallEntity> calls : callsByRunId.values()) {
            for (RunToolCallEntity call : calls) {
                if (isActiveToolStatus(call.getStatus())
                        && call.getToolKind() == ToolKind.MCP
                        && call.getToolId() != null
                        && !call.getToolId().isBlank()) {
                    mcpToolIds.add(call.getToolId());
                }
            }
        }
        if (mcpToolIds.isEmpty()) {
            return Map.of();
        }
        return toolCallProjectionHelper.loadMcpToolMetaBatch(mcpToolIds);
    }

    private SubagentTaskResponse buildTaskResponse(
            RunEntity child,
            SubagentContext ctx,
            List<RunToolCallEntity> childCalls,
            Map<String, McpToolEntity> activeMcpMeta,
            boolean hasReasoning,
            List<RunPendingInteractionResponse> pendingInteractions) {
        int totalToolCount = childCalls.size();
        int completedToolCount = 0;
        int activeToolCount = 0;
        RunToolCallEntity firstActiveCall = null;
        for (RunToolCallEntity call : childCalls) {
            RunToolCallStatus callStatus = call.getStatus();
            if (isTerminalToolStatus(callStatus)) {
                completedToolCount++;
            } else if (isActiveToolStatus(callStatus)) {
                activeToolCount++;
                if (firstActiveCall == null) {
                    firstActiveCall = call;
                }
            }
        }
        String activeToolDisplayName = null;
        if (firstActiveCall != null && toolCallProjectionHelper != null) {
            McpToolEntity mcpMeta = firstActiveCall.getToolId() != null
                    ? activeMcpMeta.get(firstActiveCall.getToolId())
                    : null;
            activeToolDisplayName = toolCallProjectionHelper.resolveSafeDisplayName(firstActiveCall, mcpMeta);
        }
        return new SubagentTaskResponse(
                ctx.subRunId(),
                nonNull(child.getParentProtocolToolCallId()),
                child.getSubagentProfileId(),
                ctx.subagentSlug(),
                ctx.subagentName(),
                ctx.taskIndex(),
                ctx.taskSummary(),
                child.getStatus(),
                child.getErrorCode(),
                ctx.createdAt(),
                child.getFirstStartedAt(),
                child.getFinishedAt(),
                completedToolCount,
                totalToolCount,
                activeToolDisplayName,
                activeToolCount,
                hasReasoning,
                pendingInteractions);
    }

    private static boolean isTerminalToolStatus(RunToolCallStatus status) {
        return status == RunToolCallStatus.COMPLETED
                || status == RunToolCallStatus.FAILED
                || status == RunToolCallStatus.CANCELLED
                || status == RunToolCallStatus.UNKNOWN;
    }

    private static boolean isActiveToolStatus(RunToolCallStatus status) {
        return status == RunToolCallStatus.EXECUTING
                || status == RunToolCallStatus.PENDING_APPROVAL
                || status == RunToolCallStatus.APPROVED;
    }

    private void collectPendingInputs(
            RunEntity child,
            SubagentContext ctx,
            List<PendingSubagentInputResponse> pendingInputs,
            List<RunPendingInteractionResponse> childInteractions) {
        List<RunInputRequestEntity> pendings = runInputRequestMapper.listPendingByRunId(child.getId());
        if (pendings == null || pendings.isEmpty()) {
            return;
        }
        for (RunInputRequestEntity pending : pendings) {
            String questionText = extractMessageText(pending.getQuestionMessageId());
            Instant reqCreatedAt = pending.getCreatedAt() != null ? pending.getCreatedAt() : ctx.createdAt();
            pendingInputs.add(
                    new PendingSubagentInputResponse(
                            ctx.subRunId(),
                            ctx.subagentSlug(),
                            ctx.subagentName(),
                            ctx.taskIndex(),
                            ctx.taskSummary(),
                            nonNull(pending.getId()),
                            nonNull(pending.getQuestionMessageId()),
                            questionText,
                            pending.getOptions() != null ? List.copyOf(pending.getOptions()) : List.of(),
                            Boolean.TRUE.equals(pending.getAllowMultiple()),
                            reqCreatedAt));
            childInteractions.add(RunPendingInteractionResponse.forUserInput(pending, questionText));
        }
    }

    private void collectPendingApprovals(
            RunEntity child,
            SubagentContext ctx,
            List<PendingSubagentApprovalResponse> pendingApprovals,
            List<RunPendingInteractionResponse> childInteractions) {
        List<RunToolCallEntity> approvals = runToolCallMapper.selectPendingApprovals(child.getId());
        if (approvals == null || approvals.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : approvals) {
            ApprovalCardProjection card = toolCallProjectionHelper.buildToolCardProjection(
                    child, call, toolCallProjectionHelper.loadMcpToolMeta(call));
            pendingApprovals.add(
                    new PendingSubagentApprovalResponse(
                            ctx.subRunId(),
                            ctx.subagentSlug(),
                            ctx.subagentName(),
                            ctx.taskIndex(),
                            ctx.taskSummary(),
                            nonNull(call.getProtocolToolCallId()),
                            nonNull(call.getCallMessageId()),
                            call.getOrdinal() != null ? call.getOrdinal() : 0L,
                            nonNull(call.getFunctionName()),
                            card.displayName(),
                            card.approvalSummary(),
                            com.athena.tool.model.ToolModels.toFormattedArgumentMaps(
                                    card.formattedArguments()),
                            card.hiddenArgumentCount(),
                            call.getToolKind(),
                            call.getApprovalRequestedAt() != null
                                    ? call.getApprovalRequestedAt()
                                    : ctx.createdAt(),
                            call.getSafeSkillProjection(),
                            card.safeSandboxProjection()));
            childInteractions.add(
                    RunPendingInteractionResponse.forToolApproval(
                            RunPendingToolApprovalResponse.fromEntity(call, card)));
        }
    }

    private record SubagentContext(
            String subRunId,
            String subagentSlug,
            String subagentName,
            int taskIndex,
            String taskSummary,
            Instant createdAt) {

        private static SubagentContext from(RunEntity child, int fallbackIndex) {
            return new SubagentContext(
                    nonNull(child.getId()),
                    nonNull(child.getSubagentSlug()),
                    nonNull(child.getSubagentName()),
                    resolveTaskIndex(child, fallbackIndex),
                    resolveTaskSummary(child),
                    child.getCreatedAt() != null ? child.getCreatedAt() : Instant.EPOCH);
        }
    }

    /**
     * 投影指定 Run 的全部补充输入问答交互记录（供子任务详情展开时回看）。
     */
    public List<RunInputInteractionResponse> projectInputInteractions(String runId) {
        if (runId == null || runId.isBlank()) {
            return List.of();
        }
        List<RunInputRequestEntity> rows = runInputRequestMapper.listByRunId(runId);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<RunInputInteractionResponse> result = new ArrayList<>(rows.size());
        for (RunInputRequestEntity row : rows) {
            String questionText = extractMessageText(row.getQuestionMessageId());
            String answerText = row.getAnswerMessageId() != null
                    ? extractMessageText(row.getAnswerMessageId())
                    : null;
            Instant createdAt = row.getCreatedAt() != null ? row.getCreatedAt() : Instant.EPOCH;
            result.add(
                    new RunInputInteractionResponse(
                            nonNull(row.getId()),
                            row.getStatus(),
                            questionText,
                            answerText,
                            createdAt,
                            row.getAnsweredAt()));
        }
        return List.copyOf(result);
    }

    private String extractMessageText(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return "";
        }
        ConversationMessageEntity msg = conversationMessageMapper.selectById(messageId);
        return msg != null ? MessageModels.extractText(msg.getParts()) : "";
    }

    private static int resolveTaskIndex(RunEntity child, int fallbackIndex) {
        if (child.getToolSnapshot() != null && child.getToolSnapshot().taskIndex() != null) {
            return Math.max(1, child.getToolSnapshot().taskIndex());
        }
        return fallbackIndex;
    }

    private static String resolveTaskSummary(RunEntity child) {
        if (child.getToolSnapshot() != null && child.getToolSnapshot().taskSummary() != null) {
            return child.getToolSnapshot().taskSummary();
        }
        return "";
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
