package com.athena.knowledge.nodes;

import com.athena.config.properties.RagExecutionProperties;
import com.athena.graph.core.NodeAction;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeOutcome;
import com.athena.graph.core.NodeStateView;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeNodeHandlerProvider;
import com.athena.graph.declarative.GraphSpecModels.NodeSpec;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.knowledge.nodes.KnowledgeRetrieveSupport.LogMeta;
import com.athena.knowledge.nodes.KnowledgeRetrieveSupport.RetrieveConfig;
import com.athena.knowledge.service.KnowledgeSearchService;
import com.athena.knowledge.service.KnowledgeSearchService.AccessCheckMode;
import com.athena.knowledge.service.KnowledgeSearchService.RecallResult;
import com.athena.web.DomainException;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 声明式知识库多路并行召回节点处理器。
 */
@Component
public class KnowledgeRetrieveNodeHandlerProvider implements DeclarativeNodeHandlerProvider {

    public static final String NODE_TYPE = RagNodeContract.NODE_TYPE_KNOWLEDGE_RETRIEVE;

    private static final String RETRIEVE_METRIC_NAME = "athena.knowledge.retrieve.queries";
    private static final String RETRIEVE_DURATION_METRIC_NAME =
            "athena.knowledge.retrieve.duration";
    private static final String RETRIEVE_IN_FLIGHT_METRIC_NAME =
            "athena.knowledge.retrieve.in_flight";
    private static final String OUTCOME_TAG = "outcome";
    private static final String OUTCOME_SUCCESS = "success";
    private static final String OUTCOME_TIMEOUT = "timeout";
    private static final String OUTCOME_BUSY = "busy";
    private static final String OUTCOME_FAILURE = "failure";
    private static final int PERMIT_PENDING = 0;
    private static final int PERMIT_RUNNING = 1;
    private static final int PERMIT_CANCELLED_BEFORE_START = 2;
    private static final String REASON_SERVICE_MISSING = "search_service_missing";
    private static final String REASON_OWNER_MISSING = "owner_id_missing";
    private static final String REASON_QUERIES_EMPTY = "queries_empty";
    private static final String REASON_SCOPE_UNAVAILABLE = "knowledge_scope_unavailable";
    private static final String REASON_NO_READABLE_BASES = "no_readable_knowledge_bases";
    private static final String REASON_BUSY = "knowledge_search_busy";
    private static final String REASON_TIMEOUT = "knowledge_search_timeout";
    private static final String REASON_UNAVAILABLE = "knowledge_search_unavailable";

    private static final Logger log =
            LoggerFactory.getLogger(KnowledgeRetrieveNodeHandlerProvider.class);

    private final KnowledgeSearchService defaultSearchService;
    private final RagExecutionProperties properties;
    private final ExecutorService recallExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore recallLimiter;
    @Nullable private final MeterRegistry meterRegistry;
    @Nullable private final Counter successCounter;
    @Nullable private final Counter timeoutCounter;
    @Nullable private final Counter busyCounter;
    @Nullable private final Counter failureCounter;

    @Autowired
    public KnowledgeRetrieveNodeHandlerProvider(
            KnowledgeSearchService searchService,
            RagExecutionProperties properties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.defaultSearchService = searchService;
        this.properties = properties;
        this.recallLimiter = new Semaphore(this.properties.maxConcurrentRecallTasks());
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
        if (this.meterRegistry != null) {
            this.successCounter =
                    Counter.builder(RETRIEVE_METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_SUCCESS)
                            .register(this.meterRegistry);
            this.timeoutCounter =
                    Counter.builder(RETRIEVE_METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_TIMEOUT)
                            .register(this.meterRegistry);
            this.busyCounter =
                    Counter.builder(RETRIEVE_METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_BUSY)
                            .register(this.meterRegistry);
            this.failureCounter =
                    Counter.builder(RETRIEVE_METRIC_NAME)
                            .tag(OUTCOME_TAG, OUTCOME_FAILURE)
                            .register(this.meterRegistry);
            Gauge.builder(
                            RETRIEVE_IN_FLIGHT_METRIC_NAME,
                            recallLimiter,
                            limiter ->
                                    this.properties.maxConcurrentRecallTasks()
                                            - limiter.availablePermits())
                    .register(this.meterRegistry);
        } else {
            this.successCounter = null;
            this.timeoutCounter = null;
            this.busyCounter = null;
            this.failureCounter = null;
        }
    }

