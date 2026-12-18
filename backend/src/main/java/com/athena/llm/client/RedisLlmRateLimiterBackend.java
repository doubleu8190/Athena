package com.athena.llm.client;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Redis 分布式 LLM 限流后端：使用 Lua 原子脚本管理 ZSET 租约并发桶与 60 秒 RPM 滑动窗口，
 * 并通过后台守护线程（Watchdog）对活跃租约定期续期，防止长耗时流式调用被误回收。
 * <p>
 * 说明：当前多 Key Lua 脚本面向单节点或哨兵模式 Redis；若未来切换为 Redis Cluster，
 * 可拆分为「后台并发 -> 模型并发 -> RPM」三步单 Key Lua 调用并在失败时补偿释放，或统一 Key Hash Tag。
 */
final class RedisLlmRateLimiterBackend {

    private static final Logger log = LoggerFactory.getLogger(RedisLlmRateLimiterBackend.class);
    private static final long RPM_WINDOW_MILLIS = 60_000L;
    private static final long MIN_LEASE_MILLIS = 300L;
    private static final int RENEW_BATCH_SIZE = 64;

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ACQUIRE_SCRIPT = new DefaultRedisScript<>(
            "if redis.replicate_commands then redis.replicate_commands() end "
                    + "local t = redis.call('TIME') "
                    + "local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) "
                    + "local needBg = tonumber(ARGV[1]) "
                    + "local maxBg = tonumber(ARGV[2]) "
                    + "local maxConc = tonumber(ARGV[3]) "
                    + "local maxRpm = tonumber(ARGV[4]) "
                    + "local leaseTtlMs = tonumber(ARGV[5]) "
                    + "local rpmWindowMs = tonumber(ARGV[6]) "
                    + "local permitId = ARGV[7] "
                    + "if needBg == 1 then "
                    + "  redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', nowMs) "
                    + "  if redis.call('ZCARD', KEYS[1]) >= maxBg then "
                    + "    return {0, 1, 0} "
                    + "  end "
                    + "end "
                    + "redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', nowMs) "
                    + "if redis.call('ZCARD', KEYS[2]) >= maxConc then "
                    + "  return {0, 2, 0} "
                    + "end "
                    + "if maxRpm > 0 then "
                    + "  local cutoff = nowMs - rpmWindowMs "
                    + "  redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', cutoff) "
                    + "  if redis.call('ZCARD', KEYS[3]) >= maxRpm then "
                    + "    local oldest = redis.call('ZRANGE', KEYS[3], 0, 0, 'WITHSCORES') "
                    + "    local waitMs = 50 "
                    + "    if oldest[2] then "
                    + "      waitMs = math.max(1, (tonumber(oldest[2]) + rpmWindowMs) - nowMs) "
                    + "    end "
                    + "    return {0, 3, waitMs} "
                    + "  end "
                    + "end "
                    + "local leaseExpireAt = nowMs + leaseTtlMs "
                    + "local concKeyTtl = leaseTtlMs * 2 "
                    + "if needBg == 1 then "
                    + "  redis.call('ZADD', KEYS[1], leaseExpireAt, permitId) "
                    + "  redis.call('PEXPIRE', KEYS[1], concKeyTtl) "
                    + "end "
                    + "redis.call('ZADD', KEYS[2], leaseExpireAt, permitId) "
                    + "redis.call('PEXPIRE', KEYS[2], concKeyTtl) "
                    + "if maxRpm > 0 then "
                    + "  redis.call('ZADD', KEYS[3], nowMs, permitId) "
                    + "  redis.call('PEXPIRE', KEYS[3], rpmWindowMs + 10000) "
                    + "end "
                    + "return {1, 0, 0}",
            List.class);

