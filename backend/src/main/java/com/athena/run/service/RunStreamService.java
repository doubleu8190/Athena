package com.athena.run.service;

import com.athena.config.properties.RunStreamProperties;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.runtime.StreamMode;
import com.athena.run.service.RunStreamNotificationHub.Subscription;
import com.athena.run.service.RunStreamProtocol.ParsedCursor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.service.SessionAccessService;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class RunStreamService {

    private static final Logger log = LoggerFactory.getLogger(RunStreamService.class);

    private final SessionAccessService sessionAccessService;
    private final GraphRunMapper graphRunMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final StringRedisTemplate redisTemplate;
    private final RunStreamNotificationHub notificationHub;
    private final ObjectMapper objectMapper;
    private final RunStreamProperties properties;

    @Autowired
    public RunStreamService(
            SessionAccessService sessionAccessService,
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            @Nullable StringRedisTemplate redisTemplate,
            RunStreamNotificationHub notificationHub,
            ObjectMapper objectMapper,
            @Nullable RunStreamProperties properties) {
        this.sessionAccessService = sessionAccessService;
        this.graphRunMapper = graphRunMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.redisTemplate = redisTemplate;
        this.notificationHub = notificationHub;
        this.objectMapper = objectMapper;
        this.properties = properties != null ? properties : RunStreamProperties.defaults();
    }

    public SseEmitter streamRun(
            String sessionId,
            String ownerId,
            String runId,
            String afterCursor,
            String modesParam,
            boolean isSuperAdmin) {
        SessionEntity session = sessionAccessService.findById(sessionId);
        if (session == null || !ownerId.equals(session.getOwnerId()) || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        GraphRunEntity run = graphRunMapper.selectById(runId);
        if (run == null || !sessionId.equals(run.getSessionId()) || !ownerId.equals(run.getOwnerId())) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }

        Set<StreamMode> modes = parseModes(modesParam, isSuperAdmin);
        SseEmitter emitter = new SseEmitter(Math.max(30_000L, properties.maxConnectionDurationMs()));
        Thread.ofVirtual()
                .name("athena-graph-sse-", 0)
                .start(() -> pumpStream(emitter, runId, afterCursor, modes));
        return emitter;
    }

    public SseEmitter streamRunById(
            String actorId,
            String runId,
            String afterCursor,
            String modesParam,
            boolean isSuperAdmin) {
        GraphRunEntity run = graphRunMapper.selectById(runId);
        if (run == null || (!isSuperAdmin && !actorId.equals(run.getOwnerId()))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
        }
        Set<StreamMode> modes = parseModes(modesParam, isSuperAdmin);
        SseEmitter emitter = new SseEmitter(Math.max(30_000L, properties.maxConnectionDurationMs()));
        Thread.ofVirtual()
                .name("athena-graph-sse-", 0)
                .start(() -> pumpStream(emitter, runId, afterCursor, modes));
        return emitter;
    }

    public Set<StreamMode> parseModes(String rawModes, boolean isSuperAdmin) {
        if (rawModes == null || rawModes.isBlank()) {
            return EnumSet.of(StreamMode.MESSAGES, StreamMode.UPDATES, StreamMode.CUSTOM);
        }
        EnumSet<StreamMode> selected = EnumSet.noneOf(StreamMode.class);
        for (String token : rawModes.split(",")) {
            StreamMode mode = StreamMode.fromValue(token);
            if (mode == null) {
                continue;
            }
            if (mode == StreamMode.TRACE && !isSuperAdmin) {
                throw new DomainException(HttpStatus.FORBIDDEN, "trace_mode_requires_super_admin");
            }
            selected.add(mode);
        }
        if (selected.isEmpty()) {
            return EnumSet.of(StreamMode.MESSAGES, StreamMode.UPDATES, StreamMode.CUSTOM);
        }
        return selected;
    }

    private void pumpStream(
            SseEmitter emitter, String runId, String afterCursor, Set<StreamMode> allowedModes) {
        String lastId = resolveStartRedisId(afterCursor);
        long deadlineMs = System.currentTimeMillis() + Math.max(30_000L, properties.maxConnectionDurationMs());
        try (Subscription sub = notificationHub.register(runId)) {
            while (System.currentTimeMillis() < deadlineMs) {
                lastId = flushRedisEntries(emitter, runId, lastId, allowedModes);
                GraphRunEntity current = graphRunMapper.selectById(runId);
                if (current == null || isTerminal(current.getStatus())) {
                    flushRedisEntries(emitter, runId, lastId, allowedModes);
                    sendTerminalSnapshot(emitter, current);
                    emitter.complete();
                    return;
                }
                if (current.getStatus() == GraphRunStatus.WAITING_FOR_INTERACTION) {
                    lastId = flushRedisEntries(emitter, runId, lastId, allowedModes);
                    sendWaitingSnapshot(emitter, current);
                    emitter.complete();
                    return;
                }
                if (sub != null) {
                    sub.await(Math.max(200L, properties.readBlockMs()));
                } else {
                    Thread.sleep(Math.max(200L, properties.readBlockMs()));
                }
            }
            emitter.complete();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            emitter.complete();
        } catch (Exception e) {
            log.debug("graph_sse_pump_error run_id={} err={}", runId, e.getMessage());
            emitter.complete();
        }
    }

    private static final Set<String> WORKFLOW_NODE_LIFECYCLE_EVENTS = Set.of(
            "node_started", "node_completed", "node_interrupted", "node_failed");
    private static final Set<String> PROJECTED_NODE_PAYLOAD_KEYS = Set.of(
            "status", "duration_ms", "error_code");
    private static final String NODE_STARTED_EVENT = "node_started";
    private static final String NODE_RUNNING_STATUS = "RUNNING";

    private String flushRedisEntries(
            SseEmitter emitter, String runId, String afterId, Set<StreamMode> allowedModes)
            throws IOException {
        if (redisTemplate == null) {
            return afterId;
        }
        String streamKey = RunStreamProtocol.streamKey(runId);
        Range<String> range = afterId == null
                ? Range.unbounded()
                : Range.rightOpen(afterId, "+");
        List<MapRecord<String, Object, Object>> records = redisTemplate.opsForStream()
                .range(streamKey, range, Limit.limit().count(Math.max(10, properties.readCount())));
        if (records == null || records.isEmpty()) {
            return afterId;
        }
        String latest = afterId;
        for (MapRecord<String, Object, Object> record : records) {
            String recId = record.getId().getValue();
            if (afterId != null && afterId.equals(recId)) {
                continue;
            }
            latest = recId;
            Map<Object, Object> value = record.getValue();
            String modeRaw = value.get("mode") instanceof String s ? s : "updates";
            StreamMode mode = StreamMode.fromValue(modeRaw);
            String eventName = value.get("kind") instanceof String s && !s.isBlank() ? s : "update";
            Object rawPayload = parsePayload(value.get("payload_json"));
            ProjectedFrame projected = projectFrameForModes(mode, eventName, rawPayload, allowedModes);
            if (projected == null) {
                continue;
            }
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("mode", projected.mode().value());
            frame.put("event", eventName);
            frame.put("run_id", runId);
            frame.put("branch_id", value.getOrDefault("branch_id", ""));
            frame.put("execution_epoch", parseLong(value.get("execution_epoch")));
            frame.put("checkpoint_ns", value.getOrDefault("checkpoint_ns", ""));
            frame.put("superstep", parseLong(value.get("superstep")));
            frame.put("node_id", value.getOrDefault("node_id", ""));
            frame.put("seq", parseLong(value.get("seq")));
            if (value.get("text") != null) {
                frame.put("text", value.get("text"));
            }
            frame.put("payload", projected.payload());
            emitter.send(SseEmitter.event()
                    .id(recId)
                    .name(eventName)
                    .data(objectMapper.writeValueAsString(frame)));
        }
        return latest;
    }

    /**
     * 按订阅模式投影事件帧；当订阅方仅开启 UPDATES 时，将 TRACE 中的节点生命周期事件
     * 安全投影为 UPDATES，仅保留白名单非敏感字段（status / duration_ms / error_code）。
     */
    ProjectedFrame projectFrameForModes(
            StreamMode mode, String eventName, Object rawPayload, Set<StreamMode> allowedModes) {
        if (mode == null) {
            return null;
        }
        if (allowedModes.contains(mode)) {
            return new ProjectedFrame(mode, rawPayload);
        }
        if (mode == StreamMode.TRACE
                && allowedModes.contains(StreamMode.UPDATES)
                && WORKFLOW_NODE_LIFECYCLE_EVENTS.contains(eventName)) {
            Map<String, Object> projectedPayload = new LinkedHashMap<>();
            if (NODE_STARTED_EVENT.equals(eventName)) {
                projectedPayload.put("status", NODE_RUNNING_STATUS);
            }
            if (rawPayload instanceof Map<?, ?> map) {
                for (String key : PROJECTED_NODE_PAYLOAD_KEYS) {
                    if (map.containsKey(key) && map.get(key) != null) {
                        projectedPayload.put(key, map.get(key));
                    }
                }
            }
            return new ProjectedFrame(StreamMode.UPDATES, projectedPayload);
        }
        return null;
    }

    record ProjectedFrame(StreamMode mode, Object payload) {}

    private void sendTerminalSnapshot(SseEmitter emitter, GraphRunEntity run) throws IOException {
        if (run == null) {
            return;
        }
        String event = switch (run.getStatus()) {
            case COMPLETED -> "run_completed";
            case CANCELLED -> "run_cancelled";
            default -> "run_failed";
        };
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", run.getId());
        payload.put("status", run.getStatus().value());
        if (run.getHeadCheckpointId() != null) {
            payload.put("checkpoint_id", run.getHeadCheckpointId());
        }
        if (run.getErrorCode() != null) {
            payload.put("error_code", run.getErrorCode());
        }
        Map<String, Object> envelope = buildEnvelope(StreamMode.UPDATES, event, run, payload);
        emitter.send(SseEmitter.event().name(event).data(objectMapper.writeValueAsString(envelope)));
    }

    private void sendWaitingSnapshot(SseEmitter emitter, GraphRunEntity run) throws IOException {
        int pendingCount = interruptTicketMapper.selectPendingByRunId(run.getId()).size();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", run.getId());
        payload.put("status", run.getStatus().value());
        payload.put("interrupt_count", pendingCount);
        Map<String, Object> envelope = buildEnvelope(
                StreamMode.UPDATES, "run_waiting_for_user_action", run, payload);
        emitter.send(SseEmitter.event()
                .name("run_waiting_for_user_action")
                .data(objectMapper.writeValueAsString(envelope)));
    }

    private static Map<String, Object> buildEnvelope(
            StreamMode mode, String event, GraphRunEntity run, Map<String, Object> payload) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("mode", mode.value());
        frame.put("event", event);
        frame.put("run_id", run.getId());
        frame.put("branch_id", run.getBranchId() == null ? "" : run.getBranchId());
        frame.put("execution_epoch", run.getExecutionEpoch() == null ? 0L : run.getExecutionEpoch());
        frame.put("checkpoint_ns", "");
        frame.put("superstep", 0L);
        frame.put("node_id", "");
        frame.put("seq", 0L);
        frame.put("payload", payload);
        return frame;
    }

    private Object parsePayload(Object raw) {
        if (!(raw instanceof String s) || s.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(s, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String resolveStartRedisId(String afterCursor) {
        if (afterCursor == null || afterCursor.isBlank()) {
            return null;
        }
        ParsedCursor parsed = RunStreamProtocol.parseCursor(afterCursor).orElse(null);
        if (parsed != null) {
            return parsed.redisStreamId();
        }
        return RunStreamProtocol.parseStreamId(afterCursor.trim()) != null ? afterCursor.trim() : null;
    }

    private static boolean isTerminal(GraphRunStatus status) {
        return status == GraphRunStatus.COMPLETED
                || status == GraphRunStatus.FAILED
                || status == GraphRunStatus.CANCELLED;
    }

    private static long parseLong(Object raw) {
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0L;
    }
}
