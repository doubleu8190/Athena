package com.athena.run.worker;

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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 工具并发批处理与单工具执行落库辅助器（基于 Java 21 虚拟线程与信号量限流）。
 */
final class ToolBatchExecutionSupport {

    private static final Logger log = LoggerFactory.getLogger(ToolBatchExecutionSupport.class);

    record RunnableToolTask(
            int slotIndex,
            RunToolCallEntity entity,
            String functionName,
            String argumentsJson,
            PreparedToolCall prepared,
            boolean insertBeforeExecute) {
    }

    record BatchExecutionResult(
            ToolRoundOutcome outcome, Map<Integer, ToolExecutionResult> resultsBySlot) {
    }

    private final RunMapper runMapper;
    private final RunToolCallMapper runToolCallMapper;
    private final ToolExecutionBridge toolBridge;
    private final RunEventPublisher eventPublisher;
    private final ToolResultPersistenceSupport persistenceSupport;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final Duration cancelPollInterval;
    private final int toolConcurrency;

    ToolBatchExecutionSupport(
            RunMapper runMapper,
            RunToolCallMapper runToolCallMapper,
            ToolExecutionBridge toolBridge,
            RunEventPublisher eventPublisher,
            ToolResultPersistenceSupport persistenceSupport,
            Clock clock,
            TransactionTemplate transactionTemplate,
            Duration cancelPollInterval,
            int toolConcurrency) {
        this.runMapper = runMapper;
        this.runToolCallMapper = runToolCallMapper;
        this.toolBridge = toolBridge;
        this.eventPublisher = eventPublisher;
        this.persistenceSupport = persistenceSupport;
        this.clock = clock;
        this.transactionTemplate = transactionTemplate;
        this.cancelPollInterval = cancelPollInterval;
        this.toolConcurrency = toolConcurrency;
    }

    BatchExecutionResult executeToolBatch(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        if (tasks.isEmpty()) {
            return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, Map.of());
        }
        if (tasks.size() == 1 || toolConcurrency <= 1) {
            return executeSequentially(run, tasks, options);
        }
        return executeConcurrently(run, tasks, options);
    }

    private BatchExecutionResult executeSequentially(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        Map<Integer, ToolExecutionResult> resultsBySlot = new LinkedHashMap<>(tasks.size());
        for (RunnableToolTask task : tasks) {
            if (persistenceSupport.isRunOrParentCancelled(run)) {
                return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
            }
            ToolExecutionResult singleRes = executeAndRecordToolCall(run, task, options, null);
            if (singleRes == null || Thread.currentThread().isInterrupted()) {
                Thread.interrupted();
                return new BatchExecutionResult(
                        persistenceSupport.interruptedRound(run), Map.of());
            }
            resultsBySlot.put(task.slotIndex(), singleRes);
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private BatchExecutionResult executeConcurrently(
            RunEntity run, List<RunnableToolTask> tasks, ToolOptions options) {
        boolean suppressRealtime = RunEventPublisher.isRealtimeSuppressed();
        Semaphore concurrencyLimiter = new Semaphore(toolConcurrency);
        AtomicBoolean batchAborted = new AtomicBoolean(false);
        CountDownLatch doneLatch = new CountDownLatch(tasks.size());
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<ToolExecutionResult>> futures = new ArrayList<>(tasks.size());
        try {
            for (RunnableToolTask task : tasks) {
                futures.add(
                        executor.submit(
                                () -> runConcurrentTask(
                                        run,
                                        task,
                                        options,
                                        suppressRealtime,
                                        concurrencyLimiter,
                                        batchAborted,
                                        doneLatch)));
            }

            long pollMs = Math.max(20L, cancelPollInterval.toMillis());
            while (!doneLatch.await(pollMs, TimeUnit.MILLISECONDS)) {
                if (persistenceSupport.isRunOrParentCancelled(run)) {
                    abortBatch(batchAborted, futures, executor);
                    return new BatchExecutionResult(ToolRoundOutcome.CANCELLED, Map.of());
                }
            }
            return collectConcurrentResults(run, tasks, futures, batchAborted, executor);
        } catch (InterruptedException ie) {
            abortBatch(batchAborted, futures, executor);
            Thread.interrupted();
            return new BatchExecutionResult(persistenceSupport.interruptedRound(run), Map.of());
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
                if (persistenceSupport.isRunOrParentCancelled(run)) {
                    batchAborted.set(true);
                    return null;
                }
                return executeAndRecordToolCall(run, task, options, batchAborted);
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
            ExecutorService executor)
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
            return new BatchExecutionResult(persistenceSupport.interruptedRound(run), Map.of());
        }
        return new BatchExecutionResult(ToolRoundOutcome.CONTINUE, resultsBySlot);
    }

    private ToolExecutionResult executeAndRecordToolCall(
            RunEntity run,
            RunnableToolTask task,
            ToolOptions options,
            AtomicBoolean batchAborted) {
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        RunToolCallEntity entity = task.entity();
        long epoch = run.getExecutionEpoch() != null ? run.getExecutionEpoch() : 1L;
        if (!markToolExecuting(run, task, epoch, batchAborted)
                || isAbortedOrInterrupted(batchAborted)) {
            return null;
        }

        ToolExecutionResult rawRes = invokeToolBridge(run, task, options, batchAborted);
        if (isAbortedOrInterrupted(batchAborted)) {
            return null;
        }
        ToolExecutionResult toolRes = rawRes.success() ? rawRes
                : ToolResultPersistenceSupport.formatFailedResultForLlm(rawRes);
        return transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return null;
            }
            persistenceSupport.persistToolResult(
                    run,
                    entity,
                    toolRes,
                    false,
                    !ToolResultPersistenceSupport.isSubagentRun(run)
                            && (batchAborted == null || !batchAborted.get()),
                    null);
            return toolRes;
        });
    }

    private boolean markToolExecuting(
            RunEntity run, RunnableToolTask task, long epoch, AtomicBoolean batchAborted) {
        RunToolCallEntity entity = task.entity();
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            if (runMapper.lockActiveLeaseOwner(run.getId(), run.getWorkerId(), epoch) == null) {
                return false;
            }
            entity.setStatus(RunToolCallStatus.EXECUTING);
            entity.setExecutionEpoch(epoch);
            entity.setStartedAt(clock.instant());
            if (task.insertBeforeExecute()) {
                runToolCallMapper.insert(entity);
            } else {
                runToolCallMapper.updateById(entity);
            }
            if (!ToolResultPersistenceSupport.isSubagentRun(run)
                    && (batchAborted == null || !batchAborted.get())) {
                eventPublisher.publish(
                        run.getId(),
                        run.getSessionId(),
                        RunEventType.TOOL_CALL_STARTED,
                        ToolResultPersistenceSupport.buildToolCallEventPayload(run.getId(), entity, null));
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
                options);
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
}
