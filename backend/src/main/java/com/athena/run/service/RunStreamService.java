package com.athena.run.service;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Run SSE 流式推流与 Redis Pub/Sub 实时订阅服务。
 */
@Service
public class RunStreamService {

    private static final Logger log = LoggerFactory.getLogger(RunStreamService.class);
    private static final long SSE_HEARTBEAT_INTERVAL_MS = 10_000L;
    private static final long SSE_DB_POLL_INTERVAL_MS = 300L;

    private static final Set<String> TERMINAL_OR_WAITING_STATUSES = Set.of(
            RunModels.STATUS_COMPLETED,
            RunModels.STATUS_FAILED,
            RunModels.STATUS_CANCELLED,
            RunModels.STATUS_WAITING_FOR_INPUT,
            RunModels.STATUS_WAITING_FOR_APPROVAL);

    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final RedisMessageListenerContainer redisListenerContainer;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SubagentProjectionService subagentProjectionService;

    @Autowired
    public RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ConversationMessageMapper conversationMessageMapper,
            ObjectProvider<RedisMessageListenerContainer> redisListenerContainerProvider,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService) {
        this(
                runMapper,
                runEventMapper,
                conversationMessageMapper,
                redisListenerContainerProvider.getIfAvailable(),
                objectMapper,
                clock,
                subagentProjectionService);
    }

    RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ConversationMessageMapper conversationMessageMapper,
            RedisMessageListenerContainer redisListenerContainer,
            ObjectMapper objectMapper,
            Clock clock,
            SubagentProjectionService subagentProjectionService) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.redisListenerContainer = redisListenerContainer;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.subagentProjectionService = subagentProjectionService;
    }

    /**
     * SSE 流式订阅 Run 事件：先从 afterSeq 补放历史 run_events，再通过 Redis Pub/Sub（无 Redis 时轮询 DB）推流。
     */
    public SseEmitter streamRun(String sessionId, String ownerId, String runId, long afterSeq) {
        RunEntity run = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
        if (run == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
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

        // 使用虚拟线程独立泵送单个 SSE 连接，避免阻塞 Servlet 容器工作线程
        Thread.ofVirtual()
                .name("athena-sse-", 0)
                .start(
                        () ->
                                pumpSseEvents(
                                        emitter, closed, sessionId, ownerId, runId, afterSeq));
        return emitter;
    }

    private void pumpSseEvents(
            SseEmitter emitter,
            AtomicBoolean closed,
            String sessionId,
            String ownerId,
            String runId,
            long initialAfterSeq) {
        SseSession session =
                new SseSession(emitter, runId, sessionId, ownerId, 0L, Math.max(0L, initialAfterSeq));
        MessageListener pubsubListener = null;
        ChannelTopic pubsubTopic = null;
        BlockingQueue<String> pubsubQueue = new LinkedBlockingQueue<>();

        try {
            // 1. 复用全局共享单例 RedisMessageListenerContainer，仅按需动态注册当前 Run Topic 监听器，再读取权威快照防漏事件
            if (redisListenerContainer != null && redisListenerContainer.isRunning()) {
                try {
                    pubsubTopic = new ChannelTopic(RunEventPublisher.channelForRun(runId));
                    pubsubListener =
                            (msg, pattern) ->
                                    pubsubQueue.offer(
                                            new String(msg.getBody(), StandardCharsets.UTF_8));
                    redisListenerContainer.addMessageListener(pubsubListener, pubsubTopic);
                } catch (Exception e) {
                    log.warn("sse_redis_subscribe_failed run_id={} fallback_to_db_poll", runId);
                    pubsubListener = null;
                    pubsubTopic = null;
                }
            }

            // 2. 首帧必须下发权威 snapshot（前端凭此初始化或直接优雅收敛终态/等待态）
            RunEntity latest = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
            if (latest == null) {
                sendSseFrame(session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
                emitter.complete();
                return;
            }
            session.executionEpoch = executionEpochOf(latest);
            session.status = latest.getStatus();
            sendSseFrame(session, "snapshot", buildSnapshotPayload(latest, sessionId), null);
            long snapshotEventSeq =
                    latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
            if (snapshotEventSeq > session.cursor) {
                session.cursor = snapshotEventSeq;
            }
            session.lastSnapshotEventSeq = snapshotEventSeq;

            // 若建连时已处于终态或人工等待态，首帧 snapshot 已完成状态同步，直接优雅关闭
            if (TERMINAL_OR_WAITING_STATUSES.contains(session.status)) {
                emitter.complete();
                return;
            }

            // 3. 实时推送 text_delta / reasoning_delta / run_event / heartbeat，并在状态变更或进入终态/等待态时下发权威 snapshot
            long lastHeartbeatAt = System.currentTimeMillis();
            boolean firstIteration = true;
            while (!closed.get()) {
                if (firstIteration) {
                    firstIteration = false;
                } else {
                    // 排空队列中的 Redis 批次前先刷新数据库权威状态，确保旧代次增量按最新快照判定
                    latest = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
                    if (latest == null) {
                        sendSseFrame(
                                session, "stream_interrupted", Map.of("reason", "stream_gap"), null);
                        emitter.complete();
                        return;
                    }
                    long currentEpoch = executionEpochOf(latest);
                    String currentStatus = latest.getStatus();
                    long currentEventSeq =
                            latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
                    boolean epochChanged = currentEpoch != session.executionEpoch;
                    boolean statusChanged = !Objects.equals(currentStatus, session.status);
                    boolean waitingSubagentsUpdated =
                            RunModels.STATUS_WAITING_FOR_SUBAGENTS.equals(currentStatus)
                                    && currentEventSeq > session.lastSnapshotEventSeq;
                    if (TERMINAL_OR_WAITING_STATUSES.contains(currentStatus)) {
                        session.executionEpoch = currentEpoch;
                        session.status = currentStatus;
                        session.lastSnapshotEventSeq = currentEventSeq;
                        replayPersistedEvents(session, sessionId);
                        sendSseFrame(
                                session, "snapshot", buildSnapshotPayload(latest, sessionId), null);
                        emitter.complete();
                        return;
                    }
                    if (epochChanged || statusChanged || waitingSubagentsUpdated) {
                        session.executionEpoch = currentEpoch;
                        session.status = currentStatus;
                        if (currentEventSeq > session.cursor) {
                            session.cursor = currentEventSeq;
                        }
                        session.lastSnapshotEventSeq = currentEventSeq;
                        sendSseFrame(
                                session, "snapshot", buildSnapshotPayload(latest, sessionId), null);
                    }
                }

                if (pubsubListener != null) {
                    for (String rawMsg =
                                    pubsubQueue.poll(
                                            SSE_DB_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                            rawMsg != null;
                            rawMsg = pubsubQueue.poll()) {
                        handlePubSubMessage(session, rawMsg);
                    }
                } else {
                    Thread.sleep(SSE_DB_POLL_INTERVAL_MS);
                    replayPersistedEvents(session, sessionId);
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastHeartbeatAt >= SSE_HEARTBEAT_INTERVAL_MS) {
                    sendSseFrame(session, "heartbeat", Map.of("at", clock.instant().toString()), null);
                    lastHeartbeatAt = nowMs;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException e) {
            // 客户端断开连接
            closed.set(true);
            emitter.complete();
        } catch (Exception e) {
            log.debug("sse_stream_ended run_id={} err={}", runId, e.getMessage());
            emitter.completeWithError(e);
        } finally {
            // 仅解绑本次 SSE 连接注册的监听器，切勿 stop/destroy 共享容器
            if (redisListenerContainer != null && pubsubListener != null && pubsubTopic != null) {
                try {
                    redisListenerContainer.removeMessageListener(pubsubListener, pubsubTopic);
                } catch (Exception ignored) {
                    // 忽略解绑异常
                }
            }
        }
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
                        String.valueOf(ev.getSequence()));
                session.cursor = ev.getSequence();
            }
            if (events.size() < 100) {
                break;
            }
        }
    }

    void handlePubSubMessage(SseSession session, String rawJson) throws IOException {
        Map<?, ?> envelope = objectMapper.readValue(rawJson, Map.class);
        boolean ephemeral = Boolean.TRUE.equals(envelope.get("ephemeral"));
        String type = String.valueOf(envelope.get("type"));
        if (ephemeral) {
            if (!(envelope.get("execution_epoch") instanceof Number eventEpochNumber)) {
                return;
            }
            long eventEpoch = eventEpochNumber.longValue();
            if (eventEpoch < session.executionEpoch) {
                return;
            }
            if (eventEpoch > session.executionEpoch) {
                if (session.sessionId == null || session.ownerId == null) {
                    return;
                }
                RunEntity latest =
                        runMapper.selectByIdSessionOwner(
                                session.runId, session.sessionId, session.ownerId);
                if (latest == null
                        || executionEpochOf(latest) != eventEpoch
                        || !RunModels.STATUS_RUNNING.equals(latest.getStatus())) {
                    return;
                }
                session.executionEpoch = eventEpoch;
                session.status = latest.getStatus();
                long latestEventSeq =
                        latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
                if (latestEventSeq > session.cursor) {
                    session.cursor = latestEventSeq;
                }
                session.lastSnapshotEventSeq = latestEventSeq;
                sendSseFrame(session, "snapshot", buildSnapshotPayload(latest, session.sessionId), null);
            }
            if (!RunModels.STATUS_RUNNING.equals(session.status)) {
                return;
            }
            if (("text_delta".equals(type) || "reasoning_delta".equals(type))
                    && envelope.get("payload") instanceof Map<?, ?> p
                    && p.get("text") instanceof String text
                    && !text.isEmpty()) {
                if ("text_delta".equals(type)) {
                    sendSseFrame(session, type, Map.of("text", text), null, eventEpoch);
                } else if (p.get("round_no") instanceof Number round && round.intValue() > 0) {
                    sendSseFrame(session, type, Map.of("text", text, "round_no", round.intValue()),
                            null, eventEpoch);
                }
            }
            return;
        }
        long seq =
                envelope.get("sequence") instanceof Number n ? n.longValue() : session.cursor;
        if (seq <= session.cursor) {
            return;
        }
        Map<String, Object> eventMap = new LinkedHashMap<>();
        eventMap.put("id", envelope.get("id"));
        eventMap.put("run_id", envelope.get("run_id"));
        eventMap.put("sequence", seq);
        eventMap.put("type", type);
        eventMap.put("payload", envelope.get("payload") != null ? envelope.get("payload") : Map.of());
        eventMap.put("created_at", envelope.get("created_at"));
        sendSseFrame(session, "run_event", Map.of("event", eventMap), String.valueOf(seq));
        session.cursor = seq;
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

        SseSession(SseEmitter emitter, String runId, long executionEpoch, long cursor) {
            this(emitter, runId, null, null, executionEpoch, cursor);
        }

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

    Map<String, Object> buildSnapshotPayload(RunEntity run, String sessionId) {
        List<ConversationMessageEntity> descMessages =
                conversationMessageMapper.listMainRunMessages(sessionId, null, 200);
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(descMessages);
        Collections.reverse(ascMessages);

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
                runEventMapper.listAfterSequence(run.getId(), sessionId, 0L, 500);
        List<RunEventResponse> eventDtos =
                rawEvents.stream().map(RunEventResponse::fromEntity).toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", run.getStatus());
        payload.put("event_sequence", run.getEventSequence() != null ? run.getEventSequence() : 0L);
        payload.put("report_message_id", null);
        payload.put("assistant_message_id", assistantMessageId);
        payload.put("messages", messageDtos);
        payload.put("has_reasoning", run.getHasReasoning());
        payload.put("events", eventDtos);
        payload.put("messages_complete", true);
        payload.put("events_complete", true);
        SubagentProjectionBundle subagentBundle =
                subagentProjectionService.projectForParentRun(run);
        payload.put("subagent_tasks", subagentBundle.subagentTasks());
        payload.put("pending_subagent_inputs", subagentBundle.pendingSubagentInputs());
        payload.put("pending_subagent_approvals", subagentBundle.pendingSubagentApprovals());
        return payload;
    }

    private static long executionEpochOf(RunEntity run) {
        return run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 0L;
    }
}
