package com.athena.eval.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.athena.config.AthenaProperties;
import com.athena.file.mapper.SessionFileMapper;
import com.athena.memory.service.MemoryService;
import com.athena.run.service.RunSnapshotService;
import com.athena.storage.ObjectStorageService;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.EvalGraderEngine.GradingOutcome;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.service.EvalRunService;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.mapper.RunMapper;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.RunService;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.run.worker.RunExecutor;
import com.athena.session.mapper.SessionMapper;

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

                EvalTrialRunner runner = new EvalTrialRunner(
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
                                mock(SessionFileMapper.class),
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                new AthenaProperties(),
                                Clock.fixed(NOW, ZoneOffset.UTC),
                                mock(EvalInterruptHandler.class));

                EvalRunEntity evalRun = new EvalRunEntity();
                evalRun.setId("erun_1");
                evalRun.setStatus(EvalRunStatus.RUNNING);
                evalRun.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_1")).thenReturn(evalRun);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_1");
                vc.setCaseKey("subagent_case");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "subagent_case",
                                                null,
                                                null,
                                                null,
                                                ContextSetup.EMPTY,
                                                List.of(EvalTurn.user("请帮我调研")),
                                                List.of(),
                                                ApprovalPolicy.EMPTY,
                                                List.of()));
                when(versionCaseMapper.selectById("evc_1")).thenReturn(vc);

                RunResponse parentRunResp = mock(RunResponse.class);
                when(parentRunResp.id()).thenReturn("run_parent");
                when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_1"), any()))
                                .thenReturn(parentRunResp);

                RunEntity parentRun = new RunEntity();
                parentRun.setId("run_parent");
                parentRun.setStatus(RunStatus.QUEUED);
                parentRun.setUsage(RunUsage.of(100L, 40L, true));

                RunEntity childRun = new RunEntity();
                childRun.setId("run_child");
                childRun.setParentRunId("run_parent");
                childRun.setStatus(RunStatus.QUEUED);
                childRun.setUsage(RunUsage.of(30L, 20L, true));

                when(runMapper.claimEvalRunById(eq("run_parent"), any(), any(), any(), any()))
                                .thenReturn(parentRun);
                when(runMapper.claimEvalRunById(eq("run_child"), any(), any(), any(), any()))
                                .thenReturn(childRun);
                when(runMapper.selectById("run_parent")).thenReturn(parentRun);
                when(runMapper.selectById("run_child")).thenReturn(childRun);
                when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(childRun));

                var executionOptions = new ArrayList<RunExecutionOptions>();
                AtomicInteger parentExecCount = new AtomicInteger();
                doAnswer(
                                inv -> {
                                        executionOptions.add(inv.getArgument(2));
                                        RunEntity r = inv.getArgument(0);
                                        if ("run_parent".equals(r.getId())) {
                                                if (parentExecCount.incrementAndGet() == 1) {
                                                        r.setStatus(RunStatus.WAITING_FOR_SUBAGENTS);
                                                } else {
                                                        r.setStatus(RunStatus.COMPLETED);
                                                }
                                        } else if ("run_child".equals(r.getId())) {
                                                r.setStatus(RunStatus.COMPLETED);
                                                // 模拟子 Run 结束后将父 Run 重新置为 queued
                                                parentRun.setStatus(RunStatus.QUEUED);
                                        }
                                        return null;
                                })
                                .when(runExecutor)
                                .execute(any(), eq(false), any());

                when(toolCallMapper.selectList(any())).thenReturn(List.of());
                ConversationMessageEntity reply = new ConversationMessageEntity();
                reply.setParts(MessagePart.textParts("子 Agent 已完成调研"));
                when(messageMapper.selectList(any())).thenReturn(List.of(reply));
                when(graderEngine.evaluateAndPersist(any()))
                                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId("etrial_1");
                trial.setEvalRunId("erun_1");
                trial.setVersionCaseId("evc_1");
                trial.setTrialIndex(1);

                runner.executeTrial(trial);
                assertThat(executionOptions).hasSize(3).allSatisfy(
                                options -> assertThat(options).isSameAs(executionOptions.getFirst()));

                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.COMPLETED);
                assertThat(trial.getFinalPassed()).isTrue();
                assertThat(trial.getInputTokens()).isEqualTo(130);
                assertThat(trial.getOutputTokens()).isEqualTo(60);
                verify(runMapper).failUnfinishedEvalRuns(eq("etrial_1"), eq("eval_trial_terminated"), any());
                verify(evalRunService, org.mockito.Mockito.times(2)).refreshRunSummary("erun_1");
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

                EvalTrialRunner runner = new EvalTrialRunner(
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
                                mock(SessionFileMapper.class),
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                props,
                                Clock.systemUTC(),
                                mock(EvalInterruptHandler.class));

                EvalRunEntity evalRun = new EvalRunEntity();
                evalRun.setId("erun_timeout");
                evalRun.setStatus(EvalRunStatus.RUNNING);
                evalRun.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_timeout")).thenReturn(evalRun);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_timeout");
                vc.setCaseKey("timeout_case");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "timeout_case",
                                                null,
                                                null,
                                                null,
                                                ContextSetup.EMPTY,
                                                List.of(EvalTurn.user("hello")),
                                                List.of(),
                                                ApprovalPolicy.EMPTY,
                                                List.of()));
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

                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.TIMEOUT);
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

                EvalTrialRunner runner = new EvalTrialRunner(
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
                                mock(SessionFileMapper.class),
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                props,
                                Clock.fixed(NOW, ZoneOffset.UTC),
                                mock(EvalInterruptHandler.class));

                EvalRunEntity evalRun = new EvalRunEntity();
                evalRun.setId("erun_clamp");
                evalRun.setStatus(EvalRunStatus.RUNNING);
                evalRun.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_clamp")).thenReturn(evalRun);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_clamp");
                vc.setCaseKey("clamp_case");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "clamp_case",
                                                null,
                                                null,
                                                null,
                                                ContextSetup.EMPTY,
                                                List.of(EvalTurn.user("请并行调用子 Agent")),
                                                List.of(),
                                                ApprovalPolicy.EMPTY,
                                                List.of()));
                when(versionCaseMapper.selectById("evc_clamp")).thenReturn(vc);

                RunResponse parentRunResp = mock(RunResponse.class);
                when(parentRunResp.id()).thenReturn("run_parent");
                when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_clamp"), any()))
                                .thenReturn(parentRunResp);

                RunEntity parentRun = new RunEntity();
                parentRun.setId("run_parent");
                parentRun.setStatus(RunStatus.QUEUED);

                RunEntity shortChild = new RunEntity();
                shortChild.setId("run_child_short");
                shortChild.setParentRunId("run_parent");
                shortChild.setStatus(RunStatus.QUEUED);
                shortChild.setTimeoutSeconds(10);

                RunEntity longChild = new RunEntity();
                longChild.setId("run_child_long");
                longChild.setParentRunId("run_parent");
                longChild.setStatus(RunStatus.QUEUED);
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
                                                        r.setStatus(RunStatus.WAITING_FOR_SUBAGENTS);
                                                } else {
                                                        r.setStatus(RunStatus.COMPLETED);
                                                }
                                        } else if ("run_child_short".equals(r.getId())) {
                                                r.setStatus(RunStatus.COMPLETED);
                                        } else if ("run_child_long".equals(r.getId())) {
                                                r.setStatus(RunStatus.COMPLETED);
                                                parentRun.setStatus(RunStatus.QUEUED);
                                        }
                                        return null;
                                })
                                .when(runExecutor)
                                .execute(any(), eq(false), any());

                when(toolCallMapper.selectList(any())).thenReturn(List.of());
                ConversationMessageEntity reply = new ConversationMessageEntity();
                reply.setParts(MessagePart.textParts("全部子 Agent 已完成"));
                when(messageMapper.selectList(any())).thenReturn(List.of(reply));
                when(graderEngine.evaluateAndPersist(any()))
                                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId("etrial_clamp");
                trial.setEvalRunId("erun_clamp");
                trial.setVersionCaseId("evc_clamp");
                trial.setTrialIndex(1);

                runner.executeTrial(trial);

                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.COMPLETED);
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

        @Test
        void preservesChildApprovalFailureInsteadOfFailingToClaimParent() {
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
                EvalInterruptHandler interruptHandler = mock(EvalInterruptHandler.class);

                EvalTrialRunner runner = new EvalTrialRunner(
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
                                mock(SessionFileMapper.class),
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                new AthenaProperties(),
                                Clock.fixed(NOW, ZoneOffset.UTC),
                                interruptHandler);

                EvalRunEntity evalRun = new EvalRunEntity();
                evalRun.setId("erun_sub_approval_fail");
                evalRun.setStatus(EvalRunStatus.RUNNING);
                evalRun.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_sub_approval_fail")).thenReturn(evalRun);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_sub_approval_fail");
                vc.setCaseKey("sub_approval_fail");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "sub_approval_fail",
                                                null,
                                                null,
                                                null,
                                                ContextSetup.EMPTY,
                                                List.of(EvalTurn.user("委派子助手执行敏感操作")),
                                                List.of(),
                                                new ApprovalPolicy(EvalApprovalAction.FAIL, null, List.of(), List.of()),
                                                List.of()));
                when(versionCaseMapper.selectById("evc_sub_approval_fail")).thenReturn(vc);

                RunResponse parentRunResp = mock(RunResponse.class);
                when(parentRunResp.id()).thenReturn("run_parent");
                when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_sub_approval_fail"), any()))
                                .thenReturn(parentRunResp);

                RunEntity parentRun = new RunEntity();
                parentRun.setId("run_parent");
                parentRun.setStatus(RunStatus.QUEUED);

                RunEntity childRun = new RunEntity();
                childRun.setId("run_child");
                childRun.setParentRunId("run_parent");
                childRun.setStatus(RunStatus.QUEUED);

                when(runMapper.claimEvalRunById(eq("run_parent"), any(), any(), any(), any()))
                                .thenAnswer(inv -> parentRun.getStatus() == RunStatus.QUEUED ? parentRun : null);
                when(runMapper.claimEvalRunById(eq("run_child"), any(), any(), any(), any()))
                                .thenAnswer(inv -> childRun.getStatus() == RunStatus.QUEUED ? childRun : null);
                when(runMapper.selectById("run_parent")).thenReturn(parentRun);
                when(runMapper.selectById("run_child")).thenReturn(childRun);
                when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(childRun));
                when(interruptHandler.resolve(eq(childRun), any(), any(), any())).thenReturn(false);

                doAnswer(
                                inv -> {
                                        RunEntity r = inv.getArgument(0);
                                        if ("run_parent".equals(r.getId())) {
                                                r.setStatus(RunStatus.WAITING_FOR_SUBAGENTS);
                                        } else if ("run_child".equals(r.getId())) {
                                                r.setStatus(RunStatus.WAITING_FOR_APPROVAL);
                                        }
                                        return null;
                                })
                                .when(runExecutor)
                                .execute(any(), eq(false), any());

                when(toolCallMapper.selectList(any())).thenReturn(List.of());
                when(messageMapper.selectList(any())).thenReturn(List.of());

                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId("etrial_sub_approval_fail");
                trial.setEvalRunId("erun_sub_approval_fail");
                trial.setVersionCaseId("evc_sub_approval_fail");
                trial.setTrialIndex(1);

                runner.executeTrial(trial);

                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.FAILED);
                assertThat(trial.getErrorMessage()).isEqualTo("run_ended_with_status:waiting_for_approval");
                verify(runMapper, org.mockito.Mockito.times(1))
                                .claimEvalRunById(eq("run_parent"), any(), any(), any(), any());
        }

        @Test
        void resumesParentWhenFailedChildTerminatedAndRequeuedParent() {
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

                EvalTrialRunner runner = new EvalTrialRunner(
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
                                mock(SessionFileMapper.class),
                                mock(ObjectStorageService.class),
                                mock(MemoryService.class),
                                mock(RunSnapshotService.class),
                                new AthenaProperties(),
                                Clock.fixed(NOW, ZoneOffset.UTC),
                                mock(EvalInterruptHandler.class));

                EvalRunEntity evalRun = new EvalRunEntity();
                evalRun.setId("erun_sub_fail_resume");
                evalRun.setStatus(EvalRunStatus.RUNNING);
                evalRun.setTriggeredBy("admin_1");
                when(evalRunMapper.selectById("erun_sub_fail_resume")).thenReturn(evalRun);

                EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
                vc.setId("evc_sub_fail_resume");
                vc.setCaseKey("sub_fail_resume");
                vc.setPayload(
                                new EvalCasePayload(
                                                null,
                                                "sub_fail_resume",
                                                null,
                                                null,
                                                null,
                                                ContextSetup.EMPTY,
                                                List.of(EvalTurn.user("委派子助手调研")),
                                                List.of(),
                                                ApprovalPolicy.EMPTY,
                                                List.of()));
                when(versionCaseMapper.selectById("evc_sub_fail_resume")).thenReturn(vc);

                RunResponse parentRunResp = mock(RunResponse.class);
                when(parentRunResp.id()).thenReturn("run_parent");
                when(runService.createEvalRun(any(), eq("admin_1"), eq("etrial_sub_fail_resume"), any()))
                                .thenReturn(parentRunResp);

                RunEntity parentRun = new RunEntity();
                parentRun.setId("run_parent");
                parentRun.setStatus(RunStatus.QUEUED);

                RunEntity childRun = new RunEntity();
                childRun.setId("run_child");
                childRun.setParentRunId("run_parent");
                childRun.setStatus(RunStatus.QUEUED);

                when(runMapper.claimEvalRunById(eq("run_parent"), any(), any(), any(), any()))
                                .thenAnswer(inv -> parentRun.getStatus() == RunStatus.QUEUED ? parentRun : null);
                when(runMapper.claimEvalRunById(eq("run_child"), any(), any(), any(), any()))
                                .thenAnswer(inv -> childRun.getStatus() == RunStatus.QUEUED ? childRun : null);
                when(runMapper.selectById("run_parent")).thenReturn(parentRun);
                when(runMapper.selectById("run_child")).thenReturn(childRun);
                when(runMapper.listByParentRunId("run_parent")).thenReturn(List.of(childRun));

                AtomicInteger parentExecCount = new AtomicInteger();
                doAnswer(
                                inv -> {
                                        RunEntity r = inv.getArgument(0);
                                        if ("run_parent".equals(r.getId())) {
                                                if (parentExecCount.incrementAndGet() == 1) {
                                                        r.setStatus(RunStatus.WAITING_FOR_SUBAGENTS);
                                                } else {
                                                        r.setStatus(RunStatus.COMPLETED);
                                                }
                                        } else if ("run_child".equals(r.getId())) {
                                                r.setStatus(RunStatus.FAILED);
                                                r.setSafeErrorCode("llm_timeout");
                                                // 子 Run 终结并回填结果后，父 Run 恢复为 queued
                                                parentRun.setStatus(RunStatus.QUEUED);
                                        }
                                        return null;
                                })
                                .when(runExecutor)
                                .execute(any(), eq(false), any());

                when(toolCallMapper.selectList(any())).thenReturn(List.of());
                ConversationMessageEntity reply = new ConversationMessageEntity();
                reply.setParts(MessagePart.textParts("子助手超时，已采用兜底结论"));
                when(messageMapper.selectList(any())).thenReturn(List.of(reply));
                when(graderEngine.evaluateAndPersist(any()))
                                .thenReturn(new GradingOutcome(BigDecimal.ONE, true, List.of()));

                EvalTrialEntity trial = new EvalTrialEntity();
                trial.setId("etrial_sub_fail_resume");
                trial.setEvalRunId("erun_sub_fail_resume");
                trial.setVersionCaseId("evc_sub_fail_resume");
                trial.setTrialIndex(1);

                runner.executeTrial(trial);

                assertThat(trial.getStatus()).isEqualTo(EvalTrialStatus.COMPLETED);
                assertThat(trial.getFinalPassed()).isTrue();
                verify(runMapper, org.mockito.Mockito.times(2))
                                .claimEvalRunById(eq("run_parent"), any(), any(), any(), any());
        }
}
