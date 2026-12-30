package com.athena.tool.pipeline;

import com.athena.common.Hashes;
import com.athena.config.JacksonConfig;
import com.athena.graph.artifact.ArtifactRef;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.tool.pipeline.ToolEffectLedgerMapper.ExecutionResultUpdate;
import com.athena.tool.pipeline.ToolEffectLedgerMapper.ResolveEntryCommand;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 工具副作用账本执行辅助类：保障幂等执行、参数一致性校验、人工对账中断与恢复。 */
public final class ToolEffectLedgerSupport {

    private static final Logger log = LoggerFactory.getLogger(ToolEffectLedgerSupport.class);

    private static final Set<String> ABORT_DECISIONS =
            Set.of("rejected", "reject", "abort", "cancel", "expired");
    private static final Set<String> RETRY_DECISIONS = Set.of("retry", "re_execute");
    private static final String[] NESTED_PAYLOAD_KEYS = {"edited_arguments", "edited_payload"};
    private static final String[] CONFIRMED_TEXT_KEYS = {
        "result_text", "output", "note", "comment"
    };
    private static final String KEY_RECONCILIATION_STATUS = "reconciliation_status";
    private static final String KEY_RECONCILIATION_REASON = "reconciliation_reason";
    private static final String KEY_RESOLVED_BY = "resolved_by";
    private static final String KEY_APPROVED_BY = "approved_by";
    private static final String KEY_NOTE = "note";
    private static final String KEY_COMMENT = "comment";
    private static final String KEY_ACTION = "action";
    private static final String KEY_DECISION = "decision";
    private static final String KEY_IDEMPOTENCY_KEY = "idempotency_key";

    private final ToolEffectLedgerMapper mapper;
    private final GraphArtifactStore artifactStore;

    public ToolEffectLedgerSupport(
            ToolEffectLedgerMapper mapper, GraphArtifactStore artifactStore) {
        this.mapper = mapper;
        this.artifactStore = artifactStore;
    }

