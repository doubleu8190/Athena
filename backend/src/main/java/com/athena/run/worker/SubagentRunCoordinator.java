package com.athena.run.worker;

import com.athena.run.enums.RunEventType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.enums.ResourceType;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.mapper.ExecutionMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.model.MessagePart.ToolCallsPart;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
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
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {
    };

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
     * 子智能体前置派发事务状态（父 Run 保持 running 与当前租约）。
     */
    public enum PreDispatchStatus {
        DISPATCHED,
        ALL_REJECTED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    /**
     * 子智能体前置派发事务返回结果。
     */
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

        public static PreDispatchOutcome allRejectedContinue(
                List<RejectedDispatchMessage> rejectedMessages) {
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

    /**
     * 子智能体汇合判定事务状态。
     */
    public enum FinalizeDispatchStatus {
        SUSPENDED,
        ALL_COMPLETED_CONTINUE,
        LEASE_LOST_OR_CANCELLED
    }

    /**
     * 在普通工具并发执行期间已结束的子智能体工具回执，供父 Run 直接装入下一轮消息上下文。
     */
    public record CompletedDispatchMessage(String toolCallId, String outputText) {
    }

    /**
     * 子智能体汇合判定事务返回结果。
     */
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
            return new FinalizeDispatchOutcome(
                    FinalizeDispatchStatus.LEASE_LOST_OR_CANCELLED, List.of());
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
    public record RejectedDispatchMessage(String toolCallId, String outputText) {
    }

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
    private final RunContextSnapshotStore snapshotStore;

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
            RunSnapshotService runSnapshotService) {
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
                runSnapshotService,
                (RunContextSnapshotStore) null);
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
            RunSnapshotService runSnapshotService,
            ObjectProvider<RunContextSnapshotStore> snapshotStoreProvider) {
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
                runSnapshotService,
                snapshotStoreProvider != null ? snapshotStoreProvider.getIfAvailable() : null);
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
            RunContextSnapshotStore snapshotStore) {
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
    }

    /**
     * 校验并解析单条 dispatch_subagents 调用参数、权限及模型快照。
     */
    public PreparedSubagentDispatch prepareSubagentDispatch(
            RunEntity parentRun, String argumentsJson) {
        return prepareSubagentDispatch(parentRun, argumentsJson, ToolOptions.DEFAULT);
    }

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

        Map<String, Object> args = parseArgumentsJson(argumentsJson);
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
                        .filter(
                                id -> id != null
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

    public PreDispatchOutcome dispatchSubRuns(
            RunEntity parentRun,
            long executionEpoch,
            List<PendingSubagentDispatch> dispatches,
            List<RunToolCallEntity> deferredTools) {
        if (parentRun == null || dispatches == null || dispatches.isEmpty()) {
            return PreDispatchOutcome.leaseLostOrCancelled();
        }
        return inTransaction(
                () -> {
                    RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
                    if (!isActiveLeaseOwner(
                            lockedParent, parentRun.getWorkerId(), executionEpoch)) {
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
                    int remainingTotal = (int) Math.max(0L, SubagentModels.MAX_SUBAGENTS_PER_RUN - existingCount);
                    int maxAllowedNow = Math.min(SubagentModels.MAX_SUBAGENTS_PER_ROUND, remainingTotal);
                    int acceptedLimit = Math.min(dispatches.size(), maxAllowedNow);
                    Instant now = clock.instant();

                    if (acceptedLimit == 0) {
                        ToolExecutionResult limitFailure = totalDispatchLimitFailure();
                        List<RejectedDispatchMessage> rejectedMessages = new ArrayList<>(dispatches.size());
                        for (PendingSubagentDispatch item : dispatches) {
                            RejectedDispatchMessage rejected = persistFailedDispatch(parentRun, item, limitFailure,
                                    now);
                            if (rejected != null) {
                                rejectedMessages.add(rejected);
                            }
                        }
                        return PreDispatchOutcome.allRejectedContinue(rejectedMessages);
                    }

                    List<PendingSubagentDispatch> accepted = dispatches.subList(0, acceptedLimit);
                    List<PendingSubagentDispatch> overflow = dispatches.subList(acceptedLimit, dispatches.size());

                    int nextTaskIndex = (int) existingCount + 1;
                    String rootRunId = parentRun.getRootRunId() != null && !parentRun.getRootRunId().isBlank()
                            ? parentRun.getRootRunId()
                            : parentRun.getId();
                    List<String> subRunIds = new ArrayList<>(accepted.size());
                    List<String> dispatchedToolCallIds = new ArrayList<>(accepted.size());

                    for (PendingSubagentDispatch item : accepted) {
                        PreparedSubagentDispatch prep = item.prepared();
                        SubagentEntity subagent = prep.subagent();
                        RunToolCallEntity toolCall = item.toolCall();

                        String subRunId = Ids.newId("run");
                        subRunIds.add(subRunId);
                        dispatchedToolCallIds.add(toolCall.getProtocolToolCallId());
                        RunEntity subRun = buildSubRunEntity(
                                parentRun,
                                item,
                                subRunId,
                                rootRunId,
                                nextTaskIndex++,
                                now);
                        runMapper.insert(subRun);
                        runSnapshotService.saveSnapshot(subRun);

                        executionMessageWriter.writeText(
                                parentRun.getSessionId(),
                                subRunId,
                                ExecutionMessageRole.USER,
                                prep.taskPrompt(),
                                now);

                        Map<String, Object> pendingOutcome = new LinkedHashMap<>();
                        pendingOutcome.put("status", "unknown");
                        pendingOutcome.put("sub_run_id", subRunId);
                        pendingOutcome.put("subagent_slug", subagent.getSlug());
                        pendingOutcome.put("subagent_name", subagent.getName());
                        pendingOutcome.put("summary", prep.taskSummary());
                        pendingOutcome.put("truncated", false);
                        toolCall.setStatus(RunToolCallStatus.EXECUTING);
                        toolCall.setStartedAt(now);
                        toolCall.setOutcome(pendingOutcome);
                        persistToolCall(toolCall, item.persistedBeforeDispatch());

                        eventPublisher.publish(
                                subRunId,
                                parentRun.getSessionId(),
                                RunEventType.RUN_QUEUED,
                                Map.of("run_id", subRunId, "status", RunStatus.QUEUED.value()));
                    }

                    List<RejectedDispatchMessage> overflowMessages = new ArrayList<>(overflow.size());
                    if (!overflow.isEmpty()) {
                        ToolExecutionResult overflowFailure = existingCount
                                + accepted.size() >= SubagentModels.MAX_SUBAGENTS_PER_RUN
                                        ? totalDispatchLimitFailure()
                                        : roundDispatchLimitFailure();
                        for (PendingSubagentDispatch item : overflow) {
                            RejectedDispatchMessage rejected = persistFailedDispatch(parentRun, item, overflowFailure,
                                    now);
                            if (rejected != null) {
                                overflowMessages.add(rejected);
                            }
                        }
                    }

                    return PreDispatchOutcome.dispatched(
                            subRunIds, dispatchedToolCallIds, overflowMessages);
                });
    }

    public void recoverInterruptedTools(RunEntity run, long executionEpoch) {
        inTransactionVoid(() -> {
            RunEntity locked = runMapper.selectByIdForUpdate(run.getId());
            if (!isActiveLeaseOwner(locked, run.getWorkerId(), executionEpoch)) {
                return;
            }
            Instant now = clock.instant();
            for (RunToolCallEntity call : runToolCallMapper.selectInterruptedToolsForUpdate(run.getId(),
                    executionEpoch)) {
                completeInterruptedTool(run, call, findToolResult(run, call.getProtocolToolCallId()),
                        RunToolCallStatus.UNKNOWN, "tool_execution_interrupted", "工具执行中断，结果未知。", now);
                runToolCallMapper.updateById(call);
            }
            backfillUnrecordedToolCalls(run, executionEpoch, now);
        });
    }

    @SuppressWarnings("null")
    private void backfillUnrecordedToolCalls(RunEntity run, long executionEpoch, Instant now) {
        Set<String> recorded = new HashSet<>(runToolCallMapper.listProtocolToolCallIds(run.getId()));
        long ordinal = runToolCallMapper.selectMaxOrdinal(run.getId());
        List<ExecutionMessageEntity> messages = executionMessageMapper.selectList(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, run.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.ASSISTANT)
                        .apply("parts @> jsonb_build_array(jsonb_build_object('type', CAST({0} AS text)))",
                                "tool_calls")
                        .orderByAsc(ExecutionMessageEntity::getSequence));
        for (ExecutionMessageEntity message : messages) {
            for (MessagePart part : message.getParts()) {
                if (!(part instanceof ToolCallsPart calls) || calls.toolCalls() == null) {
                    continue;
                }
                for (OpenAiToolCall tool : calls.toolCalls()) {
                    if (tool == null || tool.id() == null || tool.id().isBlank() || tool.function() == null
                            || tool.function().name() == null || !recorded.add(tool.id())) {
                        continue;
                    }
                    RunToolCallEntity call = new RunToolCallEntity();
                    call.setId(Ids.newId("rtcall"));
                    call.setRunId(run.getId());
                    call.setSessionId(run.getSessionId());
                    call.setProtocolToolCallId(tool.id());
                    call.setFunctionName(tool.function().name());
                    call.setOrdinal(++ordinal);
                    call.setExecutionEpoch(executionEpoch);
                    call.setCallMessageId(message.getId());
                    call.setRoundNo(
                            run.getLlmRequestCount() == null ? 0L : Math.max(0L, run.getLlmRequestCount() - 1L));
                    call.setRequiresApproval(false);
                    ExecutionMessageEntity existing = findToolResult(run, tool.id());
                    if (existing == null) {
                        completeInterruptedTool(run, call, null, RunToolCallStatus.FAILED,
                                "tool_execution_not_started", "工具执行前 Worker 中断。", now);
                    } else {
                        completeInterruptedTool(run, call, existing, RunToolCallStatus.UNKNOWN,
                                "tool_execution_interrupted", "工具执行记录不完整。", now);
                    }
                    runToolCallMapper.insert(call);
                }
            }
        }
    }

    @SuppressWarnings("null")
    private ExecutionMessageEntity findToolResult(RunEntity run, String callId) {
        return executionMessageMapper.selectOne(
                new LambdaQueryWrapper<ExecutionMessageEntity>()
                        .eq(ExecutionMessageEntity::getRunId, run.getId())
                        .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL)
                        .eq(ExecutionMessageEntity::getThreadId, run.getId())
                        .eq(ExecutionMessageEntity::getProtocolToolCallId, callId));
    }

    private void completeInterruptedTool(
            RunEntity run,
            RunToolCallEntity call,
            ExecutionMessageEntity existing,
            RunToolCallStatus status,
            String code,
            String summary,
            Instant now) {
        String resultId = existing != null
                ? existing.getId()
                : executionMessageWriter.writeToolResult(
                        null, run.getSessionId(), run.getId(), call.getProtocolToolCallId(), summary, now);
        call.setResultMessageId(resultId);
        call.setStatus(status);
        call.setFinishedAt(now);
        call.setErrorCode(code);
        call.setOutcome(Map.of(
                "status", status == RunToolCallStatus.UNKNOWN ? "unknown" : "error",
                "summary", summary, "truncated", false));
    }

    /**
     * 两阶段派发之阶段二：在普通工具批处理完成后锁定父 Run 并检查活跃子 Run 数量：
     * <ul>
     * <li>仍有活跃子 Run：将父 Run 置为 waiting_for_subagents 并释放租约，发布 WAITING_FOR_SUBAGENTS
     * 事件；
     * <li>全部子 Run 已结束：补齐遗漏回填并按 dispatchedToolCallIds 收集 tool_result，父 Run 保持
     * running 直接继续。
     * </ul>
     */
    public FinalizeDispatchOutcome suspendParentOrCollectCompleted(
            RunEntity parentRun,
            long executionEpoch,
            List<String> dispatchedToolCallIds,
            List<String> dispatchedSubRunIds) {
        if (parentRun == null) {
            return FinalizeDispatchOutcome.leaseLostOrCancelled();
        }
        return inTransaction(
                () -> {
                    RunEntity lockedParent = runMapper.selectByIdForUpdate(parentRun.getId());
                    if (!isActiveLeaseOwner(
                            lockedParent, parentRun.getWorkerId(), executionEpoch)) {
                        return FinalizeDispatchOutcome.leaseLostOrCancelled();
                    }
                    Instant now = clock.instant();
                    long activeChildren = runMapper.countActiveChildrenByParentRunId(parentRun.getId());
                    if (activeChildren > 0L) {
                        int updated = runMapper.markWaitingForSubagentsIfOwner(
                                parentRun.getId(),
                                parentRun.getWorkerId(),
                                executionEpoch,
                                now);
                        if (updated == 0) {
                            return FinalizeDispatchOutcome.leaseLostOrCancelled();
                        }
                        List<String> eventSubRunIds = resolveWaitingSubRunIds(parentRun.getId(), dispatchedSubRunIds);
                        eventPublisher.publish(
                                parentRun.getId(),
                                parentRun.getSessionId(),
                                RunEventType.WAITING_FOR_SUBAGENTS,
                                Map.of(
                                        "run_id",
                                        parentRun.getId(),
                                        "status",
                                        RunStatus.WAITING_FOR_SUBAGENTS.value(),
                                        "sub_run_ids",
                                        eventSubRunIds));
                        return FinalizeDispatchOutcome.suspended();
                    }

                    Map<String, String> backfilledTexts = backfillResidualExecutingCalls(lockedParent, now);
                    List<CompletedDispatchMessage> completedMessages = loadCompletedDispatchMessages(
                            lockedParent, dispatchedToolCallIds, backfilledTexts);
                    return FinalizeDispatchOutcome.allCompletedContinue(completedMessages);
                });
    }

    /**
     * 原子事务：先锁定父 Run 校验租约，再统一裁决单轮与累计配额：
     * <ul>
     * <li>若全部超额：保持父 Run 为 running，同一事务内落库失败 tool_call 与 tool 回执，返回
     * ALL_REJECTED_CONTINUE；
     * <li>若有可派发条目：挂起父 Run 为 waiting_for_subagents，创建子 Run，落库接受/超额 tool_call，返回
     * SUSPENDED；
     * <li>若父 Run 租约丢失或已取消：零写库，返回 LEASE_LOST_OR_CANCELLED。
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
                    if (parentRun.getModelSnapshot() == null) {
                        runSnapshotService.hydrate(parentRun);
                    }

                    long existingCount = runMapper.countByParentRunId(parentRun.getId());
                    int remainingTotal = (int) Math.max(0L, SubagentModels.MAX_SUBAGENTS_PER_RUN - existingCount);
                    int maxAllowedNow = Math.min(SubagentModels.MAX_SUBAGENTS_PER_ROUND, remainingTotal);
                    int acceptedLimit = Math.min(dispatches.size(), maxAllowedNow);
                    Instant now = clock.instant();

                    if (acceptedLimit == 0) {
                        ToolExecutionResult limitFailure = totalDispatchLimitFailure();
                        List<RejectedDispatchMessage> rejectedMessages = new ArrayList<>(dispatches.size());
                        for (PendingSubagentDispatch item : dispatches) {
                            RejectedDispatchMessage rejected = persistFailedDispatch(parentRun, item, limitFailure,
                                    now);
                            if (rejected != null) {
                                rejectedMessages.add(rejected);
                            }
                        }
                        return DispatchOutcome.allRejectedContinue(rejectedMessages);
                    }

                    int updated = runMapper.markWaitingForSubagentsIfOwner(
                            parentRun.getId(), parentRun.getWorkerId(), executionEpoch, now);
                    if (updated == 0) {
                        return DispatchOutcome.leaseLostOrCancelled();
                    }

                    List<PendingSubagentDispatch> accepted = dispatches.subList(0, acceptedLimit);
                    List<PendingSubagentDispatch> overflow = dispatches.subList(acceptedLimit, dispatches.size());

                    int nextTaskIndex = (int) existingCount + 1;
                    String rootRunId = parentRun.getRootRunId() != null && !parentRun.getRootRunId().isBlank()
                            ? parentRun.getRootRunId()
                            : parentRun.getId();
                    List<String> subRunIds = new ArrayList<>(accepted.size());

                    for (PendingSubagentDispatch item : accepted) {
                        PreparedSubagentDispatch prep = item.prepared();
                        SubagentEntity subagent = prep.subagent();
                        RunToolCallEntity toolCall = item.toolCall();

                        String subRunId = Ids.newId("run");
                        subRunIds.add(subRunId);
                        RunEntity subRun = buildSubRunEntity(
                                parentRun,
                                item,
                                subRunId,
                                rootRunId,
                                nextTaskIndex++,
                                now);
                        runMapper.insert(subRun);
                        runSnapshotService.saveSnapshot(subRun);

                        executionMessageWriter.writeText(
                                parentRun.getSessionId(), subRunId, ExecutionMessageRole.USER, prep.taskPrompt(), now);

                        Map<String, Object> pendingOutcome = new LinkedHashMap<>();
                        pendingOutcome.put("status", "unknown");
                        pendingOutcome.put("sub_run_id", subRunId);
                        pendingOutcome.put("subagent_slug", subagent.getSlug());
                        pendingOutcome.put("subagent_name", subagent.getName());
                        pendingOutcome.put("summary", prep.taskSummary());
                        pendingOutcome.put("truncated", false);
                        toolCall.setStatus(RunToolCallStatus.EXECUTING);
                        toolCall.setStartedAt(now);
                        toolCall.setOutcome(pendingOutcome);
                        persistToolCall(toolCall, item.persistedBeforeDispatch());

                        eventPublisher.publish(
                                subRunId,
                                parentRun.getSessionId(),
                                RunEventType.RUN_QUEUED,
                                Map.of("run_id", subRunId, "status", RunStatus.QUEUED.value()));
                    }

                    List<RejectedDispatchMessage> overflowMessages = new ArrayList<>(overflow.size());
                    if (!overflow.isEmpty()) {
                        ToolExecutionResult overflowFailure = existingCount
                                + accepted.size() >= SubagentModels.MAX_SUBAGENTS_PER_RUN
                                        ? totalDispatchLimitFailure()
                                        : roundDispatchLimitFailure();
                        for (PendingSubagentDispatch item : overflow) {
                            RejectedDispatchMessage rejected = persistFailedDispatch(parentRun, item, overflowFailure,
                                    now);
                            if (rejected != null) {
                                overflowMessages.add(rejected);
                            }
                        }
                    }

                    eventPublisher.publish(
                            parentRun.getId(),
                            parentRun.getSessionId(),
                            RunEventType.WAITING_FOR_SUBAGENTS,
                            Map.of(
                                    "run_id",
                                    parentRun.getId(),
                                    "status",
                                    RunStatus.WAITING_FOR_SUBAGENTS.value(),
                                    "sub_run_ids",
                                    List.copyOf(subRunIds)));
                    return DispatchOutcome.suspended(overflowMessages);
                });
    }

    private static boolean isActiveLeaseOwner(
            RunEntity lockedParent, String workerId, long executionEpoch) {
        if (lockedParent == null || lockedParent.getStatus() != RunStatus.RUNNING) {
            return false;
        }
        long currentEpoch = lockedParent.getExecutionEpoch() != null ? lockedParent.getExecutionEpoch() : 1L;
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

    /**
     * 向父 Run 推送子智能体非终态变更事件（如 running / waiting_for_approval / waiting_for_input /
     * queued）。
     */
    public void notifyParentSubagentStatusChanged(RunEntity subRun, RunStatus newStatus) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        publishSubagentStatusChanged(
                subRun.getParentRunId(),
                subRun.getSessionId(),
                subRun.getId(),
                subRun.getParentProtocolToolCallId(),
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
        List<RunToolCallEntity> persistedCalls = dispatches.stream()
                .filter(PendingSubagentDispatch::persistedBeforeDispatch)
                .map(PendingSubagentDispatch::toolCall)
                .filter(Objects::nonNull)
                .toList();
        cancelToolCalls(persistedCalls, clock.instant(), "run_cancelled", "Cancelled by user");
    }

    /**
     * 子 Run 进入终态（completed / failed / cancelled）时的原子汇聚入口：
     * 锁定父 Run 行，幂等回填父 Run 的 tool_call 与 execution_message，并在全部子 Run 结束时唤醒父 Run。
     */
    public void onSubRunTerminal(
            RunEntity subRun,
            RunStatus terminalStatus,
            String finalOutputText,
            String safeErrorCode) {
        if (subRun == null || subRun.getParentRunId() == null || subRun.getParentRunId().isBlank()) {
            return;
        }
        String parentRunId = subRun.getParentRunId();
        String subRunId = subRun.getId();
        String parentToolCallId = subRun.getParentProtocolToolCallId();
        inTransactionVoid(
                () -> {
                    RunEntity parent = runMapper.selectByIdForUpdate(parentRunId);
                    if (parent == null) {
                        return;
                    }
                    Instant now = clock.instant();
                    String effectiveSessionId = subRun.getSessionId() != null
                            ? subRun.getSessionId()
                            : parent.getSessionId();

                    if (parentToolCallId != null && !parentToolCallId.isBlank()) {
                        RunToolCallEntity parentCall = runToolCallMapper.selectByRunAndCallIdForUpdate(
                                parentRunId, effectiveSessionId, parentToolCallId);
                        if (parentCall != null && parentCall.getStatus() == RunToolCallStatus.EXECUTING) {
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

                    // 仅当父 Run 处于 running 或 waiting_for_subagents 时推送状态事件
                    if (parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS
                            && parent.getStatus() != RunStatus.RUNNING) {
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

                    if (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS) {
                        long activeChildren = runMapper.countActiveChildrenByParentRunId(parentRunId);
                        if (activeChildren == 0L) {
                            sweepAndResumeWaitingParent(parent, now);
                        }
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
                            || parent.getStatus() != RunStatus.WAITING_FOR_SUBAGENTS) {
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
        stopChildren(parentRun, now, "run_cancelled", "Cancelled by user");
    }

    public void stopChildrenAfterParentFailure(RunEntity parentRun, Instant now) {
        inTransactionVoid(() -> {
            stopChildren(parentRun, now, "parent_run_failed", "Parent run failed");
            runToolCallMapper.markExecutingRegularCallsUnknown(parentRun.getId(), now);
        });
    }

    private void stopChildren(RunEntity parentRun, Instant now, String errorCode, String summary) {
        if (parentRun == null || parentRun.getId() == null) {
            return;
        }
        inTransactionVoid(
                () -> {
                    List<RunEntity> children = runMapper.listByParentRunIdForUpdate(parentRun.getId());
                    if (children != null) {
                        for (RunEntity child : children) {
                            RunStatus status = child.getStatus();
                            if (status != null
                                    && (status.isTerminal() || status == RunStatus.CANCELLING)) {
                                continue;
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
                                        Map.of(
                                                "run_id",
                                                child.getId(),
                                                "status",
                                                RunStatus.CANCELLING.value()));
                            } else {
                                runMapper.update(
                                        null,
                                        new UpdateWrapper<RunEntity>()
                                                .eq("id", child.getId())
                                                .set("status", RunStatus.CANCELLED.value())
                                                .set("cancel_requested_at", now)
                                                .set("finished_at", now)
                                                .set("updated_at", now));
                                runInputRequestMapper.closePendingByRunId(child.getId(), now);
                                cancelToolCalls(
                                        runToolCallMapper.selectPendingApprovals(child.getId()),
                                        now, errorCode, summary);
                                cancelToolCalls(
                                        runToolCallMapper.selectApprovedCalls(child.getId()), now, errorCode, summary);
                                eventPublisher.publish(
                                        child.getId(),
                                        child.getSessionId(),
                                        RunEventType.RUN_CANCELLED,
                                        Map.of(
                                                "run_id",
                                                child.getId(),
                                                "status",
                                                RunStatus.CANCELLED.value()));
                                deleteSnapshotAfterCommit(child.getId());
                            }
                        }
                    }

                    cancelToolCalls(
                            runToolCallMapper.selectExecutingDispatchCalls(parentRun.getId()),
                            now, errorCode, summary);
                    cancelToolCalls(
                            runToolCallMapper.selectApprovedCalls(parentRun.getId()),
                            now, errorCode, summary);
                    cancelToolCalls(
                            runToolCallMapper.selectPendingApprovals(parentRun.getId()),
                            now, errorCode, summary);
                });
    }

    private void deleteSnapshotAfterCommit(String runId) {
        if (snapshotStore == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            snapshotStore.delete(runId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                snapshotStore.delete(runId);
            }
        });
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
                parentRun.getCompressionPromptVersionId(),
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
        List<RunEntity> children = runMapper.listByParentRunId(parent.getId());
        Map<String, RunEntity> byParentCallId = new LinkedHashMap<>();
        if (children != null) {
            for (RunEntity child : children) {
                if (child.getParentProtocolToolCallId() != null) {
                    byParentCallId.put(child.getParentProtocolToolCallId(), child);
                }
            }
        }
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

    private List<String> resolveWaitingSubRunIds(
            String parentRunId, List<String> dispatchedSubRunIds) {
        if (dispatchedSubRunIds != null && !dispatchedSubRunIds.isEmpty()) {
            return List.copyOf(dispatchedSubRunIds);
        }
        List<RunEntity> children = runMapper.listByParentRunId(parentRunId);
        if (children == null || children.isEmpty()) {
            return List.of();
        }
        List<String> activeIds = new ArrayList<>();
        for (RunEntity child : children) {
            if (child != null
                    && child.getId() != null
                    && (child.getStatus() == null || !child.getStatus().isTerminal())) {
                activeIds.add(child.getId());
            }
        }
        return List.copyOf(activeIds);
    }

    @SuppressWarnings("null")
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
            String text = backfilledTexts != null ? backfilledTexts.get(toolCallId) : null;
            if (text == null) {
                RunToolCallEntity call = runToolCallMapper.selectByRunAndCallId(
                        parent.getId(), parent.getSessionId(), toolCallId);
                if (call != null
                        && call.getResultMessageId() != null
                        && !call.getResultMessageId().isBlank()) {
                    ExecutionMessageEntity msg = executionMessageMapper.selectById(call.getResultMessageId());
                    if (msg != null) {
                        text = MessageModels.extractText(msg.getParts());
                    }
                }
                if (text == null) {
                    ExecutionMessageEntity toolMsg = executionMessageMapper.selectOne(
                            new LambdaQueryWrapper<ExecutionMessageEntity>()
                                    .eq(ExecutionMessageEntity::getRunId, parent.getId())
                                    .eq(
                                            ExecutionMessageEntity::getRole,
                                            ExecutionMessageRole.TOOL)
                                    .eq(
                                            ExecutionMessageEntity::getProtocolToolCallId,
                                            toolCallId)
                                    .orderByDesc(ExecutionMessageEntity::getSequence)
                                    .last("LIMIT 1"));
                    if (toolMsg != null) {
                        text = MessageModels.extractText(toolMsg.getParts());
                    }
                }
                if (text == null
                        && call != null
                        && call.getOutcome() != null
                        && call.getOutcome().get("summary") instanceof String summary) {
                    text = summary;
                }
            }
            completed.add(new CompletedDispatchMessage(toolCallId, text != null ? text : ""));
        }
        return List.copyOf(completed);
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
        String resolvedText;
        RunToolCallStatus callStatus;
        String outcomeStatus;
        String callErrCode;

        if (terminalStatus == RunStatus.COMPLETED) {
            resolvedText = finalOutputText != null
                    ? finalOutputText
                    : resolveSubRunFinalAssistantText(subRunId);
            if (resolvedText == null) {
                resolvedText = "";
            }
            callStatus = RunToolCallStatus.COMPLETED;
            outcomeStatus = "ok";
            callErrCode = null;
        } else if (terminalStatus == RunStatus.CANCELLED) {
            resolvedText = "子智能体任务已取消。";
            callStatus = RunToolCallStatus.CANCELLED;
            outcomeStatus = "cancelled";
            callErrCode = safeErrorCode != null ? safeErrorCode : "run_cancelled";
        } else {
            String err = safeErrorCode != null
                    ? safeErrorCode
                    : (subRun != null && subRun.getErrorCode() != null
                            ? subRun.getErrorCode()
                            : "subagent_execution_failed");
            if ("run_execution_timeout".equals(err)) {
                resolvedText = "子智能体执行超时。";
            } else if ("run_worker_lost".equals(err)) {
                resolvedText = "子智能体执行节点失联，任务已终止。";
            } else if (RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED.equals(err)) {
                resolvedText = "子智能体已达到最大推理轮次上限。";
            } else {
                resolvedText = "子智能体执行失败（" + err + "）。";
            }
            callStatus = RunToolCallStatus.FAILED;
            outcomeStatus = "error";
            callErrCode = err;
        }

        String summary = resolvedText.length() > 300 ? resolvedText.substring(0, 300) : resolvedText;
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
                && (parent.getStatus() == RunStatus.WAITING_FOR_SUBAGENTS
                        || parent.getStatus() == RunStatus.RUNNING)) {
            String resultMsgId = executionMessageWriter.writeToolResult(
                    null,
                    parent.getSessionId(),
                    parent.getId(),
                    parentCall.getProtocolToolCallId(),
                    resolvedText,
                    now);
            parentCall.setResultMessageId(resultMsgId);
        }

        parentCall.setFinishedAt(now);
        parentCall.setStatus(callStatus);
        parentCall.setErrorCode(callErrCode);
        parentCall.setOutcome(outcome);
        runToolCallMapper.updateById(parentCall);
        return resolvedText;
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
        if (subRunId != null) {
            payload.put("sub_run_id", subRunId);
        }
        if (parentToolCallId != null) {
            payload.put("parent_protocol_tool_call_id", parentToolCallId);
        }
        if (subagentSlug != null) {
            payload.put("subagent_slug", subagentSlug);
        }
        if (subagentName != null) {
            payload.put("subagent_name", subagentName);
        }
        payload.put("status", status != null ? status.value() : null);
        if (safeErrorCode != null && !safeErrorCode.isBlank()) {
            payload.put("error_code", safeErrorCode);
        }
        eventPublisher.publish(parentRunId, sessionId, RunEventType.SUBAGENT_STATUS_CHANGED, payload);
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

    private void cancelToolCalls(
            List<RunToolCallEntity> calls, Instant now, String errorCode, String summary) {
        if (calls == null || calls.isEmpty()) {
            return;
        }
        for (RunToolCallEntity call : calls) {
            call.setStatus(RunToolCallStatus.CANCELLED);
            call.setFinishedAt(now);
            call.setErrorCode(errorCode);
            call.setOutcome(
                    Map.of(
                            "status",
                            "cancelled",
                            "summary",
                            summary,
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
