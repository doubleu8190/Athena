package com.athena.eval.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.model.EvalRunModels.BudgetConfig;

class EvalRunBudgetTest {

    @Test
    void combinedUsageTripsBudgetAndCountsCancelledPendingTrial() {
        EvalRunMapper runs = mock(EvalRunMapper.class);
        EvalTrialMapper trials = mock(EvalTrialMapper.class);
        EvalRunService service = new EvalRunService(
                null, null, runs, trials, null, null, null, null, Clock.systemUTC());
        EvalRunEntity run = new EvalRunEntity();
        run.setId("experiment");
        run.setStatus(EvalRunStatus.RUNNING);
        run.setBudgetConfig(new BudgetConfig(100L, null, null, null, null, null, null));
        when(runs.selectById("experiment")).thenReturn(run);
        EvalTrialEntity done = new EvalTrialEntity();
        done.setDraftCaseId("case-1");
        done.setStatus(EvalTrialStatus.COMPLETED);
        done.setInputTokens(80);
        done.setOutputTokens(21);
        done.setFinalPassed(true);
        done.setAutoScore(BigDecimal.ONE);
        EvalTrialEntity pending = new EvalTrialEntity();
        pending.setDraftCaseId("case-1");
        pending.setStatus(EvalTrialStatus.PENDING);
        when(trials.selectList(any())).thenReturn(List.of(done, pending));
        when(trials.cancelPendingTrials("experiment")).thenReturn(1);

        service.refreshRunSummary("experiment");

        verify(runs).lockRun("experiment");
        verify(trials).cancelPendingTrials("experiment");
        var update = ArgumentCaptor.forClass(EvalRunEntity.class);
        verify(runs).updateById(update.capture());
        assertThat(update.getValue().getStatus()).isEqualTo(EvalRunStatus.BUDGET_EXCEEDED);
        assertThat(update.getValue().getSummaryMetrics().completedTrials()).isEqualTo(2);
        assertThat(update.getValue().getSummaryMetrics().casePassAtK()).isEqualTo(1.0);
        assertThat(update.getValue().getSummaryMetrics().casePassPowK()).isEqualTo(0.0);
    }

    @Test
    void listRunsReturnsDatasetRecommendedBaselineEvenOutsideCurrentPage() {
        EvalRunMapper runs = mock(EvalRunMapper.class);
        EvalTrialMapper trials = mock(EvalTrialMapper.class);
        EvalRunService service = new EvalRunService(
                null, null, runs, trials, null, null, null, null, Clock.systemUTC());

        com.athena.security.model.AuthContext admin = new com.athena.security.model.AuthContext(
                new com.athena.security.model.AuthUser(
                        "usr_admin",
                        "admin@athena.local",
                        "Admin",
                        com.athena.security.enums.UserStatus.ACTIVE,
                        com.athena.security.enums.UserRole.SUPER_ADMIN,
                        com.athena.security.enums.AuthProvider.LOCAL,
                        null,
                        null,
                        null,
                        null),
                "sess_admin");

        EvalRunEntity latest = new EvalRunEntity();
        latest.setId("erun_latest");
        latest.setName("Latest Run");
        latest.setDatasetId("eds_1");
        latest.setStatus(EvalRunStatus.COMPLETED);
        latest.setBaseline(false);

        EvalRunEntity olderBaseline = new EvalRunEntity();
        olderBaseline.setId("erun_old_baseline");
        olderBaseline.setName("Older Recommended Baseline");
        olderBaseline.setDatasetId("eds_1");
        olderBaseline.setStatus(EvalRunStatus.COMPLETED);
        olderBaseline.setBaseline(true);

        com.baomidou.mybatisplus.extension.plugins.pagination.Page<EvalRunEntity> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 100);
        page.setRecords(List.of(latest));
        page.setTotal(150);
        when(runs.selectPage(any(), any())).thenReturn(page);
        when(runs.selectOne(any())).thenReturn(olderBaseline);

        var resp = service.listRuns(admin, "eds_1", 1, 100);

        assertThat(resp.items()).hasSize(1);
        assertThat(resp.recommendedBaseline()).isNotNull();
        assertThat(resp.recommendedBaseline().id()).isEqualTo("erun_old_baseline");
        assertThat(resp.recommendedBaseline().name()).isEqualTo("Older Recommended Baseline");
    }
}
