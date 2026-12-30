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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
        return startStream(runId, afterCursor, modes);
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
        return startStream(runId, afterCursor, modes);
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

    private SseEmitter startStream(
            String runId, String afterCursor, Set<StreamMode> allowedModes) {
        long maxDurationMs = properties.maxConnectionDurationMs();
        // 0 表示不设容器级异步超时，连接由 run 终态、等待交互或客户端断开结束
        long emitterTimeoutMs = maxDurationMs > 0L ? Math.max(1_000L, maxDurationMs) : 0L;
        SseEmitter emitter = new SseEmitter(emitterTimeoutMs);
        AtomicBoolean streamClosed = new AtomicBoolean(false);
        AtomicReference<Subscription> subscriptionRef = new AtomicReference<>();
        Runnable markClosedAndWake = () -> {
            streamClosed.set(true);
            Subscription active = subscriptionRef.get();
            if (active != null) {
                active.wake();
            }
        };
        emitter.onCompletion(markClosedAndWake);
        emitter.onTimeout(markClosedAndWake);
        emitter.onError(error -> markClosedAndWake.run());
        Thread.ofVirtual()
                .name("athena-graph-sse-", 0)
                .start(
                        () ->
                                pumpStream(
                                        emitter,
                                        runId,
                                        afterCursor,
                                        allowedModes,
                                        emitterTimeoutMs,
                                        streamClosed,
                                        subscriptionRef));
        return emitter;
    }

    private void pumpStream(
            SseEmitter emitter,
            String runId,
            String afterCursor,
            Set<StreamMode> allowedModes,
            long emitterTimeoutMs,
            AtomicBoolean streamClosed,
            AtomicReference<Subscription> subscriptionRef) {
        String lastId = resolveStartRedisId(afterCursor);
        long startedAtMs = System.currentTimeMillis();
        long deadlineMs = emitterTimeoutMs > 0L ? startedAtMs + emitterTimeoutMs : Long.MAX_VALUE;
        long heartbeatIntervalMs = resolveHeartbeatIntervalMs(properties.heartbeatIntervalMs());
        long lastWriteAtMs = startedAtMs;
        String closeReason = "client_closed";
        try (Subscription sub = notificationHub != null ? notificationHub.register(runId) : null) {
            subscriptionRef.set(sub);
            if (streamClosed.get()) {
                return;
            }
            while (!streamClosed.get()) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    closeReason = "timeout";
                    break;
                }
                String nextId = flushRedisEntries(emitter, runId, lastId, allowedModes);
                if (!Objects.equals(nextId, lastId)) {
                    lastId = nextId;
                    lastWriteAtMs = System.currentTimeMillis();
                }
                GraphRunEntity current = graphRunMapper.selectById(runId);
                if (current == null || isTerminal(current.getStatus())) {
                    flushRedisEntries(emitter, runId, lastId, allowedModes);
                    sendTerminalSnapshot(emitter, current);
                    closeReason = "terminal";
                    break;
                }
                if (current.getStatus() == GraphRunStatus.WAITING_FOR_INTERACTION) {
                    lastId = flushRedisEntries(emitter, runId, lastId, allowedModes);
                    sendWaitingSnapshot(emitter, current);
                    closeReason = "waiting";
                    break;
                }
                lastWriteAtMs = maybeSendKeepalive(emitter, heartbeatIntervalMs, lastWriteAtMs);
                long nowMs = System.currentTimeMillis();
                long waitMs =
                        computeWaitMs(
                                properties.readBlockMs(),
                                deadlineMs,
                                heartbeatIntervalMs,
                                lastWriteAtMs,
                                nowMs);
                awaitNextEvent(sub, waitMs);
            }
            completeQuietly(emitter, streamClosed);
        } catch (IOException e) {
            closeReason = "client_closed";
            completeQuietly(emitter, streamClosed);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeReason = "interrupted";
            completeQuietly(emitter, streamClosed);
        } catch (Exception e) {
            closeReason = "error";
            log.warn(
                    "graph_sse_pump_error run_id={} duration_ms={}",
                    runId,
                    System.currentTimeMillis() - startedAtMs,
                    e);
            completeQuietly(emitter, streamClosed);
        } finally {
            subscriptionRef.set(null);
            logStreamClosed(runId, closeReason, System.currentTimeMillis() - startedAtMs);
        }
    }

    private static long resolveHeartbeatIntervalMs(long configuredMs) {
        return configuredMs > 0L ? Math.max(1_000L, configuredMs) : 0L;
    }

    private static long maybeSendKeepalive(
            SseEmitter emitter, long heartbeatIntervalMs, long lastWriteAtMs) throws IOException {
        if (heartbeatIntervalMs <= 0L) {
            return lastWriteAtMs;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastWriteAtMs < heartbeatIntervalMs) {
            return lastWriteAtMs;
        }
        emitter.send(SseEmitter.event().comment("keepalive"));
        return nowMs;
    }

    private static long computeWaitMs(
            long readBlockMs,
            long deadlineMs,
            long heartbeatIntervalMs,
            long lastWriteAtMs,
            long nowMs) {
        long waitMs = Math.max(200L, readBlockMs);
        if (deadlineMs < Long.MAX_VALUE) {
            waitMs = Math.min(waitMs, Math.max(1L, deadlineMs - nowMs));
        }
        if (heartbeatIntervalMs > 0L) {
            long untilHeartbeatMs = Math.max(1L, heartbeatIntervalMs - (nowMs - lastWriteAtMs));
            waitMs = Math.min(waitMs, untilHeartbeatMs);
        }
        return waitMs;
    }

    private static void awaitNextEvent(@Nullable Subscription sub, long waitMs)
            throws InterruptedException {
        if (sub != null) {
            sub.await(waitMs);
        } else {
            Thread.sleep(waitMs);
        }
    }

    private static void logStreamClosed(String runId, String closeReason, long durationMs) {
        if ("timeout".equals(closeReason)) {
            log.info("graph_sse_connection_timeout run_id={} duration_ms={}", runId, durationMs);
            return;
        }
        log.debug(
                "graph_sse_closed run_id={} reason={} duration_ms={}",
                runId,
                closeReason,
                durationMs);
    }

    private static void completeQuietly(SseEmitter emitter, AtomicBoolean streamClosed) {
        if (!streamClosed.compareAndSet(false, true)) {
            return;
        }
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // 连接已由容器或并发回调完成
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
