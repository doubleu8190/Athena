package com.athena.run.worker;

import com.athena.common.BuiltinToolIds;
import com.athena.config.properties.LlmProperties;
import com.athena.file.service.SessionFileService;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolCall;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.service.ExecutionMessageWriter;
import com.athena.message.service.ExecutionMessageWriter.WrittenExecutionMessage;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.compression.ToolOutputIngressSupport;
import com.athena.sandbox.SandboxToolExecutor;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolRetryPolicy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具调用与结果落库记录器：负责租约保护下的工具调用消息写入、结果落库、事件发布与上下文入栈裁剪。
 */
@Component
class ToolResultRecorder {

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ExecutionMessageWriter executionMessageWriter;
    private final RunEventPublisher eventPublisher;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final int maxToolResultContextChars;
    private final SessionFileService sessionFileService;
    private final BooleanSupplier sandboxAvailableSupplier;

    ToolResultRecorder(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ExecutionMessageWriter executionMessageWriter,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            Clock clock,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            @Nullable SessionFileService sessionFileService,
            @Nullable SandboxToolExecutor sandboxToolExecutor) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.executionMessageWriter = executionMessageWriter;
        this.eventPublisher = eventPublisher;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        int configuredChars = llmProperties != null
                ? llmProperties.maxToolResultContextChars()
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.maxToolResultContextChars = configuredChars > 0
                ? configuredChars
                : MidRunContextCompactor.MAX_TOOL_RESULT_CONTEXT_CHARS;
        this.sessionFileService = sessionFileService;
        this.sandboxAvailableSupplier = sandboxToolExecutor != null ? sandboxToolExecutor::isAvailable : () -> false;
    }

    WrittenExecutionMessage recordAssistantToolCallsMessage(
            RunEntity run, LlmStreamResult result, List<LlmMessage> messages, long epoch, Instant now) {
        List<OpenAiToolCall> toolCallItems = new ArrayList<>(result.toolCalls().size());
        for (LlmToolCall tc : result.toolCalls()) {
            toolCallItems.add(OpenAiToolCall.function(tc.id(), tc.name(), tc.argumentsJson()));
        }

        WrittenExecutionMessage writtenCallMsg = transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            return executionMessageWriter.writePartsWithSequence(
                    null, run.getSessionId(), run.getId(), ExecutionMessageRole.ASSISTANT,
                    List.of(MessagePart.toolCalls(toolCallItems)), null, null, now);
        });
        if (writtenCallMsg != null) {
            messages.add(LlmMessage.ofAssistantToolCalls(result.content(), result.toolCalls()));
        }
        return writtenCallMsg;
    }

    /**
     * 立即落库单个工具结果（如校验失败、熔断或被拦截），成功时返回已裁剪好的上下文消息，失租时返回 empty。
     */
    Optional<LlmMessage> persistImmediateToolResult(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult result,
            boolean insert) {
        long epoch = run.effectiveEpoch(1L);
        boolean persisted = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            persistToolResultInTx(run, entity, result, insert, false);
            return true;
        }));
        if (!persisted) {
            return Optional.empty();
        }
        if (run.isSubagent()) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(run, run.getStatus());
        }
        return Optional.of(toContextToolMessage(run, entity, result.outputText()));
    }

    /**
     * 在调用方已持有的租约事务内写入工具结果消息、更新工具调用终态并按需发布完成事件。
     */
    void persistToolResultInTx(
            RunEntity run,
            RunToolCallEntity entity,
            ToolExecutionResult toolRes,
            boolean insertRecord,
            boolean publishEvent) {
        Instant finishedAt = clock.instant();
        if (entity.getStartedAt() == null) {
            entity.setStartedAt(finishedAt);
        }
        String resultMsgId = executionMessageWriter.writeToolResult(
                null,
                run.getSessionId(),
                run.getId(),
                entity.getProtocolToolCallId(),
                toolRes.outputText(),
                finishedAt);
        String finalStatus = toolRes.success() ? "completed" : "failed";
        entity.setResultMessageId(resultMsgId);
        entity.setFinishedAt(finishedAt);
        entity.setStatus(RunToolCallStatus.fromValue(finalStatus));
        entity.setErrorCode(toolRes.errorCode());
        entity.setOutcome(toolRes.outcome());
        entity.setMocked(toolRes.mocked());
        if (insertRecord) {
            runToolCallMapper.insert(entity);
        } else {
            runToolCallMapper.updateById(entity);
        }
        if (publishEvent) {
            eventPublisher.publish(
                    run.getId(),
                    run.getSessionId(),
                    RunEventType.TOOL_CALL_FINISHED,
                    buildToolCallEventPayload(run.getId(), entity, finalStatus));
        }
    }

    LlmMessage toContextToolMessage(RunEntity run, RunToolCallEntity entity, String rawOutput) {
        String callId = entity != null ? entity.getProtocolToolCallId() : null;
        return LlmMessage.ofToolResult(callId, formatToolResultForContext(run, entity, rawOutput));
    }

    String formatToolResultForContext(RunEntity run, RunToolCallEntity entity, String rawOutput) {
        if (isToolCallResultGetCall(entity)) {
            return rawOutput != null ? rawOutput : "";
        }
        String recordId = entity != null ? entity.getId() : null;
        String protocolCallId = entity != null ? entity.getProtocolToolCallId() : null;
        boolean sandboxAvailable = sandboxAvailableSupplier.getAsBoolean();
        return ToolOutputIngressSupport.ingestForContext(
                sessionFileService,
                run != null ? run.getSessionId() : null,
                run != null ? run.getOwnerId() : null,
                recordId,
                protocolCallId,
                rawOutput,
                maxToolResultContextChars,
                sandboxAvailable).content();
    }

    static ToolExecutionResult formatFailedResultForLlm(ToolExecutionResult failure) {
        if (failure == null) {
            return ToolExecutionResult.error("tool_error", "工具调用失败。");
        }
        Map<String, Object> outcome = failure.outcome();
        int attempts = outcome != null && outcome.get("attempts") instanceof Number n
                ? Math.max(1, n.intValue())
                : 1;
        boolean retryable = outcome != null && Boolean.TRUE.equals(outcome.get("retryable"));
        boolean circuitBroken = outcome != null && Boolean.TRUE.equals(outcome.get("circuit_broken"));
        Map<String, Object> enrichedOutcome = outcome != null && outcome.containsKey("attempts")
                ? outcome
                : ToolRetryPolicy.enrichOutcomeWithRetryMetadata(
                        outcome, attempts, retryable, circuitBroken);
        String formattedText = ToolRetryPolicy.formatStructuredErrorForLlm(
                failure.errorCode(), failure.outputText(), attempts, retryable, circuitBroken);
        return new ToolExecutionResult(
                false, formattedText, failure.errorCode(), enrichedOutcome, failure.mocked());
    }

    static boolean isPermissionDeniedFailure(ToolExecutionResult toolRes) {
        String code = toolRes.errorCode();
        if ("tool_permission_denied".equals(code)
                || "mcp_access_denied".equals(code)
                || "subagent_tool_forbidden".equals(code)
                || "PERMISSION_DENIED".equals(code)) {
            return true;
        }
        String text = toolRes.outputText();
        return text != null && text.contains("\"PERMISSION_DENIED\"");
    }

    static Map<String, Object> buildToolCallEventPayload(
            String runId, RunToolCallEntity entity, String status) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", runId);
        putIfNonNull(payload, "protocol_tool_call_id", entity.getProtocolToolCallId());
        putIfNonNull(payload, "record_id", entity.getId());
        putIfNonNull(payload, "function_name", entity.getFunctionName());
        putIfNonNull(payload, "ordinal", entity.getOrdinal());
        putIfNonNull(payload, "status", status);
        return payload;
    }

    private static boolean isToolCallResultGetCall(RunToolCallEntity entity) {
        if (entity == null) {
            return false;
        }
        return BuiltinToolIds.isToolCallResultGet(entity.getFunctionName())
                || BuiltinToolIds.isToolCallResultGet(entity.getToolId());
    }

    private static void putIfNonNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }
}
