package com.athena.run.service;

import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RunWorkerProperties;
import com.athena.config.JacksonConfig;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Run 挂起上下文快照存储（Redis）：在 Run 进入 waiting 状态释放租约前保存内存消息快照与水位线，
 * 恢复时复用并仅增量加载挂起后新增执行消息；无 Redis 或发生异常时静默降级。
 */
@Service
public class RunContextSnapshotStore {

    private static final Logger log = LoggerFactory.getLogger(RunContextSnapshotStore.class);
    public static final int SCHEMA_VERSION = 1;
    public static final String KEY_PREFIX = "athena:run:ctx:";
    static final String FIELD_EPOCH = "epoch";
    static final String FIELD_PAYLOAD = "payload";
    static final Duration DEFAULT_TTL = Duration.ofHours(24);
    static final int DEFAULT_MAX_BYTES = 2 * 1024 * 1024;
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final DefaultRedisScript<Long> SAVE_WITH_EPOCH_GUARD_SCRIPT =
            new DefaultRedisScript<>(
                    "local current = redis.call('HGET', KEYS[1], 'epoch') "
                            + "local candidate = tonumber(ARGV[1]) "
                            + "if not candidate then return 0 end "
                            + "if current then "
                            + "  local curNum = tonumber(current) "
                            + "  if curNum and curNum > candidate then return 0 end "
                            + "end "
                            + "redis.call('HSET', KEYS[1], 'epoch', ARGV[1], 'payload', ARGV[2]) "
                            + "redis.call('PEXPIRE', KEYS[1], ARGV[3]) "
                            + "return 1",
                    Long.class);

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final boolean enabled;
    private final Duration ttl;
    private final int maxBytes;

    @Autowired
    public RunContextSnapshotStore(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            Clock clock,
            ObjectProvider<AthenaProperties> propertiesProvider) {
        this(
                redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                clock,
                resolveProperties(propertiesProvider));
    }

    private RunContextSnapshotStore(
            StringRedisTemplate redisTemplate, Clock clock, RunWorkerProperties props) {
        this(
                redisTemplate,
                clock,
                props.isContextCacheEnabled(),
                Duration.ofSeconds(Math.max(60, props.getContextCacheTtlSeconds())),
                Math.max(1024, props.getContextCacheMaxBytes()));
    }

    public RunContextSnapshotStore(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            Duration ttl,
            int maxBytes) {
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.enabled = enabled;
        this.ttl = ttl != null && !ttl.isNegative() && !ttl.isZero() ? ttl : DEFAULT_TTL;
        this.maxBytes = Math.max(1024, maxBytes);
    }

    private static RunWorkerProperties resolveProperties(
            ObjectProvider<AthenaProperties> propertiesProvider) {
        AthenaProperties props = propertiesProvider != null ? propertiesProvider.getIfAvailable() : null;
        if (props != null && props.getWorkers() != null && props.getWorkers().getRun() != null) {
            return props.getWorkers().getRun();
        }
        return new RunWorkerProperties();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record RunContextSnapshot(
            int schemaVersion,
            String runId,
            long executionEpoch,
            Long contextCutoffSequence,
            long lastExecutionSequence,
            int executionPrefixEndIndex,
            List<ChatMessage> messages,
            Instant createdAt) {}

    public static String snapshotKey(String runId) {
        return KEY_PREFIX + runId;
    }

    public void save(RunContextSnapshot candidate) {
        if (!enabled
                || redisTemplate == null
                || candidate == null
                || candidate.runId() == null
                || candidate.runId().isBlank()
                || candidate.messages() == null
                || candidate.messages().isEmpty()
                || candidate.lastExecutionSequence() <= 0L) {
            return;
        }
        try {
            RunContextSnapshot toStore =
                    new RunContextSnapshot(
                            SCHEMA_VERSION,
                            candidate.runId(),
                            candidate.executionEpoch(),
                            candidate.contextCutoffSequence(),
                            candidate.lastExecutionSequence(),
                            candidate.executionPrefixEndIndex(),
                            candidate.messages(),
                            candidate.createdAt() != null ? candidate.createdAt() : clock.instant());
            String json = JSON_MAPPER.writeValueAsString(toStore);
            int byteSize = json.getBytes(StandardCharsets.UTF_8).length;
            if (byteSize > maxBytes) {
                log.warn(
                        "run_context_snapshot_skipped_oversize run_id={} bytes={} max_bytes={}",
                        candidate.runId(),
                        byteSize,
                        maxBytes);
                // 体积超限跳过写入时同步清理旧快照，避免恢复时误读更早轮次的过期数据
                delete(candidate.runId());
                return;
            }
            Long written =
                    redisTemplate.execute(
                            SAVE_WITH_EPOCH_GUARD_SCRIPT,
                            List.of(snapshotKey(candidate.runId())),
                            String.valueOf(candidate.executionEpoch()),
                            json,
                            String.valueOf(ttl.toMillis()));
            if (Long.valueOf(0L).equals(written)) {
                log.debug(
                        "run_context_snapshot_stale_epoch_skipped run_id={} epoch={}",
                        candidate.runId(),
                        candidate.executionEpoch());
            }
        } catch (Exception e) {
            log.warn(
                    "run_context_snapshot_save_failed run_id={} err={}",
                    candidate.runId(),
                    e.getMessage());
        }
    }

    public Optional<RunContextSnapshot> load(String runId) {
        if (!enabled || redisTemplate == null || runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        try {
            Object raw = redisTemplate.opsForHash().get(snapshotKey(runId), FIELD_PAYLOAD);
            if (!(raw instanceof String json) || json.isBlank()) {
                return Optional.empty();
            }
            RunContextSnapshot snapshot = JSON_MAPPER.readValue(json, RunContextSnapshot.class);
            if (snapshot == null) {
                return Optional.empty();
            }
            return Optional.of(snapshot);
        } catch (Exception e) {
            log.warn("run_context_snapshot_load_failed run_id={} err={}", runId, e.getMessage());
            return Optional.empty();
        }
    }

    public void delete(String runId) {
        if (redisTemplate == null || runId == null || runId.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(snapshotKey(runId));
        } catch (Exception e) {
            log.warn("run_context_snapshot_delete_failed run_id={} err={}", runId, e.getMessage());
        }
    }
}
