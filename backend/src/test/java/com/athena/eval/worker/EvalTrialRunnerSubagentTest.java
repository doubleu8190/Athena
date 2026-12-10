package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.service.EvalRunService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutor;
import com.athena.session.mapper.SessionMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EvalTrialRunnerSubagentTest {

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");

    @Test
    void drivesQueuedSubagentAndResumesParentRunToCompletion() {
        EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
        EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
        EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
        EvalRunService evalRunService = mock(EvalRunService.class);
        EvalGraderEngine graderEngine = mock(EvalGraderEngine.class);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        RunService runService = mock(RunService.class);
        RunMapper runMapper = mock(RunMapper.class);
        RunExecutor runExecutor = mock(RunExecutor.class);
        ConversationMessageMapper messageMapper = mock(ConversationMessageMapper.class);
        RunToolCallMapper toolCallMapper = mock(RunToolCallMapper.class);

        EvalTrialRunner runner =
                new EvalTrialRunner(
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        evalRunService,
                        graderEngine,
                        sessionMapper,
                        runService,
                        runMapper,
                        runExecutor,
                        messageMapper,
                        toolCallMapper,
                        mock(UserMemoryMapper.class),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        new AthenaProperties(),
                        Clock.fixed(NOW, ZoneOffset.UTC));

        EvalRunEntity evalRun = new EvalRunEntity();
        evalRun.setId("erun_1");
        evalRun.setStatus("RUNNING");
        evalRun.setTriggeredBy("admin_1");
        when(evalRunMapper.selectById("erun_1")).thenReturn(evalRun);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_1");
        vc.setCaseKey("subagent_case");
        vc.setPayloadJson(Map.of("turns", List.of("请帮我调研")));
        when(versionCaseMapper.selectById("evc_1")).thenReturn(vc);

        RunResponse parentRunResp = mock(RunResponse.class);
        when(parentRunResp.id()).thenReturn("run_parent");
        when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_1"), any()))
                .thenReturn(parentRunResp);

        RunEntity parentRun = new RunEntity();
        parentRun.setId("run_parent");
        parentRun.setStatus("queued");
        parentRun.setUsage(Map.of("input_tokens", 100, "output_tokens", 40));

        RunEntity childRun = new RunEntity();
        childRun.setId("run_child");
        childRun.setParentRunId("run_parent");
        childRun.setStatus("queued");
        childRun.setUsage(Map.of("input_tokens", 30, "output_tokens", 20));

        when(runMapper.claimEvalRunById(eq("run_parent"), any(), any(), any(), any()))
                .thenReturn(parentRun);
        when(runMapper.claimEvalRunById(eq("run_child"), any(), any(), any(), any()))
                .thenReturn(childRun);
        when(runMapper.selectById("run_parent")).thenReturn(parentRun);
        when(runMapper.selectById("run_child")).thenReturn(childRun);
        when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(childRun));

        AtomicInteger parentExecCount = new AtomicInteger();
        doAnswer(
                        inv -> {
                            RunEntity r = inv.getArgument(0);
                            if ("run_parent".equals(r.getId())) {
                                if (parentExecCount.incrementAndGet() == 1) {
                                    r.setStatus("waiting_for_subagents");
                                } else {
                                    r.setStatus("completed");
                                }
                            } else if ("run_child".equals(r.getId())) {
                                r.setStatus("completed");
                                // 模拟子 Run 结束后将父 Run 重新置为 queued
                                parentRun.setStatus("queued");
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(any(), eq(false));

        when(toolCallMapper.selectList(any())).thenReturn(List.of());
        ConversationMessageEntity reply = new ConversationMessageEntity();
        reply.setParts(List.of(Map.of("type", "text", "text", "子 Agent 已完成调研")));
        when(messageMapper.selectList(any())).thenReturn(List.of(reply));
        when(graderEngine.evaluateAndPersist(any()))
                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        trial.setVersionCaseId("evc_1");
        trial.setTrialIndex(1);

        runner.executeTrial(trial);

        assertThat(trial.getStatus()).isEqualTo("COMPLETED");
        assertThat(trial.getFinalPassed()).isTrue();
        assertThat(trial.getInputTokens()).isEqualTo(130);
        assertThat(trial.getOutputTokens()).isEqualTo(60);
        verify(runMapper).failUnfinishedEvalRuns(eq("etrial_1"), eq("eval_trial_terminated"), any());
        verify(evalRunService).refreshRunSummary("erun_1");
    }

    @Test
    void terminatesUnfinishedRunsWhenSubagentExecutionTimesOut() {
        EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
        EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
        EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
        EvalRunService evalRunService = mock(EvalRunService.class);
        RunService runService = mock(RunService.class);
        RunMapper runMapper = mock(RunMapper.class);

        AthenaProperties props = new AthenaProperties();
        props.getEval().setDefaultTrialTimeoutSeconds(0);

        EvalTrialRunner runner =
                new EvalTrialRunner(
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        evalRunService,
                        mock(EvalGraderEngine.class),
                        mock(SessionMapper.class),
                        runService,
                        runMapper,
                        mock(RunExecutor.class),
                        mock(ConversationMessageMapper.class),
                        mock(RunToolCallMapper.class),
                        mock(UserMemoryMapper.class),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        props,
                        Clock.systemUTC());

        EvalRunEntity evalRun = new EvalRunEntity();
        evalRun.setId("erun_timeout");
        evalRun.setStatus("RUNNING");
        evalRun.setTriggeredBy("admin_1");
        when(evalRunMapper.selectById("erun_timeout")).thenReturn(evalRun);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_timeout");
        vc.setCaseKey("timeout_case");
        vc.setPayloadJson(Map.of("turns", List.of("hello")));
        when(versionCaseMapper.selectById("evc_timeout")).thenReturn(vc);

        RunResponse parentRunResp = mock(RunResponse.class);
        when(parentRunResp.id()).thenReturn("run_parent_timeout");
        when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_timeout"), any()))
                .thenReturn(parentRunResp);
        when(mock(RunToolCallMapper.class).selectList(any())).thenReturn(List.of());

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_timeout");
        trial.setEvalRunId("erun_timeout");
        trial.setVersionCaseId("evc_timeout");
        trial.setTrialIndex(1);

        runner.executeTrial(trial);

        assertThat(trial.getStatus()).isEqualTo("FAILED");
        assertThat(trial.getErrorMessage()).isEqualTo("eval_trial_timeout");
        verify(runMapper)
                .failUnfinishedEvalRuns(eq("etrial_timeout"), eq("eval_trial_terminated"), any());
        verify(runMapper)
                .failUnfinishedEvalToolCalls(
                        eq("etrial_timeout"), eq("eval_trial_terminated"), any());
        verify(runMapper).closePendingEvalInputRequests(eq("etrial_timeout"), any());
        verify(evalRunService).refreshRunSummary("erun_timeout");
    }

    @Test
    void clampsSubagentDeadlineToEarlierOfTrialAndSubagentTimeout() {
        EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
        EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
        EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
        EvalRunService evalRunService = mock(EvalRunService.class);
        EvalGraderEngine graderEngine = mock(EvalGraderEngine.class);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        RunService runService = mock(RunService.class);
        RunMapper runMapper = mock(RunMapper.class);
        RunExecutor runExecutor = mock(RunExecutor.class);
        ConversationMessageMapper messageMapper = mock(ConversationMessageMapper.class);
        RunToolCallMapper toolCallMapper = mock(RunToolCallMapper.class);

        AthenaProperties props = new AthenaProperties();
        props.getEval().setDefaultTrialTimeoutSeconds(120);

        EvalTrialRunner runner =
                new EvalTrialRunner(
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        evalRunService,
                        graderEngine,
                        sessionMapper,
                        runService,
                        runMapper,
                        runExecutor,
                        messageMapper,
                        toolCallMapper,
                        mock(UserMemoryMapper.class),
                        Optional.empty(),
                        Optional.empty(),
                        Optional.empty(),
                        props,
                        Clock.fixed(NOW, ZoneOffset.UTC));

        EvalRunEntity evalRun = new EvalRunEntity();
        evalRun.setId("erun_clamp");
        evalRun.setStatus("RUNNING");
        evalRun.setTriggeredBy("admin_1");
        when(evalRunMapper.selectById("erun_clamp")).thenReturn(evalRun);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_clamp");
        vc.setCaseKey("clamp_case");
        vc.setPayloadJson(Map.of("turns", List.of("请并行调用子 Agent")));
        when(versionCaseMapper.selectById("evc_clamp")).thenReturn(vc);

        RunResponse parentRunResp = mock(RunResponse.class);
        when(parentRunResp.id()).thenReturn("run_parent");
        when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_clamp"), any()))
                .thenReturn(parentRunResp);

        RunEntity parentRun = new RunEntity();
        parentRun.setId("run_parent");
        parentRun.setStatus("queued");

        RunEntity shortChild = new RunEntity();
        shortChild.setId("run_child_short");
        shortChild.setParentRunId("run_parent");
        shortChild.setStatus("queued");
        shortChild.setTimeoutSeconds(10);

        RunEntity longChild = new RunEntity();
        longChild.setId("run_child_long");
        longChild.setParentRunId("run_parent");
        longChild.setStatus("queued");
        longChild.setTimeoutSeconds(300);

        when(runMapper.claimEvalRunById(eq("run_parent"), any(), any(), any(), any()))
                .thenReturn(parentRun);
        when(runMapper.claimEvalRunById(eq("run_child_short"), any(), any(), any(), any()))
                .thenReturn(shortChild);
        when(runMapper.claimEvalRunById(eq("run_child_long"), any(), any(), any(), any()))
                .thenReturn(longChild);
        when(runMapper.selectById("run_parent")).thenReturn(parentRun);
        when(runMapper.selectById("run_child_short")).thenReturn(shortChild);
        when(runMapper.selectById("run_child_long")).thenReturn(longChild);
        when(runMapper.listByParentRunId("run_parent"))
                .thenReturn(List.of(shortChild, longChild));

        AtomicInteger parentExecCount = new AtomicInteger();
        doAnswer(
                        inv -> {
                            RunEntity r = inv.getArgument(0);
                            if ("run_parent".equals(r.getId())) {
                                if (parentExecCount.incrementAndGet() == 1) {
                                    r.setStatus("waiting_for_subagents");
                                } else {
                                    r.setStatus("completed");
                                }
                            } else if ("run_child_short".equals(r.getId())) {
                                r.setStatus("completed");
                            } else if ("run_child_long".equals(r.getId())) {
                                r.setStatus("completed");
                                parentRun.setStatus("queued");
                            }
                            return null;
                        })
                .when(runExecutor)
                .execute(any(), eq(false));

        when(toolCallMapper.selectList(any())).thenReturn(List.of());
        ConversationMessageEntity reply = new ConversationMessageEntity();
        reply.setParts(List.of(Map.of("type", "text", "text", "全部子 Agent 已完成")));
        when(messageMapper.selectList(any())).thenReturn(List.of(reply));
        when(graderEngine.evaluateAndPersist(any()))
                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_clamp");
        trial.setEvalRunId("erun_clamp");
        trial.setVersionCaseId("evc_clamp");
        trial.setTrialIndex(1);

        runner.executeTrial(trial);

        assertThat(trial.getStatus()).isEqualTo("COMPLETED");
        assertThat(trial.getFinalPassed()).isTrue();
        verify(runMapper)
                .claimEvalRunById(
                        eq("run_child_short"), any(), eq(NOW), any(), eq(NOW.plusSeconds(10)));
        verify(runMapper)
                .claimEvalRunById(
                        eq("run_child_long"), any(), eq(NOW), any(), eq(NOW.plusSeconds(120)));
        verify(runMapper, atLeastOnce())
                .claimEvalRunById(
                        eq("run_parent"), any(), eq(NOW), any(), eq(NOW.plusSeconds(120)));
    }
}
