package com.athena.run.service;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RunStreamProperties;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Run 事件持久化发布器：序列单调递增写入 run_events 表，并通过 Redis Streams 实时追加增量与业务通知。
 */
@Component
public class RunEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RunEventPublisher.class);
    private static final long DELTA_FRAME_OVERHEAD_BYTES = 96L;
    private static final long EVENT_FRAME_OVERHEAD_BYTES = 128L;

    /**
     * KEYS: [1]=epochKey, [2]=metaKey, [3]=streamKey
     * ARGV: [1]=epoch, [2]=deltaSeq, [3]=roundNo, [4]=kind, [5]=text, [6]=payloadBytes, [7]=maxPayloadBytes, [8]=runId
     */
    private static final DefaultRedisScript<String> APPEND_DELTA_SCRIPT =
            new DefaultRedisScript<>(
                    "local current = redis.call('GET', KEYS[1]) "
                            + "if not current or current ~= ARGV[1] then return 'REJECTED' end "
                            + "if redis.call('EXISTS', KEYS[2]) == 0 then return 'INCOMPLETE' end "
                            + "local completeness = redis.call('HGET', KEYS[2], 'completeness') "
                            + "if completeness ~= 'complete' then return 'INCOMPLETE' end "
                            + "local lastSeqStr = redis.call('HGET', KEYS[2], 'last_delta_seq') or '0' "
                            + "local lastSeq = tonumber(lastSeqStr) or 0 "
                            + "local deltaSeq = tonumber(ARGV[2]) "
                            + "if not deltaSeq then return 'GAP' end "
                            + "if deltaSeq == lastSeq then "
                            + "  local prevId = redis.call('HGET', KEYS[2], 'last_delta_stream_id') or '' "
                            + "  return 'DUP|' .. prevId "
                            + "end "
                            + "if deltaSeq ~= lastSeq + 1 then "
                            + "  redis.call('HSET', KEYS[2], 'completeness', 'incomplete', 'incomplete_reason', 'sequence_gap') "
                            + "  return 'GAP' "
                            + "end "
                            + "local curBytes = tonumber(redis.call('HGET', KEYS[2], 'payload_bytes') or '0') or 0 "
                            + "local addBytes = tonumber(ARGV[6]) or 0 "
                            + "local maxBytes = tonumber(ARGV[7]) or 16777216 "
                            + "if curBytes + addBytes > maxBytes then "
                            + "  redis.call('HSET', KEYS[2], 'completeness', 'incomplete', 'incomplete_reason', 'capacity_exceeded') "
                            + "  return 'CAPACITY' "
                            + "end "
                            + "local streamId = redis.call('XADD', KEYS[3], '*', "
                            + "  'kind', ARGV[4], "
                            + "  'run_id', ARGV[8], "
                            + "  'execution_epoch', ARGV[1], "
                            + "  'round_no', ARGV[3], "
                            + "  'delta_sequence', ARGV[2], "
                            + "  'text', ARGV[5]) "
                            + "redis.call('HSET', KEYS[2], "
                            + "  'payload_bytes', tostring(curBytes + addBytes), "
                            + "  'last_delta_seq', ARGV[2], "
                            + "  'last_delta_stream_id', streamId) "
                            + "return 'OK|' .. streamId",
                    String.class);

    /**
     * KEYS: [1]=metaKey, [2]=streamKey
     * ARGV: [1]=id, [2]=runId, [3]=sequence, [4]=type, [5]=createdAt, [6]=payloadJson, [7]=payloadBytes, [8]=maxPayloadBytes
     */
    private static final DefaultRedisScript<Long> APPEND_RUN_EVENT_SCRIPT =
            new DefaultRedisScript<>(
                    "if redis.call('EXISTS', KEYS[1]) == 1 then "
                            + "  local curBytes = tonumber(redis.call('HGET', KEYS[1], 'payload_bytes') or '0') or 0 "
                            + "  local addBytes = tonumber(ARGV[7]) or 0 "
                            + "  local maxBytes = tonumber(ARGV[8]) or 16777216 "
                            + "  if curBytes + addBytes > maxBytes then return 0 end "
                            + "  redis.call('HSET', KEYS[1], 'payload_bytes', tostring(curBytes + addBytes)) "
                            + "end "
                            + "redis.call('XADD', KEYS[2], '*', "
                            + "  'kind', 'run_event', "
                            + "  'id', ARGV[1], "
                            + "  'run_id', ARGV[2], "
                            + "  'sequence', ARGV[3], "
                            + "  'type', ARGV[4], "
                            + "  'created_at', ARGV[5], "
                            + "  'payload_json', ARGV[6]) "
                            + "return 1",
                    Long.class);

    /**
     * KEYS: [1]=metaKey, [2]=streamKey
     * ARGV: [1]=ttlSeconds
     */
    private static final DefaultRedisScript<Long> APPLY_TTL_SCRIPT =
            new DefaultRedisScript<>(
                    "local ttl = tonumber(ARGV[1]) or 86400 "
                            + "for i = 1, 2 do "
                            + "  if redis.call('EXISTS', KEYS[i]) == 1 and redis.call('TTL', KEYS[i]) == -1 then "
                            + "    redis.call('EXPIRE', KEYS[i], ttl) "
                            + "  end "
                            + "end "
                            + "return 1",
                    Long.class);

    /**
     * KEYS: [1]=epochKey, [2]=metaKey
     * ARGV: [1]=executionEpoch, [2]=reason
     */
    private static final DefaultRedisScript<Long> MARK_INCOMPLETE_SCRIPT =
            new DefaultRedisScript<>(
                    "local current = redis.call('GET', KEYS[1]) "
                            + "if current and current == ARGV[1] and redis.call('EXISTS', KEYS[2]) == 1 then "
                            + "  redis.call('HSET', KEYS[2], 'completeness', 'incomplete', 'incomplete_reason', ARGV[2]) "
                            + "  return 1 "
                            + "end "
                            + "return 0",
                    Long.class);

    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final long maxPayloadBytes;
    private final long terminalRetentionSeconds;

    @Autowired
    public RunEventPublisher(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper,
            Clock clock,
            ObjectProvider<AthenaProperties> propertiesProvider) {
        this(
                runMapper,
                runEventMapper,
                redisTemplateProvider.getIfAvailable(),
                objectMapper,
                clock,
                propertiesProvider.getIfAvailable());
    }

    RunEventPublisher(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock) {
        this(runMapper, runEventMapper, redisTemplate, objectMapper, clock, null);
    }

    RunEventPublisher(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            AthenaProperties properties) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
        RunStreamProperties streamProps =
                properties != null && properties.getRunStream() != null
                        ? properties.getRunStream()
                        : new RunStreamProperties();
        this.maxPayloadBytes = Math.max(1024L, streamProps.getMaxPayloadBytesPerRun());
        this.terminalRetentionSeconds =
                Math.max(60L, (long) streamProps.getTerminalRetentionHours() * 3600L);
    }

    /**
     * 原子递增事件序号并持久化写入 run_events，随后在事务提交后尽力追加到 Redis Stream（无 Redis 时安全降级）。
     */
    @Transactional(rollbackFor = Exception.class)
    public RunEventEntity publish(
            String runId, String sessionId, String type, Map<String, Object> payload) {
        Instant now = clock.instant();
        Long seq = runMapper.incrementAndGetEventSequence(runId, now);
        long nextSeq = seq != null ? seq : 1L;

        RunEventEntity event = new RunEventEntity();
        event.setId(Ids.newId("runevt"));
        event.setRunId(runId);
        event.setSessionId(sessionId);
        event.setSequence(nextSeq);
        event.setType(type);
        event.setCreatedAt(now);
        event.setPayload(payload != null ? payload : Map.of());
        runEventMapper.insert(event);

        // 若处于活跃事务中，延迟至事务提交后再追加 Redis Stream，防止订阅端在事务提交前查库读不到事件
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            publishRealtimeNotification(event);
                        }
                    });
        } else {
            publishRealtimeNotification(event);
        }
        return event;
    }

    /**
     * 向 Redis Stream 有序幂等追加流式增量事件（text_delta / reasoning_delta，不落库 run_events）。
     * 遇到瞬态异常时仅用相同 deltaSequence 做最多 1 次同步幂等重试，失败则将当前代次标记为不完整。
     */
    public boolean publishEphemeral(
            String runId,
            long executionEpoch,
            int roundNo,
            long deltaSequence,
            String type,
            String text) {
        if (redisTemplate == null
                || runId == null
                || executionEpoch <= 0L
                || deltaSequence <= 0L
                || text == null
                || text.isEmpty()) {
            return false;
        }
        long payloadBytes =
                text.getBytes(StandardCharsets.UTF_8).length + DELTA_FRAME_OVERHEAD_BYTES;
        List<String> keys =
                List.of(
                        RunStreamProtocol.epochKey(runId),
                        RunStreamProtocol.metaKey(runId),
                        RunStreamProtocol.streamKey(runId));
        String epochArg = Long.toString(executionEpoch);
        String seqArg = Long.toString(deltaSequence);
        String roundArg = Integer.toString(Math.max(1, roundNo));
        String bytesArg = Long.toString(payloadBytes);
        String maxBytesArg = Long.toString(maxPayloadBytes);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String result =
                        redisTemplate.execute(
                                APPEND_DELTA_SCRIPT,
                                keys,
                                epochArg,
                                seqArg,
                                roundArg,
                                type,
                                text,
                                bytesArg,
                                maxBytesArg,
                                runId);
                return result != null && (result.startsWith("OK|") || result.startsWith("DUP|"));
            } catch (Exception e) {
                if (attempt == 0) {
                    log.debug(
                            "run_ephemeral_append_retry run_id={} seq={} err={}",
                            runId,
                            deltaSequence,
                            e.getMessage());
                } else {
                    log.warn(
                            "run_ephemeral_append_failed run_id={} seq={} err={}",
                            runId,
                            deltaSequence,
                            e.getMessage());
                    markIncompleteIfActive(runId, executionEpoch, "write_failed");
                }
            }
        }
        return false;
    }

    /**
     * 在终态或人工等待态落库后，为 Stream 与 Metadata 设置 24 小时保留期（幂等，仅在无 TTL 时设置）。
     */
    public void applyTerminalRetention(String runId) {
        if (redisTemplate == null || runId == null || runId.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(
                    APPLY_TTL_SCRIPT,
                    List.of(RunStreamProtocol.metaKey(runId), RunStreamProtocol.streamKey(runId)),
                    Long.toString(terminalRetentionSeconds));
        } catch (Exception e) {
            log.debug("run_stream_ttl_apply_failed run_id={} err={}", runId, e.getMessage());
        }
    }

    public void markIncompleteIfActive(String runId, long executionEpoch, String reason) {
        if (redisTemplate == null || runId == null || executionEpoch <= 0L) {
            return;
        }
        try {
            redisTemplate.execute(
                    MARK_INCOMPLETE_SCRIPT,
                    List.of(RunStreamProtocol.epochKey(runId), RunStreamProtocol.metaKey(runId)),
                    Long.toString(executionEpoch),
                    reason != null ? reason : "unknown");
        } catch (Exception ignored) {
            // 尽力标记不完整，不抛出异常阻断执行
        }
    }

    private void publishRealtimeNotification(RunEventEntity event) {
        if (redisTemplate == null) {
            return;
        }
        try {
            String payloadJson =
                    objectMapper.writeValueAsString(
                            event.getPayload() != null ? event.getPayload() : Map.of());
            long payloadBytes =
                    payloadJson.getBytes(StandardCharsets.UTF_8).length
                            + EVENT_FRAME_OVERHEAD_BYTES;
            redisTemplate.execute(
                    APPEND_RUN_EVENT_SCRIPT,
                    List.of(
                            RunStreamProtocol.metaKey(event.getRunId()),
                            RunStreamProtocol.streamKey(event.getRunId())),
                    event.getId(),
                    event.getRunId(),
                    Long.toString(event.getSequence()),
                    event.getType(),
                    event.getCreatedAt().toString(),
                    payloadJson,
                    Long.toString(payloadBytes),
                    Long.toString(maxPayloadBytes));
        } catch (Exception e) {
            // Redis 异常不影响已提交的数据库事件，SSE 会通过周期对账从 PostgreSQL 补齐
            log.warn("run_event_redis_append_failed run_id={} err={}", event.getRunId(), e.getMessage());
        }
    }
}
