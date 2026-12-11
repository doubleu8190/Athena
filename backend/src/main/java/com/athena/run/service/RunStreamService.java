package com.athena.run.service;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RunStreamProperties;
import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.service.RunStreamProtocol.ParsedCursor;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Run SSE 流式推流与 Redis Streams 续传/重放/轻量对账服务。
 */
@Service
public class RunStreamService {

    private static final Logger log = LoggerFactory.getLogger(RunStreamService.class);
    private static final int SNAPSHOT_MESSAGE_LIMIT = 200;
    private static final int SNAPSHOT_EVENT_LIMIT = 500;

    private static final Set<String> TERMINAL_OR_WAITING_STATUSES = Set.of(
            RunModels.STATUS_COMPLETED,
            RunModels.STATUS_FAILED,
            RunModels.STATUS_CANCELLED,
            RunModels.STATUS_WAITING_FOR_INPUT,
            RunModels.STATUS_WAITING_FOR_APPROVAL);

    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final RunReasoningMapper runReasoningMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final StringRedisTemplate redisTemplate;
    private final BlockingRedisConnectionProvider blockingConnectionProvider;
    private final RunEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SubagentProjectionService subagentProjectionService;
    private final RunSnapshotService runSnapshotService;
    private final long reconcileIntervalMs;
    private final long heartbeatIntervalMs;
    private final long readBlockMs;
    private final int readCount;
    private final long maxBatchBytes;

