package com.athena.run.scheduler;

import com.athena.common.Ids;
import com.athena.common.execution.ExecutionStopReason;
import com.athena.common.store.GraphStore;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.Checkpointer;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphCancelledException;
import com.athena.graph.core.GraphExecutionException;
import com.athena.graph.core.GraphLeaseLostException;
import com.athena.graph.core.GraphRecursionLimitException;
import com.athena.graph.core.GraphShutdownException;
import com.athena.graph.middleware.StepTelemetryCollector;
import com.athena.graph.runtime.ExecutionIdentity;
import com.athena.graph.runtime.ExecutionLifecycle;
import com.athena.graph.runtime.ExecutionObservability;
import com.athena.graph.runtime.ExecutionResources;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.ExecutionSecurity;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;
import com.athena.graph.runtime.PregelRunner;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.runtime.StreamMode;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(
        prefix = "athena.workers.graph",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class GraphRunScheduler {

    private static final Logger log = LoggerFactory.getLogger(GraphRunScheduler.class);
    // 移除全局执行截止时间后，按小时间隔输出只读告警以保留长耗时或卡死任务的排查信号
    private static final long LONG_RUNNING_WARN_INTERVAL_SECONDS = 3600L;

    private final GraphRunMapper graphRunMapper;
    private final Checkpointer checkpointer;
    private final PregelRunner pregelRunner;
    private final GraphExecutionControlRegistry controlRegistry;
    private final GraphStore graphStore;
    private final GraphArtifactStore artifactStore;
    private final AthenaGraphRunRuntimeFactory runtimeFactory;
    private final GraphWorkerProperties props;
    private final String workerId;
    private final Semaphore concurrencyLimiter;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    @Autowired
    public GraphRunScheduler(
            GraphRunMapper graphRunMapper,
            Checkpointer checkpointer,
            PregelRunner pregelRunner,
            GraphExecutionControlRegistry controlRegistry,
            GraphWorkerProperties properties,
            GraphStore graphStore,
            GraphArtifactStore artifactStore,
            AthenaGraphRunRuntimeFactory runtimeFactory) {
        this.graphRunMapper = graphRunMapper;
        this.checkpointer = checkpointer;
        this.pregelRunner = pregelRunner;
        this.controlRegistry = controlRegistry;
        this.graphStore = graphStore;
        this.artifactStore = artifactStore;
        this.runtimeFactory = runtimeFactory;
        this.props = properties != null ? properties : GraphWorkerProperties.defaults();
        this.workerId = Ids.newId("gwrk");
        this.concurrencyLimiter = new Semaphore(Math.max(1, this.props.workerConcurrency()));
    }

    public String workerId() {
        return workerId;
    }

    /** 返回调度器当前是否处于运行状态。 */
    public boolean isRunning() {
        return running.get();
    }

    /** 返回调度器使用的工作线程配置快照。 */
    public GraphWorkerProperties getConfig() {
        return props;
    }

    @PostConstruct
    public void start() {
        if (!props.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        scheduler = Executors.newScheduledThreadPool(2);
        long pollMs = Math.max(50L, props.queuePollMillis());
        long reclaimMs = Math.max(1000L, props.reclaimSeconds() * 1000L);
        scheduler.scheduleWithFixedDelay(
                this::pollAndDispatchOnce, pollMs, pollMs, TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(
                this::reclaimExpiredLeases, reclaimMs, reclaimMs, TimeUnit.MILLISECONDS);
        log.info(
                "graph_run_worker_started worker_id={} concurrency={}",
                workerId,
                props.workerConcurrency());
    }

    @PreDestroy
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
        controlRegistry.signalAll(ExecutionStopReason.SHUTDOWN);
        int maxConcurrency = Math.max(1, props.workerConcurrency());
        long drainSeconds = Math.max(1L, props.shutdownDrainSeconds());
        try {
            if (concurrencyLimiter.tryAcquire(maxConcurrency, drainSeconds, TimeUnit.SECONDS)) {
                concurrencyLimiter.release(maxConcurrency);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (scheduler != null) {
            try {
                scheduler.awaitTermination(drainSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler.shutdownNow();
            }
        }
    }

    public boolean pollAndDispatchOnce() {
        if (!concurrencyLimiter.tryAcquire()) {
            return false;
        }
        boolean dispatched = false;
        try {
            GraphRunEntity claimed =
                    graphRunMapper.claimNextQueuedRun(
                            workerId, props.leaseSeconds());
            if (claimed == null) {
                return false;
            }
            Thread.ofVirtual()
                    .name("athena-graph-run-", 0)
                    .start(() -> {
                        try {
                            executeClaimedRun(claimed);
                        } finally {
                            concurrencyLimiter.release();
                        }
                    });
            dispatched = true;
            return true;
        } finally {
            if (!dispatched) {
                concurrencyLimiter.release();
            }
        }
    }

    public void executeClaimedRun(GraphRunEntity run) {
        executeClaimedRun(run, RunDispatchOptions.DEFAULT);
    }

    public void executeClaimedRun(
            GraphRunEntity run, @Nullable RunDispatchOptions dispatchOptions) {
        RunLease lease = RunLease.fromClaimedRun(run, workerId);
        controlRegistry.register(lease.runId(), lease.cancellationToken());
        AtomicBoolean active = new AtomicBoolean(true);

        Thread heartbeat =
                Thread.ofVirtual()
                        .name("athena-graph-hb-", 0)
                        .start(() -> runHeartbeatLoop(lease, active));

        GraphStreamSink streamSink = GraphStreamSink.NOOP;
        RunDispatchOptions effectiveOptions =
                dispatchOptions != null ? dispatchOptions : RunDispatchOptions.DEFAULT;
        try {
            ResolvedExecution resolvedExecution = runtimeFactory.resolve(run, effectiveOptions);
            streamSink = resolvedExecution.streamSink();
            ExecutionRuntimeContext ctx = buildExecutionContext(run, lease, resolvedExecution);
            RunTrigger trigger = toTrigger(run);
            emitLeaseSwitchedIfRetry(streamSink, lease);
            RunExecutionResult result = invokeRunner(resolvedExecution.graph(), trigger, ctx);
            handleRunOutcome(lease, result, streamSink);
        } catch (GraphLeaseLostException e) {
            log.warn(
                    "graph_run_lease_lost run_id={} worker_id={} epoch={}",
                    lease.runId(),
                    lease.workerId(),
                    lease.executionEpoch());
        } catch (GraphShutdownException e) {
            releaseOnShutdown(lease);
        } catch (GraphCancelledException e) {
            handleCancelledRun(lease, streamSink);
        } catch (GraphRecursionLimitException e) {
            failRun(streamSink, lease, "recursion_limit_exceeded");
        } catch (GraphExecutionException e) {
            failRun(streamSink, lease, e.errorCode());
        } catch (Exception e) {
            log.error("graph_run_failed run_id={} err={}", lease.runId(), e.getMessage(), e);
            failRun(streamSink, lease, "graph_execution_error");
        } finally {
            active.set(false);
            heartbeat.interrupt();
            controlRegistry.unregister(lease.runId(), lease.cancellationToken());
            Thread.interrupted();
        }
    }

    private ExecutionRuntimeContext buildExecutionContext(
            GraphRunEntity run, RunLease lease, ResolvedExecution resolvedExecution) {
        ExecutionIdentity identity =
                new ExecutionIdentity(
                        lease.runId(),
                        run.getThreadId(),
                        run.getBranchId(),
                        lease.workerId(),
                        lease.executionEpoch(),
                        run.getSessionId(),
                        run.getGraphVersionId());
        ExecutionLifecycle lifecycle =
                new ExecutionLifecycle(lease.cancellationToken());
        ExecutionSecurity security =
                new ExecutionSecurity(
                        resolvedExecution.rootPolicy(), resolvedExecution.storeAccessContext());
        ExecutionResources resources =
                new ExecutionResources(
                        graphStore,
                        artifactStore,
                        IdempotencyScope.root(run.getThreadId(), lease.runId()));
        ExecutionObservability observability =
                new ExecutionObservability(
                        resolvedExecution.streamSink(), new StepTelemetryCollector());
        return new ExecutionRuntimeContext(
                identity,
                lifecycle,
                security,
                resources,
                observability,
                resolvedExecution.nodeExtensions());
    }

    private void releaseOnShutdown(RunLease lease) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        int released =
                graphRunMapper.releaseLeaseForRequeueFenced(
                        lease.runId(), lease.workerId(), lease.executionEpoch());
        log.info(
                "graph_run_released_on_shutdown run_id={} worker_id={} epoch={} released={}",
                lease.runId(),
                lease.workerId(),
                lease.executionEpoch(),
                released);
    }

    private void handleCancelledRun(RunLease lease, GraphStreamSink streamSink) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        if (lease.cancellationToken().stopReason() == ExecutionStopReason.SHUTDOWN) {
            releaseOnShutdown(lease);
            return;
        }
        graphRunMapper.markCancelledFenced(lease.runId(), lease.workerId(), lease.executionEpoch());
        emitTerminalUpdate(
                streamSink, "run_cancelled", lease.runId(), GraphRunStatus.CANCELLED.value(), null);
    }

    private void emitLeaseSwitchedIfRetry(GraphStreamSink streamSink, RunLease lease) {
        if (!lease.isRetryAttempt()) {
            return;
        }
        streamSink.emit(
                StreamMode.TRACE,
                "lease_switched",
                "",
                0,
                null,
                Map.of(
                        "previous_epoch", lease.executionEpoch() - 1,
                        "execution_epoch", lease.executionEpoch(),
                        "worker_id", lease.workerId()));
    }

    private RunExecutionResult invokeRunner(
            CompiledGraph graph, RunTrigger trigger, ExecutionRuntimeContext ctx) throws Exception {
        return ExecutionRuntimeScope.callWith(
                ctx, () -> pregelRunner.execute(graph, trigger, checkpointer));
    }

    private void handleRunOutcome(
            RunLease lease, RunExecutionResult result, GraphStreamSink streamSink) {
        if (result.status() == GraphRunStatus.COMPLETED) {
            graphRunMapper.markCompletedWithUsageFenced(
                    lease.runId(),
                    lease.workerId(),
                    lease.executionEpoch(),
                    result.headCheckpointId(),
                    result.usage());
            streamSink.emit(
                    StreamMode.UPDATES,
                    "run_completed",
                    "",
                    result.superstepsExecuted(),
                    null,
                    Map.of(
                            "run_id", lease.runId(),
                            "status", GraphRunStatus.COMPLETED.value(),
                            "checkpoint_id",
                                    result.headCheckpointId() == null
                                            ? ""
                                            : result.headCheckpointId()));
            return;
        }
        if (result.status() == GraphRunStatus.WAITING_FOR_INTERACTION) {
            streamSink.emit(
                    StreamMode.UPDATES,
                    "run_waiting_for_user_action",
                    "",
                    result.superstepsExecuted(),
                    null,
                    Map.of(
                            "run_id", lease.runId(),
                            "status", GraphRunStatus.WAITING_FOR_INTERACTION.value(),
                            "interrupt_count", result.interrupts().size()));
        }
    }

    private void failRun(GraphStreamSink streamSink, RunLease lease, String errorCode) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        graphRunMapper.markFailedFenced(
                lease.runId(), lease.workerId(), lease.executionEpoch(), errorCode);
        emitTerminalUpdate(streamSink, "run_failed", lease.runId(), null, errorCode);
    }

    private void emitTerminalUpdate(
            GraphStreamSink streamSink,
            String event,
            String runId,
            String status,
            String errorCode) {
        Map<String, Object> payload =
                status != null
                        ? Map.of("run_id", runId, "status", status)
                        : Map.of("run_id", runId, "error_code", errorCode == null ? "" : errorCode);
        streamSink.emit(StreamMode.UPDATES, event, "", 0, null, payload);
    }

    public void reclaimExpiredLeases() {
        List<GraphRunEntity> cancelled = graphRunMapper.reclaimCancellingRuns();
        int requeued = graphRunMapper.requeueLeaseExpiredRuns();
        List<GraphRunEntity> exhausted = graphRunMapper.failExhaustedLeaseRuns();
        if (requeued > 0
                || (cancelled != null && !cancelled.isEmpty())
                || (exhausted != null && !exhausted.isEmpty())) {
            log.info(
                    "graph_run_reclaim_summary requeued={} cancelled={} exhausted={}",
                    requeued,
                    cancelled == null ? 0 : cancelled.size(),
                    exhausted == null ? 0 : exhausted.size());
        }
    }

    private void runHeartbeatLoop(RunLease lease, AtomicBoolean active) {
        long intervalMs = Math.max(1000L, props.heartbeatSeconds() * 1000L);
        long startedNanos = System.nanoTime();
        long nextWarnSeconds = LONG_RUNNING_WARN_INTERVAL_SECONDS;
        while (active.get()) {
            try {
                Thread.sleep(intervalMs);
                if (!active.get()) {
                    return;
                }
                GraphRunStatus status =
                        graphRunMapper.renewLeaseAndGetStatus(
                                lease.runId(),
                                lease.workerId(),
                                lease.executionEpoch(),
                                props.leaseSeconds());
                if (status == GraphRunStatus.CANCELLING) {
                    lease.cancellationToken().trigger(ExecutionStopReason.USER_CANCELLED);
                } else if (status == null && active.get()) {
                    lease.cancellationToken().trigger(ExecutionStopReason.LEASE_LOST);
                    return;
                }
                long elapsedSeconds =
                        TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startedNanos);
                if (elapsedSeconds >= nextWarnSeconds) {
                    log.warn(
                            "graph_run_long_running run_id={} worker_id={} execution_epoch={} status={} elapsed_seconds={}",
                            lease.runId(),
                            lease.workerId(),
                            lease.executionEpoch(),
                            status,
                            elapsedSeconds);
                    nextWarnSeconds =
                            ((elapsedSeconds / LONG_RUNNING_WARN_INTERVAL_SECONDS) + 1)
                                    * LONG_RUNNING_WARN_INTERVAL_SECONDS;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.debug(
                        "graph_run_heartbeat_error run_id={} err={}",
                        lease.runId(),
                        e.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private RunTrigger toTrigger(GraphRunEntity run) {
        Map<String, Object> payload =
                run.getTriggerPayload() == null ? Map.of() : run.getTriggerPayload();
        return switch (run.getTriggerType()) {
            case RESUME_INTERRUPT -> {
                Map<String, Object> resumePayloads =
                        payload.get("resume_payloads") instanceof Map<?, ?> map
                                ? (Map<String, Object>) map
                                : Map.of();
                Map<String, String> namespaces =
                        payload.get("interrupt_namespaces") instanceof Map<?, ?> map
                                ? (Map<String, String>) map
                                : Map.of();
                yield new RunTrigger.ResumeInterruptTrigger(
                        run.getThreadId(),
                        run.getBranchId(),
                        run.getStartCheckpointId(),
                        resumePayloads,
                        namespaces);
            }
            case FORK_RETRY, EVAL_REPLAY -> {
                Map<String, Object> patch =
                        payload.get("state_patch") instanceof Map<?, ?> map
                                ? (Map<String, Object>) map
                                : Map.of();
                String checkpointNs = payload.get("checkpoint_ns") instanceof String s ? s : "";
                yield new RunTrigger.ForkReplayTrigger(
                        run.getThreadId(),
                        run.getBranchId(),
                        run.getStartCheckpointId(),
                        patch,
                        checkpointNs);
            }
            case USER_MESSAGE ->
                    new RunTrigger.InitialInputTrigger(
                            run.getThreadId(),
                            run.getBranchId(),
                            run.getStartCheckpointId(),
                            payload);
        };
    }
}
