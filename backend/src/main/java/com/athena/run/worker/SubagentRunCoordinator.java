package com.athena.run.worker;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.BuiltinToolIds;
import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.service.ToolCallProjectionHelper;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 异步子智能体（Subagent）子 Run 生命周期协调器：
 * 负责子 Run 派发入队与挂起父 Run、多子 Run 并发完成汇聚与父 Run 原子唤醒、级联取消与超时兜底对齐。
 */
@Component
public class SubagentRunCoordinator {

    private static final int MAX_TASK_SUMMARY_LENGTH = 200;

    /**
     * 经过前置校验与配置解析的待派发子智能体条目。
     */
    public record PreparedSubagentDispatch(
            boolean valid,
            SubagentEntity subagent,
            ModelSnapshot modelSnapshot,
            List<String> allowedToolIds,
            String taskPrompt,
            String taskSummary,
            ToolExecutionResult failure) {

        public static PreparedSubagentDispatch ok(
                SubagentEntity subagent,
                ModelSnapshot modelSnapshot,
                List<String> allowedToolIds,
                String taskPrompt,
                String taskSummary) {
            return new PreparedSubagentDispatch(
                    true, subagent, modelSnapshot, allowedToolIds, taskPrompt, taskSummary, null);
        }

        public static PreparedSubagentDispatch failed(ToolExecutionResult failure) {
            return new PreparedSubagentDispatch(false, null, null, List.of(), "", "", failure);
        }
    }

    /**
     * 已准备等待在统一事务中裁决与派发的父 Run 工具调用与子智能体参数组合。
     */
    public record PendingSubagentDispatch(
            RunToolCallEntity toolCall,
            PreparedSubagentDispatch prepared,
            boolean persistedBeforeDispatch) {

        public PendingSubagentDispatch(RunToolCallEntity toolCall, PreparedSubagentDispatch prepared) {
            this(toolCall, prepared, false);
        }
    }

    public enum PreDispatchStatus {
        DISPATCHED,
        ALL_REJECTED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    public record PreDispatchOutcome(
            PreDispatchStatus status,
            List<String> subRunIds,
            List<String> dispatchedToolCallIds,
            List<RejectedDispatchMessage> rejectedMessages) {

        public static PreDispatchOutcome dispatched(
                List<String> subRunIds,
                List<String> dispatchedToolCallIds,
                List<RejectedDispatchMessage> rejectedMessages) {
            return new PreDispatchOutcome(
                    PreDispatchStatus.DISPATCHED,
                    subRunIds != null ? List.copyOf(subRunIds) : List.of(),
                    dispatchedToolCallIds != null ? List.copyOf(dispatchedToolCallIds) : List.of(),
                    rejectedMessages != null ? List.copyOf(rejectedMessages) : List.of());
        }

        public static PreDispatchOutcome allRejectedContinue(List<RejectedDispatchMessage> rejectedMessages) {
            return new PreDispatchOutcome(
                    PreDispatchStatus.ALL_REJECTED_CONTINUE,
                    List.of(),
                    List.of(),
                    rejectedMessages != null ? List.copyOf(rejectedMessages) : List.of());
        }

        public static PreDispatchOutcome leaseLostOrCancelled() {
            return new PreDispatchOutcome(
                    PreDispatchStatus.LEASE_LOST_OR_CANCELLED, List.of(), List.of(), List.of());
        }
    }

    public enum FinalizeDispatchStatus {
        SUSPENDED,
        ALL_COMPLETED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    public record CompletedDispatchMessage(String toolCallId, String outputText) {
    }

    public record FinalizeDispatchOutcome(
            FinalizeDispatchStatus status, List<CompletedDispatchMessage> completedMessages) {

        public static FinalizeDispatchOutcome suspended() {
            return new FinalizeDispatchOutcome(FinalizeDispatchStatus.SUSPENDED, List.of());
        }

        public static FinalizeDispatchOutcome allCompletedContinue(
                List<CompletedDispatchMessage> completedMessages) {
            return new FinalizeDispatchOutcome(
                    FinalizeDispatchStatus.ALL_COMPLETED_CONTINUE,
                    completedMessages != null ? List.copyOf(completedMessages) : List.of());
        }

        public static FinalizeDispatchOutcome leaseLostOrCancelled() {
            return new FinalizeDispatchOutcome(FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED, List.of());
        }
    }

    public record RejectedDispatchMessage(String toolCallId, String outputText) {
    }

    private record AcceptedDispatchBatch(
            List<String> subRunIds,
            List<String> dispatchedToolCallIds,
            List<RejectedDispatchMessage> overflowMessages) {
    }

    private record TerminalResolution(
            String resolvedText,
            RunToolCallStatus callStatus,
            String outcomeStatus,
            String callErrCode) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunInputRequestMapper runInputRequestMapper;
    private final ExecutionMessageMapper executionMessageMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final SubagentMapper subagentMapper;
    private final AccessPolicyService accessPolicyService;
    private final ModelProfileService modelProfileService;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final RunSnapshotService runSnapshotService;
    private final RunContextSnapshotStore snapshotStore;
    private final RunWorkerProperties workerProperties;

