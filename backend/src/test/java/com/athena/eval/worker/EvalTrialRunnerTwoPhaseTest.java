package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.run.service.RunSnapshotService;
import com.athena.storage.ObjectStorageService;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.grader.LlmJudgeGrader;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.GraderEvidence;
import com.athena.eval.service.EvalRunService;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.ChatCompletionRequest;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.service.ModelProfileService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.RunEventPublisher;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutor;
import com.athena.session.mapper.SessionMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class EvalTrialRunnerTwoPhaseTest {

    private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");

    @Test
    void phaseOneSuccessTransitionsToAwaitingGradingWithoutInvokingGrader() {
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
        UserMemoryMapper userMemoryMapper = mock(UserMemoryMapper.class);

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
                        userMemoryMapper,
                        mock(SessionFileMapper.class),
                        mock(ObjectStorageService.class),
                        mock(MemoryService.class),
                        mock(RunSnapshotService.class),
                        new AthenaProperties(),
                        Clock.fixed(NOW, ZoneOffset.UTC),
                        mock(EvalInterruptHandler.class));

        EvalRunEntity run = baseRun(null);
        when(evalRunMapper.selectById("erun_1")).thenReturn(run);
        when(versionCaseMapper.selectById("evc_1")).thenReturn(baseCase());

        RunResponse createdResp = mockRunResponse("run_1");
        when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_1"), any()))
                .thenReturn(createdResp);
        RunEntity claimed = new RunEntity();
        claimed.setId("run_1");
        when(runMapper.claimEvalRunById(eq("run_1"), any(), any(), any(), any())).thenReturn(claimed);
        RunEntity completed = new RunEntity();
        completed.setId("run_1");
        completed.setStatus(RunStatus.COMPLETED);
        completed.setUsage(new RunUsage(120L, 45L, 165L, true, List.of(), null, null));
        when(runMapper.selectById("run_1")).thenReturn(completed);
        when(toolCallMapper.selectList(any())).thenReturn(List.of());

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        trial.setVersionCaseId("evc_1");
        trial.setTrialIndex(1);

        runner.executeTrialPhase(trial);

        assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.AWAITING_GRADING);
        assertThat(trial.getFinishedAt()).isNull();
        assertThat(trial.getInputTokens()).isEqualTo(120);
        assertThat(trial.getOutputTokens()).isEqualTo(45);
        assertThat(RunEventPublisher.isRealtimeSuppressed()).isFalse();
        verify(graderEngine, never()).evaluateAndPersist(any());
        verify(userMemoryMapper).delete(any());
        verify(evalRunService).refreshRunSummary("erun_1");
    }

    @Test
    void phaseTwoUsesIndependentGradingTimeoutAndRecordsGradingLatency() {
        EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
        EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
        EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
        EvalRunService evalRunService = mock(EvalRunService.class);
        EvalGraderEngine graderEngine = mock(EvalGraderEngine.class);
        ConversationMessageMapper messageMapper = mock(ConversationMessageMapper.class);
        RunToolCallMapper toolCallMapper = mock(RunToolCallMapper.class);

        EvalTrialRunner runner =
                new EvalTrialRunner(
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        evalRunService,
                        graderEngine,
                        mock(SessionMapper.class),
                        mock(RunService.class),
                        mock(RunMapper.class),
                        mock(RunExecutor.class),
                        messageMapper,
                        toolCallMapper,
                        mock(UserMemoryMapper.class),
                        mock(SessionFileMapper.class),
                        mock(ObjectStorageService.class),
                        mock(MemoryService.class),
                        mock(RunSnapshotService.class),
                        new AthenaProperties(),
                        Clock.fixed(NOW, ZoneOffset.UTC),
                        mock(EvalInterruptHandler.class));

        EvalRunEntity run =
                baseRun(new BudgetConfig(null, null, 1, null, null, null, null, 95));
        when(evalRunMapper.selectById("erun_1")).thenReturn(run);
        when(versionCaseMapper.selectById("evc_1")).thenReturn(baseCase());

        ConversationMessageEntity msg = new ConversationMessageEntity();
        msg.setRole(ConversationMessageRole.ASSISTANT);
        msg.setParts(MessagePart.textParts("final answer"));
        when(messageMapper.selectList(any())).thenReturn(List.of(msg));
        when(toolCallMapper.selectList(any())).thenReturn(List.of());

        EvalGraderResultEntity grade = new EvalGraderResultEntity();
        grade.setGraderType(EvalGraderType.LLM_JUDGE);
        grade.setScore(BigDecimal.ONE);
        grade.setPassed(true);
        grade.setEvidence(GraderEvidence.llmJudge(30, 10, 0.7, List.of()));
        when(graderEngine.evaluateAndPersist(any()))
                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of(grade)));

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        trial.setVersionCaseId("evc_1");
        trial.setSessionId("sess_1");
        trial.setStatus(EvalTrialStatus.GRADING);
        trial.setLatencyMs(999L);
        trial.setInputTokens(100);
        trial.setOutputTokens(50);

        runner.gradeTrialPhase(trial);

        ArgumentCaptor<TrialEvidence> evidenceCaptor = ArgumentCaptor.forClass(TrialEvidence.class);
        verify(graderEngine).evaluateAndPersist(evidenceCaptor.capture());
        assertThat(evidenceCaptor.getValue().deadline()).isEqualTo(NOW.plusSeconds(95));
        assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.COMPLETED);
        assertThat(trial.getLatencyMs()).isEqualTo(999L);
        assertThat(trial.getGradingLatencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(trial.getInputTokens()).isEqualTo(130);
        assertThat(trial.getOutputTokens()).isEqualTo(60);
        assertThat(trial.getFinalPassed()).isTrue();
        assertThat(trial.getFinishedAt()).isNotNull();
    }

    @Test
    void phaseTwoTimeoutMarksTimeoutWithEvalGradingTimeoutCode() {
        EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
        EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
        EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
        EvalRunService evalRunService = mock(EvalRunService.class);
        EvalGraderEngine graderEngine = mock(EvalGraderEngine.class);
        ConversationMessageMapper messageMapper = mock(ConversationMessageMapper.class);
        RunToolCallMapper toolCallMapper = mock(RunToolCallMapper.class);

        Clock advancingClock = mock(Clock.class);
        AtomicInteger ticks = new AtomicInteger(0);
        when(advancingClock.instant())
                .thenAnswer(inv -> ticks.getAndIncrement() == 0 ? NOW : NOW.plusSeconds(200));

        EvalTrialRunner runner =
                new EvalTrialRunner(
                        evalRunMapper,
                        evalTrialMapper,
                        versionCaseMapper,
                        evalRunService,
                        graderEngine,
                        mock(SessionMapper.class),
                        mock(RunService.class),
                        mock(RunMapper.class),
                        mock(RunExecutor.class),
                        messageMapper,
                        toolCallMapper,
                        mock(UserMemoryMapper.class),
                        mock(SessionFileMapper.class),
                        mock(ObjectStorageService.class),
                        mock(MemoryService.class),
                        mock(RunSnapshotService.class),
                        new AthenaProperties(),
                        advancingClock,
                        mock(EvalInterruptHandler.class));

        when(evalRunMapper.selectById("erun_1")).thenReturn(baseRun(null));
        when(versionCaseMapper.selectById("evc_1")).thenReturn(baseCase());
        when(messageMapper.selectList(any())).thenReturn(List.of());
        when(toolCallMapper.selectList(any())).thenReturn(List.of());
        when(graderEngine.evaluateAndPersist(any()))
                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        trial.setVersionCaseId("evc_1");
        trial.setSessionId("sess_1");
        trial.setStatus(EvalTrialStatus.GRADING);
        trial.setLatencyMs(500L);

        runner.gradeTrialPhase(trial);

        assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.TIMEOUT);
        assertThat(trial.getErrorMessage()).isEqualTo("eval_grading_timeout");
        assertThat(trial.getAutoScore()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(trial.getFinalPassed()).isFalse();
        assertThat(trial.getLatencyMs()).isEqualTo(500L);
        assertThat(trial.getGradingLatencyMs()).isNotNull();
    }

    @Test
    void llmJudgeGraderAllowsTimeoutAbove60SecondsAndThrowsGradingTimeoutWhenExpired() {
        ModelProfileService profileService = mock(ModelProfileService.class);
        OpenAiStreamingClient llmClient = mock(OpenAiStreamingClient.class);
        LlmJudgeGrader grader = new LlmJudgeGrader(profileService, llmClient);

        when(llmClient.complete(any(), any()))
                .thenReturn(
                        new CompleteResult(
                                "{\"score\":0.9,\"passed\":true,\"reasoning\":\"ok\"}",
                                "stop",
                                new UsageInfo(10, 5, 15)));

        TrialEvidence longDeadlineEvidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hi"),
                        "hello",
                        List.of(),
                        100L,
                        10,
                        5,
                        baseCase().getPayload(),
                        JudgeConfig.EMPTY,
                        NOW.plusSeconds(110));

        grader.evaluate(
                "etrial_1",
                "judge",
                new GraderSpec(EvalGraderType.LLM_JUDGE, "judge", 1.0, null, null, null, "rubric", null, 0.7),
                longDeadlineEvidence,
                NOW);

        ArgumentCaptor<ChatCompletionRequest> reqCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llmClient).complete(any(), reqCaptor.capture());
        assertThat(reqCaptor.getValue().timeoutSeconds()).isEqualTo(110);

        TrialEvidence expiredEvidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hi"),
                        "hello",
                        List.of(),
                        100L,
                        10,
                        5,
                        baseCase().getPayload(),
                        JudgeConfig.EMPTY,
                        NOW.minusSeconds(1));
        EvalGraderResultEntity expiredResult =
                grader.evaluate(
                        "etrial_1",
                        "judge",
                        new GraderSpec(EvalGraderType.LLM_JUDGE, "judge", 1.0, null, null, null, "rubric", null, 0.7),
                        expiredEvidence,
                        NOW);
        assertThat(expiredResult.getReasoning()).contains("eval_grading_timeout");
        assertThat(expiredResult.getEvidence().hasGraderError()).isTrue();
    }

    private static EvalRunEntity baseRun(BudgetConfig budget) {
        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_1");
        run.setStatus(EvalRunStatus.RUNNING);
        run.setTriggeredBy("admin_1");
        run.setBudgetConfig(budget != null ? budget : BudgetConfig.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        return run;
    }

    private static EvalVersionCaseEntity baseCase() {
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_1");
        vc.setCaseKey("case_1");
        vc.setPayload(
                new EvalCasePayload(
                        null,
                        "case_1",
                        null,
                        null,
                        null,
                        ContextSetup.EMPTY,
                        List.of(EvalTurn.user("hello")),
                        List.of(),
                        ApprovalPolicy.EMPTY,
                        List.of()));
        return vc;
    }

    private static RunResponse mockRunResponse(String runId) {
        RunResponse resp = mock(RunResponse.class);
        when(resp.id()).thenReturn(runId);
        return resp;
    }
}
