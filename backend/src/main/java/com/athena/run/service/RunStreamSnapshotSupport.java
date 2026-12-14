package com.athena.run.service;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.model.RunModels.RunEventResponse;
import com.athena.run.service.RunStreamService.SseSession;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Run SSE 快照构建、Redis 元数据读取、持久化事件补齐与 SSE 帧发送辅助器。
 */
final class RunStreamSnapshotSupport {

    private static final Logger log = LoggerFactory.getLogger(RunStreamSnapshotSupport.class);
    private static final int SNAPSHOT_MESSAGE_LIMIT = 200;
    private static final int SNAPSHOT_EVENT_LIMIT = 500;

    record StreamMeta(
            String streamInstanceId,
            long executionEpoch,
            String epochStartId,
            boolean complete,
            String incompleteReason) {
    }

    private final RunEventMapper runEventMapper;
    private final ConversationMessageMapper conversationMessageMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SubagentProjectionService subagentProjectionService;

    RunStreamSnapshotSupport(
            RunEventMapper runEventMapper,
            ConversationMessageMapper conversationMessageMapper,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            SubagentProjectionService subagentProjectionService) {
        this.runEventMapper = runEventMapper;
        this.conversationMessageMapper = conversationMessageMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.subagentProjectionService = subagentProjectionService;
    }

    void replayPersistedEvents(SseSession session, String sessionId) throws IOException {
        while (true) {
            List<RunEventEntity> events = runEventMapper.listAfterSequence(session.runId, sessionId, session.cursor,
                    100);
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

    StreamMeta readStreamMeta(String runId) {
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

    String readTailStreamId(String runId) {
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

    Map<String, Object> buildSnapshotPayload(
            RunEntity run,
            String sessionId,
            String snapshotMode,
            boolean cacheComplete,
            String incompleteReason,
            List<Integer> savedReasoningRounds,
            String streamInstanceId) {
        SnapshotMessages messages = loadSnapshotMessages(run, sessionId);
        SnapshotEvents events = loadSnapshotEvents(run.getId(), sessionId);

        Map<String, Object> payload = buildBaseSnapshotFields(
                run, snapshotMode, cacheComplete, incompleteReason, savedReasoningRounds, streamInstanceId);
        payload.put("assistant_message_id", messages.assistantMessageId());
        payload.put("messages", messages.dtos());
        payload.put("events", events.dtos());
        payload.put("messages_complete", messages.complete());
        payload.put("messages_before_sequence", messages.beforeSequence());
        payload.put("events_complete", events.complete());
        payload.put("events_after_sequence", events.afterSequence());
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
        appendSubagentProjections(payload, run);
        return payload;
    }

    void sendSseFrame(SseSession session, String eventName, Object payload, String eventId)
            throws IOException {
        sendSseFrame(session, eventName, payload, eventId, session.executionEpoch);
    }

    void sendSseFrame(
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

    private SnapshotMessages loadSnapshotMessages(RunEntity run, String sessionId) {
        List<ConversationMessageEntity> rawDescMessages = conversationMessageMapper.listMainRunMessages(
                sessionId, null, SNAPSHOT_MESSAGE_LIMIT + 1);
        boolean messagesComplete = rawDescMessages.size() <= SNAPSHOT_MESSAGE_LIMIT;
        List<ConversationMessageEntity> trimmedDesc = messagesComplete
                ? rawDescMessages
                : rawDescMessages.subList(0, SNAPSHOT_MESSAGE_LIMIT);
        List<ConversationMessageEntity> ascMessages = new ArrayList<>(trimmedDesc);
        Collections.reverse(ascMessages);

        Long beforeSeq = !messagesComplete && !ascMessages.isEmpty()
                ? ascMessages.get(0).getSequence()
                : null;
        ensureExpectedAssistantVisible(ascMessages, run, sessionId);

        List<Map<String, Object>> messageDtos = new ArrayList<>(ascMessages.size());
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

    private static Map<String, Object> toMessageDto(ConversationMessageEntity msg) {
        List<Map<String, Object>> projectedParts = MessageModels.projectParts(msg.getParts());
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("id", msg.getId());
        dto.put("session_id", msg.getSessionId());
        dto.put("role", msg.getRole() != null ? msg.getRole().value() : null);
        dto.put("status", msg.getStatus() != null ? msg.getStatus().value() : null);
        dto.put("sequence", msg.getSequence() != null ? msg.getSequence() : 0L);
        dto.put("text", MessageModels.extractText(msg.getParts()));
        dto.put("parts", projectedParts);
        dto.put("has_reasoning", msg.getHasReasoning());
        dto.put("reply_to_message_id", msg.getReplyToMessageId());
        dto.put("run_id", msg.getRunId());
        dto.put("created_at", msg.getCreatedAt() != null ? msg.getCreatedAt().toString() : null);
        dto.put("completed_at", msg.getCompletedAt() != null ? msg.getCompletedAt().toString() : null);
        return dto;
    }

    private SnapshotEvents loadSnapshotEvents(String runId, String sessionId) {
        List<RunEventEntity> rawEvents = runEventMapper.listAfterSequence(
                runId, sessionId, 0L, SNAPSHOT_EVENT_LIMIT + 1);
        boolean eventsComplete = rawEvents.size() <= SNAPSHOT_EVENT_LIMIT;
        List<RunEventEntity> trimmedEvents = eventsComplete
                ? rawEvents
                : rawEvents.subList(0, SNAPSHOT_EVENT_LIMIT);
        Long eventsAfterSequence = !eventsComplete && !trimmedEvents.isEmpty()
                ? trimmedEvents.get(trimmedEvents.size() - 1).getSequence()
                : null;
        List<RunEventResponse> eventDtos = trimmedEvents.stream().map(RunEventResponse::fromEntity).toList();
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

    static Map<String, String> toStringMap(Map<Object, Object> raw) {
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

    static Map<String, String> decodeByteMap(Map<byte[], byte[]> raw) {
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

    static long estimateRecordBytes(Map<String, String> fields) {
        long bytes = 64L;
        for (Map.Entry<String, String> e : fields.entrySet()) {
            bytes += e.getKey().length() + e.getValue().length();
        }
        return bytes;
    }

    static String strVal(Object val) {
        return val != null ? String.valueOf(val) : null;
    }

    static long parseLongOr(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static long executionEpochOf(RunEntity run) {
        return run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 0L;
    }

    private record SnapshotMessages(
            List<Map<String, Object>> dtos,
            String assistantMessageId,
            boolean complete,
            Long beforeSequence) {
    }

    private record SnapshotEvents(
            List<RunEventResponse> dtos, boolean complete, Long afterSequence) {
    }
}
