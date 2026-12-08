package com.athena.run.service;

import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Registers the current execution epoch before its worker is allowed to publish stream deltas. */
@Service
public class RunStreamEpochRegistry {

    public static final String KEY_PREFIX = "athena:run:stream-epoch:";
    public static final Duration KEY_RETENTION = Duration.ofDays(7);

    private static final DefaultRedisScript<Long> REGISTER_SCRIPT =
            new DefaultRedisScript<>(
                    "local current = redis.call('GET', KEYS[1]) "
                            + "local candidate = ARGV[1] "
                            + "if not string.match(candidate, '^[0-9]+$') then return 0 end "
                            + "if current then "
                            + "  if not string.match(current, '^[0-9]+$') then return 0 end "
                            + "  if string.len(current) > string.len(candidate) then return 0 end "
                            + "  if string.len(current) == string.len(candidate) and current > candidate then return 0 end "
                            + "end "
                            + "redis.call('SET', KEYS[1], candidate, 'PX', ARGV[2]) "
                            + "return 1",
                    Long.class);

    private final RunMapper runMapper;
    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    @Autowired
    public RunStreamEpochRegistry(
            RunMapper runMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            Clock clock) {
        this(runMapper, redisTemplateProvider.getIfAvailable(), clock);
    }

    RunStreamEpochRegistry(RunMapper runMapper, StringRedisTemplate redisTemplate, Clock clock) {
        this.runMapper = runMapper;
        this.redisTemplate = redisTemplate;
        this.clock = clock;
    }

    public static String keyForRun(String runId) {
        return KEY_PREFIX + runId;
    }

    /**
     * Holds a short database row lock across validation and Redis registration. A stale owner cannot
     * register after a newer claim has changed the row; the caller must never retry this registration.
     */
    @Transactional(timeout = 3, rollbackFor = Exception.class)
    public boolean register(String runId, String workerId, long executionEpoch) {
        if (redisTemplate == null || runId == null || workerId == null || executionEpoch <= 0L) {
            return false;
        }
        RunEntity current = runMapper.selectByIdForUpdate(runId);
        if (current == null
                || !"running".equals(current.getStatus())
                || !workerId.equals(current.getWorkerId())
                || current.getExecutionEpoch() == null
                || current.getExecutionEpoch() != executionEpoch
                || current.getLeaseExpiresAt() == null
                || !current.getLeaseExpiresAt().isAfter(clock.instant())) {
            return false;
        }
        Long registered =
                redisTemplate.execute(
                        REGISTER_SCRIPT,
                        List.of(keyForRun(runId)),
                        Long.toString(executionEpoch),
                        Long.toString(KEY_RETENTION.toMillis()));
        return Long.valueOf(1L).equals(registered);
    }
}
