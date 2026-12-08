package com.athena.run.service;

import com.athena.common.Ids;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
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
import com.athena.run.entity.RunEventEntity;
import com.athena.run.mapper.RunEventMapper;
import com.athena.run.mapper.RunMapper;

/**
 * Run 事件持久化发布器：序列单调递增写入 run_events 表，并可选通过 Redis Pub/Sub 实时推送。
 */
@Component
public class RunEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RunEventPublisher.class);
    public static final String CHANNEL_PREFIX = "athena:run:events:";

    private static final DefaultRedisScript<Long> PUBLISH_EPOCH_SCRIPT =
            new DefaultRedisScript<>(
                    "local current = redis.call('GET', KEYS[1]) "
                            + "if not current or current ~= ARGV[1] then return 0 end "
                            + "redis.call('PUBLISH', ARGV[2], ARGV[3]) "
                            + "return 1",
                    Long.class);

    private final RunMapper runMapper;
    private final RunEventMapper runEventMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public RunEventPublisher(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ObjectMapper objectMapper,
            Clock clock) {
        this(
                runMapper,
                runEventMapper,
                redisTemplateProvider.getIfAvailable(),
                objectMapper,
                clock);
    }

    RunEventPublisher(
            RunMapper runMapper,
            RunEventMapper runEventMapper,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            Clock clock) {
        this.runMapper = runMapper;
        this.runEventMapper = runEventMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public static String channelForRun(String runId) {
        return CHANNEL_PREFIX + runId;
    }

    /**
     * 原子递增事件序号并持久化写入 run_events，随后尽力发布到 Redis Pub/Sub（无 Redis 时安全降级）。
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

        // 若处于活跃事务中，延迟至事务提交后再发送 Redis Pub/Sub，防止订阅端在事务提交前查库读不到事件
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
     * 仅向 Redis Pub/Sub 广播临时流式增量事件（如 text_delta / reasoning_delta，不落库 run_events）。
     */
    public boolean publishEphemeral(
            String runId, long executionEpoch, String type, Map<String, Object> payload) {
        if (redisTemplate == null) {
            return false;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("ephemeral", true);
            envelope.put("type", type);
            envelope.put("run_id", runId);
            envelope.put("execution_epoch", executionEpoch);
            envelope.put("payload", payload != null ? payload : Map.of());
            String json = objectMapper.writeValueAsString(envelope);
            Long published =
                    redisTemplate.execute(
                            PUBLISH_EPOCH_SCRIPT,
                            java.util.List.of(RunStreamEpochRegistry.keyForRun(runId)),
                            Long.toString(executionEpoch),
                            channelForRun(runId),
                            json);
            return Long.valueOf(1L).equals(published);
        } catch (Exception e) {
            log.debug("run_ephemeral_publish_skipped run_id={} err={}", runId, e.getMessage());
            return false;
        }
    }

    private void publishRealtimeNotification(RunEventEntity event) {
        if (redisTemplate == null) {
            return;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("ephemeral", false);
            envelope.put("id", event.getId());
            envelope.put("run_id", event.getRunId());
            envelope.put("sequence", event.getSequence());
            envelope.put("type", event.getType());
            envelope.put("created_at", event.getCreatedAt().toString());
            envelope.put("payload", event.getPayload());
            String json = objectMapper.writeValueAsString(envelope);
            redisTemplate.convertAndSend(channelForRun(event.getRunId()), json);
        } catch (Exception e) {
            // Redis 异常不影响已提交的数据库事件，SSE 会自动从 PostgreSQL 补齐
            log.warn("run_event_redis_publish_failed run_id={} err={}", event.getRunId(), e.getMessage());
        }
    }
}
