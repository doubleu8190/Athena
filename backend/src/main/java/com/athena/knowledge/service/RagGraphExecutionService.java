package com.athena.knowledge.service;

import com.athena.common.Exceptions;
import com.athena.common.Ids;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.store.StoreAccessContext;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.RagExecutionProperties;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.SubgraphLookup;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.declarative.RagNodeContract;
import com.athena.graph.middleware.NodeStepMetricRecord;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionLifecycle;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.knowledge.mapper.KnowledgeChunkMapper;
import com.athena.knowledge.nodes.BuiltInRagGraphBootstrap;
import com.athena.knowledge.service.RagGraphModels.RagExecuteRequest;
import com.athena.knowledge.service.RagGraphModels.RagExecuteResponse;
import com.athena.knowledge.service.RagGraphTraceProjector.RawCandidateMode;
import com.athena.knowledge.service.RagGraphTraceProjector.SpanExportContext;
import com.athena.llm.client.LlmClient;
import com.athena.llm.service.ModelProfileService;
import com.athena.security.model.AuthContext;
import com.athena.tracing.OtlpTraceExporter;
import com.athena.tracing.OtlpTraceExporter.TraceParent;
import com.athena.web.DomainException;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 声明式 RAG 图内联执行编排服务，用于管理员评测与诊断回放。
 */
@Service
public class RagGraphExecutionService {

    private static final Logger log = LoggerFactory.getLogger(RagGraphExecutionService.class);
    private static final String EXECUTION_METRIC_NAME = "athena.rag.graph.execute";
    private static final String EXECUTION_IN_FLIGHT_METRIC_NAME =
            "athena.rag.graph.execute.in_flight";
    private static final String WORKER_ID = "rag-eval-inline";
    private static final String STATUS_COMPLETED = "completed";
    private static final String STATUS_UNKNOWN = "UNKNOWN";
    private static final String TAG_STATUS = "status";
    private static final String OUTCOME_INVALID_REQUEST = "invalid_request";
    private static final String OUTCOME_BUSY = "busy";
    private static final String OUTCOME_TIMEOUT = "timeout";
    private static final String OUTCOME_ERROR = "error";
    private static final String OUTCOME_FAILED = "failed";
    private static final String OUTCOME_NOT_FOUND = "not_found";
    private static final int PERMIT_PENDING = 0;
    private static final int PERMIT_RUNNING = 1;
    private static final int PERMIT_CANCELLED_BEFORE_START = 2;

    private final GraphVersionResolver graphVersionResolver;
    private final KnowledgeSearchService searchService;
    private final RagGraphPreparationSupport preparationSupport;
    private final LlmClient llmClient;
    private final ModelProfileService modelProfileService;
    private final OtlpTraceExporter otlpTraceExporter;
    private final RagExecutionProperties properties;
    private final DefaultPregelRunner pregelRunner;
    private final ExecutorService executionExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore executionLimiter;
    @Nullable private final MeterRegistry meterRegistry;

    @Autowired
    public RagGraphExecutionService(
            GraphVersionResolver graphVersionResolver,
            KnowledgeSearchService searchService,
            KnowledgeChunkMapper chunkMapper,
            LlmClient llmClient,
            ModelProfileService modelProfileService,
            OtlpTraceExporter otlpTraceExporter,
            GraphWorkerProperties graphWorkerProperties,
            RagExecutionProperties ragExecutionProperties,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.graphVersionResolver = graphVersionResolver;
        this.searchService = searchService;
        this.preparationSupport =
                new RagGraphPreparationSupport(
                        graphVersionResolver, searchService, chunkMapper, modelProfileService);
        this.llmClient = llmClient;
        this.modelProfileService = modelProfileService;
        this.otlpTraceExporter = otlpTraceExporter;
        this.properties = ragExecutionProperties;
        this.executionLimiter = new Semaphore(this.properties.maxConcurrentExecutions());
        this.pregelRunner = new DefaultPregelRunner(graphWorkerProperties);
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
        if (this.meterRegistry != null) {
            Gauge.builder(
                            EXECUTION_IN_FLIGHT_METRIC_NAME,
                            executionLimiter,
                            limiter ->
                                    this.properties.maxConcurrentExecutions()
                                            - limiter.availablePermits())
                    .register(this.meterRegistry);
        }
    }

