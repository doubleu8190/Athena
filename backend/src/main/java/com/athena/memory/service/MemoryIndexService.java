package com.athena.memory.service;

import com.athena.common.SearchTextTokenizer;
import com.athena.common.TextEmbeddingPort;
import com.athena.memory.client.MemoryQdrantClient;
import com.athena.memory.client.MemoryQdrantClient.MemoryPoint;
import com.athena.memory.client.MemoryQdrantClient.RankedMemoryPoint;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class MemoryIndexService {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexService.class);

    static final int DEFAULT_SEARCH_CONCURRENCY = 16;
    static final int DEFAULT_SEARCH_QUEUE_CAPACITY = 64;
    static final int DEFAULT_WRITE_QUEUE_CAPACITY = 512;
    static final int DEFAULT_PENDING_REINDEX_MAX_SIZE = 10_000;
    static final int DEFAULT_PENDING_PROJECT_DELETES_MAX_SIZE = 1_000;

    private static final long MIN_SEARCH_TIMEOUT_MS = 200L;
    private static final long MIN_QDRANT_SEARCH_REMAINING_MS = 50L;
    private static final long MIN_EMBEDDING_REMAINING_MS = 100L;
    private static final int DELETE_MAX_ATTEMPTS = 3;
    private static final long DELETE_FIRST_BACKOFF_MS = 200L;
    private static final long DELETE_RETRY_BACKOFF_MS = 500L;
    private static final long AWAIT_WRITES_TIMEOUT_SECONDS = 10L;
    private static final long AWAIT_WRITES_POLL_MS = 10L;

    private static final String COLUMN_ID = "id";
    private static final String COLUMN_EVAL_TRIAL_ID = "eval_trial_id";
    private static final String DEFAULT_SCOPE = "personal";
    private static final String DEFAULT_CATEGORY = "fact";

    public record SearchCandidatesResult(List<String> memoryIds, boolean degraded) {
    }

    public record ReconcileResult(int scanned, int deletedOrphans) {
    }

    private record EmbeddingAttempt(float[] vector, boolean degraded) {
    }

    private record PendingProjectDelete(String userId, String projectId) {
    }

    private final MemoryQdrantClient qdrantClient;
    private final TextEmbeddingPort embeddingClient;
    private final SearchTextTokenizer tokenizer;
    private final ExecutorService searchExecutor;
    private final Semaphore searchConcurrencyLimiter;
    private final Semaphore searchAdmissionLimiter;
    private final ThreadPoolExecutor writeExecutor;
    private final int pendingReindexMaxSize;
    private final int pendingProjectDeletesMaxSize;
    private final ConcurrentHashMap<String, Long> memoryEpochs = new ConcurrentHashMap<>();
    private final Set<String> pendingReindexIds = ConcurrentHashMap.newKeySet();
    private final Set<PendingProjectDelete> pendingProjectDeletes = ConcurrentHashMap.newKeySet();
    private final AtomicLong memoryEpochSequence = new AtomicLong();
    private final AtomicLong projectEpoch = new AtomicLong();
    private final AtomicLong writeDroppedTotal = new AtomicLong();
    private final AtomicLong pendingOverflowDroppedTotal = new AtomicLong();
    private final AtomicLong searchSubmittedTotal = new AtomicLong();

    @Autowired
    public MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer) {
        this(
                qdrantClient,
                embeddingClient,
                tokenizer,
                DEFAULT_SEARCH_CONCURRENCY,
                DEFAULT_SEARCH_QUEUE_CAPACITY,
                DEFAULT_WRITE_QUEUE_CAPACITY,
                DEFAULT_PENDING_REINDEX_MAX_SIZE,
                DEFAULT_PENDING_PROJECT_DELETES_MAX_SIZE);
    }

    MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer,
            int searchQueueCapacity,
            int writeQueueCapacity) {
        this(
                qdrantClient,
                embeddingClient,
                tokenizer,
                DEFAULT_SEARCH_CONCURRENCY,
                searchQueueCapacity,
                writeQueueCapacity,
                DEFAULT_PENDING_REINDEX_MAX_SIZE,
                DEFAULT_PENDING_PROJECT_DELETES_MAX_SIZE);
    }

    MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer,
            int searchQueueCapacity,
            int writeQueueCapacity,
            int pendingReindexMaxSize,
            int pendingProjectDeletesMaxSize) {
        this(
                qdrantClient,
                embeddingClient,
                tokenizer,
                DEFAULT_SEARCH_CONCURRENCY,
                searchQueueCapacity,
                writeQueueCapacity,
                pendingReindexMaxSize,
                pendingProjectDeletesMaxSize);
    }

    MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer,
            int searchConcurrency,
            int searchQueueCapacity,
            int writeQueueCapacity) {
        this(
                qdrantClient,
                embeddingClient,
                tokenizer,
                searchConcurrency,
                searchQueueCapacity,
                writeQueueCapacity,
                DEFAULT_PENDING_REINDEX_MAX_SIZE,
                DEFAULT_PENDING_PROJECT_DELETES_MAX_SIZE);
    }

    MemoryIndexService(
            MemoryQdrantClient qdrantClient,
            TextEmbeddingPort embeddingClient,
            SearchTextTokenizer tokenizer,
            int searchConcurrency,
            int searchQueueCapacity,
            int writeQueueCapacity,
            int pendingReindexMaxSize,
            int pendingProjectDeletesMaxSize) {
        this.qdrantClient = qdrantClient;
        this.embeddingClient = embeddingClient;
        this.tokenizer = tokenizer;
        this.pendingReindexMaxSize = Math.max(1, pendingReindexMaxSize);
        this.pendingProjectDeletesMaxSize = Math.max(1, pendingProjectDeletesMaxSize);
        int effectiveSearchConcurrency = Math.max(1, searchConcurrency);
        this.searchConcurrencyLimiter = new Semaphore(effectiveSearchConcurrency);
        this.searchAdmissionLimiter = new Semaphore(effectiveSearchConcurrency + Math.max(1, searchQueueCapacity));
        this.searchExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("memory-search-worker-", 0).factory());
        ThreadFactory writeFactory = runnable -> {
            Thread thread = new Thread(runnable, "memory-index-writer");
            thread.setDaemon(true);
            return thread;
        };
        // 单线程有界串行写队列，确保同一记忆更新/删除有序执行并在下游阻塞时提供背压上限
        this.writeExecutor = new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, writeQueueCapacity)),
                writeFactory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        searchExecutor.shutdownNow();
        writeExecutor.shutdownNow();
    }

    public int getTrackedMemoryEpochCount() {
        return memoryEpochs.size();
    }

    public long getWriteDroppedTotal() {
        return writeDroppedTotal.get();
    }

    public long getPendingOverflowDroppedTotal() {
        return pendingOverflowDroppedTotal.get();
    }

    long getSearchSubmittedTotal() {
        return searchSubmittedTotal.get();
    }

    int getAvailableSearchAdmissionPermits() {
        return searchAdmissionLimiter.availablePermits();
    }

    public int getWriteQueueDepth() {
        return writeExecutor.getQueue().size();
    }

    public int getPendingReindexCount() {
        return pendingReindexIds.size();
    }

    public int getPendingProjectDeleteCount() {
        return pendingProjectDeletes.size();
    }

    public long getMemoryEpoch(String memoryId) {
        return memoryId == null ? 0L : memoryEpochs.getOrDefault(memoryId, 0L);
    }

    public void indexMemoryAsync(UserMemoryEntity entity) {
        if (entity == null || entity.getId() == null) {
            return;
        }
        UserMemoryEntity snapshot = copySnapshot(entity);
        long expectedProjectEpoch = projectEpoch.get();
        submitMemoryWrite(
                snapshot.getId(),
                "indexMemoryAsync memoryId=" + snapshot.getId(),
                expectedEpoch -> () -> indexMemorySync(snapshot, expectedEpoch, expectedProjectEpoch));
    }

    public void deleteMemoryAsync(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return;
        }
        submitMemoryWrite(
                memoryId,
                "deleteMemoryAsync memoryId=" + memoryId,
                expectedEpoch -> () -> deleteMemoryWithEpochRelease(memoryId, expectedEpoch));
    }

    public void deleteProjectMemoriesAsync(String userId, String projectId) {
        if (userId == null
                || userId.isBlank()
                || projectId == null
                || projectId.isBlank()) {
            return;
        }
        long bumpedEpoch = projectEpoch.incrementAndGet();
        try {
            writeExecutor.execute(() -> runDeleteWithRetry(
                    "userId=" + userId + ", projectId=" + projectId,
                    () -> qdrantClient.deleteByProject(userId, projectId)));
        } catch (RejectedExecutionException ex) {
            // 仅在任务确实被队列接纳时保留 projectEpoch 递增，避免队列满拒收误伤排队中的写入任务
            projectEpoch.compareAndSet(bumpedEpoch, bumpedEpoch - 1);
            if (!writeExecutor.isShutdown()) {
                recordPendingEntry(
                        pendingProjectDeletes,
                        new PendingProjectDelete(userId, projectId),
                        pendingProjectDeletesMaxSize,
                        "project_delete",
                        "user_id=" + userId + " project_id=" + projectId);
            }
            handleWriteRejection(
                    "deleteProjectMemoriesAsync userId=" + userId + ", projectId=" + projectId, ex);
        }
    }

    private void submitMemoryWrite(
            String memoryId,
            String targetDescription,
            LongFunction<Runnable> taskFactory) {
        long expectedEpoch = bumpMemoryEpoch(memoryId);
        try {
            writeExecutor.execute(taskFactory.apply(expectedEpoch));
            pendingReindexIds.remove(memoryId);
        } catch (RejectedExecutionException ex) {
            releaseMemoryEpoch(memoryId, expectedEpoch);
            if (!writeExecutor.isShutdown()) {
                recordPendingEntry(
                        pendingReindexIds,
                        memoryId,
                        pendingReindexMaxSize,
                        "reindex",
                        "memory_id=" + memoryId);
            }
            handleWriteRejection(targetDescription, ex);
        }
    }

    private void deleteMemoryWithEpochRelease(String memoryId, long expectedEpoch) {
        try {
            runDeleteWithRetry(
                    "memoryId=" + memoryId,
                    () -> qdrantClient.deleteByMemoryId(memoryId));
        } finally {
            releaseMemoryEpoch(memoryId, expectedEpoch);
        }
    }

    private <T> void recordPendingEntry(
            Set<T> targetSet,
            T entry,
            int maxSize,
            String kind,
            String keyDescription) {
        if (targetSet.contains(entry)) {
            return;
        }
        if (targetSet.size() >= maxSize) {
            long overflowTotal = pendingOverflowDroppedTotal.incrementAndGet();
            log.warn(
                    "memory_index_pending_overflow kind={} {} pending_size={} max_size={} overflow_dropped_total={}",
                    kind,
                    keyDescription,
                    targetSet.size(),
                    maxSize,
                    overflowTotal);
            return;
        }
        targetSet.add(entry);
    }

    private void handleWriteRejection(String targetDescription, RejectedExecutionException ex) {
        if (writeExecutor.isShutdown()) {
            throw ex;
        }
        long dropped = writeDroppedTotal.incrementAndGet();
        log.warn(
                "memory_index_write_dropped target={} dropped_total={} queue_depth={} pending_reindex={} pending_project_deletes={}",
                targetDescription,
                dropped,
                getWriteQueueDepth(),
                pendingReindexIds.size(),
                pendingProjectDeletes.size());
    }

    public ReconcileResult reconcileOrphanVectors(
            UserMemoryMapper memoryMapper, int pageSize, int maxPages) {
        if (memoryMapper == null || pageSize <= 0 || maxPages <= 0) {
            return new ReconcileResult(0, 0);
        }
        drainPendingProjectDeletes();
        drainPendingReindexIds(memoryMapper, pageSize);
        return new MemoryIndexReconciler(qdrantClient).reconcile(memoryMapper, pageSize, maxPages);
    }

    private void drainPendingProjectDeletes() {
        if (pendingProjectDeletes.isEmpty()) {
            return;
        }
        List<PendingProjectDelete> snapshot = new ArrayList<>(pendingProjectDeletes);
        for (PendingProjectDelete pending : snapshot) {
            if (pendingProjectDeletes.remove(pending)) {
                deleteProjectMemoriesAsync(pending.userId(), pending.projectId());
            }
        }
    }

    private void drainPendingReindexIds(UserMemoryMapper memoryMapper, int batchSize) {
        List<String> batch = takePendingReindexBatch(batchSize);
        if (batch.isEmpty()) {
            return;
        }
        replayReindexBatch(memoryMapper, batch);
    }

    private List<String> takePendingReindexBatch(int batchSize) {
        if (pendingReindexIds.isEmpty()) {
            return List.of();
        }
        List<String> batch = new ArrayList<>(Math.min(batchSize, pendingReindexIds.size()));
        for (String id : pendingReindexIds) {
            if (batch.size() >= batchSize) {
                break;
            }
            if (pendingReindexIds.remove(id)) {
                batch.add(id);
            }
        }
        return batch;
    }

    private void replayReindexBatch(UserMemoryMapper memoryMapper, List<String> batch) {
        List<UserMemoryEntity> existing = memoryMapper.selectList(
                new QueryWrapper<UserMemoryEntity>()
                        .in(COLUMN_ID, batch)
                        .isNull(COLUMN_EVAL_TRIAL_ID));
        Set<String> foundIds = new HashSet<>();
        if (existing != null) {
            for (UserMemoryEntity entity : existing) {
                if (entity == null || entity.getId() == null) {
                    continue;
                }
                foundIds.add(entity.getId());
                indexMemoryAsync(entity);
            }
        }
        for (String id : batch) {
            if (!foundIds.contains(id)) {
                deleteMemoryAsync(id);
            }
        }
    }

    public SearchCandidatesResult searchCandidates(
            String userId,
            String projectId,
            String scopeFilter,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            long timeoutMs) {
        if (query == null || query.isBlank() || limit <= 0) {
            return new SearchCandidatesResult(List.of(), false);
        }
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(MIN_SEARCH_TIMEOUT_MS, timeoutMs));
        String queryKeywords = tokenizer.buildQueryText(tokenizer.tokenize(query));
        EmbeddingAttempt embedding = embedQueryWithDeadline(query, deadlineNanos);
        if ((queryKeywords == null || queryKeywords.isBlank()) && embedding.vector() == null) {
            return new SearchCandidatesResult(List.of(), true);
        }
        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs <= MIN_QDRANT_SEARCH_REMAINING_MS) {
            return new SearchCandidatesResult(List.of(), true);
        }
        try {
            List<RankedMemoryPoint> ranked = qdrantClient.hybridSearch(
                    userId,
                    projectId,
                    scopeFilter,
                    category,
                    pinnedFilter,
                    queryKeywords,
                    embedding.vector(),
                    limit,
                    remainingMs);
            List<String> ids = ranked.stream().map(RankedMemoryPoint::memoryId).toList();
            return new SearchCandidatesResult(ids, embedding.degraded());
        } catch (Exception ex) {
            log.warn("记忆 Qdrant 检索失败，回退到 Postgres: err={}", ex.getMessage());
            return new SearchCandidatesResult(List.of(), true);
        }
    }

    void awaitPendingWritesForTest() throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_WRITES_TIMEOUT_SECONDS);
        CountDownLatch barrier = new CountDownLatch(1);
        while (true) {
            try {
                writeExecutor.execute(barrier::countDown);
                break;
            } catch (RejectedExecutionException ex) {
                if (writeExecutor.isShutdown() || System.nanoTime() >= deadlineNanos) {
                    throw new TimeoutException(
                            "Timed out waiting for memory index write executor to drain");
                }
                Thread.sleep(AWAIT_WRITES_POLL_MS);
            }
        }
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L || !barrier.await(remainingNanos, TimeUnit.NANOSECONDS)) {
            throw new TimeoutException("Timed out waiting for memory index write executor to drain");
        }
    }

    void indexMemorySync(UserMemoryEntity entity, long expectedEpoch, long expectedProjectEpoch) {
        if (entity == null) {
            return;
        }
        try {
            if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
                return;
            }
            String indexText = tokenizer.buildSearchDocumentText(entity.getContent());
            float[] vector = embedSingleIfConfigured(entity.getContent());
            if (!isWriteStillCurrent(entity.getId(), expectedEpoch, expectedProjectEpoch)) {
                return;
            }
            if (vector == null && (indexText == null || indexText.isBlank())) {
                return;
            }
            qdrantClient.upsert(toMemoryPoint(entity, indexText, vector));
        } catch (Exception ex) {
            log.warn("索引记忆到 Qdrant 失败: memoryId={}, err={}", entity.getId(), ex.getMessage());
        } finally {
            releaseMemoryEpoch(entity.getId(), expectedEpoch);
        }
    }

    private EmbeddingAttempt embedQueryWithDeadline(String query, long deadlineNanos) {
        if (!embeddingClient.isConfigured()) {
            return new EmbeddingAttempt(null, false);
        }
        long remainingMs = remainingMillis(deadlineNanos);
        if (remainingMs <= MIN_EMBEDDING_REMAINING_MS) {
            return new EmbeddingAttempt(null, true);
        }
        // 先取得准入许可再提交，避免许可耗尽时仍创建虚拟线程任务
        if (!searchAdmissionLimiter.tryAcquire()) {
            log.debug("记忆检索 Embedding 降级: 检索准入已达上限");
            return new EmbeddingAttempt(null, true);
        }
        AdmissionFuture future = new AdmissionFuture(
                new AdmissionContext(searchAdmissionLimiter), this, query, deadlineNanos);
        try {
            searchExecutor.execute(future);
            searchSubmittedTotal.incrementAndGet();
        } catch (RejectedExecutionException ex) {
            future.releaseAdmissionPermit();
            log.debug("记忆检索 Embedding 降级: err={}", ex.getMessage());
            return new EmbeddingAttempt(null, true);
        } catch (RuntimeException ex) {
            future.releaseAdmissionPermit();
            throw ex;
        }
        return awaitEmbeddingFuture(future, remainingMs);
    }

    private static EmbeddingAttempt awaitEmbeddingFuture(AdmissionFuture future, long remainingMs) {
        try {
            return future.get(remainingMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            // 调用方被中断后取消在途 Embedding，促使其释放 HTTP 连接与检索并发配额
            future.cancel(true);
            Thread.currentThread().interrupt();
            log.debug("记忆检索 Embedding 降级: err={}", ex.getMessage());
            return new EmbeddingAttempt(null, true);
        } catch (TimeoutException | ExecutionException | CancellationException ex) {
            future.cancel(true);
            log.debug("记忆检索 Embedding 降级: err={}", ex.getMessage());
            return new EmbeddingAttempt(null, true);
        }
    }

    private static final class AdmissionContext {
        private static final int PENDING = 0;
        private static final int RUNNING = 1;
        private static final int RELEASED = 2;

        private final AtomicInteger state = new AtomicInteger(PENDING);
        private final AtomicBoolean entered = new AtomicBoolean();
        private final Semaphore limiter;

        AdmissionContext(Semaphore limiter) {
            this.limiter = limiter;
        }

        boolean markRunning() {
            return state.compareAndSet(PENDING, RUNNING);
        }

        void markEntered() {
            entered.set(true);
        }

        boolean entered() {
            return entered.get();
        }

        void release() {
            if (state.getAndSet(RELEASED) != RELEASED) {
                limiter.release();
            }
        }

        void releaseIfPending() {
            if (state.compareAndSet(PENDING, RELEASED)) {
                limiter.release();
            }
        }
    }

    private record EmbeddingTask(
            AdmissionContext context,
            MemoryIndexService service,
            String query,
            long deadlineNanos) implements Callable<EmbeddingAttempt> {

        @Override
        public EmbeddingAttempt call() {
            context.markEntered();
            try {
                return service.embedQueryTask(query, deadlineNanos);
            } finally {
                context.release();
            }
        }
    }

    private static final class AdmissionFuture extends FutureTask<EmbeddingAttempt> {
        private final AdmissionContext context;

        AdmissionFuture(
                AdmissionContext context,
                MemoryIndexService service,
                String query,
                long deadlineNanos) {
            super(new EmbeddingTask(context, service, query, deadlineNanos));
            this.context = context;
        }

        @Override
        public void run() {
            if (!context.markRunning()) {
                return;
            }
            try {
                super.run();
            } finally {
                if (!context.entered()) {
                    context.release();
                }
            }
        }

        @Override
        protected void done() {
            context.releaseIfPending();
        }

        // 进入执行体的任务由执行体 finally 释放；未进入执行体即被取消或提交失败时由 done()/失败路径释放
        void releaseAdmissionPermit() {
            context.release();
        }
    }

    private EmbeddingAttempt embedQueryTask(String query, long deadlineNanos) {
        try {
            searchConcurrencyLimiter.acquire();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new EmbeddingAttempt(null, true);
        }
        return embedWithinConcurrencyPermit(query, deadlineNanos);
    }

    private EmbeddingAttempt embedWithinConcurrencyPermit(String query, long deadlineNanos) {
        try {
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 0L) {
                return new EmbeddingAttempt(null, true);
            }
            return new EmbeddingAttempt(embedSingleIfConfigured(query, remainingMs), false);
        } finally {
            searchConcurrencyLimiter.release();
        }
    }

    private float[] embedSingleIfConfigured(String text, long timeoutMs) {
        if (!embeddingClient.isConfigured()) {
            return null;
        }
        List<float[]> vectors = embeddingClient.embed(List.of(text), timeoutMs);
        return vectors.isEmpty() ? null : vectors.getFirst();
    }

    private float[] embedSingleIfConfigured(String text) {
        if (!embeddingClient.isConfigured()) {
            return null;
        }
        List<float[]> vectors = embeddingClient.embed(List.of(text));
        return vectors.isEmpty() ? null : vectors.getFirst();
    }

    private void runDeleteWithRetry(String targetDescription, Runnable action) {
        for (int attempt = 1; attempt <= DELETE_MAX_ATTEMPTS; attempt++) {
            try {
                action.run();
                return;
            } catch (Exception ex) {
                if (attempt == DELETE_MAX_ATTEMPTS) {
                    log.warn(
                            "异步删除 Qdrant 记忆点失败（已达最大重试次数）: {}, err={}",
                            targetDescription,
                            ex.getMessage());
                    return;
                }
                if (!sleepRetryBackoff(attempt)) {
                    return;
                }
            }
        }
    }

    private static boolean sleepRetryBackoff(int attempt) {
        try {
            Thread.sleep(attempt == 1 ? DELETE_FIRST_BACKOFF_MS : DELETE_RETRY_BACKOFF_MS);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private long bumpMemoryEpoch(String memoryId) {
        // 使用全局单调递增序列避免键回收后 epoch 重置为 1 引发的 ABA 竞态
        return memoryEpochs.compute(
                memoryId, (key, current) -> memoryEpochSequence.incrementAndGet());
    }

    private void releaseMemoryEpoch(String memoryId, long expectedEpoch) {
        if (memoryId == null) {
            return;
        }
        // 与 bumpMemoryEpoch 共享同一键桶锁，仅在无更新的后续任务排队时原子移除条目
        memoryEpochs.compute(
                memoryId,
                (key, current) -> (current != null && current == expectedEpoch) ? null : current);
    }

    private boolean isWriteStillCurrent(
            String memoryId, long expectedEpoch, long expectedProjectEpoch) {
        Long current = memoryEpochs.get(memoryId);
        return current != null
                && current == expectedEpoch
                && projectEpoch.get() == expectedProjectEpoch;
    }

    private static MemoryPoint toMemoryPoint(
            UserMemoryEntity entity, String indexText, float[] vector) {
        return new MemoryPoint(
                entity.getId(),
                entity.getUserId(),
                entity.getScope() != null ? entity.getScope().value() : DEFAULT_SCOPE,
                entity.getProjectId(),
                entity.getCategory() != null ? entity.getCategory().value() : DEFAULT_CATEGORY,
                Boolean.TRUE.equals(entity.getPinned()),
                indexText,
                vector);
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    private static UserMemoryEntity copySnapshot(UserMemoryEntity source) {
        UserMemoryEntity copy = new UserMemoryEntity();
        copy.setId(source.getId());
        copy.setUserId(source.getUserId());
        copy.setScope(source.getScope());
        copy.setProjectId(source.getProjectId());
        copy.setCategory(source.getCategory());
        copy.setPinned(source.getPinned());
        copy.setContent(source.getContent());
        copy.setSource(source.getSource());
        copy.setSourceSessionId(source.getSourceSessionId());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(source.getUpdatedAt());
        return copy;
    }
}
