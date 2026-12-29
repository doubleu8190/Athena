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
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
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
                            workerId, props.leaseSeconds(), props.executionSeconds());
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
        executeClaimedRun(run, Map.of());
    }

    public void executeClaimedRun(GraphRunEntity run, Map<String, Object> runtimeOptions) {
        long epoch = run.getExecutionEpoch() == null ? 1L : run.getExecutionEpoch();
        String assignedWorker = run.getWorkerId() != null ? run.getWorkerId() : workerId;
        CancellationToken token = new CancellationToken(run.getId(), assignedWorker, epoch);
        controlRegistry.register(run.getId(), token);
        AtomicBoolean active = new AtomicBoolean(true);

        Thread heartbeat =
                Thread.ofVirtual()
                        .name("athena-graph-hb-", 0)
                        .start(() ->
                                runHeartbeatLoop(
                                        run.getId(), assignedWorker, epoch, token, active));

        GraphStreamSink streamSink = GraphStreamSink.NOOP;
        try {
            ResolvedExecution resolved =
                    runtimeFactory.resolve(run, runtimeOptions == null ? Map.of() : runtimeOptions);
            CompiledGraph graph = resolved.graph();
            streamSink = resolved.streamSink();
            ExecutionRuntimeContext ctx =
                    buildExecutionContext(run, assignedWorker, epoch, token, streamSink, resolved);
            RunTrigger trigger = toTrigger(run);
            emitLeaseSwitchedIfRetry(streamSink, assignedWorker, epoch);
            RunExecutionResult result = invokeRunner(resolved, ctx, graph, trigger);
            handleRunOutcome(run, assignedWorker, epoch, result, streamSink);
        } catch (GraphLeaseLostException e) {
            log.warn(
                    "graph_run_lease_lost run_id={} worker_id={} epoch={}",
                    run.getId(),
                    assignedWorker,
                    epoch);
        } catch (GraphShutdownException e) {
            releaseOnShutdown(run.getId(), assignedWorker, epoch);
        } catch (GraphCancelledException e) {
            handleCancelledRun(run.getId(), assignedWorker, epoch, token, streamSink);
        } catch (GraphRecursionLimitException e) {
            failRun(streamSink, run.getId(), assignedWorker, epoch, "recursion_limit_exceeded");
        } catch (GraphExecutionException e) {
            failRun(streamSink, run.getId(), assignedWorker, epoch, e.errorCode());
        } catch (Exception e) {
            log.error("graph_run_failed run_id={} err={}", run.getId(), e.getMessage(), e);
            failRun(streamSink, run.getId(), assignedWorker, epoch, "graph_execution_error");
        } finally {
            active.set(false);
            heartbeat.interrupt();
            controlRegistry.unregister(run.getId(), token);
            Thread.interrupted();
        }
    }

    private ExecutionRuntimeContext buildExecutionContext(
            GraphRunEntity run,
            String assignedWorker,
            long epoch,
            CancellationToken token,
            GraphStreamSink streamSink,
            ResolvedExecution resolved) {
        return new ExecutionRuntimeContext(
                run.getId(),
                run.getThreadId(),
                run.getBranchId(),
                assignedWorker,
                epoch,
                token,
                streamSink,
                run.getExecutionDeadlineAt(),
                graphStore,
                resolved.storeAccessContext(),
                artifactStore,
                resolved.rootPolicy(),
                new StepTelemetryCollector(),
                resolved.sessionId(),
                run.getGraphVersionId());
    }

    private void releaseOnShutdown(String runId, String assignedWorker, long epoch) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        int released = graphRunMapper.releaseLeaseForRequeueFenced(runId, assignedWorker, epoch);
        log.info(
                "graph_run_released_on_shutdown run_id={} worker_id={} epoch={} released={}",
                runId,
                assignedWorker,
                epoch,
                released);
    }

    private void handleCancelledRun(
            String runId,
            String assignedWorker,
            long epoch,
            CancellationToken token,
            GraphStreamSink streamSink) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        if (token.stopReason() == ExecutionStopReason.SHUTDOWN) {
            releaseOnShutdown(runId, assignedWorker, epoch);
            return;
        }
        graphRunMapper.markCancelledFenced(runId, assignedWorker, epoch);
        emitTerminalUpdate(
                streamSink, "run_cancelled", runId, GraphRunStatus.CANCELLED.value(), null);
    }

    private void emitLeaseSwitchedIfRetry(
            GraphStreamSink streamSink, String assignedWorker, long epoch) {
        if (epoch <= 1) {
            return;
        }
        streamSink.emit(
                StreamMode.TRACE,
                "lease_switched",
                "",
                0,
                null,
                Map.of(
                        "previous_epoch", epoch - 1,
                        "execution_epoch", epoch,
                        "worker_id", assignedWorker));
    }

    private RunExecutionResult invokeRunner(
            ResolvedExecution resolved,
            ExecutionRuntimeContext ctx,
            CompiledGraph graph,
            RunTrigger trigger)
            throws Exception {
        ExecutionRuntimeContext effectiveCtx =
                resolved.nodeExtensions().isEmpty()
                        ? ctx
                        : ctx.withNodeExtensions(resolved.nodeExtensions());
        return ExecutionRuntimeScope.callWith(
                effectiveCtx, () -> pregelRunner.execute(graph, trigger, checkpointer, graphStore));
    }

    private void handleRunOutcome(
            GraphRunEntity run,
            String assignedWorker,
            long epoch,
            RunExecutionResult result,
            GraphStreamSink streamSink) {
        if (result.status() == GraphRunStatus.COMPLETED) {
            graphRunMapper.markCompletedWithUsageFenced(
                    run.getId(), assignedWorker, epoch, result.headCheckpointId(), result.usage());
            streamSink.emit(
                    StreamMode.UPDATES,
                    "run_completed",
                    "",
                    result.superstepsExecuted(),
                    null,
                    Map.of(
                            "run_id", run.getId(),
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
                            "run_id", run.getId(),
                            "status", GraphRunStatus.WAITING_FOR_INTERACTION.value(),
                            "interrupt_count", result.interrupts().size()));
        }
    }

    private void failRun(
            GraphStreamSink streamSink,
            String runId,
            String assignedWorker,
            long epoch,
            String errorCode) {
        // 虚拟线程携带中断标志执行 JDBC 建连会触发 SocketException: Closed by interrupt。
        Thread.interrupted();
        graphRunMapper.markFailedFenced(runId, assignedWorker, epoch, errorCode);
        emitTerminalUpdate(streamSink, "run_failed", runId, null, errorCode);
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
        List<GraphRunEntity> timedOut = graphRunMapper.failDeadlineExceededRuns();
        int requeued = graphRunMapper.requeueLeaseExpiredRuns();
        List<GraphRunEntity> exhausted = graphRunMapper.failExhaustedLeaseRuns();
        if (requeued > 0
                || (cancelled != null && !cancelled.isEmpty())
                || (timedOut != null && !timedOut.isEmpty())
                || (exhausted != null && !exhausted.isEmpty())) {
            log.info(
                    "graph_run_reclaim_summary requeued={} cancelled={} timed_out={} exhausted={}",
                    requeued,
                    cancelled == null ? 0 : cancelled.size(),
                    timedOut == null ? 0 : timedOut.size(),
                    exhausted == null ? 0 : exhausted.size());
        }
    }

    private void runHeartbeatLoop(
            String runId,
            String assignedWorker,
            long epoch,
            CancellationToken token,
            AtomicBoolean active) {
        long intervalMs = Math.max(1000L, props.heartbeatSeconds() * 1000L);
        while (active.get()) {
            try {
                Thread.sleep(intervalMs);
                if (!active.get()) {
                    return;
                }
                GraphRunStatus status =
                        graphRunMapper.renewLeaseAndGetStatus(
                                runId, assignedWorker, epoch, props.leaseSeconds());
                if (status == GraphRunStatus.CANCELLING) {
                    token.trigger(ExecutionStopReason.USER_CANCELLED);
                } else if (status == null && active.get()) {
                    token.trigger(ExecutionStopReason.LEASE_LOST);
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.debug("graph_run_heartbeat_error run_id={} err={}", runId, e.getMessage());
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