    /**
     * 判断内联执行线程池是否处于运行状态。
     */
    public boolean isRunning() {
        return !executionExecutor.isShutdown();
    }

    /**
     * 返回当前生效的 RAG 执行配置。
     */
    public RagExecutionProperties getConfig() {
        return properties;
    }

    /**
     * 返回当前正在执行的 RAG 图任务数量。
     */
    public int inFlightExecutions() {
        return properties.maxConcurrentExecutions() - executionLimiter.availablePermits();
    }

    /**
     * 返回当前剩余可用的并发执行许可数量。
     */
    public int availablePermits() {
        return executionLimiter.availablePermits();
    }

    /**
     * 关闭内联执行线程池并中断在飞任务。
     */
    @PreDestroy
    public void shutdown() {
        executionExecutor.shutdownNow();
    }

    /**
     * 执行目标 RAG 图并返回语料指纹、最终输出与步骤诊断轨迹。
     */
    public RagExecuteResponse execute(
            AuthContext actor,
            @Nullable String traceparentHeader,
            RagExecuteRequest request) {
        long startNano = System.nanoTime();
        long startUnixNano = currentEpochNanos();
        validateExecuteRequest(request, startNano);
        TraceParent parsedParent =
                OtlpTraceExporter.parseTraceparent(traceparentHeader).orElse(null);
        if (!executionLimiter.tryAcquire()) {
            log.warn(
                    "rag_graph_execute_busy trace_id={} graph_slug={} graph_version_id={}"
                            + " max_concurrent={}",
                    parsedParent != null ? parsedParent.traceId() : "-",
                    request.graphSlug() != null
                            ? request.graphSlug()
                            : BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                    request.graphVersionId() != null ? request.graphVersionId() : "-",
                    properties.maxConcurrentExecutions());
            recordExecutionMetric(OUTCOME_BUSY, Math.max(0L, System.nanoTime() - startNano));
            throw new DomainException(HttpStatus.TOO_MANY_REQUESTS, "rag_execution_busy");
        }
        boolean permitTransferred = false;
        try {
            PreparedExecution prepared =
                    prepareExecution(actor, parsedParent, request, startNano, startUnixNano);
            AsyncSubmission submission = submitExecution(prepared);
            permitTransferred = true;
            RunExecutionResult result = awaitExecution(prepared, submission, startNano);
            return finishSuccess(prepared, request, result, startNano);
        } catch (RuntimeException e) {
            if (permitTransferred || e instanceof DomainException) {
                throw e;
            }
            long elapsedNanos = Math.max(0L, System.nanoTime() - startNano);
            recordExecutionMetric(OUTCOME_ERROR, elapsedNanos);
            Throwable root = Exceptions.unwrapCause(e);
            log.error(
                    "rag_graph_prepare_failed trace_id={} graph_slug={} graph_version_id={}"
                            + " err_type={} root_err_type={}",
                    parsedParent != null ? parsedParent.traceId() : "-",
                    request.graphSlug() != null
                            ? request.graphSlug()
                            : BuiltInRagGraphBootstrap.RAG_GRAPH_SLUG,
                    request.graphVersionId() != null ? request.graphVersionId() : "-",
                    e.getClass().getSimpleName(),
                    root.getClass().getSimpleName(),
                    root);
            throw e;
        } finally {
            if (!permitTransferred) {
                executionLimiter.release();
            }
        }
    }

    private void validateExecuteRequest(@Nullable RagExecuteRequest request, long startNano) {
        if (request == null || request.userQuery() == null || request.userQuery().isBlank()) {
            recordExecutionMetric(
                    OUTCOME_INVALID_REQUEST, Math.max(0L, System.nanoTime() - startNano));
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_query_required");
        }
        try {
            RagGraphPreparationSupport.validateRetrievalOptions(request.retrievalOptions());
        } catch (DomainException e) {
            recordExecutionMetric(
                    OUTCOME_INVALID_REQUEST, Math.max(0L, System.nanoTime() - startNano));
            throw e;
        }
    }

