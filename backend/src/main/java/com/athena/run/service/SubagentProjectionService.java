package com.athena.run.service;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.PendingSubagentApprovalResponse;
import com.athena.run.model.RunModels.PendingSubagentInputResponse;
import com.athena.run.model.RunModels.RunInputInteractionResponse;
import com.athena.run.model.RunModels.SubagentTaskResponse;
import com.athena.tool.model.ToolModels.ApprovalCardProjection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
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

        public static final SubagentProjectionBundle EMPTY =
                new SubagentProjectionBundle(List.of(), List.of(), List.of());
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final ToolCallProjectionHelper toolCallProjectionHelper;
    private final RunSnapshotService runSnapshotService;

    public SubagentProjectionService(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ConversationMessageMapper conversationMessageMapper,
            ToolCallProjectionHelper toolCallProjectionHelper) {
        this(
                runMapper,
                runToolCallMapper,
                runInputRequestMapper,
                conversationMessageMapper,
                toolCallProjectionHelper,
                Optional.empty());
    }

    @Autowired
    public SubagentProjectionService(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ConversationMessageMapper conversationMessageMapper,
            ToolCallProjectionHelper toolCallProjectionHelper,
            Optional<RunSnapshotService> runSnapshotService) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.toolCallProjectionHelper = toolCallProjectionHelper;
        this.runSnapshotService =
                runSnapshotService != null ? runSnapshotService.orElse(null) : null;
    }

    /**
     * 为主 Run 聚合并投影子智能体任务清单、待回复提问与待审批操作卡片。
     */
    public SubagentProjectionBundle projectForParentRun(RunEntity run) {
        if (run == null || run.getId() == null || (run.getDepth() != null && run.getDepth() > 0)) {
            return SubagentProjectionBundle.EMPTY;
        }
        List<RunEntity> children = runMapper.listByParentRunId(run.getId());
        if (children == null || children.isEmpty()) {
            return SubagentProjectionBundle.EMPTY;
        }
        if (runSnapshotService != null) {
            runSnapshotService.hydrateAll(children);
        }

        List<SubagentTaskResponse> tasks = new ArrayList<>(children.size());
        List<PendingSubagentInputResponse> pendingInputs = new ArrayList<>();
        List<PendingSubagentApprovalResponse> pendingApprovals = new ArrayList<>();

        for (int i = 0; i < children.size(); i++) {
            RunEntity child = children.get(i);
            int taskIndex = resolveTaskIndex(child, i + 1);
            String taskSummary = resolveTaskSummary(child);
            String subRunId = nonNull(child.getId());
            String subagentSlug = nonNull(child.getSubagentSlug());
            String subagentName = nonNull(child.getSubagentName());
            String parentToolCallId = nonNull(child.getParentToolCallId());
            Instant createdAt =
                    child.getCreatedAt() != null ? child.getCreatedAt() : Instant.EPOCH;

            tasks.add(
                    new SubagentTaskResponse(
                            subRunId,
                            parentToolCallId,
                            child.getSubagentProfileId(),
                            subagentSlug,
                            subagentName,
                            taskIndex,
                            taskSummary,
                            nonNull(child.getStatus()),
                            child.getSafeErrorCode(),
                            createdAt,
                            child.getFirstStartedAt(),
                            child.getFinishedAt()));

            if (RunModels.STATUS_WAITING_FOR_INPUT.equals(child.getStatus())) {
                RunInputRequestEntity pending =
                        runInputRequestMapper.selectPendingByRunId(child.getId());
                if (pending != null) {
                    String questionText = extractMessageText(pending.getQuestionMessageId());
                    Instant reqCreatedAt =
                            pending.getCreatedAt() != null ? pending.getCreatedAt() : createdAt;
                    pendingInputs.add(
                            new PendingSubagentInputResponse(
                                    subRunId,
                                    subagentSlug,
                                    subagentName,
                                    taskIndex,
                                    taskSummary,
                                    nonNull(pending.getId()),
                                    nonNull(pending.getQuestionMessageId()),
                                    questionText,
                                    reqCreatedAt));
                }
            }

            if (RunModels.STATUS_WAITING_FOR_APPROVAL.equals(child.getStatus())) {
                List<RunToolCallEntity> approvals =
                        runToolCallMapper.selectPendingApprovals(child.getId());
                if (approvals != null) {
                    for (RunToolCallEntity call : approvals) {
                        ApprovalCardProjection card =
                                toolCallProjectionHelper.buildToolCardProjection(
                                        child, call, toolCallProjectionHelper.loadMcpToolMeta(call));
                        pendingApprovals.add(
                                new PendingSubagentApprovalResponse(
                                        subRunId,
                                        subagentSlug,
                                        subagentName,
                                        taskIndex,
                                        taskSummary,
                                        nonNull(call.getToolCallId()),
                                        nonNull(call.getCallMessageId()),
                                        call.getOrdinal() != null ? call.getOrdinal() : 0L,
                                        nonNull(call.getModelName()),
                                        card.displayName(),
                                        card.approvalSummary(),
                                        com.athena.tool.model.ToolModels.toFormattedArgumentMaps(
                                                card.formattedArguments()),
                                        card.hiddenArgumentCount(),
                                        call.getToolKind(),
                                        call.getRequestedAt() != null
                                                ? call.getRequestedAt()
                                                : createdAt,
                                        call.getSafeSkillProjection(),
                                        card.safeSandboxProjection()));
                    }
                }
            }
        }

        return new SubagentProjectionBundle(
                List.copyOf(tasks), List.copyOf(pendingInputs), List.copyOf(pendingApprovals));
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
            String answerText =
                    row.getAnswerMessageId() != null
                            ? extractMessageText(row.getAnswerMessageId())
                            : null;
            Instant createdAt = row.getCreatedAt() != null ? row.getCreatedAt() : Instant.EPOCH;
            result.add(
                    new RunInputInteractionResponse(
                            nonNull(row.getId()),
                            nonNull(row.getStatus()),
                            questionText,
                            answerText,
                            createdAt,
                            row.getAnsweredAt()));
        }
        return List.copyOf(result);
    }

    private String extractMessageText(String messageId) {
        if (messageId == null || messageId.isBlank() || conversationMessageMapper == null) {
            return "";
        }
        ConversationMessageEntity msg = conversationMessageMapper.selectById(messageId);
        return msg != null ? MessageModels.extractText(msg.getParts()) : "";
    }

    private static int resolveTaskIndex(RunEntity child, int fallbackIndex) {
        if (child.getToolSnapshot() != null
                && child.getToolSnapshot().get("task_index") instanceof Number n) {
            return Math.max(1, n.intValue());
        }
        return fallbackIndex;
    }

    private static String resolveTaskSummary(RunEntity child) {
        if (child.getToolSnapshot() != null
                && child.getToolSnapshot().get("task_summary") instanceof String s) {
            return s;
        }
        return "";
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
