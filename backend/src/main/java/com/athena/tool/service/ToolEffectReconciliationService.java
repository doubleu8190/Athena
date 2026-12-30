package com.athena.tool.service;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.ToolEffectReconciliationProperties;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationItemResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationListResponse;
import com.athena.tool.model.ToolEffectModels.ToolEffectReconciliationResolveRequest;
import com.athena.tool.pipeline.ToolEffectLedgerEntity;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;
import com.athena.tool.pipeline.ToolEffectReconciliationAction;
import com.athena.tool.pipeline.ToolEffectReconciliationStatus;
import com.athena.tool.pipeline.ToolEffectStatus;
import com.athena.tool.pipeline.ToolSideEffectLevels;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** 工具副作用账本对账服务：扫描终态 run 遗留调用并提供会话所有者查询与处置接口。 */
@Service
public class ToolEffectReconciliationService {

    private static final Logger log =
            LoggerFactory.getLogger(ToolEffectReconciliationService.class);
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();
    private static final int MAX_PENDING_LIMIT = 100;
    private static final int MAX_RESULT_TEXT_CHARS = 4000;
    private static final int MAX_NOTE_CHARS = 2000;

    private final ToolEffectLedgerMapper ledgerMapper;
    private final GraphArtifactStore artifactStore;
    private final ToolEffectReconciliationProperties properties;
    private final Clock clock;
    private final AtomicLong resolvedConfirmedTotal = new AtomicLong();
    private final AtomicLong resolvedNotOccurredTotal = new AtomicLong();
    private final AtomicLong resolvedAbortedTotal = new AtomicLong();

    @Autowired
    public ToolEffectReconciliationService(
            ToolEffectLedgerMapper ledgerMapper,
            GraphArtifactStore artifactStore,
            ToolEffectReconciliationProperties properties,
            Clock clock) {
        this.ledgerMapper = ledgerMapper;
        this.artifactStore = artifactStore;
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = clock;
    }

    /**
     * 查询当前用户待对账的工具副作用记录列表。
     *
     * @param ownerId 会话所有者用户 ID
     * @param limit 返回条数上限
     * @return 待对账记录列表
     */
    @Transactional(readOnly = true)
    public ToolEffectReconciliationListResponse listPending(String ownerId, int limit) {
        int effectiveLimit = Math.max(1, Math.min(limit, MAX_PENDING_LIMIT));
        List<ToolEffectReconciliationItemResponse> items =
                ledgerMapper.selectPendingByOwner(ownerId, effectiveLimit).stream()
                        .map(this::toItem)
                        .toList();
        return new ToolEffectReconciliationListResponse(items);
    }

    /**
     * 将终态 run 中仍处于执行中或未知状态的账本记录转为待人工对账。
     *
     * @return 本次标记为待对账的记录数量
     */
    @Transactional(rollbackFor = Exception.class)
    public int reconcileTerminalRuns() {
        return ledgerMapper.markTerminalRunEntriesUnknown(clock.instant());
    }

    /**
     * 对单条待对账记录提交处置结论并更新账本状态。
     *
     * @param ownerId 会话所有者用户 ID
     * @param idempotencyKey 账本幂等键
     * @param request 对账结论请求
     * @return 更新后的对账记录
     */
    @Transactional(rollbackFor = Exception.class)
    public ToolEffectReconciliationItemResponse resolve(
            String ownerId,
            String idempotencyKey,
            @Nullable ToolEffectReconciliationResolveRequest request) {
        ToolEffectReconciliationAction action =
                parseAction(request == null ? null : request.action());
        String note = normalizeNote(request == null ? null : request.note());
        ToolEffectLedgerEntity row = ledgerMapper.selectByIdForUpdate(idempotencyKey);
        if (row == null || ledgerMapper.countOwnedRun(row.getRunId(), ownerId) == 0) {
            throw new DomainException(HttpStatus.NOT_FOUND, "tool_effect_reconciliation_not_found");
        }
        boolean pending =
                row.getReconciliationStatus() == ToolEffectReconciliationStatus.PENDING
                        && row.getStatus() == ToolEffectStatus.UNKNOWN;
        if (!pending) {
            log.warn(
                    "tool_effect_reconciliation_not_pending run_id={} thread_id={}"
                            + " idempotency_key={} owner_id={} action={}",
                    row.getRunId(),
                    row.getThreadId(),
                    idempotencyKey,
                    ownerId,
                    action.value());
            throw new DomainException(
                    HttpStatus.CONFLICT, "tool_effect_reconciliation_not_pending");
        }

        Instant now = clock.instant();
        applyResolution(row, action, request == null ? null : request.resultText());
        row.setReconciliationStatus(ToolEffectReconciliationStatus.RESOLVED);
        row.setReconciliationAction(action);
        row.setResolvedBy(ownerId);
        row.setResolvedAt(now);
        row.setResolutionNote(note);
        row.setUpdatedAt(now);
        if (ledgerMapper.updateById(row) == 0) {
            log.warn(
                    "tool_effect_reconciliation_update_conflict run_id={} thread_id={}"
                            + " idempotency_key={} owner_id={} action={}",
                    row.getRunId(),
                    row.getThreadId(),
                    idempotencyKey,
                    ownerId,
                    action.value());
            throw new DomainException(
                    HttpStatus.CONFLICT, "tool_effect_reconciliation_not_pending");
        }
        incrementResolutionMetric(action);
        log.info(
                "tool_effect_reconciliation_resolved run_id={} thread_id={} idempotency_key={}"
                        + " owner_id={} action={}",
                row.getRunId(),
                row.getThreadId(),
                idempotencyKey,
                ownerId,
                action.value());
        return toItem(row);
    }

