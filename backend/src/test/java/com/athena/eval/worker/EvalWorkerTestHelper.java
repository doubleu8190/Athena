package com.athena.eval.worker;

import com.athena.config.properties.EvalProperties;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.worker.EvalTrialRunner.EvalRunExecutorPort;
import java.time.Clock;

/**
 * com.athena.eval.worker 包内真实集成测试工厂，用于组装 EvalInterruptHandler 与 EvalTrialRunner（0 Mock）。
 */
final class EvalWorkerTestHelper {

    private EvalWorkerTestHelper() {}

    static EvalInterruptHandler newInterruptHandler(EvalContext ctx) {
        return new EvalInterruptHandler(
                ctx.runService(),
                ctx.toolCallMapper(),
                ctx.runInputRequestMapper(),
                ctx.toolCallProjectionHelper());
    }

    static EvalTrialRunner newTrialRunner(
            EvalContext ctx,
            EvalRunExecutorPort executorPort,
            EvalProperties evalProperties,
            Clock clock) {
        Clock effectiveClock = clock != null ? clock : ctx.clock();
        EvalRunService effectiveRunService =
                clock != null ? ctx.evalRunServiceWithClock(clock) : ctx.evalRunService();
        EvalGraderEngine effectiveGraderEngine =
                clock != null ? ctx.graderEngineWithClock(clock) : ctx.graderEngine();
        return new EvalTrialRunner(
                ctx.evalRunMapper(),
                ctx.evalTrialMapper(),
                ctx.versionCaseMapper(),
                effectiveRunService,
                effectiveGraderEngine,
                ctx.sessionMapper(),
                ctx.runService(),
                ctx.runMapper(),
                null,
                ctx.messageMapper(),
                ctx.toolCallMapper(),
                ctx.userMemoryMapper(),
                ctx.sessionFileMapper(),
                ctx.objectStorageService(),
                ctx.memoryService(),
                ctx.runSnapshotService(),
                evalProperties != null ? evalProperties : EvalProperties.defaults(),
                effectiveClock,
                newInterruptHandler(ctx),
                ctx.userMapper()).withExecutorPort(executorPort);
    }
}