    private PreparedExecution prepareExecution(
            AuthContext actor,
            @Nullable TraceParent parent,
            RagExecuteRequest request,
            long startNano,
            long startUnixNano) {
        String ownerId = actor.user().id();
        CompiledGraph graph = resolveGraphOrRecord(request, startNano);
        String modelProfileId =
                resolveModelOrRecord(actor, request.modelProfileId(), startNano);
        String corpusFingerprint =
                preparationSupport.computeCorpusFingerprint(
                        ownerId, request.projectId(), request.knowledgeBaseIds());

        String runId = Ids.newId("ragrun");
        String threadId = Ids.newId("ragthr");
        String branchId = Ids.newId("ragbr");
        String traceId = parent != null ? parent.traceId() : OtlpTraceExporter.newTraceId();
        String rootSpanId = OtlpTraceExporter.newSpanId();

        StepTelemetryCollector telemetry = new StepTelemetryCollector();
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        ExecutionIdentity identity =
                new ExecutionIdentity(
                        runId,
                        threadId,
                        branchId,
                        WORKER_ID,
                        1L,
                        null,
                        graph.graphVersionId());
        ExecutionLifecycle lifecycle = ExecutionLifecycle.forIdentity(identity);
        ExecutionRuntimeContext runtimeContext =
                buildRuntimeContext(
                        new RuntimeContextParams(
                                graph, ownerId, modelProfileId, identity, lifecycle, telemetry));
        RunTrigger trigger =
                new RunTrigger.InitialInputTrigger(
                        threadId,
                        branchId,
                        null,
                        RagGraphPreparationSupport.buildInitialInput(request));
        return new PreparedExecution(
                graph,
                ownerId,
                modelProfileId,
                corpusFingerprint,
                runId,
                traceId,
                rootSpanId,
                parent,
                startUnixNano,
                telemetry,
                checkpointer,
                lifecycle,
                runtimeContext,
                trigger);
    }

    private AsyncSubmission submitExecution(PreparedExecution prepared) {
        AtomicInteger permitState = new AtomicInteger(PERMIT_PENDING);
        // 使用实例级虚拟线程执行器 + 标准 Future，保证 cancel(true) 可真正中断阻塞 I/O。
        // 通过三态 CAS 保证任务启动前后发生取消时许可有且仅有一次释放。
        Future<RunExecutionResult> future =
                executionExecutor.submit(
                        () -> {
                            if (!permitState.compareAndSet(PERMIT_PENDING, PERMIT_RUNNING)) {
                                return null;
                            }
                            try {
                                return ExecutionRuntimeScope.supplyWith(
                                        prepared.runtimeContext(),
                                        () ->
                                                pregelRunner.execute(
                                                        prepared.graph(),
                                                        prepared.trigger(),
                                                        prepared.checkpointer()));
                            } finally {
                                executionLimiter.release();
                            }
                        });
        return new AsyncSubmission(future, permitState);
    }