    @Autowired
    public RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            RunReasoningMapper runReasoningMapper,
            ConversationMessageMapper conversationMessageMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectProvider<BlockingRedisConnectionProvider> blockingConnectionProvider,
            RunEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService,
            ObjectProvider<AthenaProperties> propertiesProvider,
            ObjectProvider<RunSnapshotService> runSnapshotServiceProvider) {
        this(
                runMapper,
                runEventMapper,
                runReasoningMapper,
                conversationMessageMapper,
                redisTemplateProvider.getIfAvailable(),
                blockingConnectionProvider.getIfAvailable(),
                eventPublisher,
                objectMapper,
                clock,
                subagentProjectionService,
                propertiesProvider.getIfAvailable(),
                runSnapshotServiceProvider != null ? runSnapshotServiceProvider.getIfAvailable() : null);
    }

    RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            RunReasoningMapper runReasoningMapper,
            ConversationMessageMapper conversationMessageMapper,
            StringRedisTemplate redisTemplate,
            BlockingRedisConnectionProvider blockingConnectionProvider,
            RunEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService,
            AthenaProperties properties) {
        this(
                runMapper,
                runEventMapper,
                runReasoningMapper,
                conversationMessageMapper,
                redisTemplate,
                blockingConnectionProvider,
                eventPublisher,
                objectMapper,
                clock,
                subagentProjectionService,
                properties,
                null);
    }

    RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            RunReasoningMapper runReasoningMapper,
            ConversationMessageMapper conversationMessageMapper,
            StringRedisTemplate redisTemplate,
            BlockingRedisConnectionProvider blockingConnectionProvider,
            RunEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService,
            AthenaProperties properties,
            RunSnapshotService runSnapshotService) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.runReasoningMapper = runReasoningMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.redisTemplate = redisTemplate;
        this.blockingConnectionProvider = blockingConnectionProvider;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.subagentProjectionService = subagentProjectionService;
        this.runSnapshotService = runSnapshotService;
        RunStreamProperties props =
                properties != null && properties.getRunStream() != null
                        ? properties.getRunStream()
                        : new RunStreamProperties();
        this.reconcileIntervalMs = Math.max(50L, props.getReconcileIntervalMs());
        this.heartbeatIntervalMs = Math.max(50L, props.getHeartbeatIntervalMs());
        this.readBlockMs = Math.max(100L, props.getReadBlockMs());
        this.readCount = Math.max(1, props.getReadCount());
        this.maxBatchBytes = Math.max(4096L, props.getMaxBatchBytes());
    }

    /**
     * SSE 流式订阅 Run 事件：支持基于版本化游标的普通断线续传，以及首次建连/刷新/失效后的 bootstrap 重放。
     */
    public SseEmitter streamRun(
            String sessionId, String ownerId, String runId, String resumeCursor) {
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        if (runSnapshotService != null) {
            runSnapshotService.hydrate(run);
        }

        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(
                () -> {
                    closed.set(true);
                    emitter.complete();
                });
        emitter.onError(ex -> closed.set(true));

        Thread.ofVirtual()
                .name("athena-sse-", 0)
                .start(
                        () ->
                                pumpSseEvents(
                                        emitter,
                                        closed,
                                        sessionId,
                                        ownerId,
                                        runId,
                                        resumeCursor));
        return emitter;
    }

    private void pumpSseEvents(
            SseEmitter emitter,
            AtomicBoolean closed,
            String sessionId,
            String ownerId,
            String runId,
            String resumeCursor) {
        SseSession session = new SseSession(emitter, runId, sessionId, ownerId, 0L, 0L);
        RedisConnection blockingConn = null;
        boolean redisUnavailableNotified = false;

        try {
            boolean resumed = tryResumeFromCursor(session, resumeCursor);
            if (!resumed) {
                if (!bootstrapSession(session)) {
                    return;
                }
            }

            if (TERMINAL_OR_WAITING_STATUSES.contains(session.status)) {
                if (eventPublisher != null) {
                    eventPublisher.applyTerminalRetention(runId);
                }
                emitter.complete();
                return;
            }

            long lastHeartbeatAt = System.currentTimeMillis();
            long lastReconcileAt = System.currentTimeMillis();

            while (!closed.get()) {
                boolean redisReadable =
                        redisTemplate != null && blockingConnectionProvider != null;

                if (redisReadable) {
                    try {
                        if (blockingConn == null) {
                            blockingConn = blockingConnectionProvider.getConnection();
                        }
                        byte[] streamKeyBytes =
                                RunStreamProtocol.streamKey(runId).getBytes(StandardCharsets.UTF_8);
                        String readFrom =
                                session.lastRedisId != null ? session.lastRedisId : "0-0";
                        List<ByteRecord> records =
                                blockingConn
                                        .streamCommands()
                                        .xRead(
                                                StreamReadOptions.empty()
                                                        .count(readCount)
                                                        .block(Duration.ofMillis(readBlockMs)),
                                                StreamOffset.create(
                                                        streamKeyBytes, ReadOffset.from(readFrom)));
                        redisUnavailableNotified = false;
                        if (records != null && !records.isEmpty()) {
                            boolean needRebootstrap = processXReadBatch(session, records);
                            if (needRebootstrap) {
                                if (!bootstrapSession(session)) {
                                    return;
                                }
                                if (TERMINAL_OR_WAITING_STATUSES.contains(session.status)) {
                                    if (eventPublisher != null) {
                                        eventPublisher.applyTerminalRetention(runId);
                                    }
                                    emitter.complete();
                                    return;
                                }
                                lastReconcileAt = System.currentTimeMillis();
                                continue;
                            }
                        }
                    } catch (IOException e) {
                        throw e;
                    } catch (Exception e) {
                        log.warn(
                                "sse_redis_xread_failed run_id={} err={}",
                                runId,
                                e.getMessage());
                        closeQuietly(blockingConn);
                        blockingConn = null;
                        if (!redisUnavailableNotified) {
                            sendSseFrame(
                                    session,
                                    "stream_interrupted",
                                    Map.of("reason", "redis_unavailable"),
                                    null);
                            redisUnavailableNotified = true;
                        }
                        Thread.sleep(Math.min(reconcileIntervalMs, 2_000L));
                    }
                } else {
                    if (!redisUnavailableNotified) {
                        sendSseFrame(
                                session,
                                "stream_interrupted",
                                Map.of("reason", "redis_unavailable"),
                                null);
                        redisUnavailableNotified = true;
                    }
                    Thread.sleep(Math.min(reconcileIntervalMs, 2_000L));
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastReconcileAt >= reconcileIntervalMs) {
                    ReconcileOutcome outcome = reconcileWithDatabase(session);
                    if (outcome == ReconcileOutcome.TERMINATED) {
                        return;
                    }
                    if (outcome == ReconcileOutcome.REBOOTSTRAP) {
                        if (!bootstrapSession(session)) {
                            return;
                        }
                        if (TERMINAL_OR_WAITING_STATUSES.contains(session.status)) {
                            if (eventPublisher != null) {
                                eventPublisher.applyTerminalRetention(runId);
                            }
                            emitter.complete();
                            return;
                        }
                    }
                    lastReconcileAt = nowMs;
                }

                if (nowMs - lastHeartbeatAt >= heartbeatIntervalMs) {
                    sendSseFrame(session, "heartbeat", Map.of("at", clock.instant().toString()), null);
                    lastHeartbeatAt = nowMs;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException e) {
            closed.set(true);
            emitter.complete();
        } catch (Exception e) {
            log.debug("sse_stream_ended run_id={} err={}", runId, e.getMessage());
            emitter.completeWithError(e);
        } finally {
            closeQuietly(blockingConn);
        }
    }

    boolean tryResumeFromCursor(SseSession session, String resumeCursor) throws IOException {
        if (redisTemplate == null || resumeCursor == null || resumeCursor.isBlank()) {
            return false;
        }
        Optional<ParsedCursor> parsedOpt = RunStreamProtocol.parseCursor(resumeCursor);
        if (parsedOpt.isEmpty()) {
            return false;
        }
        ParsedCursor parsed = parsedOpt.get();
        StreamMeta meta = readStreamMeta(session.runId);
        if (meta == null || !meta.complete || !parsed.instanceId().equals(meta.streamInstanceId)) {
            return false;
        }
        String tailId = readTailStreamId(session.runId);
        if (tailId == null || meta.epochStartId == null) {
            return false;
        }
        if (RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), meta.epochStartId) < 0
                || RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), tailId) > 0) {
            return false;
        }

        RunEntity latest =
                runMapper.selectByIdSessionOwner(
                        session.runId, session.sessionId, session.ownerId);
        if (latest == null
                || TERMINAL_OR_WAITING_STATUSES.contains(latest.getStatus())
                || executionEpochOf(latest) != meta.executionEpoch) {
            return false;
        }

        session.executionEpoch = meta.executionEpoch;
        session.status = latest.getStatus();
        session.streamInstanceId = meta.streamInstanceId;
        session.lastRedisId = parsed.redisStreamId();
        long latestEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        session.cursor = latestEventSeq;
        session.lastSnapshotEventSeq = latestEventSeq;

        Map<String, Object> resumedPayload = new LinkedHashMap<>();
        resumedPayload.put("stream_instance_id", meta.streamInstanceId);
        resumedPayload.put("cache_complete", true);
        resumedPayload.put("status", latest.getStatus());
        sendSseFrame(session, "stream_resumed", resumedPayload, null);

        List<Integer> savedRounds =
                runReasoningMapper != null
                        ? runReasoningMapper.listRoundNumbers(session.runId)
                        : List.of();
        sendSseFrame(
                session,
                "snapshot",
                buildSnapshotPayload(
                        latest,
                        session.sessionId,
                        "reconcile",
                        true,
                        null,
                        savedRounds != null ? savedRounds : List.of(),
                        meta.streamInstanceId),
                null);
        return true;
    }

    private boolean bootstrapSession(SseSession session) throws IOException {
        // 1. 先读取 Stream 元数据与尾部水位 H，再在短时只读查询中读取数据库权威快照
        StreamMeta meta = readStreamMeta(session.runId);
        String tailH = meta != null ? readTailStreamId(session.runId) : null;

        RunEntity latest =
                runMapper.selectByIdSessionOwner(
                        session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            sendSseFrame(session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return false;
        }

        long dbEpoch = executionEpochOf(latest);
        long snapshotEventSeq =
                latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        List<Integer> savedRounds =
                runReasoningMapper != null
                        ? runReasoningMapper.listRoundNumbers(session.runId)
                        : List.of();
        Set<Integer> savedRoundSet =
                savedRounds != null ? new HashSet<>(savedRounds) : Set.of();

        boolean queuedBeforeStreamInit =
                RunModels.STATUS_QUEUED.equals(latest.getStatus()) && meta == null;
        boolean cacheComplete =
                queuedBeforeStreamInit
                        || (meta != null
                                && meta.complete
                                && meta.executionEpoch == dbEpoch
                                && meta.epochStartId != null
                                && !meta.epochStartId.isBlank()
                                && meta.streamInstanceId != null
                                && !meta.streamInstanceId.isBlank());
        String incompleteReason =
                cacheComplete
                        ? null
                        : (meta != null && meta.incompleteReason != null && !meta.incompleteReason.isBlank()
                                ? meta.incompleteReason
                                : "cache_unavailable");

        session.executionEpoch = dbEpoch;
        session.status = latest.getStatus();
        session.cursor = Math.max(session.cursor, snapshotEventSeq);
        session.lastSnapshotEventSeq = snapshotEventSeq;
        session.streamInstanceId = meta != null ? meta.streamInstanceId : null;

        Map<String, Object> snapshotPayload =
                buildSnapshotPayload(
                        latest,
                        session.sessionId,
                        "reset",
                        cacheComplete,
                        incompleteReason,
                        savedRounds != null ? savedRounds : List.of(),
                        session.streamInstanceId);
        sendSseFrame(session, "snapshot", snapshotPayload, null);

        if (TERMINAL_OR_WAITING_STATUSES.contains(session.status)) {
            return true;
        }

        boolean hasAssistantMessage = snapshotPayload.get("assistant_message_id") != null;
        if (cacheComplete && tailH != null
                && RunStreamProtocol.compareStreamIds(meta.epochStartId, tailH) <= 0) {
            replayRangeUntilWatermark(
                    session,
                    meta,
                    tailH,
                    savedRoundSet,
                    hasAssistantMessage);
        }

        String bootstrapCursor =
                cacheComplete && tailH != null
                        ? RunStreamProtocol.formatCursor(meta.streamInstanceId, tailH)
                        : null;
        Map<String, Object> bootstrapCompletePayload = new LinkedHashMap<>();
        bootstrapCompletePayload.put("cache_complete", cacheComplete);
        bootstrapCompletePayload.put("incomplete_reason", incompleteReason);
        bootstrapCompletePayload.put("stream_instance_id", session.streamInstanceId);
        sendSseFrame(session, "bootstrap_complete", bootstrapCompletePayload, bootstrapCursor);

        session.lastRedisId = tailH != null ? tailH : "0-0";
        return true;
    }

    private void replayRangeUntilWatermark(
            SseSession session,
            StreamMeta meta,
            String tailH,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        if (redisTemplate == null) {
            return;
        }
        String streamKey = RunStreamProtocol.streamKey(session.runId);
        Range<String> range = Range.closed(meta.epochStartId, tailH);
        while (true) {
            List<MapRecord<String, Object, Object>> batch =
                    redisTemplate.opsForStream().range(streamKey, range, Limit.limit().count(readCount));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            long batchBytes = 0L;
            String lastId = null;
            for (MapRecord<String, Object, Object> rec : batch) {
                String entryId = rec.getId().getValue();
                lastId = entryId;
                Map<String, String> fields = toStringMap(rec.getValue());
                batchBytes += estimateRecordBytes(fields);
                emitBootstrapRecord(
                        session, meta.streamInstanceId, entryId, fields, savedRoundSet, hasAssistantMessage);
                if (batchBytes >= maxBatchBytes) {
                    break;
                }
            }
            if (lastId == null || RunStreamProtocol.compareStreamIds(lastId, tailH) >= 0) {
                break;
            }
            range =
                    Range.from(Range.Bound.exclusive(lastId))
                            .to(Range.Bound.inclusive(tailH));
        }
    }

    private void emitBootstrapRecord(
            SseSession session,
            String instanceId,
            String entryId,
            Map<String, String> fields,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        String kind = fields.get("kind");
        if (RunStreamProtocol.KIND_EPOCH_STARTED.equals(kind)) {
            return;
        }
        if (RunStreamProtocol.KIND_RUN_EVENT.equals(kind)) {
            long seq = parseLongOr(fields.get("sequence"), 0L);
            if (seq > session.cursor) {
                replayPersistedEvents(session, session.sessionId);
            }
            return;
        }
        long entryEpoch = parseLongOr(fields.get("execution_epoch"), -1L);
        if (entryEpoch != session.executionEpoch) {
            return;
        }
        int roundNo = (int) parseLongOr(fields.get("round_no"), 0L);
        long deltaSeq = parseLongOr(fields.get("delta_sequence"), 0L);
        String text = fields.get("text");
        if (text == null || text.isEmpty()) {
            return;
        }
        if (RunStreamProtocol.KIND_REASONING_DELTA.equals(kind)) {
            if (roundNo > 0 && !savedRoundSet.contains(roundNo)) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("text", text);
                payload.put("round_no", roundNo);
                payload.put("delta_sequence", deltaSeq);
                sendSseFrame(
                        session,
                        "reasoning_delta",
                        payload,
                        RunStreamProtocol.formatCursor(instanceId, entryId),
                        entryEpoch);
            }
            return;
        }
        if (RunStreamProtocol.KIND_TEXT_DELTA.equals(kind) && !hasAssistantMessage) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("text", text);
            payload.put("round_no", Math.max(1, roundNo));
            payload.put("delta_sequence", deltaSeq);
            sendSseFrame(
                    session,
                    "text_delta",
                    payload,
                    RunStreamProtocol.formatCursor(instanceId, entryId),
                    entryEpoch);
        }
    }

    boolean processXReadBatch(SseSession session, List<ByteRecord> records)
            throws IOException {
        long batchBytes = 0L;
        for (ByteRecord rec : records) {
            String entryId = rec.getId().getValue();
            Map<String, String> fields = decodeByteMap(rec.getValue());
            session.lastRedisId = entryId;
            batchBytes += estimateRecordBytes(fields);

            String kind = fields.get("kind");
            if (RunStreamProtocol.KIND_EPOCH_STARTED.equals(kind)) {
                long entryEpoch = parseLongOr(fields.get("execution_epoch"), -1L);
                if (entryEpoch > session.executionEpoch) {
                    return true;
                }
                continue;
            }
            if (RunStreamProtocol.KIND_RUN_EVENT.equals(kind)) {
                long seq = parseLongOr(fields.get("sequence"), 0L);
                if (seq == 0L || seq > session.cursor) {
                    replayPersistedEvents(session, session.sessionId);
                }
                continue;
            }
            long entryEpoch = parseLongOr(fields.get("execution_epoch"), -1L);
            if (entryEpoch < session.executionEpoch) {
                continue;
            }
            if (entryEpoch > session.executionEpoch) {
                return true;
            }
            if (!RunModels.STATUS_RUNNING.equals(session.status)) {
                continue;
            }
            String text = fields.get("text");
            if (text == null || text.isEmpty()) {
                continue;
            }
            int roundNo = (int) parseLongOr(fields.get("round_no"), 0L);
            long deltaSeq = parseLongOr(fields.get("delta_sequence"), 0L);
            String cursor = RunStreamProtocol.formatCursor(session.streamInstanceId, entryId);
            if (RunStreamProtocol.KIND_TEXT_DELTA.equals(kind)) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("text", text);
                payload.put("round_no", Math.max(1, roundNo));
                payload.put("delta_sequence", deltaSeq);
                sendSseFrame(session, "text_delta", payload, cursor, entryEpoch);
            } else if (RunStreamProtocol.KIND_REASONING_DELTA.equals(kind) && roundNo > 0) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("text", text);
                payload.put("round_no", roundNo);
                payload.put("delta_sequence", deltaSeq);
                sendSseFrame(session, "reasoning_delta", payload, cursor, entryEpoch);
            }

            if (batchBytes >= maxBatchBytes) {
                break;
            }
        }
        return false;
    }

    private ReconcileOutcome reconcileWithDatabase(SseSession session) throws IOException {
        RunEntity latest =
                runMapper.selectByIdSessionOwner(
                        session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            sendSseFrame(session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return ReconcileOutcome.TERMINATED;
        }
        long currentEpoch = executionEpochOf(latest);
        if (currentEpoch != session.executionEpoch) {
            return ReconcileOutcome.REBOOTSTRAP;
        }
        String currentStatus = latest.getStatus();
        long currentEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;

        if (TERMINAL_OR_WAITING_STATUSES.contains(currentStatus)) {
            session.status = currentStatus;
            session.lastSnapshotEventSeq = currentEventSeq;
            replayPersistedEvents(session, session.sessionId);
            StreamMeta meta = readStreamMeta(session.runId);
            List<Integer> savedRounds =
                    runReasoningMapper != null
                            ? runReasoningMapper.listRoundNumbers(session.runId)
                            : List.of();
            boolean cacheComplete = meta != null && meta.complete && meta.executionEpoch == currentEpoch;
            sendSseFrame(
                    session,
                    "snapshot",
                    buildSnapshotPayload(
                            latest,
                            session.sessionId,
                            "reconcile",
                            cacheComplete,
                            meta != null ? meta.incompleteReason : null,
                            savedRounds != null ? savedRounds : List.of(),
                            session.streamInstanceId),
                    null);
            if (eventPublisher != null) {
                eventPublisher.applyTerminalRetention(session.runId);
            }
            session.emitter.complete();
            return ReconcileOutcome.TERMINATED;
        }

        boolean statusChanged = !Objects.equals(currentStatus, session.status);
        boolean eventsAdvanced = currentEventSeq > session.lastSnapshotEventSeq;
        if (statusChanged || eventsAdvanced) {
            session.status = currentStatus;
            replayPersistedEvents(session, session.sessionId);
            session.lastSnapshotEventSeq = currentEventSeq;
            StreamMeta meta = readStreamMeta(session.runId);
            List<Integer> savedRounds =
                    runReasoningMapper != null
                            ? runReasoningMapper.listRoundNumbers(session.runId)
                            : List.of();
            boolean cacheComplete = meta != null && meta.complete && meta.executionEpoch == currentEpoch;
            sendSseFrame(
                    session,
                    "snapshot",
                    buildReconcileSnapshotPayload(
                            latest,
                            cacheComplete,
                            meta != null ? meta.incompleteReason : null,
                            savedRounds != null ? savedRounds : List.of(),
                            session.streamInstanceId),
                    null);
        }
        return ReconcileOutcome.CONTINUE;
    }

    private void replayPersistedEvents(SseSession session, String sessionId) throws IOException {
        while (true) {
            List<RunEventEntity> events =
                    runEventMapper.listAfterSequence(session.runId, sessionId, session.cursor, 100);
            if (events.isEmpty()) {
                break;
            }
            for (RunEventEntity ev : events) {
                RunEventResponse eventDto = RunEventResponse.fromEntity(ev);
                sendSseFrame(
                        session,
                        "run_event",
                        Map.of("event", eventDto),
                        null);
                session.cursor = ev.getSequence();
            }
            if (events.size() < 100) {
                break;
            }
        }
    }

    private StreamMeta readStreamMeta(String runId) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            Map<Object, Object> raw =
                    redisTemplate.opsForHash().entries(RunStreamProtocol.metaKey(runId));
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            String instanceId = strVal(raw.get(RunStreamProtocol.FIELD_STREAM_INSTANCE_ID));
            long epoch = parseLongOr(strVal(raw.get(RunStreamProtocol.FIELD_EXECUTION_EPOCH)), 0L);
            String epochStartId = strVal(raw.get(RunStreamProtocol.FIELD_EPOCH_START_ID));
            String completeness = strVal(raw.get(RunStreamProtocol.FIELD_COMPLETENESS));
            String incompleteReason = strVal(raw.get(RunStreamProtocol.FIELD_INCOMPLETE_REASON));
            boolean complete = RunStreamProtocol.COMPLETENESS_COMPLETE.equals(completeness);
            return new StreamMeta(instanceId, epoch, epochStartId, complete, incompleteReason);
        } catch (Exception e) {
            log.debug("sse_read_meta_failed run_id={} err={}", runId, e.getMessage());
            return null;
        }
    }

    private String readTailStreamId(String runId) {
        if (redisTemplate == null) {
            return null;
        }
        try {
            List<MapRecord<String, Object, Object>> tail =
                    redisTemplate
                            .opsForStream()
                            .reverseRange(
                                    RunStreamProtocol.streamKey(runId),
                                    Range.unbounded(),
                                    Limit.limit().count(1));
            if (tail == null || tail.isEmpty()) {
                return null;
            }
            return tail.get(0).getId().getValue();
        } catch (Exception e) {
            log.debug("sse_read_tail_failed run_id={} err={}", runId, e.getMessage());
            return null;
        }
    }

    Map<String, Object> buildSnapshotPayload(
            RunEntity run,
            String sessionId,
            String snapshotMode,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        List<ConversationMessageEntity> rawDescMessages =
                conversationMessageMapper.listMainRunMessages(
                        sessionId, null, SNAPSHOT_MESSAGE_LIMIT + 1);
        boolean messagesComplete = rawDescMessages.size() <= SNAPSHOT_MESSAGE_LIMIT;
        List<ConversationMessageEntity> trimmedDesc =
                messagesComplete
                        ? rawDescMessages
                        : rawDescMessages.subList(0, SNAPSHOT_MESSAGE_LIMIT);
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(trimmedDesc);
        Collections.reverse(ascMessages);

        Long messagesBeforeSequence =
                !messagesComplete && !ascMessages.isEmpty()
                        ? ascMessages.get(0).getSequence()
                        : null;

        // 确保当前 Run 对应的最终消息在超页截断时依然可见
        String expectedAssistantId = run.getReportMessageId();
        boolean hasExpectedAssistant =
                expectedAssistantId == null
                        || ascMessages.stream().anyMatch(m -> expectedAssistantId.equals(m.getId()));
        if (!hasExpectedAssistant) {
            ConversationMessageEntity targetMsg =
                    conversationMessageMapper.selectById(expectedAssistantId);
            if (targetMsg != null && sessionId.equals(targetMsg.getSessionId())) {
                ascMessages.add(targetMsg);
            }
        }

        List<Map<String, Object>> messageDtos = new ArrayList<>(ascMessages.size());
        String assistantMessageId = null;
        for (ConversationMessageEntity msg : ascMessages) {
            List<Map<String, Object>> projectedParts = MessageModels.projectParts(msg.getParts());
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("id", msg.getId());
            dto.put("session_id", msg.getSessionId());
            dto.put("role", msg.getRole());
            dto.put("status", msg.getStatus());
            dto.put("sequence", msg.getSequence() != null ? msg.getSequence() : 0L);
            dto.put("text", MessageModels.extractText(msg.getParts()));
            dto.put("parts", projectedParts);
            dto.put("has_reasoning", msg.getHasReasoning());
            dto.put("reply_to_message_id", msg.getReplyToMessageId());
            dto.put("run_id", msg.getRunId());
            dto.put("created_at", msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : null);
            dto.put(
                    "completed_at",
                    msg.getCompletedAt() != null ? msg.getCompletedAt().toString() : null);
            messageDtos.add(dto);

            if ("assistant".equals(msg.getRole()) && run.getId().equals(msg.getRunId())) {
                assistantMessageId = msg.getId();
            }
        }

        List<RunEventEntity> rawEvents =
                runEventMapper.listAfterSequence(
                        run.getId(), sessionId, 0L, SNAPSHOT_EVENT_LIMIT + 1);
        boolean eventsComplete = rawEvents.size() <= SNAPSHOT_EVENT_LIMIT;
        List<RunEventEntity> trimmedEvents =
                eventsComplete ? rawEvents : rawEvents.subList(0, SNAPSHOT_EVENT_LIMIT);
        Long eventsAfterSequence =
                !eventsComplete && !trimmedEvents.isEmpty()
                        ? trimmedEvents.get(trimmedEvents.size() - 1).getSequence()
                        : null;
        List<RunEventResponse> eventDtos =
                trimmedEvents.stream().map(RunEventResponse::fromEntity).toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("snapshot_mode", snapshotMode);
        payload.put("cache_complete", cacheComplete);
        payload.put("incomplete_reason", incompleteReason);
        payload.put("stream_instance_id", streamInstanceId);
        payload.put("saved_reasoning_rounds", savedReasoningRounds);
        payload.put("status", run.getStatus());
        payload.put("event_sequence", run.getEventSequence() != null ? run.getEventSequence() : 0L);
        payload.put("report_message_id", null);
        payload.put("assistant_message_id", assistantMessageId);
        payload.put("messages", messageDtos);
        payload.put("has_reasoning", run.getHasReasoning());
        payload.put("events", eventDtos);
        payload.put("messages_complete", messagesComplete);
        payload.put("messages_before_sequence", messagesBeforeSequence);
        payload.put("events_complete", eventsComplete);
        payload.put("events_after_sequence", eventsAfterSequence);
        SubagentProjectionBundle subagentBundle =
                subagentProjectionService.projectForParentRun(run);
        payload.put("subagent_tasks", subagentBundle.subagentTasks());
        payload.put("pending_subagent_inputs", subagentBundle.pendingSubagentInputs());
        payload.put("pending_subagent_approvals", subagentBundle.pendingSubagentApprovals());
        return payload;
    }

    Map<String, Object> buildReconcileSnapshotPayload(
            RunEntity run,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("snapshot_mode", "reconcile");
        payload.put("cache_complete", cacheComplete);
        payload.put("incomplete_reason", incompleteReason);
        payload.put("stream_instance_id", streamInstanceId);
        payload.put("saved_reasoning_rounds", savedReasoningRounds);
        payload.put("status", run.getStatus());
        payload.put("event_sequence", run.getEventSequence() != null ? run.getEventSequence() : 0L);
        payload.put("report_message_id", null);
        payload.put("assistant_message_id", null);
        payload.put("has_reasoning", run.getHasReasoning());
        SubagentProjectionBundle subagentBundle =
                subagentProjectionService.projectForParentRun(run);
        payload.put("subagent_tasks", subagentBundle.subagentTasks());
        payload.put("pending_subagent_inputs", subagentBundle.pendingSubagentInputs());
        payload.put("pending_subagent_approvals", subagentBundle.pendingSubagentApprovals());
        return payload;
    }

    private void sendSseFrame(
            SseSession session, String eventName, Object payload, String eventId)
            throws IOException {
        sendSseFrame(session, eventName, payload, eventId, session.executionEpoch);
    }

    private void sendSseFrame(
            SseSession session, String eventName, Object payload, String eventId, long executionEpoch)
            throws IOException {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("run_id", session.runId);
        frame.put("execution_epoch", executionEpoch);
        frame.put("stream_sequence", session.streamSequence++);
        frame.put("payload", payload != null ? payload : Map.of());
        String json = objectMapper.writeValueAsString(frame);
        SseEmitter.SseEventBuilder builder = SseEmitter.event().name(eventName).data(json);
        if (eventId != null) {
            builder.id(eventId);
        }
        session.emitter.send(builder);
    }

    private static void closeQuietly(RedisConnection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
        }
    }

    private static Map<String, String> toStringMap(Map<Object, Object> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<Object, Object> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        return out;
    }

    private static Map<String, String> decodeByteMap(Map<byte[], byte[]> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<byte[], byte[]> e : raw.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                out.put(
                        new String(e.getKey(), StandardCharsets.UTF_8),
                        new String(e.getValue(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static long estimateRecordBytes(Map<String, String> fields) {
        long bytes = 64L;
        for (Map.Entry<String, String> e : fields.entrySet()) {
            bytes += e.getKey().length() + e.getValue().length();
        }
        return bytes;
    }

    private static String strVal(Object val) {
        return val != null ? String.valueOf(val) : null;
    }

    private static long parseLongOr(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long executionEpochOf(RunEntity run) {
        return run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 0L;
    }

    private enum ReconcileOutcome {
        CONTINUE,
        REBOOTSTRAP,
        TERMINATED
    }

    private record StreamMeta(
            String streamInstanceId,
            long executionEpoch,
            String epochStartId,
            boolean complete,
            String incompleteReason) {}

    static final class SseSession {
        final SseEmitter emitter;
        final String runId;
        final String sessionId;
        final String ownerId;
        long executionEpoch;
        long streamSequence;
        long cursor;
        long lastSnapshotEventSeq;
        String status;
        String streamInstanceId;
        String lastRedisId;

        SseSession(
                SseEmitter emitter,
                String runId,
                String sessionId,
                String ownerId,
                long executionEpoch,
                long cursor) {
            this.emitter = emitter;
            this.runId = runId;
            this.sessionId = sessionId;
            this.ownerId = ownerId;
            this.executionEpoch = executionEpoch;
            this.cursor = cursor;
        }
    }
}
