package com.athena.eval.service;



import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.AthenaProperties;
import com.athena.eval.entity.EvalGraderResultEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalModels.EvalTrialDetailResponse;
import com.athena.eval.model.EvalModels.HumanReviewRequest;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class EvalHumanReviewTest {

    private static final Instant NOW = Instant.parse("2026-12-11T05:00:00Z");

    private EvalRunMapper evalRunMapper;
    private EvalTrialMapper evalTrialMapper;
    private EvalVersionCaseMapper versionCaseMapper;
    private EvalGraderResultMapper graderResultMapper;
    private EvalRunService service;
    private AuthContext admin;

    @BeforeEach
    void setUp() {
        evalRunMapper = mock(EvalRunMapper.class);
        evalTrialMapper = mock(EvalTrialMapper.class);
        versionCaseMapper = mock(EvalVersionCaseMapper.class);
        graderResultMapper = mock(EvalGraderResultMapper.class);
        service =
                new EvalRunService(
                        mock(EvalDatasetService.class),
                        versionCaseMapper,
                        evalRunMapper,
                        evalTrialMapper,
                        graderResultMapper,
                        mock(ConversationMessageMapper.class),
                        mock(RunToolCallMapper.class),
                        new AthenaProperties(),
                        Clock.fixed(NOW, ZoneOffset.UTC));
        admin =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "Admin",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                NOW,
                                NOW),
                        "sess_auth");
    }

    @Test
    void submitHumanReviewPreservesAutoScoreAndUpdatesAgreementRate() {
        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_1");
        trial.setEvalRunId("erun_1");
        trial.setDraftCaseId("ecase_1");
        trial.setVersionCaseId("evc_1");
        trial.setTrialIndex(1);
        trial.setStatus(EvalTrialStatus.COMPLETED);
        trial.setAutoScore(new BigDecimal("0.4000"));
        trial.setAutoPassed(false);
        trial.setFinalPassed(false);
        trial.setInputTokens(100);
        trial.setOutputTokens(50);
        trial.setTotalCostUsd(new BigDecimal("0.001000"));

        EvalTrialEntity trial2 = new EvalTrialEntity();
        trial2.setId("etrial_2");
        trial2.setEvalRunId("erun_1");
        trial2.setDraftCaseId("ecase_2");
        trial2.setVersionCaseId("evc_2");
        trial2.setTrialIndex(1);
        trial2.setStatus(EvalTrialStatus.COMPLETED);
        trial2.setAutoScore(new BigDecimal("1.0000"));
        trial2.setAutoPassed(true);
        trial2.setHumanOverrideScore(new BigDecimal("1.0000"));
        trial2.setHumanOverridePassed(true);
        trial2.setFinalPassed(true);
        trial2.setInputTokens(80);
        trial2.setOutputTokens(40);
        trial2.setTotalCostUsd(new BigDecimal("0.000500"));

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_1");
        run.setStatus(EvalRunStatus.COMPLETED);
        run.setFinishedAt(NOW);

        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_1");
        vc.setCaseKey("case_1");
        vc.setTitle("Case 1");

        when(evalTrialMapper.selectById("etrial_1")).thenReturn(trial);
        when(evalRunMapper.selectById("erun_1")).thenReturn(run);
        when(evalTrialMapper.selectList(any())).thenReturn(List.of(trial, trial2));
        when(versionCaseMapper.selectById("evc_1")).thenReturn(vc);
        when(graderResultMapper.selectList(any())).thenReturn(List.of());

        EvalTrialDetailResponse detail =
                service.submitHumanReview(
                        admin,
                        "etrial_1",
                        new HumanReviewRequest(new BigDecimal("0.90"), true, "答案实质正确"));

        assertEquals(new BigDecimal("0.4000"), trial.getAutoScore());
        assertFalse(trial.getAutoPassed());
        assertEquals(new BigDecimal("0.9000"), trial.getHumanOverrideScore());
        assertTrue(trial.getHumanOverridePassed());
        assertTrue(trial.getFinalPassed());
        assertEquals(new BigDecimal("0.9000"), detail.trial().humanOverrideScore());

        ArgumentCaptor<EvalGraderResultEntity> grCaptor =
                ArgumentCaptor.forClass(EvalGraderResultEntity.class);
        verify(graderResultMapper).insert(grCaptor.capture());
        assertEquals(EvalGraderType.HUMAN, grCaptor.getValue().getGraderType());
        assertEquals("usr_admin", grCaptor.getValue().getReviewerId());
        org.junit.jupiter.api.Assertions.assertNotNull(grCaptor.getValue().getEvidence());

        org.junit.jupiter.api.Assertions.assertNotNull(run.getSummaryMetrics());
        assertEquals(2, run.getSummaryMetrics().totalTrials());
        assertEquals(2, run.getSummaryMetrics().passedTrials());
    }

    @Test
    void rejectsReviewForNonTerminalTrialAndInvalidFilter() {
        EvalTrialEntity pending = new EvalTrialEntity();
        pending.setId("etrial_p");
        pending.setStatus(EvalTrialStatus.RUNNING);
        when(evalTrialMapper.selectById("etrial_p")).thenReturn(pending);

        DomainException conflict =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.submitHumanReview(
                                        admin,
                                        "etrial_p",
                                        new HumanReviewRequest(BigDecimal.ONE, true, null)));
        assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
        assertEquals("eval_trial_not_terminal", conflict.getCode());

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_1");
        when(evalRunMapper.selectById("erun_1")).thenReturn(run);

        DomainException badFilter =
                assertThrows(
                        DomainException.class,
                        () -> service.listTrials(admin, "erun_1", null, "unknown", null, 1, 20));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, badFilter.getStatus());
        assertEquals("eval_trial_filter_invalid", badFilter.getCode());

        when(evalTrialMapper.selectPage(any(), any())).thenReturn(new Page<>(1, 20));
        assertEquals(
                0,
                service.listTrials(admin, "erun_1", null, "borderline", false, 1, 20).total());
    }
}
