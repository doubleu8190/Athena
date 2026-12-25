package com.athena.run.worker;

import com.athena.common.execution.ExecutionControl;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.worker.ToolRoundCoordinator.ToolRoundOutcome;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolExecutionBridge.PreparedToolCall;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionContext;
import com.athena.tool.runtime.ToolExecutionBridge.ToolExecutionResult;
import com.athena.tool.runtime.ToolOptions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具批处理执行器：负责普通工具的顺序或虚拟线程并发执行、并发限流、取消中断及租约保护下的状态落库。
 */
@Component
class ToolBatchExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolBatchExecutor.class);

    enum ToolPersistenceMode {
        INSERT_NEW,
        UPDATE_EXISTING
    }

    record RunnableToolTask(
            int slotIndex,
            RunToolCallEntity entity,
            String functionName,
            String argumentsJson,
            PreparedToolCall prepared) {
    }

    record BatchExecutionResult(
            ToolRoundOutcome outcome, Map<Integer, ToolExecutionResult> resultsBySlot) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final SubagentRunCoordinator subagentRunCoordinator;
    private final ToolResultRecorder resultRecorder;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final Duration cancelPollInterval;
    private final int toolConcurrency;
    private final RunStopGuard stopGuard;

    ToolBatchExecutor(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            SubagentRunCoordinator subagentRunCoordinator,
            ToolResultRecorder resultRecorder,
            Clock clock,
            RunWorkerProperties runWorkerProperties,
            LlmProperties llmProperties,
            TransactionTemplate transactionTemplate,
            RunStopGuard stopGuard) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.subagentRunCoordinator = subagentRunCoordinator;
        this.resultRecorder = resultRecorder;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.cancelPollInterval = RunWorkerProperties.resolveCancelPollInterval(runWorkerProperties, llmProperties);
        this.toolConcurrency = resolveToolConcurrency(runWorkerProperties);
        this.stopGuard = stopGuard;
    }

    BatchExecutionResult executeBatch(
            RunEntity run,
            List<RunnableToolTask> tasks,
            ToolOptions options,
            ToolPersistenceMode persistenceMode) {
        if (tasks.isEmpty()) {
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, Map.of());
        }
        if (tasks.size() == 1 || toolConcurrency <= 1) {
            return executeSequentially(run, tasks, options, persistenceMode);
        }
        return executeConcurrently(run, tasks, options, persistenceMode);
    }

    private BatchExecutionResult executeSequentially(
            RunEntity run,
            List<RunnableToolTask> tasks,
            ToolOptions options,
            ToolPersistenceMode persistenceMode) {
        ExecutionControl control = stopGuard.resolveControl(run);
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (RunnableToolTask task : tasks) {
            if (stopGuard.isStopped(run, control)) {
                Thread.interrupted();
                return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
            }
            ToolExecutionResult singleRes = executeAndRecordToolCall(run, task, options, persistenceMode, null);
            if (singleRes == null || Thread.currentThread().isInterrupted() || control.isCancelled()) {
                Thread.interrupted();
                return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
            }
            resultsBySlot.put(task.slotIndex(), singleRes);
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private BatchExecutionResult executeConcurrently(
            RunEntity run,
            List<RunnableToolTask> tasks,
            ToolOptions options,
            ToolPersistenceMode persistenceMode) {
        ExecutionControl control = stopGuard.resolveControl(run);
        boolean suppressRealtime = RunEventPublisher.isRealtimeSuppressed();
        Semaphore concurrencyLimiter = new Semaphore(toolConcurrency);
        AtomicBoolean batchAborted = new AtomicBoolean(false);
        CountDownLatch doneLatch = new CountDownLatch(tasks.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ToolExecutionResult>> futures = new ArrayList<>(tasks.size());
        try (AutoCloseable cancelGuard = control.bind(() -> abortBatch(batchAborted, futures, executor))) {
            for (RunnableToolTask task : tasks) {
                futures.add(
                        executor.submit(
                                () -> runConcurrentTask(
                                        run,
                                        task,
                                        options,
                                        persistenceMode,
                                        suppressRealtime,
                                        concurrencyLimiter,
                                        batchAborted,
                                        doneLatch)));
            }

            long pollMs = Math.max(20L, cancelPollInterval.toMillis());
            while (!doneLatch.await(pollMs, TimeUnit.MILLISECONDS)) {
                if (stopGuard.isStopped(run, control)) {
                    abortBatch(batchAborted, futures, executor);
                    return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
                }
            }
            if (control.isCancelled() || batchAborted.get()) {
                return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
            }
            return collectConcurrentResults(run, tasks, futures, batchAborted, executor, control);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
        } catch (Exception ex) {
            abortBatch(batchAborted, futures, executor);
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("工具并发执行失败", ex);
        } finally {
            if (!batchAborted.get()) {
                executor.shutdown();
            }
        }
    }

    private ToolExecutionResult runConcurrentTask(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            ToolPersistenceMode persistenceMode,
            boolean suppressRealtime,
            Semaphore concurrencyLimiter,
            AtomicBoolean batchAborted,
            CountDownLatch doneLatch) {
        AutoCloseable realtimeGuard = suppressRealtime
                ? RunEventPublisher.suppressRealtimeForCurrentThread()
                : null;
        try {
            if (batchAborted.get() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            concurrencyLimiter.acquire();
            try {
                if (batchAborted.get() || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                if (runMapper.isRunOrParentCancelled(run)) {
                    batchAborted.set(true);
                    return null;
                }
                return executeAndRecordToolCall(run, task, options, persistenceMode, batchAborted);
            } finally {
                concurrencyLimiter.release();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            closeGuardQuietly(realtimeGuard);
            doneLatch.countDown();
        }
    }

    private BatchExecutionResult collectConcurrentResults(
            RunEntity run,
            List<RunnableToolTask> tasks,
            List<Future<ToolExecutionResult>> futures,
            AtomicBoolean batchAborted,
            ExecutorService executor,
            ExecutionControl control)
            throws InterruptedException {
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            RunnableToolTask task = tasks.get(i);
            try {
                ToolExecutionResult res = futures.get(i).get();
                if (res != null) {
                    resultsBySlot.put(task.slotIndex(), res);
                }
            } catch (ExecutionException ee) {
                abortBatch(batchAborted, futures, executor);
                throw new IllegalStateException("工具执行结果未能持久化", ee.getCause());
            }
        }
        if (resultsBySlot.size() != tasks.size()) {
            return new BatchExecutionResult(stopGuard.resolveStopOutcome(run, control), Map.of());
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            ToolPersistenceMode persistenceMode,
            AtomicBoolean batchAborted) {
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        RunToolCallEntity entity = task.entity();
        long epoch = run.effectiveEpoch(1L);
        if (!markToolExecuting(run, task, epoch, persistenceMode, batchAborted)
                || isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        notifyParentSubagentIfActive(run, batchAborted);

        ToolExecutionResult rawRes = invokeToolBridge(run, task, options, batchAborted);
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        ToolExecutionResult toolRes = rawRes.success()
                ? rawRes
                : ToolResultRecorder.formatFailedResultForLlm(rawRes);
        ToolExecutionResult persisted = transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            resultRecorder.persistToolResultInTx(
                    run,
                    entity,
                    toolRes,
                    false,
                    !run.isSubagent() && isBatchActive(batchAborted));
            return toolRes;
        });
        if (persisted != null) {
            notifyParentSubagentIfActive(run, batchAborted);
        }
        return persisted;
    }

    private boolean markToolExecuting(
            RunEntity run,
            RunnableToolTask task,
            long epoch,
            ToolPersistenceMode persistenceMode,
            AtomicBoolean batchAborted) {
        RunToolCallEntity entity = task.entity();
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            entity.setStatus(RunToolCallStatus.EXECUTING);
            entity.setExecutionEpoch(epoch);
            entity.setStartedAt(clock.instant());
            if (persistenceMode == ToolPersistenceMode.INSERT_NEW) {
                runToolCallMapper.insert(entity);
            } else {
                runToolCallMapper.updateById(entity);
            }
            if (!run.isSubagent() && isBatchActive(batchAborted)) {
                eventPublisher.publish(
                        run.getId(),
                        run.getSessionId(),
                        RunEventType.TOOL_CALL_STARTED,
                        ToolResultRecorder.buildToolCallEventPayload(run.getId(), entity, null));
            }
            return true;
        }));
    }

    private ToolExecutionResult invokeToolBridge(
            RunEntity run, RunnableToolTask task, ToolOptions options, AtomicBoolean batchAborted) {
        RunToolCallEntity entity = task.entity();
        ToolExecutionContext context = new ToolExecutionContext(
                run.getId(),
                run.getSessionId(),
                run.getOwnerId(),
                entity.getProtocolToolCallId(),
                entity.getFunctionName(),
                task.argumentsJson(),
                entity.getId(),
                options,
                stopGuard.resolveControl(run));
        try {
            return task.prepared() != null
                    ? toolBridge.executePreparedToolCall(task.prepared(), context)
                    : toolBridge.executeToolCall(RunEntityToolRunResolver.from(run), context);
        } catch (RuntimeException ex) {
            if (batchAborted == null) {
                throw ex;
            }
            log.warn(
                    "tool_parallel_execution_unexpected_error run_id={} tool_call_id={}",
                    run.getId(),
                    entity.getProtocolToolCallId(),
                    ex);
            return ToolExecutionResult.error("tool_execution_failed", "工具并行执行失败。");
        }
    }

    private void notifyParentSubagentIfActive(RunEntity run, AtomicBoolean batchAborted) {
        if (run.isSubagent() && isBatchActive(batchAborted)) {
            subagentRunCoordinator.notifyParentSubagentStatusChanged(run, run.getStatus());
        }
    }

    private static boolean isBatchActive(AtomicBoolean batchAborted) {
        return batchAborted == null || !batchAborted.get();
    }

    private static boolean isAbortedOrInterrupted(AtomicBoolean batchAborted) {
        return (batchAborted != null && batchAborted.get()) || Thread.currentThread().isInterrupted();
    }

    private static void closeGuardQuietly(AutoCloseable guard) {
        if (guard == null) {
            return;
        }
        try {
            guard.close();
        } catch (Exception ignored) {
            // 忽略关闭异常
        }
    }

    private static void abortBatch(
            AtomicBoolean batchAborted,
            List<Future<ToolExecutionResult>> futures,
            ExecutorService executor) {
        batchAborted.set(true);
        for (Future<ToolExecutionResult> f : futures) {
            f.cancel(true);
        }
        executor.shutdownNow();
    }

    private static int resolveToolConcurrency(RunWorkerProperties runWorkerProperties) {
        return runWorkerProperties == null ? 4 : Math.max(1, runWorkerProperties.toolConcurrency());
    }
}
