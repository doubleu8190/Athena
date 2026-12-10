package com.athena.eval.worker;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.run.mapper.RunMapper;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class EvalWorkerSchedulerTest {

    @Test
    void releasesSemaphorePermitWhenClaimThrows() throws Exception {
        EvalTrialMapper trialMapper = mock(EvalTrialMapper.class);
        EvalTrialRunner trialRunner = mock(EvalTrialRunner.class);
        AthenaProperties props = new AthenaProperties();
        props.getEval().setMaxConcurrency(1);

        EvalWorkerScheduler scheduler = new EvalWorkerScheduler(trialMapper, trialRunner, props);
        Field runningField = EvalWorkerScheduler.class.getDeclaredField("running");
        runningField.setAccessible(true);
        ((AtomicBoolean) runningField.get(scheduler)).set(true);

        when(trialMapper.claimNextPendingTrial())
                .thenThrow(new RuntimeException("db glitch"))
                .thenReturn(null);

        // 第一次轮询抛出异常，应释放唯一许可
        scheduler.pollAndDispatch();
        // 第二次轮询应仍能正常抢占（若未释放则会直接跳过 claimNextPendingTrial）
        scheduler.pollAndDispatch();

        verify(trialMapper, times(2)).claimNextPendingTrial();
    }

    @Test
    void retriesOrphanReclaimOnNextPollAfterTransientDbFailure() throws Exception {
        EvalTrialMapper trialMapper = mock(EvalTrialMapper.class);
        EvalTrialRunner trialRunner = mock(EvalTrialRunner.class);
        RunMapper runMapper = mock(RunMapper.class);
        AthenaProperties props = new AthenaProperties();

        EvalWorkerScheduler scheduler =
                new EvalWorkerScheduler(
                        trialMapper,
                        trialRunner,
                        props,
                        Optional.of(runMapper),
                        Optional.of(
                                Clock.fixed(
                                        Instant.parse("2026-12-10T08:00:00Z"),
                                        ZoneOffset.UTC)));
        Field runningField = EvalWorkerScheduler.class.getDeclaredField("running");
        runningField.setAccessible(true);
        ((AtomicBoolean) runningField.get(scheduler)).set(true);

        when(runMapper.reclaimOrphanedEvalRuns(eq("eval_trial_terminated"), any()))
                .thenThrow(new RuntimeException("transient db error"))
                .thenReturn(1);
        when(trialMapper.claimNextPendingTrial()).thenReturn(null);

        // 首次轮询补偿失败不应阻断调度，且下一次轮询会重试补偿
        scheduler.pollAndDispatch();
        scheduler.pollAndDispatch();

        verify(runMapper, times(2)).reclaimOrphanedEvalRuns(eq("eval_trial_terminated"), any());
        verify(runMapper, times(1)).reclaimOrphanedEvalToolCalls(eq("eval_trial_terminated"), any());
        verify(runMapper, times(1)).reclaimOrphanedEvalInputRequests(any());
    }
}