    /** 返回人工确认完成的累计次数。 */
    public long getResolvedConfirmedTotal() {
        return resolvedConfirmedTotal.get();
    }

    /** 返回人工确认未发生的累计次数。 */
    public long getResolvedNotOccurredTotal() {
        return resolvedNotOccurredTotal.get();
    }

    /** 返回人工中止的累计次数。 */
    public long getResolvedAbortedTotal() {
        return resolvedAbortedTotal.get();
    }

    private void incrementResolutionMetric(ToolEffectReconciliationAction action) {
        switch (action) {
            case CONFIRMED -> resolvedConfirmedTotal.incrementAndGet();
            case NOT_OCCURRED -> resolvedNotOccurredTotal.incrementAndGet();
            case ABORTED -> resolvedAbortedTotal.incrementAndGet();
            case SYSTEM -> {}
        }
    }

    private void applyResolution(
            ToolEffectLedgerEntity row,
            ToolEffectReconciliationAction action,
            @Nullable String rawResultText) {
        if (action == ToolEffectReconciliationAction.CONFIRMED) {
            String resultText = normalizeResultText(rawResultText);
            // 结果文本限制在 4000 字符以内，产物以内联方式落库，事务内不访问对象存储。
            String resultRef =
                    artifactStore
                            .storeText(
                                    row.getThreadId(),
                                    resultText,
                                    ToolSideEffectLevels.MEDIA_TYPE_TEXT_PLAIN,
                                    GraphArtifactStore.DEFAULT_SUMMARY_MAX_CHARS)
                            .artifactId();
            row.setStatus(ToolEffectStatus.COMMITTED);
            row.setResultRef(resultRef);
            return;
        }
        row.setStatus(ToolEffectStatus.FAILED);
        row.setResultRef(null);
    }

    private static ToolEffectReconciliationAction parseAction(@Nullable String raw) {
        ToolEffectReconciliationAction action;
        try {
            action = ToolEffectReconciliationAction.fromValue(raw);
        } catch (IllegalArgumentException e) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "tool_effect_reconciliation_action_invalid");
        }
        if (action == null || action == ToolEffectReconciliationAction.SYSTEM) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "tool_effect_reconciliation_action_invalid");
        }
        return action;
    }

    private String normalizeResultText(@Nullable String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return properties.defaultConfirmedText();
        }
        if (text.length() > MAX_RESULT_TEXT_CHARS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "tool_effect_reconciliation_result_text_too_long");
        }
        return text;
    }

    @Nullable
    private static String normalizeNote(@Nullable String raw) {
        String note = raw == null ? "" : raw.trim();
        if (note.isEmpty()) {
            return null;
        }
        if (note.length() > MAX_NOTE_CHARS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "tool_effect_reconciliation_note_too_long");
        }
        return note;
    }

    private ToolEffectReconciliationItemResponse toItem(ToolEffectLedgerEntity row) {
        String key = row.getIdempotencyKey();
        return new ToolEffectReconciliationItemResponse(
                key,
                row.getRunId(),
                row.getThreadId(),
                row.getCheckpointNs(),
                row.getCheckpointId(),
                row.getTaskId(),
                row.getToolCallSeq() == null ? 0 : row.getToolCallSeq(),
                row.getProtocolToolCallId(),
                row.getToolId(),
                row.getFunctionName(),
                row.getToolKind(),
                row.getSideEffectLevel(),
                parseArguments(row.getArgumentsJson(), key),
                parseArguments(row.getProposedArgumentsJson(), key),
                row.getArgumentsSha256(),
                statusValue(row.getStatus()),
                row.getResultRef(),
                reconciliationStatusValue(row.getReconciliationStatus()),
                row.getReconciliationReason(),
                row.getReconciliationAction() == null
                        ? null
                        : row.getReconciliationAction().value(),
                row.getResolvedBy(),
                row.getResolvedAt(),
                row.getResolutionNote(),
                row.getWorkerId(),
                row.getExecutionEpoch(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    private static JsonNode parseArguments(@Nullable String raw, String idempotencyKey) {
        String effective = raw == null || raw.isBlank() ? "{}" : raw;
        try {
            JsonNode node = JSON.readTree(effective);
            return node == null ? JSON.createObjectNode() : node;
        } catch (JsonProcessingException e) {
            log.warn(
                    "tool_effect_reconciliation_arguments_parse_failed idempotency_key={} err={}",
                    idempotencyKey,
                    e.getMessage());
            return JSON.createObjectNode();
        }
    }

    private static String statusValue(@Nullable ToolEffectStatus status) {
        return status == null ? "" : status.value();
    }

    private static String reconciliationStatusValue(
            @Nullable ToolEffectReconciliationStatus status) {
        return status == null ? "" : status.value();
    }
}
