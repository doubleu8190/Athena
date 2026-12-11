package com.athena.run.worker;

import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.ResourceType;
import com.athena.access.model.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunInputRequestMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.RunExecutionOptions.ToolOptions;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 异步子智能体（Subagent）子 Run 生命周期协调器：
 * 负责子 Run 派发入队与挂起父 Run、多子 Run 并发完成汇聚与父 Run 原子唤醒、级联取消与超时兜底对齐。
 */
@Component
public class SubagentRunCoordinator {

    public static final int DEFAULT_MAX_LLM_REQUESTS = 8;
    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    private static final int MAX_TASK_SUMMARY_LENGTH = 200;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {};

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

        public PendingSubagentDispatch(
                RunToolCallEntity toolCall, PreparedSubagentDispatch prepared) {
            this(toolCall, prepared, false);
        }
    }

    /**
     * 子智能体批量派发事务的裁决状态。
     */
    public enum DispatchStatus {
        SUSPENDED,
        ALL_REJECTED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    /**
     * 因配额限制在协调器事务中直接拒绝的工具调用回执，供父 Run 立即喂给下一轮推理。
     */
    public record RejectedDispatchMessage(String toolCallId, String outputText) {}

    /**
     * 子智能体批量派发事务返回结果。
     */
    public record DispatchOutcome(
            DispatchStatus status, List<RejectedDispatchMessage> rejectedMessages) {

        public static DispatchOutcome suspended(List<RejectedDispatchMessage> rejectedMessages) {
            return new DispatchOutcome(
                    DispatchStatus.SUSPENDED,
                    rejectedMessages != null ? List.copyOf(rejectedMessages) : List.of());
        }

        public static DispatchOutcome allRejectedContinue(
                List<RejectedDispatchMessage> rejectedMessages) {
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
            TransactionTemplate transactionTemplate) {
        this(
                runMapper,
                runToolCallMapper,
                runInputRequestMapper,
                executionMessageMapper,
                executionMessageWriter,
                subagentMapper,
                accessPolicyService,
                modelProfileService,
                eventPublisher,
                clock,
                transactionTemplate,
                java.util.Optional.empty());
    }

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
            java.util.Optional<RunSnapshotService> runSnapshotService) {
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
        this.transactionTemplate =
                Objects.requireNonNull(
                        transactionTemplate, "transactionTemplate must not be null");
        this.runSnapshotService =
                runSnapshotService != null ? runSnapshotService.orElse(null) : null;
    }

    /**
     * 校验并解析单条 dispatch_subagents 调用参数、权限及模型快照。
     */
    public PreparedSubagentDispatch prepareSubagentDispatch(
            RunEntity parentRun, String argumentsJson) {
        return prepareSubagentDispatch(parentRun, argumentsJson, ToolOptions.DEFAULT);
    }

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

        Map<String, Object> args = parseArgumentsJson(argumentsJson);
        String subagentSlug =
                args.get("subagent_slug") instanceof String s ? s.trim() : "";
        String taskPrompt = args.get("task") instanceof String s ? s.trim() : "";
        if (subagentSlug.isEmpty() || taskPrompt.isEmpty()) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error(
                            "subagent_dispatch_invalid", "缺少 subagent slug 或任务描述。"));
        }

        SubagentEntity subagent =
                subagentMapper.selectOne(
                        new LambdaQueryWrapper<SubagentEntity>()
                                .eq(SubagentEntity::getSlug, subagentSlug)
                                .eq(SubagentEntity::getEnabled, true)
                                .isNull(SubagentEntity::getDeletedAt));
        if (subagent == null || !options.allowsSubagent(subagent.getId())) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error("subagent_not_found", "未找到可用子智能体。"));
        }

        ResourceAccessTarget target =
                new ResourceAccessTarget(
                        ResourceType.SUBAGENT,
                        subagent.getId(),
                        VisibilityScope.fromValue(subagent.getVisibilityScope()),
                        null,
                        subagent.getOwnerDepartmentId());
        if (!accessPolicyService.canReadTarget(parentRun.getOwnerId(), target)) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error("subagent_not_found", "无权访问该子智能体。"));
        }

        String profileId =
                subagent.getModelProfileId() != null && !subagent.getModelProfileId().isBlank()
                        ? subagent.getModelProfileId()
                        : parentRun.getModelConfigVersionId();
        ModelSnapshot modelSnapshot;
        try {
            modelSnapshot = modelProfileService.buildModelSnapshot(profileId);
        } catch (DomainException e) {
            return PreparedSubagentDispatch.failed(
                    ToolExecutionResult.error(e.getCode(), "子智能体模型配置不可用。"));
        }

        List<String> allowedToolIds =
                subagent.getAllowedToolIds() != null
                        ? subagent.getAllowedToolIds().stream()
                                .filter(
                                        id ->
                                                id != null
                                                        && !id.isBlank()
                                                        && !SubagentModels.FORBIDDEN_TOOL_IDS
                                                                .contains(id))
                                .distinct()
                                .toList()
                        : List.of();
        String taskSummary = buildTaskSummary(taskPrompt);
        return PreparedSubagentDispatch.ok(
                subagent, modelSnapshot, allowedToolIds, taskPrompt, taskSummary);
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

    /**
     * 原子事务：先锁定父 Run 校验租约，再统一裁决单轮与累计配额：
     * <ul>
     *   <li>若全部超额：保持父 Run 为 running，同一事务内落库失败 tool_call 与 tool 回执，返回 ALL_REJECTED_CONTINUE；
     *   <li>若有可派发条目：挂起父 Run 为 waiting_for_subagents，创建子 Run，落库接受/超额 tool_call，返回 SUSPENDED；
     *   <li>若父 Run 租约丢失或已取消：零写库，返回 LEASE_LOST_OR_CANCELLED。
     * </ul>
     */
    public DispatchOutcome dispatchSubRunsAndSuspendParent(
            RunEntity parentRun,
            long executionEpoch,
            List<PendingSubagentDispatch> dispatches) {
        if (parentRun == null || dispatches == null || dispatches.isEmpty()) {
            return DispatchOutcome.leaseLostOrCancelled();
        }
        return inTransaction(
                () -> {
                    RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
                    if (!isActiveLeaseOwner(
                            lockedParent, parentRun.getWorkerId(), executionEpoch)) {
                        return DispatchOutcome.leaseLostOrCancelled();
                    }
                    if (runSnapshotService != null && parentRun.getModelSnapshot() == null) {
                        runSnapshotService.hydrate(parentRun);
                    }

                    long existingCount = runMapper.countByParentRunId(parentRun.getId());
                    int remainingTotal =
                            (int) Math.max(0L, SubagentModels.MAX_SUBAGENTS_PER_RUN - existingCount);
                    int maxAllowedNow =
                            Math.min(SubagentModels.MAX_SUBAGENTS_PER_ROUND, remainingTotal);
                    int acceptedLimit = Math.min(dispatches.size(), maxAllowedNow);
                    Instant now = clock.instant();

                    if (acceptedLimit == 0) {
                        ToolExecutionResult limitFailure = totalDispatchLimitFailure();
                        List<RejectedDispatchMessage> rejectedMessages =
                                new ArrayList<>(dispatches.size());
                        for (PendingSubagentDispatch item : dispatches) {
                            RejectedDispatchMessage rejected =
                                    persistFailedDispatch(parentRun, item, limitFailure, now);
                            if (rejected != null) {
                                rejectedMessages.add(rejected);
                            }
                        }
                        return DispatchOutcome.allRejectedContinue(rejectedMessages);
                    }

                    int updated =
                            runMapper.markWaitingForSubagentsIfOwner(
                                    parentRun.getId(), parentRun.getWorkerId(), executionEpoch, now);
                    if (updated == 0) {
                        return DispatchOutcome.leaseLostOrCancelled();
                    }

                    List<PendingSubagentDispatch> accepted = dispatches.subList(0, acceptedLimit);
                    List<PendingSubagentDispatch> overflow =
                            dispatches.subList(acceptedLimit, dispatches.size());

                    int nextTaskIndex = (int) existingCount + 1;
                    String rootRunId =
                            parentRun.getRootRunId() != null && !parentRun.getRootRunId().isBlank()
                                    ? parentRun.getRootRunId()
                                    : parentRun.getId();
                    List<String> subRunIds = new ArrayList<>(accepted.size());

                    for (PendingSubagentDispatch item : accepted) {
                        PreparedSubagentDispatch prep = item.prepared();
                        SubagentEntity subagent = prep.subagent();
                        RunToolCallEntity toolCall = item.toolCall();

                        String subRunId = Ids.newId("run");
                        subRunIds.add(subRunId);
                        RunEntity subRun =
                                buildSubRunEntity(
                                        parentRun,
                                        item,
                                        subRunId,
                                        rootRunId,
                                        nextTaskIndex++,
                                        now);
                        runMapper.insert(subRun);
                        if (runSnapshotService != null) {
                            runSnapshotService.saveSnapshot(subRun);
                        }

                        executionMessageWriter.writeText(
                                parentRun.getSessionId(), subRunId, "user", prep.taskPrompt(), now);

                        Map<String, Object> pendingOutcome = new LinkedHashMap<>();
                        pendingOutcome.put("status", "unknown");
                        pendingOutcome.put("sub_run_id", subRunId);
                        pendingOutcome.put("subagent_slug", subagent.getSlug());
                        pendingOutcome.put("subagent_name", subagent.getName());
                        pendingOutcome.put("summary", prep.taskSummary());
                        pendingOutcome.put("truncated", false);
                        toolCall.setStatus("executing");
                        toolCall.setStartedAt(now);
                        toolCall.setOutcome(pendingOutcome);
                        persistToolCall(toolCall, item.persistedBeforeDispatch());

                        eventPublisher.publish(
                                subRunId,
                                parentRun.getSessionId(),
                                "run_queued",
                                Map.of("run_id", subRunId, "status", RunModels.STATUS_QUEUED));
                    }

                    List<RejectedDispatchMessage> overflowMessages =
                            new ArrayList<>(overflow.size());
                    if (!overflow.isEmpty()) {
                        ToolExecutionResult overflowFailure =
                                existingCount + accepted.size()
                                                >= SubagentModels.MAX_SUBAGENTS_PER_RUN
                                        ? totalDispatchLimitFailure()
                                        : roundDispatchLimitFailure();
                        for (PendingSubagentDispatch item : overflow) {
                            RejectedDispatchMessage rejected =
                                    persistFailedDispatch(parentRun, item, overflowFailure, now);
                            if (rejected != null) {
                                overflowMessages.add(rejected);
                            }
                        }
                    }

                    eventPublisher.publish(
                            parentRun.getId(),
                            parentRun.getSessionId(),
                            "waiting_for_subagents",
                            Map.of(
                                    "run_id",
                                    parentRun.getId(),
                                    "status",
                                    RunModels.STATUS_WAITING_FOR_SUBAGENTS,
                                    "sub_run_ids",
                                    List.copyOf(subRunIds)));
                    return DispatchOutcome.suspended(overflowMessages);
                });
    }

    private static boolean isActiveLeaseOwner(
            RunEntity lockedParent, String workerId, long executionEpoch) {
        if (lockedParent == null || !RunModels.STATUS_RUNNING.equals(lockedParent.getStatus())) {
            return false;
        }
        long currentEpoch =
                lockedParent.getExecutionEpoch() != null ? lockedParent.getExecutionEpoch() : 1L;
        return Objects.equals(lockedParent.getWorkerId(), workerId)
                && currentEpoch == executionEpoch;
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
        String resultMsgId =
                executionMessageWriter.writeToolResult(
                        null,
                        parentRun.getSessionId(),
                        parentRun.getId(),
                        call.getToolCallId(),
                        failure.outputText(),
                        now);
        call.setStartedAt(now);
        call.setFinishedAt(now);
        call.setResultMessageId(resultMsgId);
        call.setStatus("failed");
        call.setSafeErrorCode(failure.errorCode());
        call.setOutcome(failure.outcome());
        persistToolCall(call, item.persistedBeforeDispatch());
        return new RejectedDispatchMessage(call.getToolCallId(), failure.outputText());
    }

    private void persistToolCall(RunToolCallEntity call, boolean alreadyPersisted) {
        if (alreadyPersisted) {
            runToolCallMapper.updateById(call);
        } else {
            runToolCallMapper.insert(call);
        }
    }

    /**
     * 向父 Run 推送子智能体非终态变更事件（如 running / waiting_for_approval / waiting_for_input / queued）。
     */
    public void notifyParentSubagentStatusChanged(RunEntity subRun, String newStatus) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        publishSubagentStatusChanged(
                subRun.getParentRunId(),
                subRun.getSessionId(),
                subRun.getId(),
                subRun.getParentToolCallId(),
                subRun.getSubagentSlug(),
                subRun.getSubagentName(),
                newStatus,
                null);
    }

    /**
     * 取消已落库但尚未派发的待执行子智能体工具调用。
     */
    @SuppressWarnings("null")
    public void cancelPendingDispatches(List<PendingSubagentDispatch> dispatches) {
        if (dispatches == null || dispatches.isEmpty()) {
            return;
        }
        List<RunToolCallEntity> persistedCalls =
                dispatches.stream()
                        .filter(PendingSubagentDispatch::persistedBeforeDispatch)
                        .map(PendingSubagentDispatch::toolCall)
                        .filter(Objects::nonNull)
                        .toList();
        cancelToolCalls(persistedCalls, clock.instant());
    }

    /**
     * 子 Run 进入终态（completed / failed / cancelled）时的原子汇聚入口：
     * 锁定父 Run 行，幂等回填父 Run 的 tool_call 与 execution_message，并在全部子 Run 结束时唤醒父 Run。
     */
    public void onSubRunTerminal(
            RunEntity subRun,
            String terminalStatus,
            String finalOutputText,
            String safeErrorCode) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        String parentRunId = subRun.getParentRunId();
        String subRunId = subRun.getId();
        String parentToolCallId = subRun.getParentToolCallId();
        inTransactionVoid(
                () -> {
                    RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
                    if (parent == null) {
                        return;
                    }
                    Instant now = clock.instant();
                    String effectiveSessionId =
                            subRun.getSessionId() != null
                                    ? subRun.getSessionId()
                                    : parent.getSessionId();

                    if (parentToolCallId != null && !parentToolCallId.isBlank()) {
                        RunToolCallEntity parentCall =
                                runToolCallMapper.selectByRunAndCallIdForUpdate(
                                        parentRunId, effectiveSessionId, parentToolCallId);
                        if (parentCall != null && "executing".equals(parentCall.getStatus())) {
                            backfillParentToolCall(
                                    parent,
                                    parentCall,
                                    subRun,
                                    terminalStatus,
                                    finalOutputText,
                                    safeErrorCode,
                                    now);
                        }
                    }

                    // 父 Run 已非 waiting_for_subagents（例如用户已取消父 Run）时严禁反向唤醒
                    if (!RunModels.STATUS_WAITING_FOR_SUBAGENTS.equals(parent.getStatus())) {
                        return;
                    }

                    publishSubagentStatusChanged(
                            parentRunId,
                            effectiveSessionId,
                            subRunId,
                            parentToolCallId,
                            subRun.getSubagentSlug(),
                            subRun.getSubagentName(),
                            terminalStatus,
                            safeErrorCode);

                    long activeChildren = runMapper.countActiveChildrenByParentRunId(parentRunId);
                    if (activeChildren == 0L) {
                        sweepAndResumeWaitingParent(parent, now);
                    }
                });
    }

    /**
     * 崩溃恢复兜底：若发现滞留在 waiting_for_subagents 但已无活跃子 Run 的父 Run，补齐未回填结果并重新入队。
     */
    public void reconcileWaitingParent(String parentRunId) {
        if (parentRunId == null || parentRunId.isBlank()) {
            return;
        }
        inTransactionVoid(
                () -> {
                    RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
                    if (parent == null
                            || !RunModels.STATUS_WAITING_FOR_SUBAGENTS.equals(parent.getStatus())) {
                        return;
                    }
                    long activeChildren = runMapper.countActiveChildrenByParentRunId(parentRunId);
                    if (activeChildren > 0L) {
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
        List<RunEntity> children = runMapper.listByParentRunIdForUpdate(parentRun.getId());
        if (children != null) {
            for (RunEntity child : children) {
                String status = child.getStatus();
                if (RunModels.TERMINAL_STATUSES.contains(status)
                        || RunModels.STATUS_CANCELLING.equals(status)) {
                    continue;
                }
                if (RunModels.STATUS_RUNNING.equals(status)) {
                    runMapper.update(
                            null,
                            new UpdateWrapper<RunEntity>()
                                    .eq("id", child.getId())
                                    .eq("status", RunModels.STATUS_RUNNING)
                                    .set("status", RunModels.STATUS_CANCELLING)
                                    .set("cancel_requested_at", now)
                                    .set("updated_at", now));
                    eventPublisher.publish(
                            child.getId(),
                            child.getSessionId(),
                            "run_cancelling",
                            Map.of("run_id", child.getId(), "status", RunModels.STATUS_CANCELLING));
                } else {
                    runMapper.update(
                            null,
                            new UpdateWrapper<RunEntity>()
                                    .eq("id", child.getId())
                                    .set("status", RunModels.STATUS_CANCELLED)
                                    .set("cancel_requested_at", now)
                                    .set("finished_at", now)
                                    .set("updated_at", now));
                    runInputRequestMapper.closePendingByRunId(child.getId(), now);
                    cancelToolCalls(runToolCallMapper.selectPendingApprovals(child.getId()), now);
                    eventPublisher.publish(
                            child.getId(),
                            child.getSessionId(),
                            "run_cancelled",
                            Map.of("run_id", child.getId(), "status", RunModels.STATUS_CANCELLED));
                }
            }
        }

        cancelToolCalls(runToolCallMapper.selectExecutingDispatchCalls(parentRun.getId()), now);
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

        RunEntity subRun =
                RunEntity.newQueued(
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
                        parentRun.getCompressionPromptVersionId(),
                        parentRun.getCompressionPolicyVersionId(),
                        parentRun.getInputFileIds(),
                        parentRun.getKnowledgeBaseIds(),
                        parentRun.getAuthSessionId(),
                        rootRunId,
                        parentDepth + 1,
                        now);
        subRun.setParentRunId(parentRun.getId());
        subRun.setParentToolCallId(item.toolCall().getToolCallId());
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
                        : DEFAULT_MAX_LLM_REQUESTS);
        subRun.setTimeoutSeconds(
                subagent.getTimeoutSeconds() != null
                        ? subagent.getTimeoutSeconds()
                        : DEFAULT_TIMEOUT_SECONDS);

        List<String> effectiveAllowedTools = new ArrayList<>();
        if (prep.allowedToolIds() != null) {
            for (String toolId : prep.allowedToolIds()) {
                if (toolId != null && !toolId.isBlank() && !effectiveAllowedTools.contains(toolId)) {
                    effectiveAllowedTools.add(toolId);
                }
            }
        }
        if (!effectiveAllowedTools.contains(BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID)) {
            effectiveAllowedTools.add(BuiltinToolExecutor.TOOL_CALL_RESULT_GET_TOOL_ID);
        }
        subRun.setToolSnapshot(
                new RunToolSnapshot(List.copyOf(effectiveAllowedTools), taskIndex, prep.taskSummary()));
        return subRun;
    }

    private void sweepAndResumeWaitingParent(RunEntity parent, Instant now) {
        List<RunToolCallEntity> residualCalls =
                runToolCallMapper.selectExecutingDispatchCalls(parent.getId());
        if (residualCalls != null && !residualCalls.isEmpty()) {
            List<RunEntity> children = runMapper.listByParentRunId(parent.getId());
            Map<String, RunEntity> byParentCallId = new LinkedHashMap<>();
            if (children != null) {
                for (RunEntity child : children) {
                    if (child.getParentToolCallId() != null) {
                        byParentCallId.put(child.getParentToolCallId(), child);
                    }
                }
            }
            for (RunToolCallEntity call : residualCalls) {
                RunEntity child = byParentCallId.get(call.getToolCallId());
                String terminalStatus =
                        child != null && child.getStatus() != null
                                ? child.getStatus()
                                : RunModels.STATUS_FAILED;
                String errCode = child != null ? child.getSafeErrorCode() : "subagent_missing";
                backfillParentToolCall(
                        parent, call, child, terminalStatus, null, errCode, now);
            }
        }

        int resumed = runMapper.resumeFromWaitingForSubagents(parent.getId(), now);
        if (resumed > 0) {
            eventPublisher.publish(
                    parent.getId(),
                    parent.getSessionId(),
                    "subagents_resumed",
                    Map.of("run_id", parent.getId(), "status", RunModels.STATUS_QUEUED));
        }
    }

    private void backfillParentToolCall(
            RunEntity parent,
            RunToolCallEntity parentCall,
            RunEntity subRun,
            String terminalStatus,
            String finalOutputText,
            String safeErrorCode,
            Instant now) {
        String subRunId = subRun != null ? subRun.getId() : null;
        String resolvedText;
        String callStatus;
        String outcomeStatus;
        String callErrCode;

        if (RunModels.STATUS_COMPLETED.equals(terminalStatus)) {
            resolvedText =
                    finalOutputText != null
                            ? finalOutputText
                            : resolveSubRunFinalAssistantText(subRunId);
            if (resolvedText == null) {
                resolvedText = "";
            }
            callStatus = "completed";
            outcomeStatus = "ok";
            callErrCode = null;
        } else if (RunModels.STATUS_CANCELLED.equals(terminalStatus)) {
            resolvedText = "子智能体任务已取消。";
            callStatus = "cancelled";
            outcomeStatus = "cancelled";
            callErrCode = safeErrorCode != null ? safeErrorCode : "run_cancelled";
        } else {
            String err =
                    safeErrorCode != null
                            ? safeErrorCode
                            : (subRun != null && subRun.getSafeErrorCode() != null
                                    ? subRun.getSafeErrorCode()
                                    : "subagent_execution_failed");
            if ("run_execution_timeout".equals(err)) {
                resolvedText = "子智能体执行超时。";
            } else if (RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED.equals(err)) {
                resolvedText = "子智能体已达到最大推理轮次上限。";
            } else {
                resolvedText = "子智能体执行失败（" + err + "）。";
            }
            callStatus = "failed";
            outcomeStatus = "error";
            callErrCode = err;
        }

        String summary =
                resolvedText.length() > 300 ? resolvedText.substring(0, 300) : resolvedText;
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("status", outcomeStatus);
        if (subRunId != null) {
            outcome.put("sub_run_id", subRunId);
        }
        if (subRun != null && subRun.getSubagentSlug() != null) {
            outcome.put("subagent_slug", subRun.getSubagentSlug());
        }
        if (subRun != null && subRun.getSubagentName() != null) {
            outcome.put("subagent_name", subRun.getSubagentName());
        }
        outcome.put("summary", summary);
        outcome.put("truncated", false);

        if (parentCall.getResultMessageId() == null
                && RunModels.STATUS_WAITING_FOR_SUBAGENTS.equals(parent.getStatus())) {
            String resultMsgId =
                    executionMessageWriter.writeToolResult(
                            null,
                            parent.getSessionId(),
                            parent.getId(),
                            parentCall.getToolCallId(),
                            resolvedText,
                            now);
            parentCall.setResultMessageId(resultMsgId);
        }

        parentCall.setFinishedAt(now);
        parentCall.setStatus(callStatus);
        parentCall.setSafeErrorCode(callErrCode);
        parentCall.setOutcome(outcome);
        runToolCallMapper.updateById(parentCall);
    }

    private void publishSubagentStatusChanged(
            String parentRunId,
            String sessionId,
            String subRunId,
            String parentToolCallId,
            String subagentSlug,
            String subagentName,
            String status,
            String safeErrorCode) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (subRunId != null) {
            payload.put("sub_run_id", subRunId);
        }
        if (parentToolCallId != null) {
            payload.put("parent_tool_call_id", parentToolCallId);
        }
        if (subagentSlug != null) {
            payload.put("subagent_slug", subagentSlug);
        }
        if (subagentName != null) {
            payload.put("subagent_name", subagentName);
        }
        payload.put("status", status);
        if (safeErrorCode != null && !safeErrorCode.isBlank()) {
            payload.put("safe_error_code", safeErrorCode);
        }
        eventPublisher.publish(parentRunId, sessionId, "subagent_status_changed", payload);
    }

    @SuppressWarnings("null")
    private String resolveSubRunFinalAssistantText(String subRunId) {
        if (subRunId == null || subRunId.isBlank()) {
            return "";
        }
        ExecutionMessageEntity lastAssistant =
                executionMessageMapper.selectOne(
                        new LambdaQueryWrapper<ExecutionMessageEntity>()
                                .eq(ExecutionMessageEntity::getRunId, subRunId)
                                .eq(ExecutionMessageEntity::getRole, "assistant")
                                .orderByDesc(ExecutionMessageEntity::getSequence)
                                .last("LIMIT 1"));
        return lastAssistant != null ? MessageModels.extractText(lastAssistant.getParts()) : "";
    }

    private void cancelToolCalls(List<RunToolCallEntity> calls, Instant now) {
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            call.setStatus("cancelled");
            call.setFinishedAt(now);
            call.setSafeErrorCode("run_cancelled");
            call.setOutcome(
                    Map.of(
                            "status",
                            "cancelled",
                            "summary",
                            "Cancelled by user",
                            "truncated",
                            false));
            runToolCallMapper.updateById(call);
        }
    }

    private <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    private void inTransactionVoid(Runnable action) {
        transactionTemplate.executeWithoutResult(status -> action.run());
    }

    private static Map<String, Object> parseArgumentsJson(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(argumentsJson, MAP_TYPE_REF);
            return parsed != null ? parsed : Map.of();
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private static String buildTaskSummary(String taskPrompt) {
        String collapsed = taskPrompt.trim().replaceAll("\\s+", " ");
        return collapsed.length() > MAX_TASK_SUMMARY_LENGTH
                ? collapsed.substring(0, MAX_TASK_SUMMARY_LENGTH)
                : collapsed;
    }
}
