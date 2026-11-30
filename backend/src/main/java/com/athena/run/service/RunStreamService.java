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
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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

    @Autowired
    public RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ConversationMessageMapper conversationMessageMapper,
            ObjectProvider<RedisMessageListenerContainer> redisListenerContainerProvider,
            ObjectMapper objectMapper,
            Clock clock) {
        this(
                runMapper,
                runEventMapper,
                conversationMessageMapper,
                redisListenerContainerProvider.getIfAvailable(),
                objectMapper,
                clock);
    }

    RunStreamService(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ConversationMessageMapper conversationMessageMapper,
            RedisMessageListenerContainer redisListenerContainer,
            ObjectMapper objectMapper,
            Clock clock) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.redisListenerContainer = redisListenerContainer;
        this.objectMapper = objectMapper;
        this.clock = clock;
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
        long cursor = Math.max(0L, initialAfterSeq);
        AtomicLong streamSequence = new AtomicLong(0L);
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
                sendSseFrame(
                        emitter,
                        "stream_interrupted",
                        runId,
                        0L,
                        streamSequence.getAndIncrement(),
                        Map.of("reason", "stream_gap"),
                        null);
                emitter.complete();
                return;
            }
            long executionEpoch = executionEpochOf(latest);
            String lastStatus = latest.getStatus();
            sendSseFrame(
                    emitter,
                    "snapshot",
                    runId,
                    executionEpoch,
                    streamSequence.getAndIncrement(),
                    buildSnapshotPayload(latest, sessionId),
                    null);
            long snapshotEventSeq =
                    latest.getEventSequence() != null ? latest.getEventSequence() : 0L;
            if (snapshotEventSeq > cursor) {
                cursor = snapshotEventSeq;
            }

            // 若建连时已处于终态或人工等待态，首帧 snapshot 已完成状态同步，直接优雅关闭
            if (TERMINAL_OR_WAITING_STATUSES.contains(lastStatus)) {
                emitter.complete();
                return;
            }

            // 3. 实时推送 text_delta / run_event / heartbeat，并在状态变更或进入终态/等待态时下发权威 snapshot
            long lastHeartbeatAt = System.currentTimeMillis();
            while (!closed.get()) {
                if (pubsubListener != null) {
                    String rawMsg =
                            pubsubQueue.poll(SSE_DB_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    if (rawMsg != null) {
                        cursor =
                                handlePubSubMessage(
                                        emitter,
                                        rawMsg,
                                        runId,
                                        executionEpoch,
                                        streamSequence,
                                        cursor);
                        while ((rawMsg = pubsubQueue.poll()) != null) {
                            cursor =
                                    handlePubSubMessage(
                                            emitter,
                                            rawMsg,
                                            runId,
                                            executionEpoch,
                                            streamSequence,
                                            cursor);
                        }
                    }
                } else {
                    Thread.sleep(SSE_DB_POLL_INTERVAL_MS);
                    cursor =
                            replayPersistedEvents(
                                    emitter,
                                    sessionId,
                                    runId,
                                    executionEpoch,
                                    streamSequence,
                                    cursor);
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - lastHeartbeatAt >= SSE_HEARTBEAT_INTERVAL_MS) {
                    sendSseFrame(
                            emitter,
                            "heartbeat",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("at", clock.instant().toString()),
                            null);
                    lastHeartbeatAt = nowMs;
                }

                latest = runMapper.selectByIdSessionOwner(runId, sessionId, ownerId);
                if (latest == null) {
                    sendSseFrame(
                            emitter,
                            "stream_interrupted",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("reason", "stream_gap"),
                            null);
                    emitter.complete();
                    return;
                }
                executionEpoch = executionEpochOf(latest);
                String currentStatus = latest.getStatus();
                if (TERMINAL_OR_WAITING_STATUSES.contains(currentStatus)) {
                    // 终态/等待态退出前先补放未发出的持久事件，再发送终态权威 snapshot，最后优雅关闭
                    cursor =
                            replayPersistedEvents(
                                    emitter,
                                    sessionId,
                                    runId,
                                    executionEpoch,
                                    streamSequence,
                                    cursor);
                    sendSseFrame(
                            emitter,
                            "snapshot",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            buildSnapshotPayload(latest, sessionId),
                            null);
                    emitter.complete();
                    return;
                }
                if (!currentStatus.equals(lastStatus)) {
                    lastStatus = currentStatus;
                    sendSseFrame(
                            emitter,
                            "snapshot",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            buildSnapshotPayload(latest, sessionId),
                            null);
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

    private long replayPersistedEvents(
            SseEmitter emitter,
            String sessionId,
            String runId,
            long executionEpoch,
            AtomicLong streamSequence,
            long cursor)
            throws IOException {
        long current = cursor;
        while (true) {
            List<RunEventEntity> events =
                    runEventMapper.listAfterSequence(runId, sessionId, current, 100);
            if (events.isEmpty()) {
                break;
            }
            for (RunEventEntity ev : events) {
                RunEventResponse eventDto = RunEventResponse.fromEntity(ev);
                sendSseFrame(
                        emitter,
                        "run_event",
                        runId,
                        executionEpoch,
                        streamSequence.getAndIncrement(),
                        Map.of("event", eventDto),
                        String.valueOf(ev.getSequence()));
                current = ev.getSequence();
            }
            if (events.size() < 100) {
                break;
            }
        }
        return current;
    }

    private long handlePubSubMessage(
            SseEmitter emitter,
            String rawJson,
            String runId,
            long executionEpoch,
            AtomicLong streamSequence,
            long cursor)
            throws IOException {
        Map<?, ?> envelope = objectMapper.readValue(rawJson, Map.class);
        boolean ephemeral = Boolean.TRUE.equals(envelope.get("ephemeral"));
        String type = String.valueOf(envelope.get("type"));
        if (ephemeral) {
            if ("text_delta".equals(type) && envelope.get("payload") instanceof Map<?, ?> p) {
                Object rawText = p.get("text") != null ? p.get("text") : p.get("delta");
                if (rawText instanceof String text && !text.isEmpty()) {
                    sendSseFrame(
                            emitter,
                            "text_delta",
                            runId,
                            executionEpoch,
                            streamSequence.getAndIncrement(),
                            Map.of("text", text),
                            null);
                }
            }
            return cursor;
        }
        long seq =
                envelope.get("sequence") instanceof Number n ? n.longValue() : cursor;
        if (seq <= cursor) {
            return cursor;
        }
        Map<String, Object> eventMap = new LinkedHashMap<>();
        eventMap.put("id", envelope.get("id"));
        eventMap.put("run_id", envelope.get("run_id"));
        eventMap.put("sequence", seq);
        eventMap.put("type", type);
        eventMap.put("payload", envelope.get("payload") != null ? envelope.get("payload") : Map.of());
        eventMap.put("created_at", envelope.get("created_at"));
        sendSseFrame(
                emitter,
                "run_event",
                runId,
                executionEpoch,
                streamSequence.getAndIncrement(),
                Map.of("event", eventMap),
                String.valueOf(seq));
        return seq;
    }

    private void sendSseFrame(
            SseEmitter emitter,
            String eventName,
            String runId,
            long executionEpoch,
            long streamSeq,
            Object payload,
            String eventId)
            throws IOException {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("run_id", runId);
        frame.put("execution_epoch", executionEpoch);
        frame.put("stream_sequence", streamSeq);
        frame.put("payload", payload != null ? payload : Map.of());
        String json = objectMapper.writeValueAsString(frame);
        SseEmitter.SseEventBuilder builder = SseEmitter.event().name(eventName).data(json);
        if (eventId != null) {
            builder.id(eventId);
        }
        emitter.send(builder);
    }

    private Map<String, Object> buildSnapshotPayload(RunEntity run, String sessionId) {
        List<ConversationMessageEntity> descMessages =
                conversationMessageMapper.listMainRunMessages(sessionId, null, 200);
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(descMessages);
        Collections.reverse(ascMessages);

        List<Map<String, Object>> messageDtos = new ArrayList<>(ascMessages.size());
        String assistantMessageId = null;
        for (ConversationMessageEntity msg : ascMessages) {
            List<Map<String, Object>> projectedParts = MessageModels.projectParts(msg.getParts());
            StringBuilder textBuilder = new StringBuilder();
            for (Map<String, Object> part : projectedParts) {
                if ("text".equals(part.get("type")) && part.get("text") instanceof String t) {
                    textBuilder.append(t);
                }
            }
            Map<String, Object> dto = new LinkedHashMap<>();
            dto.put("id", msg.getId());
            dto.put("session_id", msg.getSessionId());
            dto.put("role", msg.getRole());
            dto.put("status", msg.getStatus());
            dto.put("sequence", msg.getSequence() != null ? msg.getSequence() : 0L);
            dto.put("text", textBuilder.toString());
            dto.put("parts", projectedParts);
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
        payload.put("events", eventDtos);
        payload.put("messages_complete", true);
        payload.put("events_complete", true);
        payload.put("subagent_tasks", List.of());
        payload.put("pending_subagent_inputs", List.of());
        payload.put("pending_subagent_approvals", List.of());
        return payload;
    }

    private static long executionEpochOf(RunEntity run) {
        return run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 0L;
    }
}
