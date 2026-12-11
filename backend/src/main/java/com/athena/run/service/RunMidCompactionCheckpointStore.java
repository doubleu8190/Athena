package com.athena.run.service;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Run 内执行态压缩检查点缓存（Redis）：避免审批或子智能体挂起恢复后重复调用压缩模型。
 * 无 Redis 或发生瞬态异常时透明降级，不阻塞主 Run 执行。
 */
@Service
public class RunMidCompactionCheckpointStore {

    private static final Logger log = LoggerFactory.getLogger(RunMidCompactionCheckpointStore.class);
    private static final String KEY_PREFIX = "athena:run:mid_compaction:";
    static final Duration DEFAULT_TTL = Duration.ofHours(24);
    private static final ObjectMapper JSON_MAPPER = JacksonConfig.sharedJsonMapper();

    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final Duration ttl;

    @Autowired
    public RunMidCompactionCheckpointStore(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider, Clock clock) {
        this(redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null, clock, DEFAULT_TTL);
    }

    public RunMidCompactionCheckpointStore(StringRedisTemplate redisTemplate, Clock clock) {
        this(redisTemplate, clock, DEFAULT_TTL);
    }

    RunMidCompactionCheckpointStore(StringRedisTemplate redisTemplate, Clock clock, Duration ttl) {
        this.redisTemplate = redisTemplate;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.ttl = ttl != null ? ttl : DEFAULT_TTL;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record MidCompactionCheckpoint(
            String runId,
            long executionEpoch,
            long coveredThroughExecSeq,
            String summaryText,
            String policyVersionId,
            Instant createdAt) {}

    public static String checkpointKey(String runId) {
        return KEY_PREFIX + runId;
    }

    /**
     * 读取指定 Run 的最新 Run 内压缩检查点；未命中或 Redis 不可用时返回 empty。
     */
    public Optional<MidCompactionCheckpoint> load(String runId) {
        if (redisTemplate == null || runId == null || runId.isBlank()) {
            return Optional.empty();
        }
        try {
            String raw = redisTemplate.opsForValue().get(checkpointKey(runId));
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            MidCompactionCheckpoint cp = JSON_MAPPER.readValue(raw, MidCompactionCheckpoint.class);
            if (cp == null
                    || cp.summaryText() == null
                    || cp.summaryText().isBlank()
                    || cp.coveredThroughExecSeq() <= 0L) {
                return Optional.empty();
            }
            return Optional.of(cp);
        } catch (Exception e) {
            log.warn("run_mid_compaction_checkpoint_load_failed run_id={} err={}", runId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 仅当 coveredThroughExecSeq 严格推进且 executionEpoch 不倒退时写入检查点。
     */
    public void saveIfNewer(MidCompactionCheckpoint candidate) {
        if (redisTemplate == null
                || candidate == null
                || candidate.runId() == null
                || candidate.runId().isBlank()
                || candidate.coveredThroughExecSeq() <= 0L
                || candidate.summaryText() == null
                || candidate.summaryText().isBlank()) {
            return;
        }
        try {
            Optional<MidCompactionCheckpoint> existingOpt = load(candidate.runId());
            if (existingOpt.isPresent()) {
                MidCompactionCheckpoint existing = existingOpt.get();
                if (candidate.executionEpoch() < existing.executionEpoch()
                        || candidate.coveredThroughExecSeq() <= existing.coveredThroughExecSeq()) {
                    return;
                }
            }
            MidCompactionCheckpoint toStore =
                    candidate.createdAt() != null
                            ? candidate
                            : new MidCompactionCheckpoint(
                                    candidate.runId(),
                                    candidate.executionEpoch(),
                                    candidate.coveredThroughExecSeq(),
                                    candidate.summaryText(),
                                    candidate.policyVersionId(),
                                    clock.instant());
            String json = JSON_MAPPER.writeValueAsString(toStore);
            redisTemplate.opsForValue().set(checkpointKey(candidate.runId()), json, ttl);
        } catch (Exception e) {
            log.warn(
                    "run_mid_compaction_checkpoint_save_failed run_id={} err={}",
                    candidate.runId(),
                    e.getMessage());
        }
    }

    /**
     * Run 进入终态时主动清理检查点。
     */
    public void delete(String runId) {
        if (redisTemplate == null || runId == null || runId.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(checkpointKey(runId));
        } catch (Exception e) {
            log.warn("run_mid_compaction_checkpoint_delete_failed run_id={} err={}", runId, e.getMessage());
        }
    }
}