    public SubagentRunCoordinator(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            RunInputRequestMapper runInputRequestMapper,
            ExecutionMessageMapper executionMessageMapper,
            ExecutionMessageWriter executionMessageWriter,
            SubagentMapper subagentMapper,
            AccessPolicyService accessPolicyService,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            Clock clock,
            TransactionTemplate transactionTemplate,
            RunSnapshotService runSnapshotService,
            @Nullable RunContextSnapshotStore snapshotStore,
            @Nullable RunWorkerProperties workerProperties) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.runInputRequestMapper = runInputRequestMapper;
        this.executionMessageMapper = executionMessageMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.subagentMapper = subagentMapper;
        this.accessPolicyService = accessPolicyService;
        this.modelProfileService = modelProfileService;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.transactionTemplate = Objects.requireNonNull(
                transactionTemplate, "transactionTemplate must not be null");
        this.runSnapshotService = runSnapshotService;
        this.snapshotStore = snapshotStore;
        this.workerProperties = workerProperties != null ? workerProperties : RunWorkerProperties.defaults();
    }

    /**
     * 校验并解析单条 dispatch_subagents 调用参数、权限及模型快照。
     */

    @SuppressWarnings("null")
    public PreparedSubagentDispatch prepareSubagentDispatch(
            RunEntity parentRun, String argumentsJson, ToolOptions options) {
        if (parentRun == null) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error("subagent_context_invalid", "缺少有效 Run 上下文。"));
        }
        int currentDepth = parentRun.getDepth() != null ? parentRun.getDepth() : 0;
        if (currentDepth >= SubagentModels.MAX_SUBAGENT_DEPTH) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error(
                            "subagent_max_depth_exceeded", "已达到子智能体最大嵌套深度，禁止继续委派。"));
        }

        Map<String, Object> args = ToolCallProjectionHelper.parseArgumentsJson(argumentsJson);
        String subagentSlug = args.get("subagent_slug") instanceof String s ? s.trim() : "";
        String taskPrompt = args.get("task") instanceof String s ? s.trim() : "";
        if (subagentSlug.isEmpty() || taskPrompt.isEmpty()) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error(
                            "subagent_dispatch_invalid", "缺少 subagent slug 或任务描述。"));
        }

        SubagentEntity subagent = subagentMapper.selectOne(
                new LambdaQueryWrapper<SubagentEntity>()
                        .eq(SubagentEntity::getSlug, subagentSlug)
                        .eq(SubagentEntity::getEnabled, true)
                        .isNull(SubagentEntity::getDeletedAt));
        if (subagent == null || !options.allowsSubagent(subagent.getId())) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error("subagent_not_found", "未找到可用子智能体。"));
        }

        ResourceAccessTarget target = new ResourceAccessTarget(
                ResourceType.SUBAGENT,
                subagent.getId(),
                subagent.getVisibilityScope(),
                null,
                subagent.getOwnerDepartmentId());
        if (!accessPolicyService.canReadTarget(parentRun.getOwnerId(), target)) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error("subagent_not_found", "无权访问该子智能体。"));
        }

        return resolveModelAndBuildDispatch(parentRun, subagent, taskPrompt);
    }

    public static ToolExecutionResult roundDispatchLimitFailure() {
        return ToolExecutionResult.error(
                SubagentModels.ERROR_SUBAGENT_ROUND_LIMIT_EXCEEDED,
                "单轮最多并发委派 "
                        + SubagentModels.MAX_SUBAGENTS_PER_ROUND
                        + " 个子智能体，超出上限的委派未执行。");
    }

    public static ToolExecutionResult totalDispatchLimitFailure() {
        return ToolExecutionResult.error(
                SubagentModels.ERROR_SUBAGENT_TOTAL_LIMIT_EXCEEDED,
                "当前任务累计委派子智能体已达上限（最多 "
                        + SubagentModels.MAX_SUBAGENTS_PER_RUN
                        + " 个），请基于已有结果直接整合回复。");
    }

    public PreDispatchOutcome dispatchSubRuns(
            RunEntity parentRun,
            long executionEpoch,
            List<PendingSubagentDispatch> dispatches,
            List<RunToolCallEntity> deferredTools) {
        if (parentRun == null || dispatches == null || dispatches.isEmpty()) {
            return PreDispatchOutcome.leaseLostOrCancelled();
        }
        return transactionTemplate.execute(
                status -> executePreDispatchInTx(parentRun, executionEpoch, dispatches, deferredTools));
    }

    private PreDispatchOutcome executePreDispatchInTx(
            RunEntity parentRun,
            long executionEpoch,
            List<PendingSubagentDispatch> dispatches,
            List<RunToolCallEntity> deferredTools) {
        RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
        if (!isActiveLeaseOwner(lockedParent, parentRun.getWorkerId(), executionEpoch)) {
            return PreDispatchOutcome.leaseLostOrCancelled();
        }
        for (RunToolCallEntity tool : deferredTools) {
            tool.setStatus(RunToolCallStatus.APPROVED);
            runToolCallMapper.insert(tool);
        }
        if (parentRun.getModelSnapshot() == null) {
            runSnapshotService.hydrate(parentRun);
        }
        long existingCount = runMapper.countByParentRunId(parentRun.getId());
        int acceptedLimit = computeAcceptedLimit(existingCount, dispatches.size());
        Instant now = clock.instant();
        if (acceptedLimit == 0) {
            return PreDispatchOutcome.allRejectedContinue(
                    rejectAllDispatches(parentRun, dispatches, totalDispatchLimitFailure(), now));
        }
        AcceptedDispatchBatch batch = persistAcceptedAndOverflow(
                parentRun, dispatches, existingCount, acceptedLimit, now);
        return PreDispatchOutcome.dispatched(
                batch.subRunIds(), batch.dispatchedToolCallIds(), batch.overflowMessages());
    }

    /**
     * 两阶段派发之阶段二：在普通工具批处理完成后锁定父 Run 并检查活跃子 Run 数量。
     */
    public FinalizeDispatchOutcome suspendParentOrCollectCompleted(
            RunEntity parentRun,
            long executionEpoch,
            List<String> dispatchedToolCallIds,
            List<String> dispatchedSubRunIds) {
        if (parentRun == null) {
            return FinalizeDispatchOutcome.leaseLostOrCancelled();
        }
        return transactionTemplate.execute(status -> executeSuspendOrCollectInTx(
                parentRun, executionEpoch, dispatchedToolCallIds, dispatchedSubRunIds));
    }

    private FinalizeDispatchOutcome executeSuspendOrCollectInTx(
            RunEntity parentRun,
            long executionEpoch,
            List<String> dispatchedToolCallIds,
            List<String> dispatchedSubRunIds) {
        RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
        if (!isActiveLeaseOwner(lockedParent, parentRun.getWorkerId(), executionEpoch)) {
            return FinalizeDispatchOutcome.leaseLostOrCancelled();
        }
        Instant now = clock.instant();
        if (runMapper.countActiveChildrenByParentRunId(parentRun.getId()) > 0L) {
            if (runMapper.markWaitingStatusIfOwner(
                    parentRun.getId(),
                    parentRun.getWorkerId(),
                    executionEpoch,
                    RunStatus.WAITING_FOR_SUBAGENTS,
                    now) == 0) {
                return FinalizeDispatchOutcome.leaseLostOrCancelled();
            }
            List<String> eventSubRunIds = resolveWaitingSubRunIds(parentRun.getId(), dispatchedSubRunIds);
            eventPublisher.publish(
                    parentRun.getId(),
                    parentRun.getSessionId(),
                    RunEventType.WAITING_FOR_SUBAGENTS,
                    Map.of(
                            "run_id", parentRun.getId(),
                            "status", RunStatus.WAITING_FOR_SUBAGENTS.value(),
                            "sub_run_ids", eventSubRunIds));
            return FinalizeDispatchOutcome.suspended();
        }
        Map<String, String> backfilledTexts = backfillResidualExecutingCalls(lockedParent, now);
        List<CompletedDispatchMessage> completedMessages = loadCompletedDispatchMessages(
                lockedParent, dispatchedToolCallIds, backfilledTexts);
        return FinalizeDispatchOutcome.allCompletedContinue(completedMessages);
    }

    /**
     * 向父 Run 推送子智能体非终态变更事件。
     */
    public void notifyParentSubagentStatusChanged(RunEntity subRun, RunStatus newStatus) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        publishSubagentStatusChanged(
                subRun.getParentRunId(), subRun.getSessionId(), subRun.getId(),
                subRun.getParentProtocolToolCallId(), subRun.getSubagentSlug(),
                subRun.getSubagentName(), newStatus, null);
    }

    /**
     * 取消已落库但尚未派发的待执行子智能体工具调用。
     */
    @SuppressWarnings("null")
    public void cancelPendingDispatches(List<PendingSubagentDispatch> dispatches) {
        if (dispatches == null || dispatches.isEmpty()) {
            return;
        }
        List<RunToolCallEntity> persistedCalls = dispatches.stream()
                .filter(PendingSubagentDispatch::persistedBeforeDispatch)
                .map(PendingSubagentDispatch::toolCall)
                .filter(Objects::nonNull)
                .toList();
        runToolCallMapper.cancelToolCalls(persistedCalls, clock.instant(), "run_cancelled", "Cancelled by user");
    }

    /**
     * 子 Run 进入终态（completed / failed / cancelled）时的原子汇聚入口。
     */
    public void onSubRunTerminal(
            RunEntity subRun,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        transactionTemplate.executeWithoutResult(
                status -> handleSubRunTerminalInTx(subRun, terminalStatus, finalOutputText, safeErrorCode));
    }

    private void handleSubRunTerminalInTx(
            RunEntity subRun, RunStatus terminalStatus, String finalOutputText, String safeErrorCode) {
        String parentRunId = subRun.getParentRunId();
        RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
        if (parent == null) {
            return;
        }
        Instant now = clock.instant();
        String effectiveSessionId = subRun.getSessionId() != null ? subRun.getSessionId() : parent.getSessionId();
        String parentToolCallId = subRun.getParentProtocolToolCallId();
        if (parentToolCallId != null && !parentToolCallId.isBlank()) {
            RunToolCallEntity parentCall = runToolCallMapper.selectByRunAndCallIdForUpdate(
                    parentRunId, effectiveSessionId, parentToolCallId);
            if (parentCall != null && parentCall.getStatus() == RunToolCallStatus.EXECUTING) {
                backfillParentToolCall(
                        parent, parentCall, subRun, terminalStatus, finalOutputText, safeErrorCode, now);
            }
        }
        if (parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS && parent.getStatus() != RunStatus.RUNNING) {
            return;
        }
        publishSubagentStatusChanged(
                parentRunId, effectiveSessionId, subRun.getId(), parentToolCallId,
                subRun.getSubagentSlug(), subRun.getSubagentName(), terminalStatus, safeErrorCode);
        if (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS
                && runMapper.countActiveChildrenByParentRunId(parentRunId) == 0L) {
            sweepAndResumeWaitingParent(parent, now);
        }
    }

    /**
     * 崩溃恢复兜底：若发现滞留在 waiting_for_subagents 但已无活跃子 Run 的父 Run，补齐未回填结果并重新入队。
     */
    public void reconcileWaitingParent(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
            if (parent == null || parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS
                    || runMapper.countActiveChildrenByParentRunId(parentRunId) > 0L) {
                return;
            }
            sweepAndResumeWaitingParent(parent, clock.instant());
        });
    }

    /**
     * 在父 Run 取消事务内级联取消全部非终态子 Run，并收尾父 Run 正在执行的委派调用。
     */
    public void cascadeCancelChildren(RunEntity parentRun, Instant now) {
        if (parentRun == null || parentRun.getId() == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(
                status -> stopChildrenInTx(parentRun, now, "run_cancelled", "Cancelled by user"));
    }

    public void stopChildrenAfterParentFailure(RunEntity parentRun, Instant now) {
        if (parentRun == null || parentRun.getId() == null) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            stopChildrenInTx(parentRun, now, "parent_run_failed", "Parent run failed");
            runToolCallMapper.markExecutingRegularCallsUnknown(parentRun.getId(), now);
        });
    }

    private PreparedSubagentDispatch resolveModelAndBuildDispatch(
            RunEntity parentRun, SubagentEntity subagent, String taskPrompt) {
        String profileId = subagent.getModelProfileId() != null && !subagent.getModelProfileId().isBlank()
                ? subagent.getModelProfileId()
                : parentRun.getModelProfileId();
        ModelSnapshot modelSnapshot;
        try {
            modelSnapshot = modelProfileService.buildModelSnapshot(profileId);
        } catch (DomainException e) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error(e.getCode(), "子智能体模型配置不可用。"));
        }

        List<String> allowedToolIds = subagent.getAllowedToolIds() != null
                ? subagent.getAllowedToolIds().stream()
                        .filter(id -> id != null && !id.isBlank()
                                && !SubagentModels.FORBIDDEN_TOOL_IDS.contains(id))
                        .distinct()
                        .toList()
                : List.of();
        return PreparedSubagentDispatch.ok(
                subagent, modelSnapshot, allowedToolIds, taskPrompt, buildTaskSummary(taskPrompt));
    }

    private static int computeAcceptedLimit(long existingCount, int requestedCount) {
        int remainingTotal = (int) Math.max(0L, SubagentModels.MAX_SUBAGENTS_PER_RUN - existingCount);
        int maxAllowedNow = Math.min(SubagentModels.MAX_SUBAGENTS_PER_ROUND, remainingTotal);
        return Math.min(requestedCount, maxAllowedNow);
    }

    private List<RejectedDispatchMessage> rejectAllDispatches(
            RunEntity parentRun,
            List<PendingSubagentDispatch> dispatches,
            ToolExecutionResult failure,
            Instant now) {
        List<RejectedDispatchMessage> rejectedMessages = new ArrayList<>(dispatches.size());
        for (PendingSubagentDispatch item : dispatches) {
            RejectedDispatchMessage rejected = persistFailedDispatch(parentRun, item, failure, now);
            if (rejected != null) {
                rejectedMessages.add(rejected);
            }
        }
        return rejectedMessages;
    }

    private AcceptedDispatchBatch persistAcceptedAndOverflow(
            RunEntity parentRun,
            List<PendingSubagentDispatch> dispatches,
            long existingCount,
            int acceptedLimit,
            Instant now) {
        List<PendingSubagentDispatch> accepted = dispatches.subList(0, acceptedLimit);
        List<PendingSubagentDispatch> overflow = dispatches.subList(acceptedLimit, dispatches.size());

        int nextTaskIndex = (int) existingCount + 1;
        String rootRunId = parentRun.getRootRunId() != null && !parentRun.getRootRunId().isBlank()
                ? parentRun.getRootRunId()
                : parentRun.getId();
        List<String> subRunIds = new ArrayList<>(accepted.size());
        List<String> dispatchedToolCallIds = new ArrayList<>(accepted.size());

        for (PendingSubagentDispatch item : accepted) {
            String subRunId = enqueueSingleSubRun(parentRun, item, rootRunId, nextTaskIndex++, now);
            subRunIds.add(subRunId);
            dispatchedToolCallIds.add(item.toolCall().getProtocolToolCallId());
        }

        List<RejectedDispatchMessage> overflowMessages = List.of();
        if (!overflow.isEmpty()) {
            ToolExecutionResult overflowFailure = existingCount
                    + accepted.size() >= SubagentModels.MAX_SUBAGENTS_PER_RUN
                            ? totalDispatchLimitFailure()
                            : roundDispatchLimitFailure();
            overflowMessages = rejectAllDispatches(parentRun, overflow, overflowFailure, now);
        }
        return new AcceptedDispatchBatch(subRunIds, dispatchedToolCallIds, overflowMessages);
    }

    private String enqueueSingleSubRun(
            RunEntity parentRun,
            PendingSubagentDispatch item,
            String rootRunId,
            int taskIndex,
            Instant now) {
        PreparedSubagentDispatch prep = item.prepared();
        SubagentEntity subagent = prep.subagent();
        RunToolCallEntity toolCall = item.toolCall();

        String subRunId = Ids.newId("run");
        RunEntity subRun = buildSubRunEntity(parentRun, item, subRunId, rootRunId, taskIndex, now);
        runMapper.insert(subRun);
        runSnapshotService.saveSnapshot(subRun);

        executionMessageWriter.writeText(
                parentRun.getSessionId(), subRunId, ExecutionMessageRole.USER, prep.taskPrompt(), now);

        toolCall.setStatus(RunToolCallStatus.EXECUTING);
        toolCall.setStartedAt(now);
        toolCall.setOutcome(Map.of(
                "status", "unknown",
                "sub_run_id", subRunId,
                "subagent_slug", subagent.getSlug(),
                "subagent_name", subagent.getName(),
                "summary", prep.taskSummary(),
                "truncated", false));
        persistToolCall(toolCall, item.persistedBeforeDispatch());

        eventPublisher.publish(
                subRunId,
                parentRun.getSessionId(),
                RunEventType.RUN_QUEUED,
                Map.of("run_id", subRunId, "status", RunStatus.QUEUED.value()));
        return subRunId;
    }

    private RejectedDispatchMessage persistFailedDispatch(
            RunEntity parentRun,
            PendingSubagentDispatch item,
            ToolExecutionResult failure,
            Instant now) {
        RunToolCallEntity call = item != null ? item.toolCall() : null;
        if (call == null || failure == null) {
            return null;
        }
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                parentRun.getSessionId(),
                parentRun.getId(),
                call.getProtocolToolCallId(),
                failure.outputText(),
                now);
        call.setStartedAt(now);
        call.setFinishedAt(now);
        call.setResultMessageId(resultMsgId);
        call.setStatus(RunToolCallStatus.FAILED);
        call.setErrorCode(failure.errorCode());
        call.setOutcome(failure.outcome());
        persistToolCall(call, item.persistedBeforeDispatch());
        return new RejectedDispatchMessage(call.getProtocolToolCallId(), failure.outputText());
    }

    private void persistToolCall(RunToolCallEntity call, boolean alreadyPersisted) {
        if (alreadyPersisted) {
            runToolCallMapper.updateById(call);
        } else {
            runToolCallMapper.insert(call);
        }
    }

    private RunEntity buildSubRunEntity(
            RunEntity parentRun,
            PendingSubagentDispatch item,
            String subRunId,
            String rootRunId,
            int taskIndex,
            Instant now) {
        PreparedSubagentDispatch prep = item.prepared();
        SubagentEntity subagent = prep.subagent();
        int parentDepth = parentRun.getDepth() != null ? parentRun.getDepth() : 0;

        RunEntity subRun = RunEntity.newQueued(
                subRunId,
                parentRun.getSessionId(),
                parentRun.getOwnerId(),
                parentRun.getTriggerMessageId(),
                parentRun.getContextCutoffSequence() != null
                        ? parentRun.getContextCutoffSequence()
                        : 0L,
                prep.modelSnapshot().id(),
                prep.modelSnapshot(),
                parentRun.getMainPromptVersionId(),
                parentRun.getCompressionPolicyVersionId(),
                parentRun.getInputFileIds(),
                parentRun.getKnowledgeBaseIds(),
                parentRun.getAuthSessionId(),
                rootRunId,
                parentDepth + 1,
                now);
        subRun.setParentRunId(parentRun.getId());
        subRun.setParentProtocolToolCallId(item.toolCall().getProtocolToolCallId());
        if (parentRun.getOrigin() != null) {
            subRun.setOrigin(parentRun.getOrigin());
        }
        subRun.setEvalTrialId(parentRun.getEvalTrialId());
        subRun.setSubagentProfileId(subagent.getId());
        subRun.setSubagentSlug(subagent.getSlug());
        subRun.setSubagentName(subagent.getName());
        subRun.setSubagentSystemPrompt(subagent.getSystemPrompt());
        subRun.setMaxLlmRequests(
                subagent.getMaxLlmRequests() != null
                        ? subagent.getMaxLlmRequests()
                        : workerProperties.subagentDefaultMaxLlmRequests());
        subRun.setTimeoutSeconds(
                subagent.getTimeoutSeconds() != null
                        ? subagent.getTimeoutSeconds()
                        : workerProperties.subagentDefaultTimeoutSeconds());

        subRun.setToolSnapshot(new RunToolSnapshot(
                buildEffectiveAllowedTools(prep.allowedToolIds()), taskIndex, prep.taskSummary()));
        return subRun;
    }

    private void stopChildrenInTx(RunEntity parentRun, Instant now, String errorCode, String summary) {
        List<RunEntity> children = runMapper.listByParentRunIdForUpdate(parentRun.getId());
        if (children != null) {
            for (RunEntity child : children) {
                stopSingleChild(child, now, errorCode, summary);
            }
        }
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectExecutingDispatchCalls(parentRun.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectApprovedCalls(parentRun.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectPendingApprovals(parentRun.getId()), now, errorCode, summary);
    }

    private void stopSingleChild(RunEntity child, Instant now, String errorCode, String summary) {
        RunStatus status = child.getStatus();
        if (status != null && (status.isTerminal() || status == RunStatus.CANCELLING)) {
            return;
        }
        if (status == RunStatus.RUNNING) {
            runMapper.update(
                    null,
                    new UpdateWrapper<RunEntity>()
                            .eq("id", child.getId())
                            .eq("status", RunStatus.RUNNING.value())
                            .set("status", RunStatus.CANCELLING.value())
                            .set("cancel_requested_at", now)
                            .set("updated_at", now));
            eventPublisher.publish(
                    child.getId(),
                    child.getSessionId(),
                    RunEventType.RUN_CANCELLING,
                    Map.of("run_id", child.getId(), "status", RunStatus.CANCELLING.value()));
            return;
        }
        runMapper.update(
                null,
                new UpdateWrapper<RunEntity>()
                        .eq("id", child.getId())
                        .set("status", RunStatus.CANCELLED.value())
                        .set("cancel_requested_at", now)
                        .set("finished_at", now)
                        .set("updated_at", now));
        runInputRequestMapper.closePendingByRunId(child.getId(), now);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectExecutingUserInputCalls(child.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectPendingApprovals(child.getId()), now, errorCode, summary);
        runToolCallMapper.cancelToolCalls(
                runToolCallMapper.selectApprovedCalls(child.getId()), now, errorCode, summary);
        eventPublisher.publish(
                child.getId(),
                child.getSessionId(),
                RunEventType.RUN_CANCELLED,
                Map.of("run_id", child.getId(), "status", RunStatus.CANCELLED.value()));
        if (snapshotStore != null) {
            CommonUtils.runAfterCommit(() -> snapshotStore.delete(child.getId()));
        }
    }

    private void sweepAndResumeWaitingParent(RunEntity parent, Instant now) {
        backfillResidualExecutingCalls(parent, now);
        int resumed = runMapper.resumeFromWaitingForSubagents(parent.getId(), now);
        if (resumed > 0) {
            eventPublisher.publish(
                    parent.getId(),
                    parent.getSessionId(),
                    RunEventType.SUBAGENTS_RESUMED,
                    Map.of("run_id", parent.getId(), "status", RunStatus.QUEUED.value()));
        }
    }

    private Map<String, String> backfillResidualExecutingCalls(RunEntity parent, Instant now) {
        Map<String, String> backfilledTexts = new LinkedHashMap<>();
        List<RunToolCallEntity> residualCalls = runToolCallMapper.selectExecutingDispatchCalls(parent.getId());
        if (residualCalls == null || residualCalls.isEmpty()) {
            return backfilledTexts;
        }
        Map<String, RunEntity> byParentCallId = indexChildrenByParentCallId(parent.getId());
        for (RunToolCallEntity call : residualCalls) {
            RunEntity child = byParentCallId.get(call.getProtocolToolCallId());
            RunStatus terminalStatus = child != null && child.getStatus() != null
                    ? child.getStatus()
                    : RunStatus.FAILED;
            String errCode = child != null ? child.getErrorCode() : "subagent_missing";
            String resolvedText = backfillParentToolCall(
                    parent, call, child, terminalStatus, null, errCode, now);
            if (call.getProtocolToolCallId() != null) {
                backfilledTexts.put(call.getProtocolToolCallId(), resolvedText);
            }
        }
        return backfilledTexts;
    }

    private Map<String, RunEntity> indexChildrenByParentCallId(String parentRunId) {
        List<RunEntity> children = runMapper.listByParentRunId(parentRunId);
        Map<String, RunEntity> byParentCallId = new LinkedHashMap<>();
        if (children != null) {
            for (RunEntity child : children) {
                if (child.getParentProtocolToolCallId() != null) {
                    byParentCallId.put(child.getParentProtocolToolCallId(), child);
                }
            }
        }
        return byParentCallId;
    }

    private List<String> resolveWaitingSubRunIds(String parentRunId, List<String> dispatchedSubRunIds) {
        if (dispatchedSubRunIds != null && !dispatchedSubRunIds.isEmpty()) {
            return List.copyOf(dispatchedSubRunIds);
        }
        List<RunEntity> children = runMapper.listByParentRunId(parentRunId);
        if (children == null || children.isEmpty()) {
            return List.of();
        }
        List<String> activeIds = new ArrayList<>();
        for (RunEntity child : children) {
            if (child != null && child.getId() != null
                    && (child.getStatus() == null || !child.getStatus().isTerminal())) {
                activeIds.add(child.getId());
            }
        }
        return List.copyOf(activeIds);
    }

    private List<CompletedDispatchMessage> loadCompletedDispatchMessages(
            RunEntity parent,
            List<String> dispatchedToolCallIds,
            Map<String, String> backfilledTexts) {
        if (dispatchedToolCallIds == null || dispatchedToolCallIds.isEmpty()) {
            return List.of();
        }
        List<CompletedDispatchMessage> completed = new ArrayList<>(dispatchedToolCallIds.size());
        for (String toolCallId : dispatchedToolCallIds) {
            if (toolCallId == null || toolCallId.isBlank()) {
                continue;
            }
            String text = resolveCompletedDispatchText(parent, toolCallId, backfilledTexts);
            completed.add(new CompletedDispatchMessage(toolCallId, text != null ? text : ""));
        }
        return List.copyOf(completed);
    }

    @SuppressWarnings("null")
    private String resolveCompletedDispatchText(
            RunEntity parent, String toolCallId, Map<String, String> backfilledTexts) {
        String text = backfilledTexts != null ? backfilledTexts.get(toolCallId) : null;
        if (text != null) {
            return text;
        }
        RunToolCallEntity call = runToolCallMapper.selectByRunAndCallId(
                parent.getId(), parent.getSessionId(), toolCallId);
        if (call != null && call.getResultMessageId() != null && !call.getResultMessageId().isBlank()) {
            ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getResultMessageId());
            if (msg != null) {
                return MessageModels.extractText(msg.getParts());
            }
        }
        ExecutionMessageEntity toolMsg = executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, parent.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL)
                        .eq(ExecutionMessageEntity::getProtocolToolCallId, toolCallId)
                        .orderByDesc(ExecutionMessageEntity::getSequence)
                        .last("LIMIT 1"));
        if (toolMsg != null) {
            return MessageModels.extractText(toolMsg.getParts());
        }
        if (call != null && call.getOutcome() != null
                && call.getOutcome().get("summary") instanceof String summary) {
            return summary;
        }
        return null;
    }

    private String backfillParentToolCall(
            RunEntity parent,
            RunToolCallEntity parentCall,
            RunEntity subRun,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode,
            Instant now) {
        String subRunId = subRun != null ? subRun.getId() : null;
        TerminalResolution res = resolveTerminalOutcome(
                subRun, subRunId, terminalStatus, finalOutputText, safeErrorCode);
        Map<String, Object> outcome = buildBackfillOutcome(subRun, subRunId, res);

        if (parentCall.getResultMessageId() == null
                && (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS
                        || parent.getStatus() == RunStatus.RUNNING)) {
            String resultMsgId = executionMessageWriter.writeToolResult(
                    null,
                    parent.getSessionId(),
                    parent.getId(),
                    parentCall.getProtocolToolCallId(),
                    res.resolvedText(),
                    now);
            parentCall.setResultMessageId(resultMsgId);
        }

        parentCall.setFinishedAt(now);
        parentCall.setStatus(res.callStatus());
        parentCall.setErrorCode(res.callErrCode());
        parentCall.setOutcome(outcome);
        runToolCallMapper.updateById(parentCall);
        return res.resolvedText();
    }

    private TerminalResolution resolveTerminalOutcome(
            RunEntity subRun,
            String subRunId,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode) {
        if (terminalStatus == RunStatus.COMPLETED) {
            String text = finalOutputText != null
                    ? finalOutputText
                    : resolveSubRunFinalAssistantText(subRunId);
            return new TerminalResolution(
                    text != null ? text : "", RunToolCallStatus.COMPLETED, "ok", null);
        }
        if (terminalStatus == RunStatus.CANCELLED) {
            String err = safeErrorCode != null ? safeErrorCode : "run_cancelled";
            return new TerminalResolution(
                    "子智能体任务已取消。", RunToolCallStatus.CANCELLED, "cancelled", err);
        }
        String err = safeErrorCode != null
                ? safeErrorCode
                : (subRun != null && subRun.getErrorCode() != null
                        ? subRun.getErrorCode()
                        : "subagent_execution_failed");
        return new TerminalResolution(
                resolveFailureMessage(err), RunToolCallStatus.FAILED, "error", err);
    }

    private static String resolveFailureMessage(String err) {
        if ("run_execution_timeout".equals(err)) {
            return "子智能体执行超时。";
        }
        if ("run_worker_lost".equals(err)) {
            return "子智能体执行节点失联，任务已终止。";
        }
        if (RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED.equals(err)) {
            return "子智能体已达到最大推理轮次上限。";
        }
        return "子智能体执行失败（" + err + "）。";
    }

    private static Map<String, Object> buildBackfillOutcome(
            RunEntity subRun, String subRunId, TerminalResolution res) {
        String text = res.resolvedText();
        String summary = text.length() > 300 ? text.substring(0, 300) : text;
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", res.outcomeStatus());
        putIfNonNull(outcome, "sub_run_id", subRunId);
        if (subRun != null) {
            putIfNonNull(outcome, "subagent_slug", subRun.getSubagentSlug());
            putIfNonNull(outcome, "subagent_name", subRun.getSubagentName());
        }
        outcome.put("summary", summary);
        outcome.put("truncated", false);
        return outcome;
    }

    private void publishSubagentStatusChanged(
            String parentRunId,
            String sessionId,
            String subRunId,
            String parentToolCallId,
            String subagentSlug,
            String subagentName,
            RunStatus status,
            String safeErrorCode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putIfNonNull(payload, "sub_run_id", subRunId);
        putIfNonNull(payload, "parent_protocol_tool_call_id", parentToolCallId);
        putIfNonNull(payload, "subagent_slug", subagentSlug);
        putIfNonNull(payload, "subagent_name", subagentName);
        payload.put("status", status != null ? status.value() : null);
        putIfNonNull(payload, "error_code", safeErrorCode != null && !safeErrorCode.isBlank() ? safeErrorCode : null);
        eventPublisher.publish(parentRunId, sessionId, RunEventType.SUBAGENT_STATUS_CHANGED, payload);
    }

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    @SuppressWarnings("null")
    private String resolveSubRunFinalAssistantText(String subRunId) {
        if (subRunId == null || subRunId.isBlank()) {
            return "";
        }
        ExecutionMessageEntity lastAssistant = executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, subRunId)
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.ASSISTANT)
                        .orderByDesc(ExecutionMessageEntity::getSequence)
                        .last("LIMIT 1"));
        return lastAssistant != null ? MessageModels.extractText(lastAssistant.getParts()) : "";
    }

    private static List<String> buildEffectiveAllowedTools(List<String> allowedToolIds) {
        List<String> effective = new ArrayList<>();
        if (allowedToolIds != null) {
            for (String toolId : allowedToolIds) {
                if (toolId != null && !toolId.isBlank() && !effective.contains(toolId)) {
                    effective.add(toolId);
                }
            }
        }
        if (!effective.contains(BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID)) {
            effective.add(BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID);
        }
        if (!effective.contains(BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID)) {
            effective.add(BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID);
        }
        return List.copyOf(effective);
    }

    private static String buildTaskSummary(String taskPrompt) {
        String collapsed = taskPrompt.trim().replaceAll("\\s+", " ");
        return collapsed.length() > MAX_TASK_SUMMARY_LENGTH
                ? collapsed.substring(0, MAX_TASK_SUMMARY_LENGTH)
                : collapsed;
    }

    private static boolean isActiveLeaseOwner(RunEntity lockedParent, String workerId, long executionEpoch) {
        if (lockedParent == null || lockedParent.getStatus() != RunStatus.RUNNING) {
            return false;
        }
        long currentEpoch = lockedParent.effectiveEpoch(1L);
        return Objects.equals(lockedParent.getWorkerId(), workerId) && currentEpoch == executionEpoch;
    }
}
