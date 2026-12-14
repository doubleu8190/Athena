package com.athena.run.service;

import com.athena.config.RedisStreamConfig.BlockingRedisConnectionProvider;
import com.athena.config.properties.RunStreamProperties;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunReasoningMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunStreamReplaySupport.ReconcileOutcome;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.stream.ByteRecord;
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

    private static final Set<RunStatus> TERMINAL_OR_WAITING_STATUSES = Set.of(
            RunModels.STATUS_COMPLETED,
            RunModels.STATUS_FAILED,
            RunModels.STATUS_CANCELLED,
            RunModels.STATUS_WAITING_FOR_INPUT,
            RunModels.STATUS_WAITING_FOR_APPROVAL);

    private final RunMapper runMapper;
    private final StringRedisTemplate redisTemplate;
    private final BlockingRedisConnectionProvider blockingConnectionProvider;
    private final RunEventPublisher eventPublisher;
    private final Clock clock;
    private final RunSnapshotService runSnapshotService;
    private final RunStreamSnapshotSupport snapshotSupport;
    private final RunStreamReplaySupport replaySupport;
    private final long reconcileIntervalMs;
    private final long heartbeatIntervalMs;
    private final long readBlockMs;
    private final int readCount;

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
            RunStreamProperties streamProperties,
            RunSnapshotService runSnapshotService) {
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
                streamProperties,
                runSnapshotService);
    }

    public RunStreamService(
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
            RunStreamProperties streamProperties,
            RunSnapshotService runSnapshotService) {
        this.runMapper = runMapper;
        this.redisTemplate = redisTemplate;
        this.blockingConnectionProvider = blockingConnectionProvider;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
        this.runSnapshotService = runSnapshotService;
        RunStreamProperties props = streamProperties != null ? streamProperties : new RunStreamProperties();
        this.reconcileIntervalMs = Math.max(50L, props.getReconcileIntervalMs());
        this.heartbeatIntervalMs = Math.max(50L, props.getHeartbeatIntervalMs());
        this.readBlockMs = Math.max(100L, props.getReadBlockMs());
        this.readCount = Math.max(1, props.getReadCount());
        long maxBatchBytes = Math.max(4096L, props.getMaxBatchBytes());
        this.snapshotSupport = new RunStreamSnapshotSupport(
                runEventMapper,
                conversationMessageMapper,
                redisTemplate,
                objectMapper,
                subagentProjectionService);
        this.replaySupport = new RunStreamReplaySupport(
                runMapper,
                runReasoningMapper,
                redisTemplate,
                eventPublisher,
                this.snapshotSupport,
                this.readCount,
                maxBatchBytes);
    }

    static boolean isTerminalOrWaiting(RunStatus status) {
        return status != null && TERMINAL_OR_WAITING_STATUSES.contains(status);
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
        runSnapshotService.hydrate(run);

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
                        () -> pumpSseEvents(
                                emitter, closed, sessionId, ownerId, runId, resumeCursor));
        return emitter;
    }

    boolean tryResumeFromCursor(SseSession session, String resumeCursor) throws IOException {
        return replaySupport.tryResumeFromCursor(session, resumeCursor);
    }

    boolean processXReadBatch(SseSession session, List<ByteRecord> records) throws IOException {
        return replaySupport.processXReadBatch(session, records);
    }

    Map<String, Object> buildSnapshotPayload(
            RunEntity run,
            String sessionId,
            String snapshotMode,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        return snapshotSupport.buildSnapshotPayload(
                run,
                sessionId,
                snapshotMode,
                cacheComplete,
                incompleteReason,
                savedReasoningRounds,
                streamInstanceId);
    }

    Map<String, Object> buildReconcileSnapshotPayload(
            RunEntity run,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        return snapshotSupport.buildReconcileSnapshotPayload(
                run, cacheComplete, incompleteReason, savedReasoningRounds, streamInstanceId);
    }

    private void pumpSseEvents(
            SseEmitter emitter,
            AtomicBoolean closed,
            String sessionId,
            String ownerId,
            String runId,
            String resumeCursor) {
        SseSession session = new SseSession(emitter, runId, sessionId, ownerId, 0L, 0L);
        PumpState state = new PumpState();

        try {
            if (!initializeSession(session, resumeCursor)) {
                return;
            }
            if (completeIfTerminal(session)) {
                return;
            }
            runEventLoop(session, closed, state);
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
            closeQuietly(state.blockingConn);
        }
    }

    private boolean initializeSession(SseSession session, String resumeCursor) throws IOException {
        if (replaySupport.tryResumeFromCursor(session, resumeCursor)) {
            return true;
        }
        return replaySupport.bootstrapSession(session);
    }

    private boolean completeIfTerminal(SseSession session) {
        if (!isTerminalOrWaiting(session.status)) {
            return false;
        }
        eventPublisher.applyTerminalRetention(session.runId);
        session.emitter.complete();
        return true;
    }

    private void runEventLoop(SseSession session, AtomicBoolean closed, PumpState state)
            throws IOException, InterruptedException {
        while (!closed.get()) {
            LoopAction redisAction = pollRedisStep(session, state);
            if (redisAction == LoopAction.STOP) {
                return;
            }
            if (redisAction == LoopAction.CONTINUE_IMMEDIATELY) {
                continue;
            }
            if (!runPeriodicReconcile(session, state)) {
                return;
            }
            runPeriodicHeartbeat(session, state);
        }
    }

    @SuppressWarnings("unchecked")
    private LoopAction pollRedisStep(SseSession session, PumpState state)
            throws IOException, InterruptedException {
        if (redisTemplate == null || blockingConnectionProvider == null) {
            notifyRedisUnavailableAndBackoff(session, state);
            return LoopAction.PROCEED;
        }
        try {
            if (state.blockingConn == null) {
                state.blockingConn = blockingConnectionProvider.getConnection();
            }
            byte[] streamKeyBytes = RunStreamProtocol.streamKey(session.runId).getBytes(StandardCharsets.UTF_8);
            String readFrom = session.lastRedisId != null ? session.lastRedisId : "0-0";
            List<ByteRecord> records = state.blockingConn
                    .streamCommands()
                    .xRead(
                            StreamReadOptions.empty()
                                    .count(readCount)
                                    .block(Duration.ofMillis(readBlockMs)),
                            StreamOffset.create(streamKeyBytes, ReadOffset.from(readFrom)));
            state.redisUnavailableNotified = false;
            if (records == null || records.isEmpty()) {
                return LoopAction.PROCEED;
            }
            boolean needRebootstrap = replaySupport.processXReadBatch(session, records);
            if (!needRebootstrap) {
                return LoopAction.PROCEED;
            }
            if (!replaySupport.bootstrapSession(session) || completeIfTerminal(session)) {
                return LoopAction.STOP;
            }
            state.lastReconcileAt = System.currentTimeMillis();
            return LoopAction.CONTINUE_IMMEDIATELY;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            log.warn("sse_redis_xread_failed run_id={} err={}", session.runId, e.getMessage());
            closeQuietly(state.blockingConn);
            state.blockingConn = null;
            notifyRedisUnavailableAndBackoff(session, state);
            return LoopAction.PROCEED;
        }
    }

    private void notifyRedisUnavailableAndBackoff(SseSession session, PumpState state)
            throws IOException, InterruptedException {
        if (!state.redisUnavailableNotified) {
            snapshotSupport.sendSseFrame(
                    session, "stream_interrupted", Map.of("reason", "redis_unavailable"), null);
            state.redisUnavailableNotified = true;
        }
        Thread.sleep(Math.min(reconcileIntervalMs, 2_000L));
    }

    private boolean runPeriodicReconcile(SseSession session, PumpState state) throws IOException {
        long nowMs = System.currentTimeMillis();
        if (nowMs - state.lastReconcileAt < reconcileIntervalMs) {
            return true;
        }
        ReconcileOutcome outcome = replaySupport.reconcileWithDatabase(session);
        if (outcome == ReconcileOutcome.TERMINATED) {
            return false;
        }
        if (outcome == ReconcileOutcome.REBOOTSTRAP) {
            if (!replaySupport.bootstrapSession(session) || completeIfTerminal(session)) {
                return false;
            }
        }
        state.lastReconcileAt = nowMs;
        return true;
    }

    private void runPeriodicHeartbeat(SseSession session, PumpState state) throws IOException {
        long nowMs = System.currentTimeMillis();
        if (nowMs - state.lastHeartbeatAt >= heartbeatIntervalMs) {
            snapshotSupport.sendSseFrame(
                    session, "heartbeat", Map.of("at", clock.instant().toString()), null);
            state.lastHeartbeatAt = nowMs;
        }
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

    private enum LoopAction {
        PROCEED,
        CONTINUE_IMMEDIATELY,
        STOP
    }

    private static final class PumpState {
        RedisConnection blockingConn;
        boolean redisUnavailableNotified;
        long lastHeartbeatAt = System.currentTimeMillis();
        long lastReconcileAt = System.currentTimeMillis();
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