    public static String idempotencyKey(NodeContext ctx, int toolCallSeq) {
        String raw =
                ctx.threadId() + "|" + ctx.checkpointNs() + "|" + ctx.taskId() + "|" + toolCallSeq;
        return Hashes.sha256Hex(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static String unknownSideEffectInterruptId(String idempotencyKey) {
        return "tkt_unk_" + idempotencyKey.substring(0, Math.min(20, idempotencyKey.length()));
    }

    public ToolExecutionOutcome executeWithLedger(
            ToolInvocation invocation, ToolExecutionPort port) {
        NodeContext ctx = invocation.nodeContext();
        String key = idempotencyKey(ctx, invocation.toolCallSeq());
        ToolEffectLedgerEntity existing = mapper.selectById(key);
        if (existing != null) {
            return handleExistingEntry(existing, invocation, port, existing.getIdempotencyKey());
        }

        ToolEffectLedgerEntity entry = buildEntry(invocation, ctx, key);
        if (mapper.insertIfAbsent(entry) == 0) {
            ToolEffectLedgerEntity concurrent = mapper.selectById(key);
            if (concurrent != null) {
                return handleExistingEntry(
                        concurrent, invocation, port, concurrent.getIdempotencyKey());
            }
            throw new IllegalStateException("tool_effect_ledger_insert_conflict");
        }
        return executeAndRecord(entry, invocation, port, key);
    }

    private ToolEffectLedgerEntity buildEntry(
            ToolInvocation invocation, NodeContext ctx, String key) {
        Instant now = Instant.now();
        ToolEffectLedgerEntity entry = new ToolEffectLedgerEntity();
        entry.setIdempotencyKey(key);
        entry.setStatus(ToolEffectStatus.IN_FLIGHT);
        entry.setReconciliationStatus(ToolEffectReconciliationStatus.NONE);
        entry.setCreatedAt(now);
        applyInvocationContent(entry, invocation, ctx, now);
        return entry;
    }

    private void applyInvocationContent(
            ToolEffectLedgerEntity entry, ToolInvocation invocation, NodeContext ctx, Instant now) {
        entry.setThreadId(ctx.threadId());
        entry.setRunId(ctx.runId());
        entry.setCheckpointNs(ctx.checkpointNs());
        entry.setCheckpointId(ctx.checkpointId());
        entry.setTaskId(ctx.taskId());
        entry.setToolCallSeq(invocation.toolCallSeq());
        entry.setProtocolToolCallId(invocation.protocolToolCallId());
        entry.setToolId(
                invocation.toolId() == null ? invocation.functionName() : invocation.toolId());
        entry.setFunctionName(invocation.functionName());
        entry.setToolKind(invocation.toolKind());
        entry.setSideEffectLevel(invocation.sideEffectLevel());
        populateArgumentsAndHash(entry, invocation);
        populateRuntimeIdentity(entry);
        entry.setUpdatedAt(now);
    }

    private static void populateArgumentsAndHash(
            ToolEffectLedgerEntity entry, ToolInvocation invocation) {
        String argumentsJson = toJson(invocation.arguments());
        entry.setArgumentsJson(argumentsJson);
        entry.setProposedArgumentsJson(toJson(invocation.proposedArguments()));
        entry.setArgumentsSha256(Hashes.sha256Hex(argumentsJson.getBytes(StandardCharsets.UTF_8)));
    }

    private static final long UNBOUND_EXECUTION_EPOCH = 0L;

    private static long resolveExecutionEpoch(@Nullable Long epoch) {
        return epoch == null ? UNBOUND_EXECUTION_EPOCH : epoch;
    }

    private static void populateRuntimeIdentity(ToolEffectLedgerEntity entry) {
        ExecutionRuntimeContext runtime = ExecutionRuntimeScope.currentOptional().orElse(null);
        if (runtime != null) {
            entry.setWorkerId(runtime.identity().workerId());
            entry.setExecutionEpoch(runtime.identity().executionEpoch());
        } else {
            entry.setExecutionEpoch(UNBOUND_EXECUTION_EPOCH);
        }
    }

    private ToolExecutionOutcome handleExistingEntry(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        boolean retryAfterNotOccurred =
                existing.getStatus() == ToolEffectStatus.FAILED
                        && existing.getReconciliationAction()
                                == ToolEffectReconciliationAction.NOT_OCCURRED;
        if (!retryAfterNotOccurred && !matchesInvocation(existing, invocation)) {
            log.warn(
                    "tool_effect_arguments_conflict run_id={} thread_id={} idempotency_key={}",
                    existing.getRunId(),
                    existing.getThreadId(),
                    key);
            return completedError("tool_effect_arguments_conflict", "同一幂等调用位的工具或参数与账本记录不一致。");
        }
        if (existing.getStatus() == ToolEffectStatus.COMMITTED) {
            return replayCommitted(existing, key);
        }
        if (existing.getStatus() == ToolEffectStatus.FAILED) {
            return handleFailedEntry(existing, invocation, port, key);
        }
        boolean isUnknown = existing.getStatus() == ToolEffectStatus.UNKNOWN;
        boolean highRisk = ToolSideEffectLevels.isHighRisk(invocation.sideEffectLevel());
        boolean requiresConfirmation =
                isUnknown || (highRisk && !invocation.supportsIdempotencyKey());
        if (requiresConfirmation) {
            String ticketId = unknownSideEffectInterruptId(key);
            Object resumeRaw =
                    invocation.nodeContext() == null
                            ? null
                            : invocation.nodeContext().resumePayloadFor(ticketId);
            if (resumeRaw == null) {
                log.info(
                        "tool_effect_unknown_interrupt_created run_id={} thread_id={}"
                                + " idempotency_key={} ticket_id={}",
                        existing.getRunId(),
                        existing.getThreadId(),
                        key,
                        ticketId);
                return buildUnknownSideEffectInterrupt(existing, invocation, key, ticketId);
            }
            return handleUnknownSideEffectResume(existing, invocation, port, key, resumeRaw);
        }
        return handleAutoRetryEntry(existing, invocation, port, key);
    }

    private ToolExecutionOutcome handleAutoRetryEntry(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        long existingEpoch = resolveExecutionEpoch(existing.getExecutionEpoch());
        if (ToolSideEffectLevels.isHighRisk(invocation.sideEffectLevel())
                && invocation.supportsIdempotencyKey()) {
            log.info(
                    "tool_effect_idempotent_auto_replay run_id={} thread_id={}"
                            + " idempotency_key={} tool_id={} execution_epoch={}",
                    existing.getRunId(),
                    existing.getThreadId(),
                    key,
                    invocation.toolId(),
                    existingEpoch);
        }
        ToolEffectLedgerEntity restarted = prepareRetryEntry(existing, invocation);
        if (restarted == null) {
            ToolEffectLedgerEntity latest = mapper.selectById(key);
            if (latest != null && latest.getStatus() == ToolEffectStatus.COMMITTED) {
                log.info(
                        "tool_effect_idempotent_replay_race_committed run_id={} thread_id={}"
                                + " idempotency_key={} execution_epoch={}",
                        latest.getRunId(),
                        latest.getThreadId(),
                        key,
                        resolveExecutionEpoch(latest.getExecutionEpoch()));
                return replayCommitted(latest, key);
            }
            log.warn(
                    "tool_effect_ledger_state_conflict run_id={} thread_id={} idempotency_key={}",
                    existing.getRunId(),
                    existing.getThreadId(),
                    key);
            return completedError(
                    "tool_effect_ledger_state_conflict", "Tool effect state changed before retry.");
        }
        return executeAndRecord(restarted, invocation, port, key);
    }

    private ToolExecutionOutcome handleFailedEntry(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        boolean retryAllowed =
                existing.getReconciliationAction() == ToolEffectReconciliationAction.NOT_OCCURRED;
        if (retryAllowed) {
            ToolEffectLedgerEntity restarted = prepareRetryEntry(existing, invocation);
            if (restarted != null) {
                return executeAndRecord(restarted, invocation, port, key);
            }
        }
        log.warn(
                "tool_effect_ledger_state_conflict run_id={} thread_id={} idempotency_key={}"
                        + " status={}",
                existing.getRunId(),
                existing.getThreadId(),
                key,
                existing.getStatus());
        return completedError(
                "tool_effect_ledger_state_conflict",
                "Tool effect already recorded with status: " + existing.getStatus());
    }

    @Nullable
    private ToolEffectLedgerEntity prepareRetryEntry(
            ToolEffectLedgerEntity existing, ToolInvocation invocation) {
        long expectedExecutionEpoch = resolveExecutionEpoch(existing.getExecutionEpoch());
        ToolEffectLedgerEntity candidate = new ToolEffectLedgerEntity();
        candidate.setIdempotencyKey(existing.getIdempotencyKey());
        candidate.setThreadId(existing.getThreadId());
        candidate.setCreatedAt(existing.getCreatedAt());
        NodeContext ctx = invocation.nodeContext();
        applyInvocationContent(candidate, invocation, ctx, Instant.now());
        candidate.setStatus(ToolEffectStatus.IN_FLIGHT);
        candidate.setResultRef(null);
        candidate.setReconciliationStatus(ToolEffectReconciliationStatus.NONE);
        candidate.setReconciliationReason(null);
        candidate.setReconciliationAction(null);
        candidate.setResolvedBy(null);
        candidate.setResolvedAt(null);
        candidate.setResolutionNote(null);
        return mapper.restartInFlight(candidate, expectedExecutionEpoch) == 1 ? candidate : null;
    }

    private static boolean matchesInvocation(
            ToolEffectLedgerEntity existing, ToolInvocation invocation) {
        if (existing.getFunctionName() != null
                && !existing.getFunctionName().isBlank()
                && !Objects.equals(existing.getFunctionName(), invocation.functionName())) {
            return false;
        }
        if (existing.getArgumentsSha256() == null || existing.getArgumentsSha256().isBlank()) {
            return false;
        }
        String currentSha =
                Hashes.sha256Hex(toJson(invocation.arguments()).getBytes(StandardCharsets.UTF_8));
        return existing.getArgumentsSha256().equals(currentSha);
    }

    private ToolExecutionOutcome replayCommitted(ToolEffectLedgerEntity existing, String key) {
        String content =
                existing.getResultRef() != null && artifactStore != null
                        ? artifactStore
                                .readText(existing.getThreadId(), existing.getResultRef())
                                .orElse("")
                        : "";
        return ToolExecutionOutcome.completed(
                ToolInvocationResult.ok(
                        content,
                        Map.of(
                                "status",
                                "ok",
                                "replayed_from_ledger",
                                true,
                                KEY_IDEMPOTENCY_KEY,
                                key)));
    }

    private ToolExecutionOutcome buildUnknownSideEffectInterrupt(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            String key,
            String ticketId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(KEY_IDEMPOTENCY_KEY, key);
        payload.put("tool_id", existing.getToolId() == null ? "" : existing.getToolId());
        payload.put(
                "function_name",
                existing.getFunctionName() == null || existing.getFunctionName().isBlank()
                        ? invocation.functionName()
                        : existing.getFunctionName());
        payload.put("tool_kind", existing.getToolKind() == null ? "" : existing.getToolKind());
        payload.put(
                "side_effect_level",
                existing.getSideEffectLevel() == null ? "" : existing.getSideEffectLevel());
        payload.put("arguments", parseArguments(existing.getArgumentsJson(), key));
        payload.put("proposed_arguments", parseArguments(existing.getProposedArgumentsJson(), key));
        payload.put("checkpoint_ns", existing.getCheckpointNs());
        payload.put("checkpoint_id", existing.getCheckpointId());
        payload.put("task_id", existing.getTaskId());
        payload.put("tool_call_seq", existing.getToolCallSeq());
        payload.put(KEY_RECONCILIATION_STATUS, reconciliationStatusValue(existing));
        payload.put(
                KEY_RECONCILIATION_REASON,
                existing.getReconciliationReason() == null
                        ? ""
                        : existing.getReconciliationReason());
        payload.put("reason", "Previous execution remained IN_FLIGHT during recovery");
        return ToolExecutionOutcome.interrupted(
                new InterruptSpec(
                        ticketId,
                        InterruptType.UNKNOWN_SIDE_EFFECT_CONFIRM,
                        payload,
                        Map.of(),
                        Map.of("mode", "SESSION_OWNER")));
    }

    private ToolExecutionOutcome executeAndRecord(
            ToolEffectLedgerEntity entry,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key) {
        long executionEpoch = resolveExecutionEpoch(entry.getExecutionEpoch());
        ToolInvocationResult result;
        try {
            result = port.execute(invocation.withIdempotencyKey(key));
        } catch (GraphLeaseLostException | GraphShutdownException | GraphCancelledException e) {
            throw e;
        } catch (RuntimeException e) {
            if (!ToolSideEffectLevels.isHighRisk(invocation.sideEffectLevel())) {
                int updated =
                        markResult(
                                key, executionEpoch, ToolEffectStatus.FAILED, null, Instant.now());
                if (updated == 0) {
                    logMarkResultConflict(entry, key, executionEpoch, ToolEffectStatus.FAILED);
                }
            }
            throw e;
        }
        if (result == null) {
            int updated =
                    markResult(key, executionEpoch, ToolEffectStatus.FAILED, null, Instant.now());
            if (updated == 0) {
                logMarkResultConflict(entry, key, executionEpoch, ToolEffectStatus.FAILED);
                return completedError(
                        "tool_effect_ledger_state_conflict",
                        "Tool effect ledger state changed during execution.");
            }
            return completedError("tool_execution_null_result", "工具执行未返回结果。");
        }
        ToolEffectStatus targetStatus;
        String resultRef;
        if (result.success()) {
            targetStatus = ToolEffectStatus.COMMITTED;
            resultRef = persistResultRef(invocation.nodeContext(), result, key);
        } else {
            targetStatus = ToolEffectStatus.FAILED;
            resultRef = null;
        }
        int updated = markResult(key, executionEpoch, targetStatus, resultRef, Instant.now());
        if (updated == 0) {
            logMarkResultConflict(entry, key, executionEpoch, targetStatus);
            return completedError(
                    "tool_effect_ledger_state_conflict",
                    "Tool effect ledger state changed during execution.");
        }
        return ToolExecutionOutcome.completed(result);
    }

    private void logMarkResultConflict(
            ToolEffectLedgerEntity entry,
            String key,
            long expectedExecutionEpoch,
            ToolEffectStatus targetStatus) {
        log.warn(
                "tool_effect_ledger_mark_result_conflict run_id={} thread_id={}"
                        + " idempotency_key={} expected_execution_epoch={} target_status={}",
                entry.getRunId(),
                entry.getThreadId(),
                key,
                expectedExecutionEpoch,
                targetStatus.value());
    }

    private int markResult(
            String key,
            long expectedExecutionEpoch,
            ToolEffectStatus status,
            @Nullable String resultRef,
            Instant now) {
        return mapper.markExecutionResult(
                new ExecutionResultUpdate(
                        key, expectedExecutionEpoch, status.value(), resultRef, now));
    }

    private ToolExecutionOutcome handleUnknownSideEffectResume(
            ToolEffectLedgerEntity existing,
            ToolInvocation invocation,
            ToolExecutionPort port,
            String key,
            Object resumeRaw) {
        String decision = extractDecision(resumeRaw);
        if (RETRY_DECISIONS.contains(decision)) {
            ToolEffectLedgerEntity restarted = prepareRetryEntry(existing, invocation);
            if (restarted == null) {
                log.warn(
                        "tool_effect_ledger_state_conflict run_id={} thread_id={}"
                                + " idempotency_key={} action=retry",
                        existing.getRunId(),
                        existing.getThreadId(),
                        key);
                return completedError("tool_effect_ledger_state_conflict", "工具副作用记录状态已变化，无法重试。");
            }
            log.info(
                    "tool_effect_resume_retry run_id={} thread_id={} idempotency_key={}",
                    restarted.getRunId(),
                    restarted.getThreadId(),
                    key);
            return executeAndRecord(restarted, invocation, port, key);
        }
        String resolvedBy = extractText(resumeRaw, KEY_RESOLVED_BY, KEY_APPROVED_BY);
        // 优先读取统一术语 note，保留 comment 作为既有中断载荷兼容回退。
        String note = extractText(resumeRaw, KEY_NOTE, KEY_COMMENT);
        Instant now = Instant.now();
        if (ABORT_DECISIONS.contains(decision)) {
            int updated =
                    mapper.resolveEntry(
                            new ResolveEntryCommand(
                                    key,
                                    ToolEffectStatus.FAILED.value(),
                                    null,
                                    ToolEffectReconciliationAction.ABORTED.value(),
                                    resolvedBy,
                                    now,
                                    note));
            if (updated == 0) {
                log.warn(
                        "tool_effect_ledger_state_conflict run_id={} thread_id={}"
                                + " idempotency_key={} action=ABORTED",
                        existing.getRunId(),
                        existing.getThreadId(),
                        key);
                return completedError(
                        "tool_effect_ledger_state_conflict", "工具副作用记录状态已变化，无法写入中止决定。");
            }
            log.info(
                    "tool_effect_resume_resolved run_id={} thread_id={} idempotency_key={}"
                            + " action=ABORTED",
                    existing.getRunId(),
                    existing.getThreadId(),
                    key);
            return completedError("unknown_side_effect_aborted", "不确定副作用工具调用已被中止或超时放弃。");
        }
        String confirmedText = extractConfirmedText(resumeRaw);
        String resultRef = storeConfirmedResult(existing.getThreadId(), confirmedText);
        int updated =
                mapper.resolveEntry(
                        new ResolveEntryCommand(
                                key,
                                ToolEffectStatus.COMMITTED.value(),
                                resultRef,
                                ToolEffectReconciliationAction.CONFIRMED.value(),
                                resolvedBy,
                                now,
                                note));
        if (updated == 0) {
            log.warn(
                    "tool_effect_ledger_state_conflict run_id={} thread_id={} idempotency_key={}"
                            + " action=CONFIRMED",
                    existing.getRunId(),
                    existing.getThreadId(),
                    key);
            return completedError("tool_effect_ledger_state_conflict", "工具副作用记录状态已变化，无法写入确认结果。");
        }
        log.info(
                "tool_effect_resume_resolved run_id={} thread_id={} idempotency_key={}"
                        + " action=CONFIRMED",
                existing.getRunId(),
                existing.getThreadId(),
                key);
        return ToolExecutionOutcome.completed(
                ToolInvocationResult.ok(
                        confirmedText,
                        Map.of(
                                "status",
                                "ok",
                                "confirmed_side_effect",
                                true,
                                KEY_IDEMPOTENCY_KEY,
                                key)));
    }

    @Nullable
    private String storeConfirmedResult(@Nullable String threadId, String text) {
        if (artifactStore == null || threadId == null) {
            return null;
        }
        ArtifactRef ref =
                artifactStore.storeText(
                        threadId,
                        text,
                        ToolSideEffectLevels.MEDIA_TYPE_TEXT_PLAIN,
                        GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        return ref.artifactId();
    }

    @Nullable
    private String persistResultRef(
            @Nullable NodeContext ctx, ToolInvocationResult result, String key) {
        if (result.artifactRef() != null && result.artifactRef().artifactId() != null) {
            return result.artifactRef().artifactId();
        }
        if (artifactStore == null || ctx == null) {
            return null;
        }
        String text = result.outputText() == null ? "" : result.outputText();
        ArtifactRef ref =
                artifactStore.storeText(
                        ctx.threadId(),
                        text,
                        ToolSideEffectLevels.MEDIA_TYPE_TEXT_PLAIN,
                        GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS);
        return ref.artifactId();
    }

    private static String extractDecision(Object resumeRaw) {
        if (resumeRaw instanceof Map<?, ?> map) {
            for (String nestedKey : NESTED_PAYLOAD_KEYS) {
                if (map.get(nestedKey) instanceof Map<?, ?> nested) {
                    String nestedDecision = firstNonBlankLower(nested, KEY_ACTION, KEY_DECISION);
                    if (nestedDecision != null) {
                        return nestedDecision;
                    }
                }
            }
            String topDecision = firstNonBlankLower(map, KEY_ACTION, KEY_DECISION);
            if (topDecision != null) {
                return topDecision;
            }
        }
        if (resumeRaw instanceof String s && !s.isBlank()) {
            return s.trim().toLowerCase(Locale.ROOT);
        }
        return "approved";
    }

    @Nullable
    private static String firstNonBlankLower(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            if (map.get(key) instanceof String s && !s.isBlank()) {
                return s.trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    @Nullable
    private static String extractText(Object resumeRaw, String... keys) {
        if (!(resumeRaw instanceof Map<?, ?> map)) {
            return null;
        }
        for (String key : keys) {
            if (map.get(key) instanceof String s && !s.isBlank()) {
                return s.trim();
            }
        }
        return null;
    }

    private static String extractConfirmedText(Object resumeRaw) {
        if (resumeRaw instanceof Map<?, ?> map) {
            for (String nestedKey : NESTED_PAYLOAD_KEYS) {
                if (map.get(nestedKey) instanceof Map<?, ?> nested) {
                    for (String field : CONFIRMED_TEXT_KEYS) {
                        if (nested.get(field) instanceof String s && !s.isBlank()) {
                            return s;
                        }
                    }
                }
            }
            for (String field : CONFIRMED_TEXT_KEYS) {
                if (map.get(field) instanceof String s && !s.isBlank()) {
                    return s;
                }
            }
        }
        return "操作已由用户确认完成，跳过重复执行。";
    }

    private static String reconciliationStatusValue(ToolEffectLedgerEntity existing) {
        return existing.getReconciliationStatus() == null
                ? ToolEffectReconciliationStatus.NONE.value()
                : existing.getReconciliationStatus().value();
    }

    private static String toJson(@Nullable Map<String, Object> map) {
        try {
            return JacksonConfig.sharedJsonMapper()
                    .writeValueAsString(map == null ? Map.of() : map);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("tool_effect_arguments_serialization_failed", e);
        }
    }

    private static Map<String, Object> parseArguments(@Nullable String json, String key) {
        try {
            return JacksonConfig.sharedJsonMapper()
                    .readValue(
                            json == null || json.isBlank() ? "{}" : json,
                            new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            log.warn(
                    "tool_effect_arguments_parse_failed idempotency_key={} err={}",
                    key,
                    e.getMessage());
            return Map.of();
        }
    }

    private static ToolExecutionOutcome completedError(String code, String message) {
        return ToolExecutionOutcome.completed(ToolInvocationResult.error(code, message));
    }
}
