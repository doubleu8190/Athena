package com.athena.run.worker;

import com.athena.access.enums.ResourceType;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.service.AccessPolicyService;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunSnapshotModels.RunToolSnapshot;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunSnapshotService;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.RejectedDispatchMessage;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.mapper.SubagentMapper;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.BuiltinToolExecutor;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 子智能体派发准备与入队辅助组件，负责参数校验、权限检查、子 Run 构建及超额拒绝落库。
 */
final class SubagentDispatchSupport {

    private static final int MAX_TASK_SUMMARY_LENGTH = 200;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE_REF = new TypeReference<>() {
    };

    record AcceptedDispatchBatch(
            List<String> subRunIds,
            List<String> dispatchedToolCallIds,
            List<RejectedDispatchMessage> overflowMessages) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final SubagentMapper subagentMapper;
    private final AccessPolicyService accessPolicyService;
    private final ModelProfileService modelProfileService;
    private final RunEventPublisher eventPublisher;
    private final RunSnapshotService runSnapshotService;
    private final RunWorkerProperties workerProperties;

    SubagentDispatchSupport(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            SubagentMapper subagentMapper,
            AccessPolicyService accessPolicyService,
            ModelProfileService modelProfileService,
            RunEventPublisher eventPublisher,
            RunSnapshotService runSnapshotService,
            RunWorkerProperties workerProperties) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.subagentMapper = subagentMapper;
        this.accessPolicyService = accessPolicyService;
        this.modelProfileService = modelProfileService;
        this.eventPublisher = eventPublisher;
        this.runSnapshotService = runSnapshotService;
        this.workerProperties = workerProperties != null ? workerProperties : new RunWorkerProperties();
    }

    int getDefaultMaxLlmRequests() {
        return workerProperties.getSubagentDefaultMaxLlmRequests();
    }

    int getDefaultTimeoutSeconds() {
        return workerProperties.getSubagentDefaultTimeoutSeconds();
    }

    @SuppressWarnings("null")
    PreparedSubagentDispatch prepareSubagentDispatch(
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

        return resolveModelAndBuildDispatch(parentRun, subagent, taskPrompt);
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

    int computeAcceptedLimit(long existingCount, int requestedCount) {
        int remainingTotal = (int) Math.max(0L, SubagentModels.MAX_SUBAGENTS_PER_RUN - existingCount);
        int maxAllowedNow = Math.min(SubagentModels.MAX_SUBAGENTS_PER_ROUND, remainingTotal);
        return Math.min(requestedCount, maxAllowedNow);
    }

    List<RejectedDispatchMessage> rejectAllDispatches(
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

    AcceptedDispatchBatch persistAcceptedAndOverflow(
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
                            ? SubagentRunCoordinator.totalDispatchLimitFailure()
                            : SubagentRunCoordinator.roundDispatchLimitFailure();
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
                        : workerProperties.getSubagentDefaultMaxLlmRequests());
        subRun.setTimeoutSeconds(
                subagent.getTimeoutSeconds() != null
                        ? subagent.getTimeoutSeconds()
                        : workerProperties.getSubagentDefaultTimeoutSeconds());

        subRun.setToolSnapshot(new RunToolSnapshot(
                buildEffectiveAllowedTools(prep.allowedToolIds()), taskIndex, prep.taskSummary()));
        return subRun;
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
        return List.copyOf(effective);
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
