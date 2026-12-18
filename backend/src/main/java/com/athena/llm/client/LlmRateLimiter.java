package com.athena.llm.client;

import com.athena.config.properties.LlmProperties;
import com.athena.llm.client.LocalLlmRateLimiterBackend.LocalRejectedException;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import com.athena.llm.client.RedisLlmRateLimiterBackend.RedisAcquireResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 全局 LLM 并发配额与 RPM 速率限制器。
 * <p>
 * 优先使用 Redis Lua 原子脚本 + ZSET 租约 + Watchdog 心跳续期实现跨实例分布式限流；
 * 当未配置 Redis 或运行期发生 Redis 访问异常时，自动进入短暂冷却期并无缝降级为进程内动态内存限流。
 */
@Component
public final class LlmRateLimiter implements DisposableBean {

    static final String DEFAULT_KEY_PREFIX = "athena:llm:rl:";

    private static final Logger log = LoggerFactory.getLogger(LlmRateLimiter.class);
    private static final int DEFAULT_MAX_BUCKETS = 1_024;
    private static final long REDIS_FALLBACK_COOLDOWN_MILLIS = 5_000L;
    private static final long INITIAL_BACKOFF_MILLIS = 50L;
    private static final long MAX_BACKOFF_MILLIS = 250L;

    private static final String OTHER_BUCKET_LABEL = "_other";

    private final int defaultMaxConcurrentPerModel;
    private final int defaultMaxRpmPerModel;
    private final long acquireTimeoutNanos;
    private final long redisFallbackCooldownMillis;
    private final long redisFallbackCooldownNanos;
    private final int maxTrackedMetricBuckets;
    private final LongSupplier nanoTimeSupplier;
    private final LocalLlmRateLimiterBackend localBackend;
    @Nullable
    private final RedisLlmRateLimiterBackend redisBackend;
    private final AtomicLong redisFallbackUntilNanos = new AtomicLong(0L);
    private final AtomicBoolean inRedisFallback = new AtomicBoolean(false);
    private final LongAdder acquiredCount = new LongAdder();
    private final LongAdder cancelledCount = new LongAdder();
    private final LongAdder redisFallbackCount = new LongAdder();
    private final LongAdder totalWaitMillis = new LongAdder();
    private final AtomicLong maxWaitMillis = new AtomicLong(0L);
    private final EnumMap<RejectReason, LongAdder> rejectedByReason = initReasonCounters();
    private final ConcurrentHashMap<String, LongAdder> rejectedByBucket = new ConcurrentHashMap<>();

    @Autowired
    public LlmRateLimiter(
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            LlmProperties properties) {
        this(
                redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null,
                DEFAULT_KEY_PREFIX,
                properties != null ? properties : LlmProperties.defaults(),
                DEFAULT_MAX_BUCKETS);
    }

    public LlmRateLimiter(LlmProperties properties) {
        this(null, DEFAULT_KEY_PREFIX, properties != null ? properties : LlmProperties.defaults(),
                DEFAULT_MAX_BUCKETS);
    }

    public LlmRateLimiter(
            int maxConcurrentPerModel,
            int maxConcurrentBackground,
            long acquireTimeoutMillis,
            int maxRpmPerModel) {
        this(
                null,
                DEFAULT_KEY_PREFIX,
                maxConcurrentPerModel,
                maxConcurrentBackground,
                acquireTimeoutMillis,
                maxRpmPerModel,
                30_000L,
                10_000L,
                DEFAULT_MAX_BUCKETS,
                true);
    }

    LlmRateLimiter(
            int maxConcurrentPerModel,
            int maxConcurrentBackground,
            long acquireTimeoutMillis,
            int maxRpmPerModel,
            int maxBuckets) {
        this(
                null,
                DEFAULT_KEY_PREFIX,
                maxConcurrentPerModel,
                maxConcurrentBackground,
                acquireTimeoutMillis,
                maxRpmPerModel,
                30_000L,
                10_000L,
                maxBuckets,
                true);
    }

    LlmRateLimiter(
            @Nullable StringRedisTemplate redisTemplate,
            String keyPrefix,
            LlmProperties properties,
            int maxBuckets) {
        this(
                redisTemplate,
                keyPrefix,
                properties.maxConcurrentPerModel(),
                properties.maxConcurrentBackground(),
                properties.rateLimitAcquireTimeoutMillis(),
                properties.maxRpmPerModel(),
                properties.rateLimitLeaseMillis(),
                properties.rateLimitRenewIntervalMillis(),
                maxBuckets,
                true);
    }

