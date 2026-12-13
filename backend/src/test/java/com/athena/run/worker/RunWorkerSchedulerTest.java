package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.model.RunModels;
import com.athena.run.service.RunContextSnapshotStore;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunStreamEpochRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RunWorkerSchedulerTest {

    private RunMapper runMapper;
    private RunExecutor runExecutor;
    private SubagentRunCoordinator coordinator;
    private RunStreamEpochRegistry streamEpochRegistry;
    private RunEventPublisher eventPublisher;
    private RunContextSnapshotStore snapshotStore;
    private AthenaProperties props;
    private RunWorkerScheduler scheduler;

    @BeforeEach
    void setUp() {
        runMapper = mock(RunMapper.class);
        runExecutor = mock(RunExecutor.class);
        coordinator = mock(SubagentRunCoordinator.class);
        streamEpochRegistry = mock(RunStreamEpochRegistry.class);
        eventPublisher = mock(RunEventPublisher.class);
        snapshotStore = mock(RunContextSnapshotStore.class);

        props = new AthenaProperties();
        props.getWorkers().getRun().setEnabled(true);
        props.getWorkers().getRun().setWorkerConcurrency(1);
        props.getWorkers().getRun().setHeartbeatSeconds(1);
        props.getWorkers().getRun().setLeaseSeconds(30);
        // 拉长定时轮询周期，避免后台周期线程干扰单测对 pollAndDispatch 的精确触发
        props.getWorkers().getRun().setQueuePollSeconds(60.0);
        props.getWorkers().getRun().setReclaimSeconds(60.0);

        scheduler = new RunWorkerScheduler(
                runMapper,
                runExecutor,
                props,
                coordinator,
                streamEpochRegistry,
                eventPublisher,
                mock(com.athena.run.service.RunSnapshotService.class),
                com.athena.common.TestTransactionTemplates.passthrough(),
                snapshotStore);
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
        Thread.interrupted();
    }

    @Test
    void renewLeaseReturningZeroInterruptsExecutingWorkerAndReleasesSemaphore() throws Exception {
        RunEntity run1 = new RunEntity();
        run1.setId("run_1");
        run1.setExecutionEpoch(1L);

        RunEntity run2 = new RunEntity();
        run2.setId("run_2");
        run2.setExecutionEpoch(1L);

        when(runMapper.claimNextQueuedRun(any(), any(), any(), any()))
                .thenReturn(run1, run2, null);
        when(runMapper.renewLease(eq("run_1"), any(), eq(1L), any(), any())).thenReturn(0);
        when(runMapper.renewLease(eq("run_2"), any(), eq(1L), any(), any())).thenReturn(1);

        CountDownLatch run1Started = new CountDownLatch(1);
        CountDownLatch run2Finished = new CountDownLatch(1);
        AtomicBoolean run1Interrupted = new AtomicBoolean(false);
        AtomicReference<Thread> run1ThreadRef = new AtomicReference<>();

        doAnswer(
                        inv -> {
                            run1ThreadRef.set(Thread.currentThread());
                            run1Started.countDown();
                            try {
                                Thread.sleep(5000L);
                            } catch (InterruptedException e) {
                                run1Interrupted.set(true);
                                Thread.currentThread().interrupt();
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(run1, false);

        doAnswer(
                        inv -> {
                            assertFalse(Thread.currentThread().isInterrupted());
                            run2Finished.countDown();
                            return null;
                        })
                .when(runExecutor)
                .execute(run2, false);

        scheduler.start();
        scheduler.pollAndDispatch();

        assertTrue(run1Started.await(1, TimeUnit.SECONDS));
        Thread workerThread = run1ThreadRef.get();
        workerThread.join(3000L);

        assertFalse(workerThread.isAlive(), "失租中断后虚拟线程应在远小于 5s 内退出");
        assertTrue(run1Interrupted.get(), "renewLease 返回 0 时心跳线程应立刻中断执行线程");

        // 并发度为 1，仅当 finally 成功释放信号量后才可继续抢占执行 run2
        scheduler.pollAndDispatch();
        assertTrue(run2Finished.await(2, TimeUnit.SECONDS));
    }

    @Test
    void executeWithLeaseHeartbeatClearsResidualInterruptFlagInFinally() {
        RunEntity run = new RunEntity();
        run.setId("run_clear_flag");
        run.setExecutionEpoch(2L);

        when(runMapper.renewLease(eq("run_clear_flag"), any(), eq(2L), any(), any())).thenReturn(0);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        doAnswer(
                        inv -> {
                            try {
                                Thread.sleep(5000L);
                            } catch (InterruptedException e) {
                                interrupted.set(true);
                                // 故意保留中断标志退出 execute()，验证 finally 会使用 Thread.interrupted() 清理
                                Thread.currentThread().interrupt();
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(run, false);

        scheduler.start();
        scheduler.executeWithLeaseHeartbeat(run);

        assertTrue(interrupted.get());
        assertFalse(
                Thread.currentThread().isInterrupted(),
                "executeWithLeaseHeartbeat 的 finally 块必须清理工作线程残留的中断标志");
    }

    @Test
    void reclaimExpiredLeasesNotifiesParentForTimedOutSubRunsAndReconcilesWaitingParents() {
        RunEntity cancelledSub = new RunEntity();
        cancelledSub.setId("sub_can");
        cancelledSub.setSessionId("ses_1");
        cancelledSub.setParentRunId("run_parent_1");
        cancelledSub.setParentProtocolToolCallId("call_can");

        RunEntity timedOutSub = new RunEntity();
        timedOutSub.setId("sub_to");
        timedOutSub.setSessionId("ses_1");
        timedOutSub.setParentRunId("run_parent_1");
        timedOutSub.setParentProtocolToolCallId("call_to");

        RunEntity timedOutMain = new RunEntity();
        timedOutMain.setId("run_main_to");
        timedOutMain.setExecutionEpoch(2L);
        timedOutMain.setSessionId("ses_1");
        timedOutMain.setParentRunId(null);

        RunEntity lostSub = new RunEntity();
        lostSub.setId("sub_lost");
        lostSub.setSessionId("ses_1");
        lostSub.setParentRunId("run_parent_1");
        lostSub.setParentProtocolToolCallId("call_lost");

        RunEntity lostMain = new RunEntity();
        lostMain.setId("run_main_lost");
        lostMain.setExecutionEpoch(3L);
        lostMain.setSessionId("ses_1");
        lostMain.setParentRunId(null);

        when(runMapper.reclaimExpiredCancellingRuns(any())).thenReturn(List.of(cancelledSub));
        when(runMapper.failDeadlineExceededRuns(any()))
                .thenReturn(List.of(timedOutSub, timedOutMain));
        when(runMapper.failLeaseExpiredRuns(any()))
                .thenReturn(List.of(lostSub, lostMain));
        when(runMapper.listReadyWaitingParentRunIds()).thenReturn(List.of("run_parent_2"));

        scheduler.start();
        scheduler.reclaimExpiredLeases();

        verify(coordinator)
                .onSubRunTerminal(
                        cancelledSub, RunModels.STATUS_CANCELLED, null, "run_cancelled");
        verify(coordinator)
                .onSubRunTerminal(
                        timedOutSub, RunModels.STATUS_FAILED, null, "run_execution_timeout");
        verify(coordinator)
                .onSubRunTerminal(
                        lostSub, RunModels.STATUS_FAILED, null, "run_worker_lost");
        verify(coordinator).stopChildrenAfterParentFailure(eq(timedOutMain), any());
        verify(coordinator).stopChildrenAfterParentFailure(eq(lostMain), any());
        verify(eventPublisher).applyTerminalRetention("run_main_to", 2L);
        verify(eventPublisher).applyTerminalRetention("run_main_lost", 3L);
        verify(coordinator).reconcileWaitingParent("run_parent_2");
    }

    @Test
    void streamEpochRegistrationEnablesStreamingForMainRun() throws Exception {
        RunEntity run = new RunEntity();
        run.setId("run_stream_ok");
        run.setExecutionEpoch(3L);
        when(runMapper.claimNextQueuedRun(any(), any(), any(), any())).thenReturn(run, (RunEntity) null);
        when(streamEpochRegistry.register(eq("run_stream_ok"), any(), eq(3L))).thenReturn(true);

        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(
                        inv -> {
                            finished.countDown();
                            return null;
                        })
                .when(runExecutor)
                .execute(run, true);

        scheduler.start();
        scheduler.pollAndDispatch();

        assertTrue(finished.await(2, TimeUnit.SECONDS));
        verify(streamEpochRegistry).register(eq("run_stream_ok"), any(), eq(3L));
        verify(runExecutor).execute(run, true);
    }

    @Test
    void streamEpochRegistrationFailureDegradesToFalseWithoutLeakingPermits() throws Exception {
        RunEntity run1 = new RunEntity();
        run1.setId("run_reg_err");
        run1.setExecutionEpoch(2L);

        RunEntity run2 = new RunEntity();
        run2.setId("run_after_err");
        run2.setExecutionEpoch(1L);

        when(runMapper.claimNextQueuedRun(any(), any(), any(), any()))
                .thenReturn(run1, run2, null);
        when(streamEpochRegistry.register(eq("run_reg_err"), any(), eq(2L)))
                .thenThrow(new RuntimeException("redis timeout"));
        when(streamEpochRegistry.register(eq("run_after_err"), any(), eq(1L))).thenReturn(false);

        CountDownLatch run1Done = new CountDownLatch(1);
        CountDownLatch run2Done = new CountDownLatch(1);
        doAnswer(
                        inv -> {
                            run1Done.countDown();
                            return null;
                        })
                .when(runExecutor)
                .execute(run1, false);
        doAnswer(
                        inv -> {
                            run2Done.countDown();
                            return null;
                        })
                .when(runExecutor)
                .execute(run2, false);

        scheduler.start();
        scheduler.pollAndDispatch();
        assertTrue(run1Done.await(2, TimeUnit.SECONDS));

        // 并发度为 1，确认异常降级后信号量已释放，后续 run2 可正常抢占执行
        for (int i = 0; i < 20 && run2Done.getCount() > 0; i++) {
            scheduler.pollAndDispatch();
            if (run2Done.await(50, TimeUnit.MILLISECONDS)) {
                break;
            }
        }
        assertTrue(run2Done.await(1, TimeUnit.SECONDS));
        verify(runExecutor).execute(run1, false);
        verify(runExecutor).execute(run2, false);
    }

    @Test
    void subagentRunSkipsStreamEpochRegistrationAndDisablesStreaming() throws Exception {
        RunEntity subRun = new RunEntity();
        subRun.setId("sub_no_stream");
        subRun.setParentRunId("run_parent");
        subRun.setExecutionEpoch(1L);

        when(runMapper.claimNextQueuedRun(any(), any(), any(), any())).thenReturn(subRun, (RunEntity) null);

        CountDownLatch finished = new CountDownLatch(1);
        doAnswer(
                        inv -> {
                            finished.countDown();
                            return null;
                        })
                .when(runExecutor)
                .execute(subRun, false);

        scheduler.start();
        scheduler.pollAndDispatch();

        assertTrue(finished.await(2, TimeUnit.SECONDS));
        verify(streamEpochRegistry, never()).register(any(), any(), anyLong());
        verify(runExecutor).execute(subRun, false);
    }

    @Test
    void stopWaitsForInFlightRunWithinDrainGracePeriodAndKeepsHeartbeat() throws Exception {
        props.getWorkers().getRun().setShutdownDrainSeconds(2.0);
        props.getWorkers().getRun().setHeartbeatSeconds(1);

        RunEntity run = new RunEntity();
        run.setId("run_drain_ok");
        run.setExecutionEpoch(1L);
        when(runMapper.claimNextQueuedRun(any(), any(), any(), any())).thenReturn(run, (RunEntity) null);
        when(runMapper.renewLease(eq("run_drain_ok"), any(), eq(1L), any(), any())).thenReturn(1);

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        AtomicBoolean completedNormally = new AtomicBoolean(false);
        AtomicBoolean interrupted = new AtomicBoolean(false);

        doAnswer(
                        inv -> {
                            started.countDown();
                            try {
                                assertTrue(allowFinish.await(2, TimeUnit.SECONDS));
                                completedNormally.set(true);
                            } catch (InterruptedException e) {
                                interrupted.set(true);
                                Thread.currentThread().interrupt();
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(run, false);

        scheduler.start();
        scheduler.pollAndDispatch();
        assertTrue(started.await(1, TimeUnit.SECONDS));

        AtomicBoolean stopReturned = new AtomicBoolean(false);
        Thread stopThread = Thread.ofVirtual().start(() -> {
            scheduler.stop();
            stopReturned.set(true);
        });

        Thread.sleep(150L);
        assertFalse(stopReturned.get(), "在途 Run 未结束前 stop() 应在宽限期内等待");
        allowFinish.countDown();
        stopThread.join(2000L);

        assertTrue(stopReturned.get());
        assertTrue(completedNormally.get(), "宽限期内完成的 Run 不应被提前中断");
        assertFalse(interrupted.get());
    }

    @Test
    void stopInterruptsRemainingInFlightRunWhenDrainGracePeriodExpires() throws Exception {
        props.getWorkers().getRun().setShutdownDrainSeconds(0.2);

        RunEntity run = new RunEntity();
        run.setId("run_drain_timeout");
        run.setExecutionEpoch(1L);
        when(runMapper.claimNextQueuedRun(any(), any(), any(), any())).thenReturn(run, (RunEntity) null);
        when(runMapper.renewLease(eq("run_drain_timeout"), any(), eq(1L), any(), any())).thenReturn(1);

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch execExited = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);

        doAnswer(
                        inv -> {
                            started.countDown();
                            try {
                                Thread.sleep(5000L);
                            } catch (InterruptedException e) {
                                interrupted.set(true);
                                Thread.currentThread().interrupt();
                            } finally {
                                execExited.countDown();
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(run, false);

        scheduler.start();
        scheduler.pollAndDispatch();
        assertTrue(started.await(1, TimeUnit.SECONDS));

        scheduler.stop();

        assertTrue(execExited.await(2, TimeUnit.SECONDS));
        assertTrue(interrupted.get(), "超过停机排空宽限期后应中断仍未完成的在途线程");
    }

    @Test
    void reclaimExpiredLeasesDeletesContextSnapshotsForReclaimedRuns() {
        RunEntity cancelledMain = new RunEntity();
        cancelledMain.setId("run_reclaim_cancel");
        RunEntity timedOutSub = new RunEntity();
        timedOutSub.setId("sub_reclaim_timeout");
        timedOutSub.setParentRunId("run_parent");
        RunEntity lostMain = new RunEntity();
        lostMain.setId("run_reclaim_lost");

        when(runMapper.reclaimExpiredCancellingRuns(any())).thenReturn(List.of(cancelledMain));
        when(runMapper.failDeadlineExceededRuns(any())).thenReturn(List.of(timedOutSub));
        when(runMapper.failLeaseExpiredRuns(any())).thenReturn(List.of(lostMain));
        when(runMapper.listReadyWaitingParentRunIds()).thenReturn(List.of());

        scheduler.start();
        scheduler.reclaimExpiredLeases();

        verify(snapshotStore).delete("run_reclaim_cancel");
        verify(snapshotStore).delete("sub_reclaim_timeout");
        verify(snapshotStore).delete("run_reclaim_lost");
    }
}
