package com.athena.run.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.access.enums.VisibilityScope;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels;
import com.athena.run.worker.SubagentRunCoordinator.PendingSubagentDispatch;
import com.athena.run.worker.SubagentRunCoordinator.PreparedSubagentDispatch;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.ToolOptions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubagentRunCoordinatorExtendedTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void prepareNotifyCancelPendingAndBackfillBranches() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_sub_ext",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

                    SubagentRunCoordinator coordinator = ctx.subagentRunCoordinator();

                    // 1. prepareSubagentDispatch error branches
                    assertThat(coordinator.prepareSubagentDispatch(null, "{}", ToolOptions.DEFAULT).valid())
                            .isFalse();

                    RunEntity deepParent = new RunEntity();
                    deepParent.setDepth(SubagentModels.MAX_SUBAGENT_DEPTH);
                    assertThat(
                                    coordinator
                                            .prepareSubagentDispatch(deepParent, "{}", ToolOptions.DEFAULT)
                                            .failure()
                                            .errorCode())
                            .isEqualTo("subagent_max_depth_exceeded");

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_p",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            NOW);
                    RunEntity parent = ctx.runMapper().selectById("run_p");
                    parent.setModelProfileId("llmprof_missing");

                    assertThat(
                                    coordinator
                                            .prepareSubagentDispatch(parent, "{}", ToolOptions.DEFAULT)
                                            .failure()
                                            .errorCode())
                            .isEqualTo("subagent_dispatch_invalid");

                    assertThat(
                                    coordinator
                                            .prepareSubagentDispatch(
                                                    parent,
                                                    "{\"subagent_slug\":\"sa\",\"task\":\"do it\"}",
                                                    ToolOptions.DEFAULT)
                                            .failure()
                                            .errorCode())
                            .isEqualTo("subagent_not_found");

                    // 其他部门可见子智能体对非该部门成员 usr_1 不可见 -> subagent_not_found
                    ctx.jdbc()
                            .update(
                                    "INSERT INTO departments (id, external_id, name, path,"
                                            + " created_at, updated_at) VALUES ('dept_other',"
                                            + " 'ext_dept_other', 'Other Dept', '/dept_other', ?,"
                                            + " ?)",
                                    java.sql.Timestamp.from(NOW),
                                    java.sql.Timestamp.from(NOW));
                    SubagentEntity privateSa = new SubagentEntity();
                    privateSa.setId("sa_priv");
                    privateSa.setSlug("private_bot");
                    privateSa.setName("Private Bot");
                    privateSa.setDescription("desc private_bot");
                    privateSa.setSystemPrompt("p");
                    privateSa.setVisibilityScope(VisibilityScope.DEPARTMENT);
                    privateSa.setOwnerDepartmentId("dept_other");
                    privateSa.setEnabled(true);
                    privateSa.setVersion(1);
                    privateSa.setCreatedBy("usr_admin");
                    privateSa.setCreatedAt(NOW);
                    privateSa.setUpdatedAt(NOW);
                    ctx.subagentMapper().insert(privateSa);

                    assertThat(
                                    coordinator
                                            .prepareSubagentDispatch(
                                                    parent,
                                                    "{\"subagent_slug\":\"private_bot\",\"task\":\"do"
                                                            + " it\"}",
                                                    ToolOptions.DEFAULT)
                                            .failure()
                                            .errorCode())
                            .isEqualTo("subagent_not_found");

                    // 公司可见子智能体，但父 Run 引用了不存在的模型配置 -> llm_model_profile_not_found
                    SubagentEntity sa = new SubagentEntity();
                    sa.setId("sa_1");
                    sa.setSlug("researcher");
                    sa.setName("Researcher");
                    sa.setDescription("desc researcher");
                    sa.setSystemPrompt("sys");
                    sa.setVisibilityScope(VisibilityScope.COMPANY);
                    sa.setAllowedToolIds(
                            List.of("mcp_crm_query", "builtin_knowledge_search", "dispatch_subagents"));
                    sa.setEnabled(true);
                    sa.setVersion(1);
                    sa.setCreatedBy("usr_admin");
                    sa.setCreatedAt(NOW);
                    sa.setUpdatedAt(NOW);
                    ctx.subagentMapper().insert(sa);

                    assertThat(
                                    coordinator
                                            .prepareSubagentDispatch(
                                                    parent,
                                                    "{\"subagent_slug\":\"researcher\",\"task\":\"do"
                                                            + " it\"}",
                                                    ToolOptions.DEFAULT)
                                            .failure()
                                            .errorCode())
                            .isEqualTo("llm_model_profile_not_found");

                    // 修正为有效模型配置 -> 预检通过且自动剔除 dispatch_subagents
                    parent.setModelProfileId(profile.id());
                    PreparedSubagentDispatch ok =
                            coordinator.prepareSubagentDispatch(
                                    parent,
                                    "{\"subagent_slug\":\"researcher\",\"task\":\"analyze data\"}",
                                    ToolOptions.DEFAULT);
                    assertThat(ok.valid()).isTrue();
                    assertThat(ok.allowedToolIds())
                            .containsExactly("mcp_crm_query");

                    // 2. notifyParentSubagentStatusChanged & cancelPendingDispatches
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_p",
                            "wrk_1",
                            1L,
                            NOW.plusSeconds(60),
                            NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET parent_protocol_tool_call_id = 'call_1',"
                                            + " subagent_slug = 'researcher', subagent_name ="
                                            + " 'Researcher' WHERE id = 'sub_1'");
                    RunEntity sub = ctx.runMapper().selectById("sub_1");
                    coordinator.notifyParentSubagentStatusChanged(sub, RunStatus.RUNNING);

                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_p", "ses_1", 0L, 10);
                    assertThat(events)
                            .anyMatch(
                                    e ->
                                            e.getType()
                                                    == RunEventType.SUBAGENT_STATUS_CHANGED);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_p_call",
                            "ses_1",
                            "run_p",
                            1L,
                            "assistant",
                            "[]",
                            NOW);
                    RunToolCallEntity pendingCall = new RunToolCallEntity();
                    pendingCall.setId("tc_p");
                    pendingCall.setRunId("run_p");
                    pendingCall.setSessionId("ses_1");
                    pendingCall.setProtocolToolCallId("call_p");
                    pendingCall.setOrdinal(1L);
                    pendingCall.setToolId(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID);
                    pendingCall.setToolKind(ToolKind.BUILTIN);
                    pendingCall.setFunctionName("dispatch_subagents");
                    pendingCall.setExecutionEpoch(1L);
                    pendingCall.setCallMessageId("emsg_p_call");
                    pendingCall.setStatus(RunToolCallStatus.EXECUTING);
                    pendingCall.setRequiresApproval(false);
                    pendingCall.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(pendingCall);

                    coordinator.cancelPendingDispatches(
                            List.of(new PendingSubagentDispatch(pendingCall, ok, true)));
                    assertThat(ctx.runToolCallMapper().selectById("tc_p").getStatus())
                            .isEqualTo(RunToolCallStatus.CANCELLED);

                    // 3. onSubRunTerminal backfill branches: timeout, max_llm_requests, other_err,
                    // cancelled, completed via last assistant message
                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_last",
                            "ses_1",
                            "sub_1",
                            2L,
                            "assistant",
                            "[{\"type\":\"text\",\"text\":\"Final answer\"}]",
                            NOW);

                    record TerminalScenario(
                            String callId,
                            long ordinal,
                            RunStatus status,
                            String errorCode,
                            RunToolCallStatus expectedCallStatus) {}
                    List<TerminalScenario> scenarios =
                            List.of(
                                    new TerminalScenario(
                                            "call_s1",
                                            2L,
                                            RunStatus.FAILED,
                                            "run_execution_timeout",
                                            RunToolCallStatus.FAILED),
                                    new TerminalScenario(
                                            "call_s2",
                                            3L,
                                            RunStatus.FAILED,
                                            RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED,
                                            RunToolCallStatus.FAILED),
                                    new TerminalScenario(
                                            "call_s3",
                                            4L,
                                            RunStatus.FAILED,
                                            "other_err",
                                            RunToolCallStatus.FAILED),
                                    new TerminalScenario(
                                            "call_s4",
                                            5L,
                                            RunStatus.CANCELLED,
                                            "run_cancelled",
                                            RunToolCallStatus.CANCELLED),
                                    new TerminalScenario(
                                            "call_s5",
                                            6L,
                                            RunStatus.COMPLETED,
                                            null,
                                            RunToolCallStatus.COMPLETED));
                    for (TerminalScenario s : scenarios) {
                        RunToolCallEntity pCall = new RunToolCallEntity();
                        pCall.setId("tc_" + s.callId());
                        pCall.setRunId("run_p");
                        pCall.setSessionId("ses_1");
                        pCall.setProtocolToolCallId(s.callId());
                        pCall.setOrdinal(s.ordinal());
                        pCall.setToolId(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID);
                        pCall.setToolKind(ToolKind.BUILTIN);
                        pCall.setFunctionName("dispatch_subagents");
                        pCall.setExecutionEpoch(1L);
                        pCall.setCallMessageId("emsg_p_call");
                        pCall.setStatus(RunToolCallStatus.EXECUTING);
                        pCall.setRequiresApproval(false);
                        pCall.setRoundNo(0L);
                        ctx.runToolCallMapper().insert(pCall);

                        sub.setParentProtocolToolCallId(s.callId());
                        coordinator.onSubRunTerminal(sub, s.status(), null, s.errorCode());
                        assertThat(
                                        ctx.runToolCallMapper()
                                                .selectById("tc_" + s.callId())
                                                .getStatus())
                                .isEqualTo(s.expectedCallStatus());
                    }
                });
    }
}
