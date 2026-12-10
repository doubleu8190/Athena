package com.athena.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.service.AuthService;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalModels.EvalRunResponse;
import com.athena.eval.service.EvalDatasetService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.worker.EvalTrialRunner;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.service.OrgService;
import com.athena.storage.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

class OpsCliRunnerEvalTest {

    private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");

    @Test
    void evalRunUsesAtomicRunClaimAndReturnsExitCode2OnTrialErrorsEvenWithoutGate() {
        OpsCliRunner runner =
                new OpsCliRunner(
                        mock(AuthService.class),
                        mock(OrgService.class),
                        mock(ObjectStorageService.class),
                        mock(SessionFileMapper.class),
                        Clock.fixed(NOW, ZoneOffset.UTC),
                        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        new ByteArrayInputStream(new byte[0]));

        EvalDatasetService datasetService = mock(EvalDatasetService.class);
        EvalRunService runService = mock(EvalRunService.class);
        EvalTrialMapper trialMapper = mock(EvalTrialMapper.class);
        EvalTrialRunner trialRunner = mock(EvalTrialRunner.class);
        UserMapper userMapper = mock(UserMapper.class);
        runner.setEvalDependencies(datasetService, runService, trialMapper, trialRunner, userMapper);

        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_1");
        ds.setSlug("smoke");
        when(datasetService.requireDatasetBySlug("smoke")).thenReturn(ds);

        EvalRunResponse created =
                new EvalRunResponse(
                        "erun_1",
                        "CLI smoke",
                        "eds_1",
                        "edv_1",
                        null,
                        false,
                        Map.of(),
                        Map.of(),
                        1,
                        1,
                        Map.of(),
                        "QUEUED",
                        Map.of(),
                        "cli",
                        null,
                        "admin_1",
                        null,
                        null,
                        NOW,
                        NOW);
        when(runService.createRunForActor(eq("admin_1"), any(), eq("cli"), eq(null)))
                .thenReturn(created);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        when(trialMapper.claimNextPendingTrialForRun("erun_1"))
                .thenReturn(trial)
                .thenReturn(null);

        EvalRunEntity finished = new EvalRunEntity();
        finished.setId("erun_1");
        finished.setName("CLI smoke");
        finished.setStatus("COMPLETED");
        finished.setSummaryMetricsJson(Map.of("pass_rate", 0.5, "error_trials", 1));
        when(runService.requireRun("erun_1")).thenReturn(finished);

        int code =
                runner.execute(
                        new DefaultApplicationArguments(
                                "--athena.cli=eval-run",
                                "--dataset=smoke",
                                "--actor-id=admin_1"));

        assertThat(code).isEqualTo(2);
        verify(trialMapper, org.mockito.Mockito.times(2)).claimNextPendingTrialForRun("erun_1");
        verify(trialRunner).executeTrial(trial);
    }
}
