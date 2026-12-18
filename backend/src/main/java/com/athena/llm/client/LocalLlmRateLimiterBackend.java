package com.athena.llm.client;

import com.athena.llm.client.LlmRateLimiter.AcquireRequest;
import com.athena.llm.client.LlmRateLimiter.Permit;
import com.athena.llm.client.LlmRateLimiter.RejectReason;
import com.athena.llm.client.OpenAiStreamingClient.LlmClientException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * 进程内 LLM 限流后端：基于动态并发计数器与本地 60 秒滑动窗口，支持运行期按请求即时调整上限与空闲桶淘汰。
 */
final class LocalLlmRateLimiterBackend {

    private static final long RPM_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final long POLL_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private final int maxConcurrentBackground;
    private final int maxBuckets;
    private final LongSupplier nanoTimeSupplier;
    private final ReentrantLock bgLock = new ReentrantLock(true);
    private final Condition bgAvailable = bgLock.newCondition();
    private int bgInFlight;
    private final ConcurrentHashMap<String, LocalModelBucket> buckets = new ConcurrentHashMap<>();

    LocalLlmRateLimiterBackend(int maxConcurrentBackground, int maxBuckets) {
        this(maxConcurrentBackground, maxBuckets, System::nanoTime);
    }

    LocalLlmRateLimiterBackend(
            int maxConcurrentBackground, int maxBuckets, LongSupplier nanoTimeSupplier) {
        this.maxConcurrentBackground = Math.max(1, maxConcurrentBackground);
        this.maxBuckets = Math.max(1, maxBuckets);
        this.nanoTimeSupplier = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
    }

    Permit acquire(AcquireRequest request, long deadlineNanos) {
        boolean backgroundAcquired = false;
        LocalModelBucket bucket = null;
        boolean modelAcquired = false;
        try {
            if (request.background()) {
                acquireBackground(deadlineNanos, request.cancellationCheck());
                backgroundAcquired = true;
            }
            while (true) {
                LlmRateLimiter.checkCancelled(request.cancellationCheck());
                checkInterrupted();
                bucket = getOrCreateBucket(request.bucketKey());
                if (bucket.tryAcquire(
                        Math.max(1, request.maxConcurrency()),
                        Math.max(0, request.maxRpm()),
                        deadlineNanos,
                        request.cancellationCheck() != null)) {
                    modelAcquired = true;
                    break;
                }
                // 桶在等待前被并发淘汰，重新获取新桶后重试
            }
            LocalModelBucket acquiredBucket = bucket;
            boolean releaseBg = backgroundAcquired;
            return new Permit(() -> {
                acquiredBucket.release();
                if (releaseBg) {
                    releaseBackground();
                }
            });
        } catch (RuntimeException ex) {
            if (modelAcquired && bucket != null) {
                bucket.release();
            }
            if (backgroundAcquired) {
                releaseBackground();
            }
            throw ex;
        }
    }

    int bucketCount() {
        return buckets.size();
    }

    private void acquireBackground(long deadlineNanos, BooleanSupplier cancellationCheck) {
        while (true) {
            LlmRateLimiter.checkCancelled(cancellationCheck);
            checkInterrupted();
            boolean acquired = false;
            bgLock.lock();
            try {
                if (bgInFlight < maxConcurrentBackground) {
                    bgInFlight++;
                    acquired = true;
                } else {
                    long remaining = deadlineNanos - nanoTimeSupplier.getAsLong();
                    if (remaining <= 0L) {
                        throw new LocalRejectedException(RejectReason.BACKGROUND_CONCURRENCY);
                    }
                    long waitNanos = cancellationCheck != null
                            ? Math.min(remaining, POLL_SLICE_NANOS)
                            : remaining;
                    awaitNanos(bgAvailable, waitNanos, "LLM rate limit wait interrupted");
                }
            } finally {
                bgLock.unlock();
            }
            if (acquired) {
                return;
            }
        }
    }

    private void releaseBackground() {
        bgLock.lock();
        try {
            if (bgInFlight > 0) {
                bgInFlight--;
            }
            bgAvailable.signalAll();
        } finally {
            bgLock.unlock();
        }
    }