    /**
     * 判断召回执行器是否处于运行状态。
     */
    public boolean isRunning() {
        return !recallExecutor.isShutdown();
    }

    /**
     * 返回当前生效的 RAG 执行配置。
     */
    public RagExecutionProperties getConfig() {
        return properties;
    }

    /**
     * 返回当前在飞的并行召回任务数量。
     */
    public int inFlightRecallTasks() {
        return properties.maxConcurrentRecallTasks() - recallLimiter.availablePermits();
    }

    /**
     * 返回当前剩余可用的并行召回许可数量。
     */
    public int availablePermits() {
        return recallLimiter.availablePermits();
    }

    /**
     * 关闭并行召回线程池并中断未完成任务。
     */
    @PreDestroy
    public void shutdown() {
        recallExecutor.shutdownNow();
    }

    @Override
    public String nodeType() {
        return NODE_TYPE;
    }

    @Override
    public NodeAction create(NodeSpec spec, CelExpressionEngine celEngine) {
        RetrieveConfig config = RetrieveConfig.from(spec.config(), properties);
        String nodeId = spec.id();
        return (state, ctx) -> execute(config, state, ctx, celEngine, nodeId);
    }

    private NodeOutcome execute(
            RetrieveConfig config,
            NodeStateView state,
            NodeContext context,
            CelExpressionEngine celEngine,
            String nodeId) {
        LogMeta logMeta = new LogMeta(context.runId(), nodeId);
        KnowledgeSearchService searchService =
                context.extension(KnowledgeSearchService.class).orElse(defaultSearchService);
        int round = KnowledgeRetrieveSupport.currentRound(state);
        if (searchService == null) {
            return KnowledgeRetrieveSupport.unrecoverableEmptyUpdate(
                    config, round, REASON_SERVICE_MISSING);
        }

        Map<String, Object> snapshot = state.snapshot();
        Map<String, Object> input = state.inputPayload();
        String ownerId = KnowledgeRetrieveSupport.resolveOwnerId(context);
        String projectId =
                KnowledgeRetrieveSupport.trimOrEmpty(
                        input.get(RagNodeContract.INPUT_PROJECT_ID_KEY));
        if (projectId.isEmpty()) {
            projectId =
                    KnowledgeRetrieveSupport.trimOrEmpty(
                            snapshot.get(RagNodeContract.INPUT_PROJECT_ID_KEY));
        }
        List<String> queries =
                KnowledgeRetrieveSupport.resolveQueries(
                        config.queriesExpr(), snapshot, input, celEngine, logMeta);
        if (ownerId.isEmpty() || queries.isEmpty()) {
            return KnowledgeRetrieveSupport.unrecoverableEmptyUpdate(
                    config,
                    round,
                    ownerId.isEmpty() ? REASON_OWNER_MISSING : REASON_QUERIES_EMPTY);
        }

        List<String> requestedBases =
                KnowledgeRetrieveSupport.resolveBaseIds(
                                config.baseIdsExpr(), snapshot, input, celEngine, logMeta)
                        .orElse(null);
        List<String> baseIds;
        try {
            baseIds =
                    searchService
                            .resolveSearchableBaseIds(
                                    ownerId, projectId.isEmpty() ? null : projectId, requestedBases)
                            .orElse(List.of());
        } catch (Exception e) {
            log.warn(
                    "knowledge_retrieve_scope_failed run_id={} node_id={} err_type={}",
                    logMeta.runId(),
                    logMeta.nodeId(),
                    e.getClass().getSimpleName(),
                    e);
            return KnowledgeRetrieveSupport.unrecoverableEmptyUpdate(
                    config, round, REASON_SCOPE_UNAVAILABLE);
        }
        List<String> allowedBaseIds =
                baseIds.stream()
                        .filter(
                                kbId ->
                                        context.effectivePolicy()
                                                .dataBoundary()
                                                .allowsKnowledgeBase(kbId))
                        .toList();
        if (allowedBaseIds.isEmpty()) {
            return KnowledgeRetrieveSupport.unrecoverableEmptyUpdate(
                    config, round, REASON_NO_READABLE_BASES);
        }

        List<String> boundedQueries =
                queries.size() > config.maxParallelQueries()
                        ? queries.subList(0, config.maxParallelQueries())
                        : queries;
        List<Map<String, Object>> queryResults =
                executeParallelRecall(
                        new RecallRequest(
                                searchService,
                                ownerId,
                                allowedBaseIds,
                                boundedQueries,
                                config.candidateLimit(),
                                logMeta));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(RagNodeContract.PAYLOAD_ROUND_KEY, round);
        payload.put(RagNodeContract.PAYLOAD_SEARCHED_BASE_IDS_KEY, allowedBaseIds);
        payload.put(RagNodeContract.PAYLOAD_QUERY_RESULTS_KEY, queryResults);
        payload.put(RagNodeContract.PAYLOAD_UNRECOVERABLE_KEY, false);
        Map<String, Object> writes = new LinkedHashMap<>();
        writes.put(config.outputChannel(), payload);
        if (!config.incrementChannel().isEmpty()) {
            writes.put(config.incrementChannel(), 1);
        }
        return new StateUpdate(writes);
    }