    LlmRateLimiter(
            @Nullable StringRedisTemplate redisTemplate,
            String keyPrefix,
            int maxConcurrentPerModel,
            int maxConcurrentBackground,
            long acquireTimeoutMillis,
            int maxRpmPerModel,
            long leaseMillis,
            long renewIntervalMillis,
            int maxBuckets) {
        this(
                redisTemplate,
                keyPrefix,
                maxConcurrentPerModel,
                maxConcurrentBackground,
                acquireTimeoutMillis,
                maxRpmPerModel,
                leaseMillis,
                renewIntervalMillis,
                maxBuckets,
                true);
    }

    LlmRateLimiter(
            @Nullable StringRedisTemplate redisTemplate,
            String keyPrefix,
            int maxConcurrentPerModel,
            int maxConcurrentBackground,
            long acquireTimeoutMillis,
            int maxRpmPerModel,
            long leaseMillis,
            long renewIntervalMillis,
            int maxBuckets,
            boolean autoStartRedisRenew) {
        this(
                redisTemplate,
                keyPrefix,
                maxConcurrentPerModel,
                maxConcurrentBackground,
                acquireTimeoutMillis,
                maxRpmPerModel,
                leaseMillis,
                renewIntervalMillis,
                maxBuckets,
                autoStartRedisRenew,
                REDIS_FALLBACK_COOLDOWN_MILLIS,
                System::nanoTime);
    }