    private LocalModelBucket getOrCreateBucket(String bucketKey) {
        String key = bucketKey != null ? bucketKey : "";
        LocalModelBucket existing = buckets.get(key);
        if (existing != null && !existing.isEvicted()) {
            return existing;
        }
        if (buckets.size() >= maxBuckets) {
            evictIdleBuckets();
        }
        return buckets.compute(key, (ignored, current) -> {
            if (current != null && !current.isEvicted()) {
                return current;
            }
            return new LocalModelBucket(nanoTimeSupplier);
        });
    }

    private void evictIdleBuckets() {
        long now = nanoTimeSupplier.getAsLong();
        Iterator<Map.Entry<String, LocalModelBucket>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, LocalModelBucket> entry = it.next();
            if (entry.getValue().tryMarkEvictedIfIdle(now)) {
                it.remove();
            }
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new LlmClientException("llm_interrupted", 0, "LLM rate limit wait interrupted", null);
        }
    }

    private static void awaitNanos(Condition condition, long waitNanos, String interruptMessage) {
        if (waitNanos <= 0L) {
            return;
        }
        try {
            condition.awaitNanos(waitNanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmClientException("llm_interrupted", 0, interruptMessage, e);
        }
    }

    private static final class LocalModelBucket {
        private final LongSupplier nanoTimeSupplier;
        private final ReentrantLock lock = new ReentrantLock(true);
        private final Condition available = lock.newCondition();
        private final Deque<Long> requestTimestamps = new ArrayDeque<>();
        private int inFlight;
        private volatile boolean evicted;

        LocalModelBucket(LongSupplier nanoTimeSupplier) {
            this.nanoTimeSupplier = nanoTimeSupplier;
        }

        boolean isEvicted() {
            return evicted;
        }

        boolean tryMarkEvictedIfIdle(long now) {
            lock.lock();
            try {
                purgeExpiredRpmLocked(now);
                if (inFlight <= 0 && requestTimestamps.isEmpty()) {
                    evicted = true;
                    available.signalAll();
                    return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        boolean tryAcquire(
                int maxConcurrency,
                int maxRpm,
                long deadlineNanos,
                boolean pollForCancellation) {
            lock.lock();
            try {
                if (evicted) {
                    return false;
                }
                long now = nanoTimeSupplier.getAsLong();
                if (maxRpm > 0) {
                    purgeExpiredRpmLocked(now);
                }
                boolean concurrencyOk = inFlight < maxConcurrency;
                boolean rpmOk = maxRpm <= 0 || requestTimestamps.size() < maxRpm;
                if (concurrencyOk && rpmOk) {
                    inFlight++;
                    if (maxRpm > 0) {
                        requestTimestamps.addLast(now);
                    }
                    return true;
                }
                long remaining = deadlineNanos - now;
                if (remaining <= 0L) {
                    RejectReason reason = !concurrencyOk
                            ? RejectReason.MODEL_CONCURRENCY
                            : RejectReason.MODEL_RPM;
                    throw new LocalRejectedException(reason);
                }
                long waitNanos = remaining;
                if (!rpmOk && concurrencyOk) {
                    Long oldest = requestTimestamps.peekFirst();
                    if (oldest != null) {
                        waitNanos = Math.max(1L, Math.min((oldest + RPM_WINDOW_NANOS) - now, remaining));
                    }
                }
                if (pollForCancellation) {
                    waitNanos = Math.min(waitNanos, POLL_SLICE_NANOS);
                }
                awaitNanos(available, waitNanos, "LLM rate limit wait interrupted");
                return false;
            } finally {
                lock.unlock();
            }
        }

        void release() {
            lock.lock();
            try {
                if (inFlight > 0) {
                    inFlight--;
                }
                available.signalAll();
            } finally {
                lock.unlock();
            }
        }

        private void purgeExpiredRpmLocked(long now) {
            long cutoff = now - RPM_WINDOW_NANOS;
            while (!requestTimestamps.isEmpty() && requestTimestamps.peekFirst() <= cutoff) {
                requestTimestamps.pollFirst();
            }
        }
    }

    static final class LocalRejectedException extends RuntimeException {
        private final RejectReason reason;

        LocalRejectedException(RejectReason reason) {
            super(reason.message());
            this.reason = reason;
        }

        RejectReason reason() {
            return reason;
        }
    }
}
