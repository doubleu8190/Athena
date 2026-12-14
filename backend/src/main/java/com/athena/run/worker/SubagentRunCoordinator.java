package com.athena.run.worker;

import com.athena.access.service.AccessPolicyService;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.SubagentDispatchSupport.AcceptedDispatchBatch;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 异步子智能体（Subagent）子 Run 生命周期协调器：
 * 负责子 Run 派发入队与挂起父 Run、多子 Run 并发完成汇聚与父 Run 原子唤醒、级联取消与超时兜底对齐。
 */
@Component
public class SubagentRunCoordinator {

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

    public enum DispatchStatus {
        SUSPENDED,
        ALL_REJECTED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    public record RejectedDispatchMessage(String toolCallId, String outputText) {
    }

    public record DispatchOutcome(
            DispatchStatus status, List<RejectedDispatchMessage> rejectedMessages) {

        public static DispatchOutcome suspended(List<RejectedDispatchMessage> rejectedMessages) {
            return new DispatchOutcome(
                    DispatchStatus.SUSPENDED,
                    rejectedMessages != null ? List.copyOf(rejectedMessages) : List.of());
        }

        public static DispatchOutcome allRejectedContinue(List<RejectedDispatchMessage> rejectedMessages) {
            return new DispatchOutcome(
                    DispatchStatus.ALL_REJECTED_CONTINUE,
                    rejectedMessages != null ? List.copyOf(rejectedMessages) : List.of());
        }

        public static DispatchOutcome leaseLostOrCancelled() {
            return new DispatchOutcome(DispatchStatus.LEASE_LOST_OR_CANCELLED, List.of());
        }
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final RunSnapshotService runSnapshotService;
    private final SubagentDispatchSupport dispatchSupport;
    private final SubagentLifecycleSupport lifecycleSupport;

    @Autowired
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
            ObjectProvider<RunContextSnapshotStore> snapshotStoreProvider,
            ObjectProvider<RunWorkerProperties> workerPropertiesProvider) {
        this(
                runMapper, runToolCallMapper, runInputRequestMapper, executionMessageMapper,
                executionMessageWriter, subagentMapper, accessPolicyService, modelProfileService,
                eventPublisher, clock, transactionTemplate, runSnapshotService,
                snapshotStoreProvider != null ? snapshotStoreProvider.getIfAvailable() : null,
                workerPropertiesProvider != null ? workerPropertiesProvider.getIfAvailable() : null);
    }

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
            RunContextSnapshotStore snapshotStore,
            RunWorkerProperties workerProperties) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.transactionTemplate = Objects.requireNonNull(
                transactionTemplate, "transactionTemplate must not be null");
        this.runSnapshotService = runSnapshotService;
        this.dispatchSupport = new SubagentDispatchSupport(
                runMapper, runToolCallMapper, executionMessageWriter, subagentMapper,
                accessPolicyService, modelProfileService, eventPublisher, runSnapshotService,
                workerProperties);
        this.lifecycleSupport = new SubagentLifecycleSupport(
                runMapper, runToolCallMapper, runInputRequestMapper, executionMessageMapper,
                executionMessageWriter, eventPublisher, snapshotStore);
    }

    public int getDefaultMaxLlmRequests() {
        return dispatchSupport.getDefaultMaxLlmRequests();
    }

    public int getDefaultTimeoutSeconds() {
        return dispatchSupport.getDefaultTimeoutSeconds();
    }

    /**
     * 校验并解析单条 dispatch_subagents 调用参数、权限及模型快照。
     */
    public PreparedSubagentDispatch prepareSubagentDispatch(RunEntity parentRun, String argumentsJson) {
        return prepareSubagentDispatch(parentRun, argumentsJson, ToolOptions.DEFAULT);
    }

    public PreparedSubagentDispatch prepareSubagentDispatch(
            RunEntity parentRun, String argumentsJson, ToolOptions options) {
        return dispatchSupport.prepareSubagentDispatch(parentRun, argumentsJson, options);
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
        return inTransaction(() -> executePreDispatchInTx(parentRun, executionEpoch, dispatches, deferredTools));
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
        int acceptedLimit = dispatchSupport.computeAcceptedLimit(existingCount, dispatches.size());
        Instant now = clock.instant();
        if (acceptedLimit == 0) {
            return PreDispatchOutcome.allRejectedContinue(
                    dispatchSupport.rejectAllDispatches(parentRun, dispatches, totalDispatchLimitFailure(), now));
        }
        AcceptedDispatchBatch batch = dispatchSupport.persistAcceptedAndOverflow(
                parentRun, dispatches, existingCount, acceptedLimit, now);
        return PreDispatchOutcome.dispatched(
                batch.subRunIds(), batch.dispatchedToolCallIds(), batch.overflowMessages());
    }

    public void recoverInterruptedTools(RunEntity run, long executionEpoch) {
        inTransactionVoid(() -> {
            RunEntity locked = runMapper.selectByIdForUpdate(run.getId());
            if (!isActiveLeaseOwner(locked, run.getWorkerId(), executionEpoch)) {
                return;
            }
            lifecycleSupport.recoverInterruptedToolsInTx(run, executionEpoch, clock.instant());
        });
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
        return inTransaction(() -> executeSuspendOrCollectInTx(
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
            if (runMapper.markWaitingForSubagentsIfOwner(
                    parentRun.getId(), parentRun.getWorkerId(), executionEpoch, now) == 0) {
                return FinalizeDispatchOutcome.leaseLostOrCancelled();
            }
            List<String> eventSubRunIds = lifecycleSupport.resolveWaitingSubRunIds(
                    parentRun.getId(), dispatchedSubRunIds);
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
        Map<String, String> backfilledTexts = lifecycleSupport.backfillResidualExecutingCalls(lockedParent, now);
        List<CompletedDispatchMessage> completedMessages = lifecycleSupport.loadCompletedDispatchMessages(
                lockedParent, dispatchedToolCallIds, backfilledTexts);
        return FinalizeDispatchOutcome.allCompletedContinue(completedMessages);
    }

    /**
     * 原子事务：先锁定父 Run 校验租约，再统一裁决单轮与累计配额并挂起父 Run。
     */
    public DispatchOutcome dispatchSubRunsAndSuspendParent(
            RunEntity parentRun,
            long executionEpoch,
            List<PendingSubagentDispatch> dispatches) {
        if (parentRun == null || dispatches == null || dispatches.isEmpty()) {
            return DispatchOutcome.leaseLostOrCancelled();
        }
        return inTransaction(() -> executeDispatchAndSuspendInTx(parentRun, executionEpoch, dispatches));
    }

    private DispatchOutcome executeDispatchAndSuspendInTx(
            RunEntity parentRun, long executionEpoch, List<PendingSubagentDispatch> dispatches) {
        RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
        if (!isActiveLeaseOwner(lockedParent, parentRun.getWorkerId(), executionEpoch)) {
            return DispatchOutcome.leaseLostOrCancelled();
        }
        if (parentRun.getModelSnapshot() == null) {
            runSnapshotService.hydrate(parentRun);
        }
        long existingCount = runMapper.countByParentRunId(parentRun.getId());
        int acceptedLimit = dispatchSupport.computeAcceptedLimit(existingCount, dispatches.size());
        Instant now = clock.instant();
        if (acceptedLimit == 0) {
            return DispatchOutcome.allRejectedContinue(
                    dispatchSupport.rejectAllDispatches(parentRun, dispatches, totalDispatchLimitFailure(), now));
        }
        if (runMapper.markWaitingForSubagentsIfOwner(
                parentRun.getId(), parentRun.getWorkerId(), executionEpoch, now) == 0) {
            return DispatchOutcome.leaseLostOrCancelled();
        }
        AcceptedDispatchBatch batch = dispatchSupport.persistAcceptedAndOverflow(
                parentRun, dispatches, existingCount, acceptedLimit, now);
        eventPublisher.publish(
                parentRun.getId(),
                parentRun.getSessionId(),
                RunEventType.WAITING_FOR_SUBAGENTS,
                Map.of(
                        "run_id", parentRun.getId(),
                        "status", RunStatus.WAITING_FOR_SUBAGENTS.value(),
                        "sub_run_ids", List.copyOf(batch.subRunIds())));
        return DispatchOutcome.suspended(batch.overflowMessages());
    }

    /**
     * 向父 Run 推送子智能体非终态变更事件。
     */
    public void notifyParentSubagentStatusChanged(RunEntity subRun, RunStatus newStatus) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        lifecycleSupport.publishSubagentStatusChanged(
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
        lifecycleSupport.cancelToolCalls(persistedCalls, clock.instant(), "run_cancelled", "Cancelled by user");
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
        inTransactionVoid(() -> handleSubRunTerminalInTx(subRun, terminalStatus, finalOutputText, safeErrorCode));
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
                lifecycleSupport.backfillParentToolCall(
                        parent, parentCall, subRun, terminalStatus, finalOutputText, safeErrorCode, now);
            }
        }
        if (parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS && parent.getStatus() != RunStatus.RUNNING) {
            return;
        }
        lifecycleSupport.publishSubagentStatusChanged(
                parentRunId, effectiveSessionId, subRun.getId(), parentToolCallId,
                subRun.getSubagentSlug(), subRun.getSubagentName(), terminalStatus, safeErrorCode);
        if (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS
                && runMapper.countActiveChildrenByParentRunId(parentRunId) == 0L) {
            lifecycleSupport.sweepAndResumeWaitingParent(parent, now);
        }
    }

    /**
     * 崩溃恢复兜底：若发现滞留在 waiting_for_subagents 但已无活跃子 Run 的父 Run，补齐未回填结果并重新入队。
     */
    public void reconcileWaitingParent(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        inTransactionVoid(() -> {
            RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
            if (parent == null || parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS
                    || runMapper.countActiveChildrenByParentRunId(parentRunId) > 0L) {
                return;
            }
            lifecycleSupport.sweepAndResumeWaitingParent(parent, clock.instant());
        });
    }

    /**
     * 在父 Run 取消事务内级联取消全部非终态子 Run，并收尾父 Run 正在执行的委派调用。
     */
    public void cascadeCancelChildren(RunEntity parentRun, Instant now) {
        if (parentRun == null || parentRun.getId() == null) {
            return;
        }
        inTransactionVoid(() -> lifecycleSupport.stopChildrenInTx(
                parentRun, now, "run_cancelled", "Cancelled by user"));
    }

    public void stopChildrenAfterParentFailure(RunEntity parentRun, Instant now) {
        if (parentRun == null || parentRun.getId() == null) {
            return;
        }
        inTransactionVoid(() -> {
            lifecycleSupport.stopChildrenInTx(parentRun, now, "parent_run_failed", "Parent run failed");
            runToolCallMapper.markExecutingRegularCallsUnknown(parentRun.getId(), now);
        });
    }

    private static boolean isActiveLeaseOwner(RunEntity lockedParent, String workerId, long executionEpoch) {
        if (lockedParent == null || lockedParent.getStatus() != RunStatus.RUNNING) {
            return false;
        }
        long currentEpoch = lockedParent.getExecutionEpoch() != null ? lockedParent.getExecutionEpoch() : 1L;
        return Objects.equals(lockedParent.getWorkerId(), workerId) && currentEpoch == executionEpoch;
    }

    private <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    private void inTransactionVoid(Runnable action) {
        transactionTemplate.executeWithoutResult(status -> action.run());
    }
}