    private List<Map<String, Object>> executeParallelRecall(RecallRequest request) {
        ExecutionRuntimeContext parentContext =
                ExecutionRuntimeScope.currentOptional().orElse(null);
        List<String> queries = request.queries();
        List<RecallTask> tasks = new ArrayList<>(queries.size());
        for (String query : queries) {
            if (!recallLimiter.tryAcquire()) {
                increment(busyCounter);
                tasks.add(
                        new RecallTask(
                                CompletableFuture.completedFuture(
                                        KnowledgeRetrieveSupport.failedQueryEntry(
                                                query, REASON_BUSY)),
                                null));
                continue;
            }
            tasks.add(submitRecallTask(request, query, parentContext));
        }
        return awaitRecallFutures(queries, tasks, request.logMeta());
    }

    private RecallTask submitRecallTask(
            RecallRequest request, String query, @Nullable ExecutionRuntimeContext parentContext) {
        AtomicInteger permitState = new AtomicInteger(PERMIT_PENDING);
        try {
            Future<Map<String, Object>> future =
                    recallExecutor.submit(
                            () -> {
                                if (!permitState.compareAndSet(PERMIT_PENDING, PERMIT_RUNNING)) {
                                    return KnowledgeRetrieveSupport.failedQueryEntry(
                                            query, REASON_TIMEOUT);
                                }
                                try {
                                    if (parentContext != null) {
                                        return ExecutionRuntimeScope.supplyWith(
                                                parentContext,
                                                () -> recallSingleQuery(request, query));
                                    }
                                    return recallSingleQuery(request, query);
                                } finally {
                                    recallLimiter.release();
                                }
                            });
            return new RecallTask(future, permitState);
        } catch (RuntimeException e) {
            if (permitState.compareAndSet(PERMIT_PENDING, PERMIT_CANCELLED_BEFORE_START)) {
                recallLimiter.release();
            }
            increment(failureCounter);
            log.warn(
                    "knowledge_retrieve_submit_failed run_id={} node_id={} query_len={}"
                            + " query_hash={} err_type={}",
                    request.logMeta().runId(),
                    request.logMeta().nodeId(),
                    query.length(),
                    KnowledgeRetrieveSupport.queryHash(query),
                    e.getClass().getSimpleName(),
                    e);
            return new RecallTask(
                    CompletableFuture.completedFuture(
                            KnowledgeRetrieveSupport.failedQueryEntry(query, REASON_UNAVAILABLE)),
                    null);
        }
    }