    private static final DefaultRedisScript<Long> RENEW_BATCH_SCRIPT = new DefaultRedisScript<>(
            "if redis.replicate_commands then redis.replicate_commands() end "
                    + "local t = redis.call('TIME') "
                    + "local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000) "
                    + "local leaseTtlMs = tonumber(ARGV[1]) "
                    + "local count = tonumber(ARGV[2]) "
                    + "local leaseExpireAt = nowMs + leaseTtlMs "
                    + "local concKeyTtl = leaseTtlMs * 2 "
                    + "local bgKey = KEYS[1] "
                    + "local renewed = 0 "
                    + "local bgTouched = false "
                    + "for i = 1, count do "
                    + "  local modelKey = KEYS[1 + i] "
                    + "  local permitId = ARGV[1 + i * 2] "
                    + "  local needBg = tonumber(ARGV[2 + i * 2]) "
                    + "  local touched = false "
                    + "  if redis.call('ZSCORE', modelKey, permitId) then "
                    + "    redis.call('ZADD', modelKey, leaseExpireAt, permitId) "
                    + "    redis.call('PEXPIRE', modelKey, concKeyTtl) "
                    + "    touched = true "
                    + "  end "
                    + "  if needBg == 1 and redis.call('ZSCORE', bgKey, permitId) then "
                    + "    redis.call('ZADD', bgKey, leaseExpireAt, permitId) "
                    + "    bgTouched = true "
                    + "    touched = true "
                    + "  end "
                    + "  if touched then "
                    + "    renewed = renewed + 1 "
                    + "  end "
                    + "end "
                    + "if bgTouched then "
                    + "  redis.call('PEXPIRE', bgKey, concKeyTtl) "
                    + "end "
                    + "return renewed",
            Long.class);

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "redis.call('ZREM', KEYS[1], ARGV[2]) "
                    + "if tonumber(ARGV[1]) == 1 then "
                    + "  redis.call('ZREM', KEYS[2], ARGV[2]) "
                    + "end "
                    + "return 1",
            Long.class);

    record RedisAcquireResult(boolean acquired, int reasonCode, long waitHintMs, ActiveLease lease) {
    }

    record ActiveLease(
            String permitId,
            String bucketKey,
            String modelConcKey,
            String bgConcKey,
            boolean background) {
    }

    private final StringRedisTemplate redisTemplate;
    private final String keyPrefix;
    private final int maxConcurrentBackground;
    private final long leaseMillis;
    private final String instanceId;
    private final AtomicLong permitSeq = new AtomicLong(0L);
    private final ConcurrentHashMap<String, ActiveLease> activeLeases = new ConcurrentHashMap<>();
    private final ScheduledExecutorService renewExecutor;
    private final BooleanSupplier skipRenewPredicate;
    private final Consumer<RuntimeException> onRenewFailure;

    RedisLlmRateLimiterBackend(
            StringRedisTemplate redisTemplate,
            String keyPrefix,
            int maxConcurrentBackground,
            long leaseMillis,
            long renewIntervalMillis,
            BooleanSupplier skipRenewPredicate,
            Consumer<RuntimeException> onRenewFailure) {
        this(
                redisTemplate,
                keyPrefix,
                maxConcurrentBackground,
                leaseMillis,
                renewIntervalMillis,
                skipRenewPredicate,
                onRenewFailure,
                true);
    }

    RedisLlmRateLimiterBackend(
            StringRedisTemplate redisTemplate,
            String keyPrefix,
            int maxConcurrentBackground,
            long leaseMillis,
            long renewIntervalMillis,
            BooleanSupplier skipRenewPredicate,
            Consumer<RuntimeException> onRenewFailure,
            boolean autoStartRenew) {
        this.redisTemplate = redisTemplate;
        this.keyPrefix = keyPrefix != null ? keyPrefix : LlmRateLimiter.DEFAULT_KEY_PREFIX;
        this.maxConcurrentBackground = Math.max(1, maxConcurrentBackground);
        this.leaseMillis = Math.max(MIN_LEASE_MILLIS, leaseMillis);
        this.instanceId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.skipRenewPredicate = skipRenewPredicate != null ? skipRenewPredicate : () -> false;
        this.onRenewFailure = onRenewFailure != null ? onRenewFailure : ignored -> {
        };
        if (autoStartRenew) {
            long effectiveRenewMs = Math.max(50L, Math.min(renewIntervalMillis, Math.max(50L, this.leaseMillis / 2 - 1)));
            this.renewExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "athena-llm-rl-renew");
                t.setDaemon(true);
                return t;
            });
            this.renewExecutor.scheduleWithFixedDelay(
                    this::renewActiveLeases, effectiveRenewMs, effectiveRenewMs, TimeUnit.MILLISECONDS);
        } else {
            this.renewExecutor = null;
        }
    }

    RedisAcquireResult acquireOnce(
            String bucketKey, int maxConcurrency, int maxRpm, boolean background) {
        String permitId = instanceId + ":" + permitSeq.incrementAndGet();
        String bgConcKey = bgConcKey();
        String modelConcKey = modelConcKey(bucketKey);
        String modelRpmKey = modelRpmKey(bucketKey);

        List<?> raw = redisTemplate.execute(
                ACQUIRE_SCRIPT,
                List.of(bgConcKey, modelConcKey, modelRpmKey),
                background ? "1" : "0",
                String.valueOf(maxConcurrentBackground),
                String.valueOf(Math.max(1, maxConcurrency)),
                String.valueOf(Math.max(0, maxRpm)),
                String.valueOf(leaseMillis),
                String.valueOf(RPM_WINDOW_MILLIS),
                permitId);

        if (raw == null || raw.size() < 3) {
            throw new IllegalStateException("Unexpected Redis Lua acquire result: " + raw);
        }
        long acquired = toLong(raw.get(0));
        int reasonCode = (int) toLong(raw.get(1));
        long waitHintMs = Math.max(0L, toLong(raw.get(2)));
        if (acquired == 1L) {
            ActiveLease lease = new ActiveLease(permitId, bucketKey, modelConcKey, bgConcKey, background);
            activeLeases.put(permitId, lease);
            return new RedisAcquireResult(true, 0, 0L, lease);
        }
        return new RedisAcquireResult(false, reasonCode, waitHintMs, null);
    }

    void release(ActiveLease lease) {
        if (lease == null) {
            return;
        }
        activeLeases.remove(lease.permitId());
        try {
            redisTemplate.execute(
                    RELEASE_SCRIPT,
                    List.of(lease.modelConcKey(), lease.bgConcKey()),
                    lease.background() ? "1" : "0",
                    lease.permitId());
        } catch (DataAccessException | IllegalStateException e) {
            log.warn(
                    "llm_rate_limit_release_failed bucketKey={} permitId={} errorType={}",
                    lease.bucketKey(),
                    lease.permitId(),
                    e.getClass().getSimpleName());
        }
    }

    void destroy() {
        if (renewExecutor != null) {
            renewExecutor.shutdownNow();
        }
        for (ActiveLease lease : List.copyOf(activeLeases.values())) {
            release(lease);
        }
    }

    int activeLeaseCount() {
        return activeLeases.size();
    }

    String bgConcKey() {
        return keyPrefix + "conc:bg";
    }

    String modelConcKey(String bucketKey) {
        return keyPrefix + "conc:profile:" + bucketKey;
    }

    String modelRpmKey(String bucketKey) {
        return keyPrefix + "rpm:profile:" + bucketKey;
    }

    private void renewActiveLeases() {
        if (activeLeases.isEmpty() || skipRenewPredicate.getAsBoolean()) {
            return;
        }
        List<ActiveLease> snapshot = List.copyOf(activeLeases.values());
        for (int start = 0; start < snapshot.size(); start += RENEW_BATCH_SIZE) {
            int end = Math.min(snapshot.size(), start + RENEW_BATCH_SIZE);
            if (!renewBatch(snapshot.subList(start, end))) {
                return;
            }
        }
    }

    private boolean renewBatch(List<ActiveLease> batch) {
        List<String> keys = new ArrayList<>(1 + batch.size());
        keys.add(bgConcKey());
        Object[] args = new Object[2 + batch.size() * 2];
        args[0] = String.valueOf(leaseMillis);
        args[1] = String.valueOf(batch.size());
        for (int i = 0; i < batch.size(); i++) {
            ActiveLease lease = batch.get(i);
            keys.add(lease.modelConcKey());
            args[2 + i * 2] = lease.permitId();
            args[3 + i * 2] = lease.background() ? "1" : "0";
        }
        try {
            redisTemplate.execute(RENEW_BATCH_SCRIPT, keys, args);
            return true;
        } catch (RuntimeException e) {
            ActiveLease first = batch.get(0);
            log.warn(
                    "llm_rate_limit_renew_failed batchSize={} firstBucketKey={} firstPermitId={} errorType={}",
                    batch.size(),
                    first.bucketKey(),
                    first.permitId(),
                    e.getClass().getSimpleName());
            onRenewFailure.accept(e);
            return false;
        }
    }

    private static long toLong(Object val) {
        if (val instanceof Number n) {
            return n.longValue();
        }
        if (val instanceof String s) {
            return Long.parseLong(s);
        }
        return 0L;
    }
}
