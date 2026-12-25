package com.athena.eval.worker;


import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.properties.EvalProperties;
import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.EvalIntegrationTestSupport.EvalContext;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.worker.RunExecutionOptions;
import com.athena.security.model.AuthContext;
import com.athena.session.enums.SessionOrigin;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class EvalTrialRunnerSubagentTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void drivesQueuedSubagentAndResumesParentRunToCompletion() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sub_complete",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sub_1", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Subagent Model");

                    EvalTrialEntity trial =
                            seedSubagentTrial(ctx, admin.user().id(), "sub1", ApprovalPolicy.EMPTY);

                    List<RunExecutionOptions> observedOptions = new ArrayList<>();
                    AtomicInteger parentExecs = new AtomicInteger(0);
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        observedOptions.add(options);
                                        if (claimed.getParentRunId() == null) {
                                            if (parentExecs.incrementAndGet() == 1) {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.WAITING_FOR_SUBAGENTS,
                                                        null,
                                                        null);
                                                insertChildRun(
                                                        ctx,
                                                        claimed,
                                                        "run_child_1",
                                                        null);
                                            } else {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.COMPLETED,
                                                        RunUsage.of(100, 50, true),
                                                        null);
                                                insertAssistantReply(
                                                        ctx, claimed.getSessionId(), claimed.getId(), "final answer");
                                            }
                                        } else {
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getId(),
                                                    RunStatus.COMPLETED,
                                                    RunUsage.of(30, 10, true),
                                                    null);
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getParentRunId(),
                                                    RunStatus.QUEUED,
                                                    null,
                                                    null);
                                        }
                                    },
                                    evalProps(120),
                                    ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.COMPLETED, reloaded.getStatus());
                    assertTrue(Boolean.TRUE.equals(reloaded.getFinalPassed()));
                    assertEquals(130, reloaded.getInputTokens());
                    assertEquals(60, reloaded.getOutputTokens());
                    assertEquals(3, observedOptions.size());
                    assertSame(observedOptions.get(0), observedOptions.get(1));
                    assertSame(observedOptions.get(0), observedOptions.get(2));
                });
    }

    @Test
    void terminatesUnfinishedRunsWhenSubagentExecutionTimesOut() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sub_timeout",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sub_2", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Timeout Model");

                    EvalTrialEntity trial =
                            seedSubagentTrial(ctx, admin.user().id(), "sub2", ApprovalPolicy.EMPTY);
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx, (c, s, o) -> {}, evalProps(0), ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.TIMEOUT, reloaded.getStatus());
                    assertEquals("eval_trial_timeout", reloaded.getErrorMessage());
                });
    }

    @Test
    void clampsSubagentDeadlineToEarlierOfTrialAndSubagentTimeout() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sub_deadline",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sub_3", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Deadline Model");

                    EvalTrialEntity trial =
                            seedSubagentTrial(ctx, admin.user().id(), "sub3", ApprovalPolicy.EMPTY);

                    Map<String, Instant> observedDeadlines = new LinkedHashMap<>();
                    Map<String, Instant> observedStarts = new LinkedHashMap<>();
                    AtomicBoolean spawned = new AtomicBoolean(false);
                    AtomicInteger completedChildren = new AtomicInteger(0);

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        observedDeadlines.put(
                                                claimed.getId(), claimed.getExecutionDeadlineAt());
                                        observedStarts.put(
                                                claimed.getId(), claimed.getExecutionStartedAt());
                                        if (claimed.getParentRunId() == null) {
                                            if (spawned.compareAndSet(false, true)) {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.WAITING_FOR_SUBAGENTS,
                                                        null,
                                                        null);
                                                insertChildRun(ctx, claimed, "run_short_child", 10);
                                                insertChildRun(ctx, claimed, "run_long_child", 300);
                                            } else {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.COMPLETED,
                                                        RunUsage.of(50, 20, true),
                                                        null);
                                                insertAssistantReply(
                                                        ctx, claimed.getSessionId(), claimed.getId(), "done");
                                            }
                                        } else {
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getId(),
                                                    RunStatus.COMPLETED,
                                                    RunUsage.of(10, 5, true),
                                                    null);
                                            if (completedChildren.incrementAndGet() == 2) {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getParentRunId(),
                                                        RunStatus.QUEUED,
                                                        null,
                                                        null);
                                            }
                                        }
                                    },
                                    evalProps(120),
                                    ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.COMPLETED, reloaded.getStatus());
                    assertEquals(
                            10L,
                            Duration.between(
                                            observedStarts.get("run_short_child"),
                                            observedDeadlines.get("run_short_child"))
                                    .getSeconds());
                    assertEquals(
                            120L,
                            Duration.between(
                                            observedStarts.get("run_long_child"),
                                            observedDeadlines.get("run_long_child"))
                                    .getSeconds());
                    String parentRunId = reloaded.getRunIds().getFirst();
                    assertEquals(
                            120L,
                            Duration.between(
                                            observedStarts.get(parentRunId),
                                            observedDeadlines.get(parentRunId))
                                    .getSeconds());
                });
    }

    @Test
    void preservesChildApprovalFailureInsteadOfFailingToClaimParent() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sub_approval",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sub_4", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Approval Model");

                    ApprovalPolicy failPolicy =
                            new ApprovalPolicy(
                                    EvalApprovalAction.FAIL, null, List.of(), List.of());
                    EvalTrialEntity trial =
                            seedSubagentTrial(ctx, admin.user().id(), "sub4", failPolicy);

                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        if (claimed.getParentRunId() == null) {
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getId(),
                                                    RunStatus.WAITING_FOR_SUBAGENTS,
                                                    null,
                                                    null);
                                            insertChildRun(ctx, claimed, "run_child_approval", 60);
                                        } else {
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getId(),
                                                    RunStatus.WAITING_FOR_USER_ACTION,
                                                    null,
                                                    null);
                                            EvalIntegrationTestSupport.seedCallExecutionMessage(
                                                    ctx.jdbc(),
                                                    "emsg_pending_child",
                                                    claimed.getSessionId(),
                                                    claimed.getId(),
                                                    100L,
                                                    NOW);
                                            RunToolCallEntity pending = new RunToolCallEntity();
                                            pending.setId("rtcall_pending_child");
                                            pending.setRunId(claimed.getId());
                                            pending.setSessionId(claimed.getSessionId());
                                            pending.setProtocolToolCallId("call_danger");
                                            pending.setToolKind(ToolKind.MCP);
                                            pending.setToolId("mcp_danger");
                                            pending.setFunctionName("danger_tool");
                                            pending.setOrdinal(1L);
                                            pending.setRoundNo(1L);
                                            pending.setExecutionEpoch(1L);
                                            pending.setCallMessageId("emsg_pending_child");
                                            pending.setRequiresApproval(true);
                                            pending.setStatus(RunToolCallStatus.PENDING_APPROVAL);
                                            pending.setApprovalRequestedAt(NOW);
                                            ctx.toolCallMapper().insert(pending);
                                        }
                                    },
                                    evalProps(120),
                                    ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.FAILED, reloaded.getStatus());
                    assertNotNull(reloaded.getErrorMessage());
                    assertTrue(
                            reloaded.getErrorMessage()
                                    .contains("run_ended_with_status:waiting_for_user_action"));
                });
    }

    @Test
    void resumesParentWhenFailedChildTerminatedAndRequeuedParent() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sub_recover",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_sub_5", NOW);
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Recover Model");

                    EvalTrialEntity trial =
                            seedSubagentTrial(ctx, admin.user().id(), "sub5", ApprovalPolicy.EMPTY);

                    AtomicInteger parentExecs = new AtomicInteger(0);
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) -> {
                                        if (claimed.getParentRunId() == null) {
                                            if (parentExecs.incrementAndGet() == 1) {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.WAITING_FOR_SUBAGENTS,
                                                        null,
                                                        null);
                                                insertChildRun(ctx, claimed, "run_child_failed", 60);
                                            } else {
                                                updateRunStatus(
                                                        ctx,
                                                        claimed.getId(),
                                                        RunStatus.COMPLETED,
                                                        RunUsage.of(80, 30, true),
                                                        null);
                                                insertAssistantReply(
                                                        ctx,
                                                        claimed.getSessionId(),
                                                        claimed.getId(),
                                                        "recovered answer");
                                            }
                                        } else {
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getId(),
                                                    RunStatus.FAILED,
                                                    null,
                                                    "llm_timeout");
                                            updateRunStatus(
                                                    ctx,
                                                    claimed.getParentRunId(),
                                                    RunStatus.QUEUED,
                                                    null,
                                                    null);
                                        }
                                    },
                                    evalProps(120),
                                    ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity reloaded = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.COMPLETED, reloaded.getStatus());
                    assertTrue(Boolean.TRUE.equals(reloaded.getFinalPassed()));
                });
    }

    private static EvalProperties evalProps(int trialTimeoutSeconds) {
        EvalProperties props =
                TestProperties.eval()
                        .defaultTrialTimeoutSeconds(trialTimeoutSeconds)
                        .build();
        return props;
    }

    private static EvalTrialEntity seedSubagentTrial(
            EvalContext ctx, String userId, String suffix, ApprovalPolicy policy) {
        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_" + suffix);
        ds.setSlug("slug_" + suffix);
        ds.setName("Subagent DS " + suffix);
        ds.setLatestVersionNo(1);
        ds.setDraftDirty(false);
        ds.setTags(List.of());
        ds.setCreatedBy(userId);
        ds.setCreatedAt(NOW);
        ds.setUpdatedAt(NOW);
        ctx.datasetMapper().insert(ds);

        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId("edv_" + suffix);
        ver.setDatasetId(ds.getId());
        ver.setVersionNo(1);
        ver.setSnapshotSha256("sha_" + suffix);
        ver.setCaseCount(1);
        ver.setCreatedBy(userId);
        ver.setCreatedAt(NOW);
        ctx.versionMapper().insert(ver);

        EvalCasePayload payload =
                new EvalCasePayload(
                        null,
                        "case_" + suffix,
                        "Subagent Case",
                        "cat",
                        EvalCaseSeverity.NORMAL,
                        ContextSetup.EMPTY,
                        List.of(EvalTurn.user("delegate task")),
                        List.of(),
                        policy,
                        List.of());
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_" + suffix);
        vc.setDatasetVersionId(ver.getId());
        vc.setDraftCaseId("dc_" + suffix);
        vc.setCaseKey("case_" + suffix);
        vc.setTitle("Subagent Case");
        vc.setCategory("cat");
        vc.setSeverity(EvalCaseSeverity.NORMAL);
        vc.setSortOrder(0);
        vc.setPayload(payload);
        ctx.versionCaseMapper().insert(vc);

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + suffix);
        run.setName("Subagent Run " + suffix);
        run.setDatasetId(ds.getId());
        run.setDatasetVersionId(ver.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(1));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(userId);
        run.setCreatedAt(NOW);
        run.setUpdatedAt(NOW);
        ctx.evalRunMapper().insert(run);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_" + suffix);
        trial.setEvalRunId(run.getId());
        trial.setDraftCaseId("dc_" + suffix);
        trial.setVersionCaseId(vc.getId());
        trial.setTrialIndex(1);
        trial.setStatus(EvalTrialStatus.RUNNING);
        trial.setRunIds(List.of());
        trial.setCreatedAt(NOW);
        ctx.evalTrialMapper().insert(trial);
        return trial;
    }

    private static void insertChildRun(
            EvalContext ctx, RunEntity parent, String childId, Integer timeoutSeconds) {
        RunEntity child = new RunEntity();
        child.setId(childId);
        child.setSessionId(parent.getSessionId());
        child.setOwnerId(parent.getOwnerId());
        child.setParentRunId(parent.getId());
        child.setRootRunId(parent.getRootRunId());
        child.setDepth(1);
        child.setStatus(RunStatus.QUEUED);
        child.setTriggerMessageId(parent.getTriggerMessageId());
        child.setOrigin(SessionOrigin.EVAL);
        child.setEvalTrialId(parent.getEvalTrialId());
        child.setModelProfileId(parent.getModelProfileId());
        child.setMainPromptVersionId(parent.getMainPromptVersionId());
        child.setContextCutoffSequence(0L);
        child.setEventSequence(0L);
        child.setExecutionEpoch(1L);
        child.setLlmRequestCount(0L);
        child.setTimeoutSeconds(timeoutSeconds);
        child.setQueuedAt(NOW);
        child.setCreatedAt(NOW);
        child.setUpdatedAt(NOW);
        ctx.runMapper().insert(child);
    }

    private static void updateRunStatus(
            EvalContext ctx,
            String runId,
            RunStatus status,
            RunUsage usage,
            String errorCode) {
        RunEntity current = ctx.runMapper().selectById(runId);
        current.setStatus(status);
        if (usage != null) {
            current.setUsage(usage);
        }
        if (errorCode != null) {
            current.setErrorCode(errorCode);
        }
        if (status.isTerminal()) {
            current.setFinishedAt(NOW);
        }
        current.setUpdatedAt(NOW);
        ctx.runMapper().updateById(current);
    }

    private static void insertAssistantReply(
            EvalContext ctx, String sessionId, String runId, String text) {
        ConversationMessageEntity msg = new ConversationMessageEntity();
        msg.setId("msg_reply_" + runId);
        msg.setSessionId(sessionId);
        msg.setRunId(runId);
        msg.setContextTurnId("turn_" + runId);
        msg.setRole(ConversationMessageRole.ASSISTANT);
        msg.setStatus(ConversationMessageStatus.COMPLETED);
        msg.setSequence(10L);
        msg.setParts(MessagePart.textParts(text));
        msg.setMetadata(Map.of());
        msg.setCreatedAt(NOW);
        msg.setCompletedAt(NOW);
        ctx.messageMapper().insert(msg);
    }
}
