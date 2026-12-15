package com.athena.run.service;

import com.athena.config.JacksonConfig;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.llm.client.OpenAiStreamingClient.ChatMessage;
import com.athena.run.worker.compression.CompressionModels.MidRunCompressionState;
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
 * Run 挂起上下文快照存储（Redis v2）：在 Run 进入 waiting 状态释放租约前保存内存消息快照、水位线及 Run 内压缩态，
 * 恢复时复用并仅增量加载挂起后新增执行消息；读取到 v1 旧快照或发生异常时自动 miss 回退重建。
 */
@Service
public class RunContextSnapshotStore {

    private static final Logger log = LoggerFactory.getLogger(RunContextSnapshotStore.class);
    public static final int SCHEMA_VERSION = 2;
    public static final String KEY_PREFIX = "athena:run:ctx:";
    static final String FIELD_EPOCH = "epoch";
    static final String FIELD_PAYLOAD = "payload";
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private static final DefaultRedisScript<Long> SAVE_WITH_EPOCH_GUARD_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('HGET', KEYS[1], 'epoch') "
                    + "local candidate = ARGV[1] "
                    + "if current and (#current > #candidate "
                    + "  or (#current == #candidate and current > candidate)) then return 0 end "
                    + "if ARGV[2] == '' then return redis.call('DEL', KEYS[1]) end "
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
            ObjectProvider<RunWorkerProperties> propertiesProvider) {
        this(
                redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                clock,
                resolveProperties(propertiesProvider));
    }

    public RunContextSnapshotStore(
            StringRedisTemplate redisTemplate, Clock clock, RunWorkerProperties props) {
        this(
                redisTemplate,
                clock,
                (props != null ? props : new RunWorkerProperties()).isContextCacheEnabled(),
                Duration.ofSeconds(
                        Math.max(1, (props != null ? props : new RunWorkerProperties()).getContextCacheTtlSeconds())),
                (props != null ? props : new RunWorkerProperties()).getContextCacheMaxBytes());
    }

    public RunContextSnapshotStore(
            StringRedisTemplate redisTemplate,
            Clock clock,
            boolean enabled,
            Duration ttl,
            int maxBytes) {
        RunWorkerProperties defaults = new RunWorkerProperties();
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.enabled = enabled;
        this.ttl = ttl != null && !ttl.isNegative() && !ttl.isZero()
                ? ttl
                : Duration.ofSeconds(defaults.getContextCacheTtlSeconds());
        this.maxBytes = Math.max(1, maxBytes);
    }

    private static RunWorkerProperties resolveProperties(
            ObjectProvider<RunWorkerProperties> propertiesProvider) {
        RunWorkerProperties props = propertiesProvider != null ? propertiesProvider.getIfAvailable() : null;
        return props != null ? props : new RunWorkerProperties();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Duration getTtl() {
        return ttl;
    }

    public int getMaxBytes() {
        return maxBytes;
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
            Instant createdAt,
            MidRunCompressionState midRunState) {

        public RunContextSnapshot(
                int schemaVersion,
                String runId,
                long executionEpoch,
                Long contextCutoffSequence,
                long lastExecutionSequence,
                int executionPrefixEndIndex,
                List<ChatMessage> messages,
                Instant createdAt) {
            this(
                    schemaVersion, runId, executionEpoch, contextCutoffSequence,
                    lastExecutionSequence, executionPrefixEndIndex, messages, createdAt, null);
        }
    }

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
                || candidate.executionEpoch() <= 0L
                || candidate.lastExecutionSequence() <= 0L) {
            return;
        }
        try {
            RunContextSnapshot toStore = new RunContextSnapshot(
                    SCHEMA_VERSION,
                    candidate.runId(),
                    candidate.executionEpoch(),
                    candidate.contextCutoffSequence(),
                    candidate.lastExecutionSequence(),
                    candidate.executionPrefixEndIndex(),
                    candidate.messages(),
                    candidate.createdAt() != null ? candidate.createdAt() : clock.instant(),
                    candidate.midRunState());
            String json = JSON_MAPPER.writeValueAsString(toStore);
            int byteSize = json.getBytes(StandardCharsets.UTF_8).length;
            if (byteSize > maxBytes) {
                log.warn(
                        "run_context_snapshot_skipped_oversize run_id={} bytes={} max_bytes={}",
                        candidate.runId(), byteSize, maxBytes);
                json = "";
            }
            Long written = redisTemplate.execute(
                    SAVE_WITH_EPOCH_GUARD_SCRIPT,
                    List.of(snapshotKey(candidate.runId())),
                    String.valueOf(candidate.executionEpoch()),
                    json,
                    String.valueOf(ttl.toMillis()));
            if (!json.isEmpty() && Long.valueOf(0L).equals(written)) {
                log.debug(
                        "run_context_snapshot_stale_epoch_skipped run_id={} epoch={}",
                        candidate.runId(), candidate.executionEpoch());
            }
        } catch (Exception e) {
            log.warn("run_context_snapshot_save_failed run_id={} err={}", candidate.runId(), e.getMessage());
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
