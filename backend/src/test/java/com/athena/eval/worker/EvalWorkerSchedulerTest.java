package com.athena.eval.worker;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.eval.mapper.EvalTrialMapper;
import java.lang.reflect.Field;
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
}
