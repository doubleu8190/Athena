package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.athena.config.AthenaProperties;
import com.athena.memory.service.MemoryService;
import com.athena.run.service.RunSnapshotService;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.service.EvalRunService;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutor;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.storage.ObjectStorageService;

class EvalTrialRunnerAttachmentTest {

        private static final Instant NOW = Instant.parse("2026-12-10T08:00:00Z");

        @Test
        void rejectsAttachmentFromSoftDeletedSourceSession() {
                EvalRunMapper evalRunMapper = mock(EvalRunMapper.class);
                EvalTrialMapper evalTrialMapper = mock(EvalTrialMapper.class);
                EvalVersionCaseMapper versionCaseMapper = mock(EvalVersionCaseMapper.class);
                SessionMapper sessionMapper = mock(SessionMapper.class);
                SessionFileMapper sessionFileMapper = mock(SessionFileMapper.class);

                EvalTrialRunner runner = new EvalTrialRunner(
                                evalRunMapper,
                                evalTrialMapper,
                                versionCaseMapper,
                                mock(EvalRunService.class),
                                mock(EvalGraderEngine.class),
                                sessionMapper,
                                mock(RunService.class),
                                mock(RunMapper.class),
                                mock(RunExecutor.class),
                                mock(ConversationMessageMapper.class),
                                mock(RunToolCallMapper.class),
                                mock(UserMemoryMapper.class),
                                sessionFileMapper,
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                new AthenaProperties(),
                                Clock.fixed(NOW, ZoneOffset.UTC),
                                mock(EvalInterruptHandler.class));

                EvalRunEntity run = new EvalRunEntity();
                run.setId("erun_1");
                run.setStatus(EvalRunStatus.RUNNING);
                run.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_1")).thenReturn(run);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_1");
                vc.setCaseKey("c1");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "c1",
                                                null,
                                                null,
                                                null,
                                                new ContextSetup(
                                                                null,
                                                                List.of(),
                                                                List.of(),
                                                                List.of(new AttachmentRef("sfile_deleted_sess")),
                                                                List.of()),
                                                List.of(EvalTurn.user("hi")),
                                                List.of(),
                                                ApprovalPolicy.EMPTY,
                                                List.of()));
                when(versionCaseMapper.selectById("evc_1")).thenReturn(vc);

                SessionFileEntity sf = new SessionFileEntity();
                sf.setId("sfile_deleted_sess");
                sf.setOwnerId("admin_1");
                sf.setSessionId("sess_old");
                when(sessionFileMapper.selectById("sfile_deleted_sess")).thenReturn(sf);

                SessionEntity deletedSession = new SessionEntity();
                deletedSession.setId("sess_old");
                deletedSession.setOwnerId("admin_1");
                deletedSession.setDeletedAt(NOW.minusSeconds(60));
                when(sessionMapper.selectById("sess_old")).thenReturn(deletedSession);

                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId("etrial_1");
                trial.setEvalRunId("erun_1");
                trial.setVersionCaseId("evc_1");
                trial.setTrialIndex(1);

                runner.executeTrial(trial);

                verify(evalTrialMapper, atLeastOnce()).updateById(trial);
                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.FAILED);
                assertThat(trial.getErrorMessage()).contains("eval_attachment_not_found");
        }
}