    private List<Map<String, Object>> awaitRecallFutures(
            List<String> queries, List<RecallTask> tasks, LogMeta logMeta) {
        long timeoutSeconds = properties.recallTimeoutSeconds();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        List<Map<String, Object>> results = new ArrayList<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            String query = queries.get(i);
            RecallTask task = tasks.get(i);
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            try {
                results.add(
                        task.future().isDone()
                                ? task.future().get()
                                : task.future().get(remainingNanos, TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                cancelTask(task);
                increment(timeoutCounter);
                log.warn(
                        "knowledge_retrieve_query_timeout run_id={} node_id={} query_len={}"
                                + " query_hash={} timeout_seconds={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        query.length(),
                        KnowledgeRetrieveSupport.queryHash(query),
                        timeoutSeconds);
                results.add(KnowledgeRetrieveSupport.failedQueryEntry(query, REASON_TIMEOUT));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelRemaining(tasks, i);
                increment(timeoutCounter);
                log.warn(
                        "knowledge_retrieve_query_interrupted run_id={} node_id={} query_len={}"
                                + " query_hash={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        query.length(),
                        KnowledgeRetrieveSupport.queryHash(query));
                for (int j = i; j < tasks.size(); j++) {
                    results.add(
                            KnowledgeRetrieveSupport.failedQueryEntry(
                                    queries.get(j), REASON_TIMEOUT));
                }
                break;
            } catch (Exception e) {
                increment(failureCounter);
                Throwable root =
                        e instanceof ExecutionException ee && ee.getCause() != null
                                ? ee.getCause()
                                : e;
                log.warn(
                        "knowledge_retrieve_query_failed run_id={} node_id={} query_len={}"
                                + " query_hash={} err_type={} root_err_type={}",
                        logMeta.runId(),
                        logMeta.nodeId(),
                        query.length(),
                        KnowledgeRetrieveSupport.queryHash(query),
                        e.getClass().getSimpleName(),
                        root.getClass().getSimpleName(),
                        root);
                results.add(KnowledgeRetrieveSupport.failedQueryEntry(query, REASON_UNAVAILABLE));
            }
        }
        return results;
    }

    private void cancelRemaining(List<RecallTask> tasks, int fromIndex) {
        for (int j = fromIndex; j < tasks.size(); j++) {
            cancelTask(tasks.get(j));
        }
    }

    private void cancelTask(RecallTask task) {
        task.future().cancel(true);
        AtomicInteger permitState = task.permitState();
        if (permitState != null
                && permitState.compareAndSet(PERMIT_PENDING, PERMIT_CANCELLED_BEFORE_START)) {
            recallLimiter.release();
        }
    }

    private Map<String, Object> recallSingleQuery(RecallRequest request, String query) {
        long startedNanos = System.nanoTime();
        String outcome = OUTCOME_FAILURE;
        try {
            RecallResult result =
                    request.searchService()
                            .retrieveCandidates(
                                    request.ownerId(),
                                    request.baseIds(),
                                    query,
                                    request.candidateLimit(),
                                    AccessCheckMode.PREVERIFIED_BASE_IDS);
            outcome = OUTCOME_SUCCESS;
            increment(successCounter);
            List<Map<String, Object>> hits =
                    result.hits().stream().map(KnowledgeRetrieveSupport::hitToMap).toList();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put(RagNodeContract.PAYLOAD_QUERY_KEY, query);
            entry.put(RagNodeContract.PAYLOAD_CHANNELS_KEY, result.channels());
            entry.put(RagNodeContract.PAYLOAD_DEGRADED_REASONS_KEY, result.degradedReasons());
            entry.put(RagNodeContract.PAYLOAD_LATENCY_MS_KEY, result.latencyMs());
            entry.put(RagNodeContract.PAYLOAD_HITS_KEY, hits);
            return entry;
        } catch (DomainException e) {
            increment(failureCounter);
            log.warn(
                    "knowledge_retrieve_query_rejected run_id={} node_id={} query_len={}"
                            + " query_hash={} code={}",
                    request.logMeta().runId(),
                    request.logMeta().nodeId(),
                    query.length(),
                    KnowledgeRetrieveSupport.queryHash(query),
                    e.getCode());
            return KnowledgeRetrieveSupport.failedQueryEntry(query, e.getCode());
        } catch (Exception e) {
            increment(failureCounter);
            log.warn(
                    "knowledge_retrieve_query_failed run_id={} node_id={} query_len={}"
                            + " query_hash={} err_type={}",
                    request.logMeta().runId(),
                    request.logMeta().nodeId(),
                    query.length(),
                    KnowledgeRetrieveSupport.queryHash(query),
                    e.getClass().getSimpleName(),
                    e);
            return KnowledgeRetrieveSupport.failedQueryEntry(query, REASON_UNAVAILABLE);
        } finally {
            recordQueryDuration(outcome, startedNanos);
        }
    }

    private void recordQueryDuration(String outcome, long startedNanos) {
        if (meterRegistry == null) {
            return;
        }
        long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
        Timer.builder(RETRIEVE_DURATION_METRIC_NAME)
                .tag(OUTCOME_TAG, outcome)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private static void increment(@Nullable Counter counter) {
        if (counter != null) {
            counter.increment();
        }
    }

    private record RecallRequest(
            KnowledgeSearchService searchService,
            String ownerId,
            List<String> baseIds,
            List<String> queries,
            int candidateLimit,
            LogMeta logMeta) {}

    private record RecallTask(
            Future<Map<String, Object>> future, @Nullable AtomicInteger permitState) {}
}