    private RunExecutionResult awaitExecution(
            PreparedExecution prepared, AsyncSubmission submission, long startNano) {
        try {
            return submission.future().get(properties.executionTimeoutSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            prepared.lifecycle().cancellationToken().trigger(ExecutionStopReason.USER_CANCELLED);
            cancelSubmission(submission);
            DomainException timeout =
                    new DomainException(HttpStatus.GATEWAY_TIMEOUT, "rag_execution_timeout");
            finishFailure(prepared, timeout, startNano, OUTCOME_TIMEOUT);
            throw timeout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            prepared.lifecycle().cancellationToken().trigger(ExecutionStopReason.USER_CANCELLED);
            cancelSubmission(submission);
            DomainException interrupted =
                    new DomainException(HttpStatus.GATEWAY_TIMEOUT, "rag_execution_interrupted");
            finishFailure(prepared, interrupted, startNano, OUTCOME_TIMEOUT);
            throw interrupted;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            RuntimeException failure =
                    cause instanceof RuntimeException re ? re : new CompletionException(cause);
            finishFailure(prepared, failure, startNano, OUTCOME_ERROR);
            throw failure;
        }
    }

    private void cancelSubmission(AsyncSubmission submission) {
        submission.future().cancel(true);
        if (submission.permitState().compareAndSet(PERMIT_PENDING, PERMIT_CANCELLED_BEFORE_START)) {
            executionLimiter.release();
        }
    }

    private RagExecuteResponse finishSuccess(
            PreparedExecution prepared,
            RagExecuteRequest request,
            RunExecutionResult result,
            long startNano) {
        List<NodeStepMetricRecord> drainedMetrics = collectStepMetrics(prepared);
        long elapsedNanos = Math.max(0L, System.nanoTime() - startNano);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        String status = result.status() == null ? STATUS_UNKNOWN : result.status().value();
        boolean succeeded = STATUS_COMPLETED.equalsIgnoreCase(status);
        RagGraphTraceProjector.exportSpans(
                otlpTraceExporter,
                new SpanExportContext(
                        prepared.traceId(),
                        prepared.rootSpanId(),
                        prepared.parent(),
                        prepared.graph().graphVersionId(),
                        prepared.runId(),
                        prepared.modelProfileId(),
                        prepared.startUnixNano(),
                        prepared.startUnixNano() + elapsedNanos,
                        succeeded
                                ? OtlpTraceExporter.SPAN_STATUS_OK
                                : OtlpTraceExporter.SPAN_STATUS_ERROR,
                        succeeded ? null : status,
                        drainedMetrics));
        recordExecutionMetric(succeeded ? STATUS_COMPLETED : OUTCOME_FAILED, elapsedNanos);
        log.info(
                "rag_graph_execute_completed run_id={} trace_id={} graph_version_id={}"
                        + " status={} elapsed_ms={}",
                prepared.runId(),
                prepared.traceId(),
                prepared.graph().graphVersionId(),
                status,
                elapsedMs);

        Map<String, Object> finalState =
                result.finalState() == null ? Map.of() : result.finalState();
        RawCandidateMode rawCandidateMode =
                Boolean.TRUE.equals(request.includeRawCandidateText())
                        ? RawCandidateMode.FULL
                        : RawCandidateMode.COMPACT;
        Map<String, Object> ragTrace =
                RagGraphTraceProjector.buildRagTrace(
                        finalState, drainedMetrics, elapsedMs, rawCandidateMode);
        return new RagExecuteResponse(
                prepared.runId(),
                prepared.traceId(),
                prepared.graph().graphVersionId(),
                status,
                prepared.corpusFingerprint(),
                finalState.get(RagNodeContract.CHANNEL_FINAL_ANSWER),
                ragTrace);
    }

    private void finishFailure(
            PreparedExecution prepared, RuntimeException error, long startNano, String outcome) {
        List<NodeStepMetricRecord> drained = collectStepMetrics(prepared);
        long elapsedNanos = Math.max(0L, System.nanoTime() - startNano);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        String statusMessage =
                error instanceof DomainException de ? de.getCode() : error.getClass().getSimpleName();
        RagGraphTraceProjector.exportSpans(
                otlpTraceExporter,
                new SpanExportContext(
                        prepared.traceId(),
                        prepared.rootSpanId(),
                        prepared.parent(),
                        prepared.graph().graphVersionId(),
                        prepared.runId(),
                        prepared.modelProfileId(),
                        prepared.startUnixNano(),
                        prepared.startUnixNano() + elapsedNanos,
                        OtlpTraceExporter.SPAN_STATUS_ERROR,
                        statusMessage,
                        drained));
        recordExecutionMetric(outcome, elapsedNanos);
        Throwable root = Exceptions.unwrapCause(error);
        if (error instanceof DomainException) {
            log.warn(
                    "rag_graph_execute_failed run_id={} trace_id={} graph_version_id={}"
                            + " outcome={} elapsed_ms={} err_type={} code={}",
                    prepared.runId(),
                    prepared.traceId(),
                    prepared.graph().graphVersionId(),
                    outcome,
                    elapsedMs,
                    error.getClass().getSimpleName(),
                    statusMessage);
        } else {
            log.error(
                    "rag_graph_execute_failed run_id={} trace_id={} graph_version_id={}"
                            + " outcome={} elapsed_ms={} err_type={} root_err_type={}",
                    prepared.runId(),
                    prepared.traceId(),
                    prepared.graph().graphVersionId(),
                    outcome,
                    elapsedMs,
                    error.getClass().getSimpleName(),
                    root.getClass().getSimpleName(),
                    root);
        }
    }

    private CompiledGraph resolveGraphOrRecord(RagExecuteRequest request, long startNano) {
        try {
            return preparationSupport.resolveGraph(request);
        } catch (DomainException e) {
            String outcome =
                    e.getStatus() == HttpStatus.UNPROCESSABLE_ENTITY
                            ? OUTCOME_INVALID_REQUEST
                            : OUTCOME_NOT_FOUND;
            recordExecutionMetric(outcome, Math.max(0L, System.nanoTime() - startNano));
            throw e;
        }
    }

    private String resolveModelOrRecord(
            AuthContext actor, @Nullable String requestedId, long startNano) {
        try {
            return preparationSupport.resolveAndValidateModelProfileId(actor, requestedId);
        } catch (DomainException e) {
            recordExecutionMetric(
                    OUTCOME_INVALID_REQUEST, Math.max(0L, System.nanoTime() - startNano));
            throw e;
        }
    }

    private ExecutionRuntimeContext buildRuntimeContext(RuntimeContextParams params) {
        LlmNodeRuntime llmRuntime =
                new LlmNodeRuntime(
                        null, params.modelProfileId(), llmClient, modelProfileService, null);
        Map<Class<?>, Object> extensions =
                Map.of(
                        SubgraphLookup.class, (SubgraphLookup) graphVersionResolver::resolve,
                        LlmNodeRuntime.class, llmRuntime,
                        KnowledgeSearchService.class, searchService);
        return new ExecutionRuntimeContext(
                params.identity(),
                params.lifecycle(),
                new ExecutionSecurity(
                        CapabilityPolicy.defaults().intersect(params.graph().defaultPolicy()),
                        StoreAccessContext.superAdmin(
                                params.ownerId(), properties.defaultOrgId())),
                ExecutionResources.empty(params.identity()),
                new ExecutionObservability(GraphStreamSink.NOOP, params.telemetry()),
                extensions);
    }

    private static long currentEpochNanos() {
        Instant now = Instant.now();
        return TimeUnit.SECONDS.toNanos(now.getEpochSecond()) + now.getNano();
    }

    private void recordExecutionMetric(String status, long elapsedNanos) {
        if (meterRegistry == null) {
            return;
        }
        Timer.builder(EXECUTION_METRIC_NAME)
                .tag(TAG_STATUS, status)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private static List<NodeStepMetricRecord> collectStepMetrics(PreparedExecution prepared) {
        List<NodeStepMetricRecord> committed = prepared.checkpointer().committedStepMetrics();
        List<NodeStepMetricRecord> pending = prepared.telemetry().drainStepMetrics();
        if (committed.isEmpty()) {
            return pending;
        }
        if (pending.isEmpty()) {
            return committed;
        }
        List<NodeStepMetricRecord> merged = new ArrayList<>(committed.size() + pending.size());
        merged.addAll(committed);
        merged.addAll(pending);
        return List.copyOf(merged);
    }

    private record PreparedExecution(
            CompiledGraph graph,
            String ownerId,
            String modelProfileId,
            String corpusFingerprint,
            String runId,
            String traceId,
            String rootSpanId,
            @Nullable TraceParent parent,
            long startUnixNano,
            StepTelemetryCollector telemetry,
            InMemoryCheckpointer checkpointer,
            ExecutionLifecycle lifecycle,
            ExecutionRuntimeContext runtimeContext,
            RunTrigger trigger) {}

    private record RuntimeContextParams(
            CompiledGraph graph,
            String ownerId,
            String modelProfileId,
            ExecutionIdentity identity,
            ExecutionLifecycle lifecycle,
            StepTelemetryCollector telemetry) {}

    private record AsyncSubmission(
            Future<RunExecutionResult> future, AtomicInteger permitState) {}
}
