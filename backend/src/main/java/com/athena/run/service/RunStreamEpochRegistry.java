package com.athena.run.service;

import com.athena.common.Ids;
import com.athena.config.AthenaProperties;
import com.athena.config.AthenaProperties.RunStreamProperties;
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

/**
 * Registers the current execution epoch and initializes the Redis Stream epoch boundary
 * before its worker is allowed to publish stream deltas.
 */
@Service
public class RunStreamEpochRegistry {

    public static final Duration KEY_RETENTION = Duration.ofDays(7);
    public static final long DEFAULT_MAX_PAYLOAD_BYTES = 16L * 1024L * 1024L;

    /**
     * KEYS: [1]=epochKey, [2]=metaKey, [3]=streamKey
     * ARGV: [1]=candidateEpoch, [2]=epochRetentionMs, [3]=newInstanceId, [4]=runId, [5]=maxPayloadBytes
     */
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
                            + "local metaExists = redis.call('EXISTS', KEYS[2]) "
                            + "local completeness = redis.call('HGET', KEYS[2], 'completeness') "
                            + "local curBytes = tonumber(redis.call('HGET', KEYS[2], 'payload_bytes') or '0') or 0 "
                            + "local maxBytes = tonumber(ARGV[5]) or 16777216 "
                            + "local instanceId = ARGV[3] "
                            + "local payloadBytes = '0' "
                            + "if metaExists == 0 or completeness ~= 'complete' or curBytes >= maxBytes then "
                            + "  redis.call('DEL', KEYS[3], KEYS[2]) "
                            + "else "
                            + "  local existingInst = redis.call('HGET', KEYS[2], 'stream_instance_id') "
                            + "  if not existingInst or existingInst == '' then "
                            + "    redis.call('DEL', KEYS[3], KEYS[2]) "
                            + "  else "
                            + "    instanceId = existingInst "
                            + "    payloadBytes = tostring(curBytes) "
                            + "    redis.call('PERSIST', KEYS[3]) "
                            + "    redis.call('PERSIST', KEYS[2]) "
                            + "  end "
                            + "end "
                            + "local startId = redis.call('XADD', KEYS[3], '*', "
                            + "  'kind', 'epoch_started', "
                            + "  'run_id', ARGV[4], "
                            + "  'execution_epoch', candidate, "
                            + "  'stream_instance_id', instanceId) "
                            + "redis.call('HSET', KEYS[2], "
                            + "  'stream_instance_id', instanceId, "
                            + "  'execution_epoch', candidate, "
                            + "  'epoch_start_id', startId, "
                            + "  'completeness', 'complete', "
                            + "  'incomplete_reason', '', "
                            + "  'payload_bytes', payloadBytes, "
                            + "  'last_delta_seq', '0', "
                            + "  'last_delta_stream_id', '') "
                            + "redis.call('SET', KEYS[1], candidate, 'PX', ARGV[2]) "
                            + "return 1",
                    Long.class);

    private final RunMapper runMapper;
    private final StringRedisTemplate redisTemplate;
    private final Clock clock;
    private final Duration epochRetention;
    private final long maxPayloadBytes;

    @Autowired
    public RunStreamEpochRegistry(
            RunMapper runMapper,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            Clock clock,
            ObjectProvider<AthenaProperties> propertiesProvider) {
        this(
                runMapper,
                redisTemplateProvider.getIfAvailable(),
                clock,
                propertiesProvider.getIfAvailable());
    }

    RunStreamEpochRegistry(RunMapper runMapper, StringRedisTemplate redisTemplate, Clock clock) {
        this(runMapper, redisTemplate, clock, null);
    }

    RunStreamEpochRegistry(
            RunMapper runMapper,
            StringRedisTemplate redisTemplate,
            Clock clock,
            AthenaProperties properties) {
        this.runMapper = runMapper;
        this.redisTemplate = redisTemplate;
        this.clock = clock;
        RunStreamProperties streamProps =
                properties != null && properties.getRunStream() != null
                        ? properties.getRunStream()
                        : new RunStreamProperties();
        this.epochRetention = Duration.ofDays(Math.max(1, streamProps.getEpochRetentionDays()));
        this.maxPayloadBytes = Math.max(1024L, streamProps.getMaxPayloadBytesPerRun());
    }

    public static String keyForRun(String runId) {
        return RunStreamProtocol.epochKey(runId);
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
                        List.of(
                                RunStreamProtocol.epochKey(runId),
                                RunStreamProtocol.metaKey(runId),
                                RunStreamProtocol.streamKey(runId)),
                        Long.toString(executionEpoch),
                        Long.toString(epochRetention.toMillis()),
                        Ids.newId("strminst"),
                        runId,
                        Long.toString(maxPayloadBytes));
        return Long.valueOf(1L).equals(registered);
    }
}