    LlmRateLimiter(
            @Nullable StringRedisTemplate redisTemplate,
            String keyPrefix,
            int maxConcurrentPerModel,
            int maxConcurrentBackground,
            long acquireTimeoutMillis,
            int maxRpmPerModel,
            long leaseMillis,
            long renewIntervalMillis,
            int maxBuckets,
            boolean autoStartRedisRenew,
            long redisFallbackCooldownMillis,
            @Nullable LongSupplier nanoTimeSupplier) {
        this.defaultMaxConcurrentPerModel = Math.max(1, maxConcurrentPerModel);
        this.defaultMaxRpmPerModel = Math.max(0, maxRpmPerModel);
        this.acquireTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, acquireTimeoutMillis));
        this.redisFallbackCooldownMillis = Math.max(1L, redisFallbackCooldownMillis);
        this.redisFallbackCooldownNanos = TimeUnit.MILLISECONDS.toNanos(this.redisFallbackCooldownMillis);
        this.maxTrackedMetricBuckets = Math.max(1, maxBuckets);
        this.nanoTimeSupplier = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        this.localBackend = new LocalLlmRateLimiterBackend(
                maxConcurrentBackground, maxBuckets, this.nanoTimeSupplier);
        this.redisBackend = redisTemplate != null
                ? new RedisLlmRateLimiterBackend(
                        redisTemplate,
                        keyPrefix,
                        maxConcurrentBackground,
                        leaseMillis,
                        renewIntervalMillis,
                        () -> isInRedisCooldown(this.nanoTimeSupplier.getAsLong()),
                        ex -> enterRedisFallback("renew", ex),
                        autoStartRedisRenew)
                : null;
    }

    public enum RejectReason {
        BACKGROUND_CONCURRENCY("background_concurrency", "LLM background concurrency quota exhausted"),
        MODEL_CONCURRENCY("model_concurrency", "LLM model concurrency quota exhausted"),
        MODEL_RPM("model_rpm", "LLM model RPM limit reached"),
        QUOTA_EXHAUSTED("quota_exhausted", "LLM rate limit exceeded");

        private final String label;
        private final String message;

        RejectReason(String label, String message) {
            this.label = label;
            this.message = message;
        }

        public String label() {
            return label;
        }

        public String message() {
            return message;
        }

        static RejectReason fromRedisCode(int reasonCode) {
            return switch (reasonCode) {
                case 1 -> BACKGROUND_CONCURRENCY;
                case 2 -> MODEL_CONCURRENCY;
                case 3 -> MODEL_RPM;
                default -> QUOTA_EXHAUSTED;
            };
        }
    }

    public record AcquireRequest(
            String bucketKey,
            int maxConcurrency,
            int maxRpm,
            boolean background,
            @Nullable BooleanSupplier cancellationCheck) {
    }

    /**
     * 限流器运行期指标快照（零外部依赖进程内原子计数，便于直接暴露或后续接入 Micrometer/Actuator）。
     */
    public record MetricsSnapshot(
            long acquiredCount,
            long rejectedCount,
            Map<String, Long> rejectedByReason,
            Map<String, Long> rejectedByBucket,
            long cancelledCount,
            long redisFallbackCount,
            boolean inRedisFallback,
            int activeRedisLeases,
            long totalWaitMillis,
            long maxWaitMillis) {
    }

    public static String modelKey(String normalizedBaseUrl, String model) {
        String base = normalizedBaseUrl != null ? normalizedBaseUrl : "";
        String modelName = model != null ? model.strip() : "";
        return base + "|" + modelName;
    }

    /**
     * 生成模型维度的限流桶标识：优先使用 ModelProfile ID；缺失时对 baseUrl|model 计算 SHA-256 前 16 字节十六进制摘要。
     */
    public static String profileBucketKey(
            @Nullable String profileId,
            @Nullable String normalizedBaseUrl,
            @Nullable String model) {
        if (profileId != null && !profileId.isBlank()) {
            return profileId.strip();
        }
        String fallback = modelKey(normalizedBaseUrl, model);
        return sha256Prefix16Hex(fallback);
    }

    public Permit acquire(
            String bucketKey, boolean background, @Nullable BooleanSupplier cancellationCheck) {
        return acquire(new AcquireRequest(
                bucketKey,
                defaultMaxConcurrentPerModel,
                defaultMaxRpmPerModel,
                background,
                cancellationCheck));
    }

    public Permit acquire(AcquireRequest request) {
        String bucketKey = request.bucketKey() != null && !request.bucketKey().isBlank()
                ? request.bucketKey().strip()
                : "default";
        int maxConc = request.maxConcurrency() > 0 ? request.maxConcurrency() : defaultMaxConcurrentPerModel;
        int maxRpm = Math.max(0, request.maxRpm());
        AcquireRequest normalized = new AcquireRequest(
                bucketKey, maxConc, maxRpm, request.background(), request.cancellationCheck());

        long startNanos = nanoTimeSupplier.getAsLong();
        long deadlineNanos = startNanos + acquireTimeoutNanos;

        if (redisBackend != null && !isInRedisCooldown(startNanos)) {
            return acquireViaRedisWithFallback(normalized, startNanos, deadlineNanos);
        }
        return acquireViaLocal(normalized, startNanos, deadlineNanos);
    }

    @Override
    public void destroy() {
        if (redisBackend != null) {
            redisBackend.destroy();
        }
    }

    public MetricsSnapshot metricsSnapshot() {
        Map<String, Long> reasonSnapshot = new LinkedHashMap<>();
        long totalRejected = 0L;
        for (RejectReason reason : RejectReason.values()) {
            long count = rejectedByReason.get(reason).sum();
            totalRejected += count;
            if (count > 0L) {
                reasonSnapshot.put(reason.label(), count);
            }
        }
        Map<String, Long> bucketSnapshot = new LinkedHashMap<>();
        rejectedByBucket.forEach((key, adder) -> {
            long count = adder.sum();
            if (count > 0L) {
                bucketSnapshot.put(key, count);
            }
        });
        int activeLeases = redisBackend != null ? redisBackend.activeLeaseCount() : 0;
        return new MetricsSnapshot(
                acquiredCount.sum(),
                totalRejected,
                Collections.unmodifiableMap(reasonSnapshot),
                Collections.unmodifiableMap(bucketSnapshot),
                cancelledCount.sum(),
                redisFallbackCount.sum(),
                inRedisFallback.get(),
                activeLeases,
                totalWaitMillis.sum(),
                maxWaitMillis.get());
    }

    int bucketCount() {
        return localBackend.bucketCount();
    }

    boolean isRedisBacked() {
        return redisBackend != null;
    }

    private Permit acquireViaRedisWithFallback(
            AcquireRequest request, long startNanos, long deadlineNanos) {
        long backoffMillis = INITIAL_BACKOFF_MILLIS;
        while (true) {
            try {
                checkCancelled(request.cancellationCheck());
            } catch (LlmClientException cancelledEx) {
                recordCancelled(startNanos);
                throw cancelledEx;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new LlmClientException("llm_interrupted", 0, "LLM rate limit wait interrupted", null);
            }
            RedisAcquireResult result;
            try {
                result = redisBackend.acquireOnce(
                        request.bucketKey(),
                        request.maxConcurrency(),
                        request.maxRpm(),
                        request.background());
            } catch (DataAccessException | IllegalStateException e) {
                enterRedisFallback("acquire", e);
                return acquireViaLocal(request, startNanos, deadlineNanos);
            }

            if (inRedisFallback.compareAndSet(true, false)) {
                log.info("llm_rate_limit_redis_recovered bucketKey={}", request.bucketKey());
            }

            if (result.acquired()) {
                recordAcquired(startNanos);
                RedisLlmRateLimiterBackend.ActiveLease lease = result.lease();
                return new Permit(() -> redisBackend.release(lease));
            }

            long nowNanos = nanoTimeSupplier.getAsLong();
            long remainingNanos = deadlineNanos - nowNanos;
            if (remainingNanos <= 0L) {
                RejectReason reason = RejectReason.fromRedisCode(result.reasonCode());
                long waitMillis = elapsedMillis(startNanos, nowNanos);
                recordRejected(request.bucketKey(), reason, waitMillis);
                log.warn(
                        "llm_rate_limit_rejected backend=redis bucketKey={} background={} reason={} waitMillis={}",
                        request.bucketKey(),
                        request.background(),
                        reason.label(),
                        waitMillis);
                throw new LlmClientException("llm_rate_limited", 429, reason.message(), null);
            }

            long sleepMillis;
            if (result.reasonCode() == 3) {
                sleepMillis = Math.min(Math.max(1L, result.waitHintMs()), MAX_BACKOFF_MILLIS);
            } else {
                sleepMillis = jitteredMillis(backoffMillis);
                backoffMillis = Math.min(MAX_BACKOFF_MILLIS, (long) Math.ceil(backoffMillis * 1.5));
            }

            long remainingMillis = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
            sleepQuietly(Math.min(sleepMillis, remainingMillis));
        }
    }

    private Permit acquireViaLocal(AcquireRequest request, long startNanos, long deadlineNanos) {
        try {
            Permit permit = localBackend.acquire(request, deadlineNanos);
            recordAcquired(startNanos);
            return permit;
        } catch (LocalRejectedException ex) {
            RejectReason reason = ex.reason();
            long waitMillis = elapsedMillis(startNanos, nanoTimeSupplier.getAsLong());
            recordRejected(request.bucketKey(), reason, waitMillis);
            log.warn(
                    "llm_rate_limit_rejected backend=local bucketKey={} background={} reason={} waitMillis={}",
                    request.bucketKey(),
                    request.background(),
                    reason.label(),
                    waitMillis);
            throw new LlmClientException("llm_rate_limited", 429, reason.message(), null);
        } catch (LlmClientException ex) {
            if ("llm_cancelled".equals(ex.getErrorCode())) {
                recordCancelled(startNanos);
            }
            throw ex;
        }
    }

    private boolean isInRedisCooldown(long nowNanos) {
        long until = redisFallbackUntilNanos.get();
        return until != 0L && (until - nowNanos) > 0L;
    }

    private void enterRedisFallback(String operation, RuntimeException ex) {
        redisFallbackUntilNanos.set(nanoTimeSupplier.getAsLong() + redisFallbackCooldownNanos);
        inRedisFallback.set(true);
        redisFallbackCount.increment();
        log.warn(
                "llm_rate_limit_redis_fallback operation={} errorType={} cooldownMillis={}",
                operation,
                ex.getClass().getSimpleName(),
                redisFallbackCooldownMillis);
    }

    private void recordAcquired(long startNanos) {
        acquiredCount.increment();
        recordWaitMillis(elapsedMillis(startNanos, nanoTimeSupplier.getAsLong()));
    }

    private void recordCancelled(long startNanos) {
        cancelledCount.increment();
        recordWaitMillis(elapsedMillis(startNanos, nanoTimeSupplier.getAsLong()));
    }

    private void recordRejected(String bucketKey, RejectReason reason, long waitMillis) {
        rejectedByReason.get(reason).increment();
        String trackedBucket = bucketKey;
        if (!rejectedByBucket.containsKey(trackedBucket)
                && rejectedByBucket.size() >= maxTrackedMetricBuckets) {
            trackedBucket = OTHER_BUCKET_LABEL;
        }
        rejectedByBucket.computeIfAbsent(trackedBucket, ignored -> new LongAdder()).increment();
        recordWaitMillis(waitMillis);
    }

    private void recordWaitMillis(long waitMillis) {
        if (waitMillis <= 0L) {
            return;
        }
        totalWaitMillis.add(waitMillis);
        maxWaitMillis.accumulateAndGet(waitMillis, Math::max);
    }

    private static long elapsedMillis(long startNanos, long endNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, endNanos - startNanos));
    }

    private static EnumMap<RejectReason, LongAdder> initReasonCounters() {
        EnumMap<RejectReason, LongAdder> map = new EnumMap<>(RejectReason.class);
        for (RejectReason reason : RejectReason.values()) {
            map.put(reason, new LongAdder());
        }
        return map;
    }

    static void checkCancelled(@Nullable BooleanSupplier cancellationCheck) {
        if (cancellationCheck != null && cancellationCheck.getAsBoolean()) {
            throw new LlmClientException("llm_cancelled", "LLM stream cancelled");
        }
    }

    private static long jitteredMillis(long baseMillis) {
        double factor = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Math.max(1L, Math.round(baseMillis * factor));
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0L) {
            return;
        }
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmClientException("llm_interrupted", 0, "LLM rate limit wait interrupted", e);
        }
    }

    private static String sha256Prefix16Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    public static final class Permit implements AutoCloseable {
        private final Runnable releaseAction;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        Permit(Runnable releaseAction) {
            this.releaseAction = releaseAction;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (releaseAction != null) {
                releaseAction.run();
            }
        }
    }
}
