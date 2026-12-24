package com.athena.run.service;

import com.athena.config.properties.RunStreamProperties;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.service.RunStreamNotificationHub.Subscription;
import com.athena.run.service.RunStreamProtocol.ParsedCursor;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Run SSE 流式推流与 Redis Streams 续传/重放/轻量对账服务。
 * 通过 Redis Pub/Sub 分片唤醒 + 全局共享连接非阻塞 XRANGE 拉取实现连接复用。
 */
@Service
public class RunStreamService implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RunStreamService.class);
    private static final int SNAPSHOT_MESSAGE_LIMIT = 200;
    private static final int SNAPSHOT_EVENT_LIMIT = 500;

    private enum ReconcileOutcome {
        CONTINUE,
        REBOOTSTRAP,
        TERMINATED
    }

    private enum LoopAction {
        PROCEED,
        CONTINUE_IMMEDIATELY,
        STOP
    }

    record BatchResult(boolean needRebootstrap, boolean hasMore) {
    }

    private record StreamMeta(
            String streamInstanceId,
            long executionEpoch,
            String epochStartId,
            boolean complete,
            String incompleteReason) {
    }

    private record BootstrapCompletePayload(
            @JsonProperty("cache_complete") boolean cacheComplete,
            @JsonProperty("incomplete_reason") String incompleteReason,
            @JsonProperty("stream_instance_id") String streamInstanceId) {
    }

    private record StreamResumedPayload(
            @JsonProperty("stream_instance_id") String streamInstanceId,
            @JsonProperty("cache_complete") boolean cacheComplete,
            @JsonProperty("status") String status) {
    }

    private record SnapshotMessageDto(
            @JsonProperty("id") String id,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("role") String role,
            @JsonProperty("status") String status,
            @JsonProperty("sequence") long sequence,
            @JsonProperty("text") String text,
            @JsonProperty("parts") List<Map<String, Object>> parts,
            @JsonProperty("has_reasoning") Boolean hasReasoning,
            @JsonProperty("reply_to_message_id") String replyToMessageId,
            @JsonProperty("run_id") String runId,
            @JsonProperty("created_at") String createdAt,
            @JsonProperty("completed_at") String completedAt) {
    }

    private record SnapshotMessages(
            List<SnapshotMessageDto> dtos,
            String assistantMessageId,
            boolean complete,
            Long beforeSequence) {
    }

    private record SnapshotEvents(
            List<RunEventResponse> dtos, boolean complete, Long afterSequence) {
    }

    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final RunReasoningMapper runReasoningMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final StringRedisTemplate redisTemplate;
    private final RunStreamNotificationHub notificationHub;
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
    private final long maxConnectionDurationMs;
    private final int maxConnections;
    private final int maxConnectionsPerUser;

    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final ConcurrentHashMap<String, Integer> activeConnectionsByOwner = new ConcurrentHashMap<>();
    private final Set<ActiveSseHandle> activeHandles = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    public RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            RunReasoningMapper runReasoningMapper,
            ConversationMessageMapper conversationMessageMapper,
            @Nullable StringRedisTemplate redisTemplate,
            @Nullable RunStreamNotificationHub notificationHub,
            RunEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService,
            RunStreamProperties streamProperties,
            RunSnapshotService runSnapshotService) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.runReasoningMapper = runReasoningMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.redisTemplate = redisTemplate;
        this.notificationHub = notificationHub;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.subagentProjectionService = subagentProjectionService;
        this.runSnapshotService = runSnapshotService;
        RunStreamProperties props = streamProperties != null ? streamProperties : RunStreamProperties.defaults();
        this.reconcileIntervalMs = Math.max(50L, props.reconcileIntervalMs());
        this.heartbeatIntervalMs = Math.max(50L, props.heartbeatIntervalMs());
        this.readBlockMs = Math.max(100L, props.readBlockMs());
        this.readCount = Math.max(1, props.readCount());
        this.maxBatchBytes = Math.max(4096L, props.maxBatchBytes());
        this.maxConnectionDurationMs = Math.max(1_000L, props.maxConnectionDurationMs());
        this.maxConnections = Math.max(1, props.maxConnections());
        this.maxConnectionsPerUser = Math.max(1, props.maxConnectionsPerUser());
    }

    public int activeConnectionCount() {
        return activeConnections.get();
    }

    public int activeConnectionCountForOwner(String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        return activeConnectionsByOwner.getOrDefault(ownerId, 0);
    }

    /**
     * SSE 流式订阅 Run 事件：支持基于版本化游标的普通断线续传，以及首次建连/刷新/失效后的 bootstrap 重放。
     */
    public SseEmitter streamRun(
            String sessionId, String ownerId, String runId, String resumeCursor) {
        Objects.requireNonNull(ownerId, "ownerId must not be null");
        Objects.requireNonNull(runId, "runId must not be null");
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        acquireConnectionPermit(ownerId, runId);

        AtomicBoolean released = new AtomicBoolean(false);
        Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true)) {
                releaseConnectionPermit(ownerId);
            }
        };

        try {
            runSnapshotService.hydrate(run);
        } catch (RuntimeException e) {
            releaseOnce.run();
            throw e;
        }

        SseEmitter emitter = createEmitter(maxConnectionDurationMs);
        ActiveSseHandle handle = new ActiveSseHandle(emitter);
        activeHandles.add(handle);

        Runnable terminate = () -> {
            handle.close();
            activeHandles.remove(handle);
            releaseOnce.run();
        };

        emitter.onCompletion(terminate);
        emitter.onTimeout(() -> {
            if (handle.markTimeoutLogged()) {
                log.info("sse_connection_timeout run_id={} owner_id={}", runId, ownerId);
            }
            terminate.run();
            emitter.complete();
        });
        emitter.onError(ex -> terminate.run());

        Thread.ofVirtual()
                .name("athena-sse-", 0)
                .start(() -> pumpSseEvents(
                        emitter, handle, terminate, sessionId, ownerId, runId, resumeCursor));
        return emitter;
    }

    SseEmitter createEmitter(long timeoutMs) {
        return new SseEmitter(timeoutMs);
    }

    @Override
    public void destroy() {
        shuttingDown.set(true);
        if (notificationHub != null) {
            notificationHub.wakeAll();
        }
        for (ActiveSseHandle handle : activeHandles) {
            handle.close();
            try {
                handle.emitter.complete();
            } catch (Exception ignored) {
                // 停机清理阶段忽略单个 emitter 关闭异常
            }
        }
    }

    private void acquireConnectionPermit(String ownerId, String runId) {
        if (shuttingDown.get()) {
            log.info(
                    "sse_connection_rejected reason=shutting_down owner_id={} run_id={}"
                            + " active_global={}",
                    ownerId,
                    runId,
                    activeConnections.get());
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "sse_connection_limit_exceeded");
        }
        boolean[] userLimitExceeded = { false };
        activeConnectionsByOwner.compute(ownerId, (key, current) -> {
            int count = current != null ? current : 0;
            if (count >= maxConnectionsPerUser) {
                userLimitExceeded[0] = true;
                return current;
            }
            return count + 1;
        });
        if (userLimitExceeded[0]) {
            log.info(
                    "sse_connection_rejected reason=user_limit owner_id={} run_id={}"
                            + " active_global={} active_user={}",
                    ownerId,
                    runId,
                    activeConnections.get(),
                    activeConnectionCountForOwner(ownerId));
            throw new DomainException(
                    HttpStatus.TOO_MANY_REQUESTS, "sse_user_connection_limit_exceeded");
        }
        int globalAfter = activeConnections.incrementAndGet();
        if (globalAfter > maxConnections) {
            activeConnections.decrementAndGet();
            decrementOwnerCounter(ownerId);
            log.info(
                    "sse_connection_rejected reason=global_limit owner_id={} run_id={}"
                            + " active_global={} active_user={}",
                    ownerId,
                    runId,
                    activeConnections.get(),
                    activeConnectionCountForOwner(ownerId));
            throw new DomainException(
                    HttpStatus.SERVICE_UNAVAILABLE, "sse_connection_limit_exceeded");
        }
    }

    private void releaseConnectionPermit(String ownerId) {
        activeConnections.decrementAndGet();
        decrementOwnerCounter(ownerId);
    }

    private void decrementOwnerCounter(String ownerId) {
        activeConnectionsByOwner.computeIfPresent(
                ownerId, (key, current) -> current <= 1 ? null : current - 1);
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
        if (!isCursorWithinValidWindow(session.runId, parsed, meta)) {
            return false;
        }

        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null
                || (latest.getStatus() != null && latest.getStatus().isTerminalOrWaiting())
                || latest.effectiveEpoch(0L) != meta.executionEpoch()) {
            return false;
        }

        applyResumedSessionState(session, latest, meta, parsed.redisStreamId());
        sendResumedFrames(session, latest, meta);
        return true;
    }

    BatchResult processStreamBatch(
            SseSession session, List<MapRecord<String, Object, Object>> records)
            throws IOException {
        long batchBytes = 0L;
        boolean hitByteLimit = false;
        for (MapRecord<String, Object, Object> rec : records) {
            String entryId = rec.getId().getValue();
            Map<String, String> fields = toStringMap(rec.getValue());
            session.lastRedisId = entryId;
            batchBytes += estimateRecordBytes(fields);

            if (dispatchStreamRecord(
                    session, session.streamInstanceId, entryId, fields, true, Set.of(), false)) {
                return new BatchResult(true, false);
            }
            if (batchBytes >= maxBatchBytes) {
                hitByteLimit = true;
                break;
            }
        }
        boolean hasMore = hitByteLimit || records.size() >= readCount;
        return new BatchResult(false, hasMore);
    }

    Map<String, Object> buildSnapshotPayload(
            RunEntity run,
            String sessionId,
            String snapshotMode,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        SnapshotEvents events = loadSnapshotEvents(run.getId(), sessionId);
        Map<String, Object> payload = buildBaseSnapshotFields(
                run, snapshotMode, cacheComplete, incompleteReason, savedReasoningRounds, streamInstanceId);
        if (run.isSubagent()) {
            payload.put("assistant_message_id", null);
            payload.put("messages", List.of());
            payload.put("events", events.dtos());
            payload.put("messages_complete", true);
            payload.put("messages_before_sequence", null);
            payload.put("events_complete", events.complete());
            payload.put("events_after_sequence", events.afterSequence());
            payload.put(
                    "final_output_text",
                    subagentProjectionService != null
                            ? subagentProjectionService.resolveSubagentFinalOutputText(run)
                            : null);
            return payload;
        }
        SnapshotMessages messages = loadSnapshotMessages(run, sessionId);
        payload.put("assistant_message_id", messages.assistantMessageId());
        payload.put("messages", messages.dtos());
        payload.put("events", events.dtos());
        payload.put("messages_complete", messages.complete());
        payload.put("messages_before_sequence", messages.beforeSequence());
        payload.put("events_complete", events.complete());
        payload.put("events_after_sequence", events.afterSequence());
        payload.put("final_output_text", null);
        appendSubagentProjections(payload, run);
        return payload;
    }

    Map<String, Object> buildReconcileSnapshotPayload(
            RunEntity run,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        Map<String, Object> payload = buildBaseSnapshotFields(
                run, "reconcile", cacheComplete, incompleteReason, savedReasoningRounds, streamInstanceId);
        payload.put("assistant_message_id", null);
        payload.put("final_output_text", null);
        if (!run.isSubagent()) {
            appendSubagentProjections(payload, run);
        }
        return payload;
    }

    private void pumpSseEvents(
            SseEmitter emitter,
            ActiveSseHandle handle,
            Runnable terminate,
            String sessionId,
            String ownerId,
            String runId,
            String resumeCursor) {
        SseSession session = new SseSession(emitter, runId, sessionId, ownerId, 0L, 0L);
        PumpState state = new PumpState(System.currentTimeMillis() + maxConnectionDurationMs);

        try (Subscription subscription = notificationHub != null ? notificationHub.register(runId) : null) {
            handle.bind(subscription);
            if (handle.isClosed() || shuttingDown.get()) {
                emitter.complete();
                return;
            }
            if (!initializeSession(session, resumeCursor)) {
                return;
            }
            if (completeIfTerminal(session)) {
                return;
            }
            runEventLoop(session, state, subscription, handle);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException e) {
            handle.close();
            emitter.complete();
        } catch (Exception e) {
            if (handle.isClosed() || shuttingDown.get()) {
                return;
            }
            log.debug("sse_stream_ended run_id={} err={}", runId, e.getMessage());
            emitter.completeWithError(e);
        } finally {
            terminate.run();
        }
    }

    private boolean initializeSession(SseSession session, String resumeCursor) throws IOException {
        if (tryResumeFromCursor(session, resumeCursor)) {
            return true;
        }
        return bootstrapSession(session);
    }

    private boolean completeIfTerminal(SseSession session) {
        if (session.status == null || !session.status.isTerminalOrWaiting()) {
            return false;
        }
        eventPublisher.applyTerminalRetention(session.runId);
        session.emitter.complete();
        return true;
    }

    private void runEventLoop(
            SseSession session,
            PumpState state,
            @Nullable Subscription subscription,
            ActiveSseHandle handle)
            throws IOException, InterruptedException {
        while (!handle.isClosed() && !shuttingDown.get()) {
            if (isDeadlineReached(session, state, handle)) {
                return;
            }
            LoopAction redisAction = pollRedisStep(session, state, subscription, handle);
            if (redisAction == LoopAction.STOP) {
                return;
            }
            if (subscription != null && subscription.consumeEventPending()) {
                replayPersistedEvents(session, session.sessionId);
            }
            if (redisAction == LoopAction.CONTINUE_IMMEDIATELY) {
                continue;
            }
            if (handle.isClosed() || shuttingDown.get() || isDeadlineReached(session, state, handle)) {
                return;
            }
            if (!runPeriodicReconcile(session, state)) {
                return;
            }
            runPeriodicHeartbeat(session, state);
        }
    }

    private boolean isDeadlineReached(
            SseSession session, PumpState state, ActiveSseHandle handle) {
        if (System.currentTimeMillis() < state.deadlineMs) {
            return false;
        }
        if (handle.markTimeoutLogged()) {
            log.info("sse_connection_timeout run_id={} owner_id={}", session.runId, session.ownerId);
        }
        session.emitter.complete();
        return true;
    }

    private LoopAction pollRedisStep(
            SseSession session,
            PumpState state,
            @Nullable Subscription subscription,
            ActiveSseHandle handle)
            throws IOException, InterruptedException {
        if (redisTemplate == null) {
            notifyRedisUnavailableAndBackoff(session, state, subscription);
            return LoopAction.PROCEED;
        }
        try {
            String streamKey = RunStreamProtocol.streamKey(session.runId);
            Range<String> range = session.lastRedisId != null && !"0-0".equals(session.lastRedisId)
                    ? Range.rightUnbounded(Range.Bound.exclusive(session.lastRedisId))
                    : Range.unbounded();
            List<MapRecord<String, Object, Object>> records = redisTemplate
                    .opsForStream()
                    .range(streamKey, range, Limit.limit().count(readCount));
            state.redisUnavailableNotified = false;
            if (records == null || records.isEmpty()) {
                awaitNextNotification(handle, state, subscription);
                return LoopAction.PROCEED;
            }
            BatchResult result = processStreamBatch(session, records);
            if (result.needRebootstrap()) {
                if (!bootstrapSession(session) || completeIfTerminal(session)) {
                    return LoopAction.STOP;
                }
                state.lastReconcileAt = System.currentTimeMillis();
                return LoopAction.CONTINUE_IMMEDIATELY;
            }
            if (result.hasMore()) {
                return LoopAction.CONTINUE_IMMEDIATELY;
            }
            return LoopAction.PROCEED;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.warn("sse_redis_xrange_failed run_id={} err={}", session.runId, e.getMessage());
            notifyRedisUnavailableAndBackoff(session, state, subscription);
            return LoopAction.PROCEED;
        }
    }

    private void awaitNextNotification(
            ActiveSseHandle handle, PumpState state, @Nullable Subscription subscription)
            throws InterruptedException {
        if (handle.isClosed() || shuttingDown.get()) {
            return;
        }
        long remainingMs = state.deadlineMs - System.currentTimeMillis();
        if (remainingMs <= 0L) {
            return;
        }
        long waitMs = Math.min(readBlockMs, remainingMs);
        if (subscription != null) {
            subscription.await(waitMs);
        } else {
            Thread.sleep(waitMs);
        }
    }

    private void notifyRedisUnavailableAndBackoff(
            SseSession session, PumpState state, @Nullable Subscription subscription)
            throws IOException, InterruptedException {
        if (!state.redisUnavailableNotified) {
            sendSseFrame(session, "stream_interrupted", Map.of("reason", "redis_unavailable"), null);
            state.redisUnavailableNotified = true;
        }
        long remainingMs = state.deadlineMs - System.currentTimeMillis();
        if (remainingMs <= 0L) {
            return;
        }
        long sleepMs = Math.min(Math.min(reconcileIntervalMs, 2_000L), remainingMs);
        if (subscription != null) {
            subscription.await(sleepMs);
        } else {
            Thread.sleep(sleepMs);
        }
    }

    private boolean runPeriodicReconcile(SseSession session, PumpState state) throws IOException {
        long nowMs = System.currentTimeMillis();
        if (nowMs - state.lastReconcileAt < reconcileIntervalMs) {
            return true;
        }
        ReconcileOutcome outcome = reconcileWithDatabase(session);
        if (outcome == ReconcileOutcome.TERMINATED) {
            return false;
        }
        if (outcome == ReconcileOutcome.REBOOTSTRAP) {
            if (!bootstrapSession(session) || completeIfTerminal(session)) {
                return false;
            }
        }
        state.lastReconcileAt = nowMs;
        return true;
    }

    private void runPeriodicHeartbeat(SseSession session, PumpState state) throws IOException {
        long nowMs = System.currentTimeMillis();
        if (nowMs - state.lastHeartbeatAt >= heartbeatIntervalMs) {
            sendSseFrame(session, "heartbeat", Map.of("at", clock.instant().toString()), null);
            state.lastHeartbeatAt = nowMs;
        }
    }

    private boolean bootstrapSession(SseSession session) throws IOException {
        // 1. 先读取 Stream 元数据与尾部水位 H，再在短时只读查询中读取数据库权威快照
        StreamMeta meta = readStreamMeta(session.runId);
        String tailH = meta != null ? readTailStreamId(session.runId) : null;

        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            sendSseFrame(session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return false;
        }

        long dbEpoch = latest.effectiveEpoch(0L);
        long snapshotEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        Set<Integer> savedRoundSet = savedRounds != null ? new HashSet<>(savedRounds) : Set.of();

        boolean cacheComplete = isBootstrapCacheComplete(latest, meta, dbEpoch);
        String incompleteReason = resolveIncompleteReason(cacheComplete, meta);

        session.executionEpoch = dbEpoch;
        session.status = latest.getStatus();
        session.cursor = Math.max(session.cursor, snapshotEventSeq);
        session.lastSnapshotEventSeq = snapshotEventSeq;
        session.streamInstanceId = meta != null ? meta.streamInstanceId() : null;

        Map<String, Object> snapshotPayload = buildSnapshotPayload(
                latest,
                session.sessionId,
                "reset",
                cacheComplete,
                incompleteReason,
                savedRounds != null ? savedRounds : List.of(),
                session.streamInstanceId);
        sendSseFrame(session, "snapshot", snapshotPayload, null);

        if (session.status != null && session.status.isTerminalOrWaiting()) {
            return true;
        }

        boolean hasAssistantMessage = latest.isSubagent()
                ? snapshotPayload.get("final_output_text") != null
                : snapshotPayload.get("assistant_message_id") != null;
        if (shouldReplayBootstrapRange(cacheComplete, meta, tailH)) {
            replayRangeUntilWatermark(session, meta, tailH, savedRoundSet, hasAssistantMessage);
        }

        sendBootstrapCompleteFrame(session, cacheComplete, incompleteReason, meta, tailH);
        session.lastRedisId = tailH != null ? tailH : "0-0";
        return true;
    }

    private static boolean shouldReplayBootstrapRange(
            boolean cacheComplete, StreamMeta meta, String tailH) {
        return cacheComplete
                && meta != null
                && tailH != null
                && RunStreamProtocol.compareStreamIds(meta.epochStartId(), tailH) <= 0;
    }

    private void sendBootstrapCompleteFrame(
            SseSession session,
            boolean cacheComplete,
            String incompleteReason,
            StreamMeta meta,
            String tailH)
            throws IOException {
        String bootstrapCursor = cacheComplete && meta != null && tailH != null
                ? RunStreamProtocol.formatCursor(meta.streamInstanceId(), tailH)
                : null;
        sendSseFrame(
                session,
                "bootstrap_complete",
                new BootstrapCompletePayload(cacheComplete, incompleteReason, session.streamInstanceId),
                bootstrapCursor);
    }

    private ReconcileOutcome reconcileWithDatabase(SseSession session) throws IOException {
        RunEntity latest = runMapper.selectByIdSessionOwner(
                session.runId, session.sessionId, session.ownerId);
        if (latest == null) {
            sendSseFrame(session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
            session.emitter.complete();
            return ReconcileOutcome.TERMINATED;
        }
        long currentEpoch = latest.effectiveEpoch(0L);
        if (currentEpoch != session.executionEpoch) {
            return ReconcileOutcome.REBOOTSTRAP;
        }

        RunStatus currentStatus = latest.getStatus();
        long currentEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        if (currentStatus != null && currentStatus.isTerminalOrWaiting()) {
            emitReconcileSnapshot(session, latest, currentEpoch, currentStatus, currentEventSeq, true);
            return ReconcileOutcome.TERMINATED;
        }

        boolean statusChanged = !Objects.equals(currentStatus, session.status);
        boolean eventsAdvanced = currentEventSeq > session.lastSnapshotEventSeq;
        if (statusChanged || eventsAdvanced) {
            emitReconcileSnapshot(session, latest, currentEpoch, currentStatus, currentEventSeq, false);
        }
        return ReconcileOutcome.CONTINUE;
    }

    private boolean isCursorWithinValidWindow(String runId, ParsedCursor parsed, StreamMeta meta) {
        if (meta == null || !meta.complete() || !parsed.instanceId().equals(meta.streamInstanceId())) {
            return false;
        }
        String tailId = readTailStreamId(runId);
        if (tailId == null || meta.epochStartId() == null) {
            return false;
        }
        return RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), meta.epochStartId()) >= 0
                && RunStreamProtocol.compareStreamIds(parsed.redisStreamId(), tailId) <= 0;
    }

    private static void applyResumedSessionState(
            SseSession session, RunEntity latest, StreamMeta meta, String redisStreamId) {
        session.executionEpoch = meta.executionEpoch();
        session.status = latest.getStatus();
        session.streamInstanceId = meta.streamInstanceId();
        session.lastRedisId = redisStreamId;
        long latestEventSeq = latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
        session.cursor = latestEventSeq;
        session.lastSnapshotEventSeq = latestEventSeq;
    }

    private void sendResumedFrames(SseSession session, RunEntity latest, StreamMeta meta)
            throws IOException {
        sendSseFrame(
                session,
                "stream_resumed",
                new StreamResumedPayload(
                        meta.streamInstanceId(),
                        true,
                        latest.getStatus() != null ? latest.getStatus().value() : null),
                null);

        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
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
                        meta.streamInstanceId()),
                null);
    }

    private static boolean isBootstrapCacheComplete(RunEntity latest, StreamMeta meta, long dbEpoch) {
        if (RunStatus.QUEUED == latest.getStatus() && meta == null) {
            return true;
        }
        return meta != null
                && meta.complete()
                && meta.executionEpoch() == dbEpoch
                && meta.epochStartId() != null
                && !meta.epochStartId().isBlank()
                && meta.streamInstanceId() != null
                && !meta.streamInstanceId().isBlank();
    }

    private static String resolveIncompleteReason(boolean cacheComplete, StreamMeta meta) {
        if (cacheComplete) {
            return null;
        }
        if (meta != null && meta.incompleteReason() != null && !meta.incompleteReason().isBlank()) {
            return meta.incompleteReason();
        }
        return "cache_unavailable";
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
        Range<String> range = Range.closed(meta.epochStartId(), tailH);
        while (true) {
            List<MapRecord<String, Object, Object>> batch = redisTemplate.opsForStream()
                    .range(streamKey, range, Limit.limit().count(readCount));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            String lastId = replayBootstrapBatch(
                    session, meta.streamInstanceId(), batch, savedRoundSet, hasAssistantMessage);
            if (lastId == null || RunStreamProtocol.compareStreamIds(lastId, tailH) >= 0) {
                break;
            }
            range = Range.from(Range.Bound.exclusive(lastId)).to(Range.Bound.inclusive(tailH));
        }
    }

    private String replayBootstrapBatch(
            SseSession session,
            String instanceId,
            List<MapRecord<String, Object, Object>> batch,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        long batchBytes = 0L;
        String lastId = null;
        for (MapRecord<String, Object, Object> rec : batch) {
            String entryId = rec.getId().getValue();
            lastId = entryId;
            Map<String, String> fields = toStringMap(rec.getValue());
            batchBytes += estimateRecordBytes(fields);
            dispatchStreamRecord(
                    session, instanceId, entryId, fields, false, savedRoundSet, hasAssistantMessage);
            if (batchBytes >= maxBatchBytes) {
                break;
            }
        }
        return lastId;
    }

    private boolean dispatchStreamRecord(
            SseSession session,
            String instanceId,
            String entryId,
            Map<String, String> fields,
            boolean liveMode,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        String kind = fields.get("kind");
        if (RunStreamProtocol.KIND_EPOCH_STARTED.equals(kind)) {
            return liveMode && parseLongOr(fields.get("execution_epoch"), -1L) > session.executionEpoch;
        }
        long entryEpoch = parseLongOr(fields.get("execution_epoch"), -1L);
        if (liveMode && entryEpoch > session.executionEpoch) {
            return true;
        }
        if (entryEpoch != session.executionEpoch || (liveMode && session.status != RunStatus.RUNNING)) {
            return false;
        }
        emitDeltaIfEligible(
                session, instanceId, entryId, kind, fields, entryEpoch, savedRoundSet, hasAssistantMessage);
        return false;
    }

    private void emitDeltaIfEligible(
            SseSession session,
            String instanceId,
            String entryId,
            String kind,
            Map<String, String> fields,
            long entryEpoch,
            Set<Integer> savedRoundSet,
            boolean hasAssistantMessage)
            throws IOException {
        String text = fields.get("text");
        if (text == null || text.isEmpty()) {
            return;
        }
        int roundNo = (int) parseLongOr(fields.get("round_no"), 0L);
        long deltaSeq = parseLongOr(fields.get("delta_sequence"), 0L);
        String cursor = RunStreamProtocol.formatCursor(instanceId, entryId);
        if (RunStreamProtocol.KIND_TEXT_DELTA.equals(kind) && !hasAssistantMessage) {
            sendDeltaFrame(session, "text_delta", text, Math.max(1, roundNo), deltaSeq, cursor, entryEpoch);
        } else if (RunStreamProtocol.KIND_REASONING_DELTA.equals(kind)
                && roundNo > 0
                && !savedRoundSet.contains(roundNo)) {
            sendDeltaFrame(session, "reasoning_delta", text, roundNo, deltaSeq, cursor, entryEpoch);
        }
    }

    private void sendDeltaFrame(
            SseSession session,
            String eventName,
            String text,
            int roundNo,
            long deltaSeq,
            String cursor,
            long entryEpoch)
            throws IOException {
        sendSseFrame(
                session,
                eventName,
                Map.of("text", text, "round_no", roundNo, "delta_sequence", deltaSeq),
                cursor,
                entryEpoch);
    }

    private void emitReconcileSnapshot(
            SseSession session,
            RunEntity latest,
            long currentEpoch,
            RunStatus currentStatus,
            long currentEventSeq,
            boolean terminal)
            throws IOException {
        session.status = currentStatus;
        session.lastSnapshotEventSeq = currentEventSeq;
        replayPersistedEvents(session, session.sessionId);
        StreamMeta meta = readStreamMeta(session.runId);
        List<Integer> savedRounds = runReasoningMapper.listRoundNumbers(session.runId);
        List<Integer> safeRounds = savedRounds != null ? savedRounds : List.of();
        boolean cacheComplete = meta != null && meta.complete() && meta.executionEpoch() == currentEpoch;
        String incompleteReason = meta != null ? meta.incompleteReason() : null;
        Map<String, Object> payload = terminal
                ? buildSnapshotPayload(
                        latest, session.sessionId, "reconcile",
                        cacheComplete, incompleteReason, safeRounds, session.streamInstanceId)
                : buildReconcileSnapshotPayload(
                        latest, cacheComplete, incompleteReason, safeRounds, session.streamInstanceId);
        sendSseFrame(session, "snapshot", payload, null);
        if (terminal) {
            eventPublisher.applyTerminalRetention(session.runId);
            session.emitter.complete();
        }
    }

    private void replayPersistedEvents(SseSession session, String sessionId) throws IOException {
        while (true) {
            List<RunEventEntity> events = runEventMapper.listAfterSequence(
                    session.runId, sessionId, session.cursor, 100);
            if (events.isEmpty()) {
                break;
            }
            for (RunEventEntity ev : events) {
                RunEventResponse eventDto = RunEventResponse.fromEntity(ev);
                sendSseFrame(session, "run_event", Map.of("event", eventDto), null);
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
            Map<Object, Object> raw = redisTemplate.opsForHash().entries(RunStreamProtocol.metaKey(runId));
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
            List<MapRecord<String, Object, Object>> tail = redisTemplate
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

    private void sendSseFrame(SseSession session, String eventName, Object payload, String eventId)
            throws IOException {
        sendSseFrame(session, eventName, payload, eventId, session.executionEpoch);
    }

    private void sendSseFrame(
            SseSession session, String eventName, Object payload, String eventId, long executionEpoch)
            throws IOException {
        Map<String, Object> frame = Map.of(
                "run_id", session.runId,
                "execution_epoch", executionEpoch,
                "stream_sequence", session.streamSequence++,
                "payload", payload != null ? payload : Map.of());
        String json = objectMapper.writeValueAsString(frame);
        SseEmitter.SseEventBuilder builder = SseEmitter.event().name(eventName).data(json);
        if (eventId != null) {
            builder.id(eventId);
        }
        session.emitter.send(builder);
    }

    private SnapshotMessages loadSnapshotMessages(RunEntity run, String sessionId) {
        RunService.PageSlice<ConversationMessageEntity> slice = RunService.slicePage(
                conversationMessageMapper.listMainRunMessages(sessionId, null, SNAPSHOT_MESSAGE_LIMIT + 1),
                SNAPSHOT_MESSAGE_LIMIT);
        boolean messagesComplete = !slice.hasMore();
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(slice.page());
        Collections.reverse(ascMessages);

        Long beforeSeq = !messagesComplete && !ascMessages.isEmpty()
                ? ascMessages.get(0).getSequence()
                : null;
        ensureExpectedAssistantVisible(ascMessages, run, sessionId);

        List<SnapshotMessageDto> messageDtos = new ArrayList<>(ascMessages.size());
        String assistantMessageId = null;
        for (ConversationMessageEntity msg : ascMessages) {
            messageDtos.add(toMessageDto(msg));
            if (msg.getRole() == ConversationMessageRole.ASSISTANT && run.getId().equals(msg.getRunId())) {
                assistantMessageId = msg.getId();
            }
        }
        return new SnapshotMessages(messageDtos, assistantMessageId, messagesComplete, beforeSeq);
    }

    private void ensureExpectedAssistantVisible(
            List<ConversationMessageEntity> ascMessages, RunEntity run, String sessionId) {
        String expectedAssistantId = run.getResponseMessageId();
        boolean hasExpectedAssistant = expectedAssistantId == null
                || ascMessages.stream().anyMatch(m -> expectedAssistantId.equals(m.getId()));
        if (hasExpectedAssistant) {
            return;
        }
        ConversationMessageEntity targetMsg = conversationMessageMapper.selectById(expectedAssistantId);
        if (targetMsg != null && sessionId.equals(targetMsg.getSessionId())) {
            ascMessages.add(targetMsg);
        }
    }

    private static SnapshotMessageDto toMessageDto(ConversationMessageEntity msg) {
        return new SnapshotMessageDto(
                msg.getId(),
                msg.getSessionId(),
                msg.getRole() != null ? msg.getRole().value() : null,
                msg.getStatus() != null ? msg.getStatus().value() : null,
                msg.getSequence() != null ? msg.getSequence() : 0L,
                MessageModels.extractText(msg.getParts()),
                MessageModels.projectParts(msg.getParts()),
                msg.getHasReasoning(),
                msg.getReplyToMessageId(),
                msg.getRunId(),
                msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : null,
                msg.getCompletedAt() != null ? msg.getCompletedAt().toString() : null);
    }

    private SnapshotEvents loadSnapshotEvents(String runId, String sessionId) {
        RunService.PageSlice<RunEventEntity> slice = RunService.slicePage(
                runEventMapper.listAfterSequence(runId, sessionId, 0L, SNAPSHOT_EVENT_LIMIT + 1),
                SNAPSHOT_EVENT_LIMIT);
        boolean eventsComplete = !slice.hasMore();
        Long eventsAfterSequence = !eventsComplete && !slice.page().isEmpty()
                ? slice.page().getLast().getSequence()
                : null;
        List<RunEventResponse> eventDtos = slice.page().stream().map(RunEventResponse::fromEntity).toList();
        return new SnapshotEvents(eventDtos, eventsComplete, eventsAfterSequence);
    }

    private Map<String, Object> buildBaseSnapshotFields(
            RunEntity run,
            String snapshotMode,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("snapshot_mode", snapshotMode);
        payload.put("cache_complete", cacheComplete);
        payload.put("incomplete_reason", incompleteReason);
        payload.put("stream_instance_id", streamInstanceId);
        payload.put("saved_reasoning_rounds", savedReasoningRounds);
        payload.put("status", run.getStatus() != null ? run.getStatus().value() : null);
        payload.put("event_sequence", run.getEventSequence() != null ? run.getEventSequence() : 0L);
        payload.put("response_message_id", null);
        payload.put("has_reasoning", run.getHasReasoning());
        return payload;
    }

    private void appendSubagentProjections(Map<String, Object> payload, RunEntity run) {
        SubagentProjectionBundle subagentBundle = subagentProjectionService.projectForParentRun(run);
        payload.put("subagent_tasks", subagentBundle.subagentTasks());
        payload.put("pending_subagent_inputs", subagentBundle.pendingSubagentInputs());
        payload.put("pending_subagent_approvals", subagentBundle.pendingSubagentApprovals());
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

    private static final class ActiveSseHandle {
        final SseEmitter emitter;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean timeoutLogged = new AtomicBoolean(false);
        volatile Subscription subscription;

        ActiveSseHandle(SseEmitter emitter) {
            this.emitter = emitter;
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean markTimeoutLogged() {
            return timeoutLogged.compareAndSet(false, true);
        }

        void bind(@Nullable Subscription subscription) {
            this.subscription = subscription;
            if (closed.get() && subscription != null) {
                subscription.wake();
            }
        }

        void close() {
            closed.set(true);
            Subscription sub = this.subscription;
            if (sub != null) {
                sub.wake();
            }
        }
    }

    private static final class PumpState {
        final long deadlineMs;
        boolean redisUnavailableNotified;
        long lastHeartbeatAt = System.currentTimeMillis();
        long lastReconcileAt = System.currentTimeMillis();

        PumpState(long deadlineMs) {
            this.deadlineMs = deadlineMs;
        }
    }

    static final class SseSession {
        final SseEmitter emitter;
        final String runId;
        final String sessionId;
        final String ownerId;
        long executionEpoch;
        long streamSequence;
        long cursor;
        long lastSnapshotEventSeq;
        RunStatus status;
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
