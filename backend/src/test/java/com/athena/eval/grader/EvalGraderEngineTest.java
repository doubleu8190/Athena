package com.athena.eval.grader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.llm.client.OpenAiStreamingClient;
import com.athena.llm.client.OpenAiStreamingClient.CompleteResult;
import com.athena.llm.client.OpenAiStreamingClient.UsageInfo;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalGraderEngineTest {

    @Test
    void marksGraderErrorWhenLlmJudgeFails() {
        ModelProfileService modelProfileService = mock(ModelProfileService.class);
        when(modelProfileService.resolveRuntimeCredentials(any()))
                .thenThrow(new RuntimeException("judge model unavailable"));

        LlmJudgeGrader llmJudge =
                new LlmJudgeGrader(modelProfileService, mock(OpenAiStreamingClient.class));
        EvalGraderEngine engine =
                new EvalGraderEngine(
                        new RuleGraderEvaluator(),
                        llmJudge,
                        mock(EvalGraderResultMapper.class),
                        Clock.fixed(Instant.parse("2026-12-10T08:00:00Z"), ZoneOffset.UTC));

        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hello"),
                        "world",
                        List.of(),
                        100L,
                        10,
                        5,
                        Map.of(
                                "graders",
                                List.of(
                                        Map.of(
                                                "type",
                                                "llm_judge",
                                                "name",
                                                "judge_1",
                                                "rubric",
                                                "check"))),
                        Map.of());

        GradingOutcome outcome = engine.evaluateAndPersist(evidence);
        assertThat(outcome.hasGraderError()).isTrue();
        assertThat(outcome.autoPassed()).isFalse();
        assertThat(outcome.graderErrorMessage()).contains("judge model unavailable");
    }

    @Test
    void marksGraderErrorWhenLlmJudgeReturnsEmptyJsonObject() {
        ModelProfileService modelProfileService = mock(ModelProfileService.class);
        RuntimeModelProfile runtime = mock(RuntimeModelProfile.class);
        when(runtime.id()).thenReturn("mprof_1");
        when(modelProfileService.resolveRuntimeCredentials(any())).thenReturn(runtime);
        OpenAiStreamingClient llmClient = mock(OpenAiStreamingClient.class);
        when(llmClient.complete(any(), any()))
                .thenReturn(new CompleteResult("{}", "stop", new UsageInfo(10, 2, 12)));

        LlmJudgeGrader llmJudge = new LlmJudgeGrader(modelProfileService, llmClient);
        EvalGraderEngine engine =
                new EvalGraderEngine(
                        new RuleGraderEvaluator(),
                        llmJudge,
                        mock(EvalGraderResultMapper.class),
                        Clock.fixed(Instant.parse("2026-12-10T08:00:00Z"), ZoneOffset.UTC));

        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hello"),
                        "world",
                        List.of(),
                        100L,
                        10,
                        5,
                        Map.of(
                                "graders",
                                List.of(
                                        Map.of(
                                                "type",
                                                "llm_judge",
                                                "name",
                                                "judge_1",
                                                "rubric",
                                                "check"))),
                        Map.of());

        GradingOutcome outcome = engine.evaluateAndPersist(evidence);
        assertThat(outcome.hasGraderError()).isTrue();
        assertThat(outcome.autoPassed()).isFalse();
        assertThat(outcome.graderErrorMessage()).contains("llm_judge_missing_numeric_score");
    }

    @Test
    void marksGraderErrorWhenLlmJudgeScoreIsOutOfRange() {
        ModelProfileService modelProfileService = mock(ModelProfileService.class);
        RuntimeModelProfile runtime = mock(RuntimeModelProfile.class);
        when(runtime.id()).thenReturn("mprof_1");
        when(modelProfileService.resolveRuntimeCredentials(any())).thenReturn(runtime);

        OpenAiStreamingClient llmClient = mock(OpenAiStreamingClient.class);
        when(llmClient.complete(any(), any()))
                .thenReturn(
                        new CompleteResult(
                                "{\"score\": 100, \"passed\": true}",
                                "stop",
                                new UsageInfo(10, 2, 12)));

        LlmJudgeGrader llmJudge = new LlmJudgeGrader(modelProfileService, llmClient);
        EvalGraderEngine engine =
                new EvalGraderEngine(
                        new RuleGraderEvaluator(),
                        llmJudge,
                        mock(EvalGraderResultMapper.class),
                        Clock.fixed(Instant.parse("2026-12-10T08:00:00Z"), ZoneOffset.UTC));

        TrialEvidence evidence =
                new TrialEvidence(
                        "etrial_1",
                        List.of("hello"),
                        "world",
                        List.of(),
                        100L,
                        10,
                        5,
                        Map.of(
                                "graders",
                                List.of(
                                        Map.of(
                                                "type",
                                                "llm_judge",
                                                "name",
                                                "judge_1",
                                                "rubric",
                                                "check"))),
                        Map.of());

        GradingOutcome outcome = engine.evaluateAndPersist(evidence);
        assertThat(outcome.hasGraderError()).isTrue();
        assertThat(outcome.autoPassed()).isFalse();
        assertThat(outcome.graderErrorMessage()).contains("llm_judge_score_out_of_range");
    }
}
