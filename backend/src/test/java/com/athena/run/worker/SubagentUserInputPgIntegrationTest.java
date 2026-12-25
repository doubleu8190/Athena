package com.athena.run.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.common.BuiltinToolIds;
import com.athena.config.TestProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ResponseSpec;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ToolCallSpec;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunInputRequestEntity;
import com.athena.run.entity.RunToolCallEntity;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.athena.run.entity.RunEventEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.PendingInteractionType;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunInputRequestStatus;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels.PendingSubagentInputResponse;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.web.DomainException;
import org.springframework.http.HttpStatus;
import com.athena.run.service.SubagentProjectionService.SubagentProjectionBundle;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.MainAgentToolPolicy;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

class SubagentUserInputPgIntegrationTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;
    private static final AtomicLong EXEC_SEQ = new AtomicLong(10L);

    private static final class FlexibleToolBridge implements ToolExecutionBridge {
        private final BiFunction<ToolRunView, ToolExecutionContext, PreparedToolCall> prepareFn;
        final List<String> executedCallIds = new CopyOnWriteArrayList<>();

        FlexibleToolBridge(BiFunction<ToolRunView, ToolExecutionContext, PreparedToolCall> prepareFn) {
            this.prepareFn = prepareFn;
        }

        @Override
        public List<LlmToolDefinition> listToolsForRun(ToolRunView run, ToolOptions options) {
            return List.of();
        }

        @Override
        public PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context) {
            return prepareFn.apply(run, context);
        }

        @Override
        public ToolExecutionResult executePreparedToolCall(
                PreparedToolCall prepared, ToolExecutionContext executionContext) {
            executedCallIds.add(executionContext.protocolToolCallId());
            return prepared.action().invoke(executionContext, null);
        }

        @Override
        public ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context) {
            executedCallIds.add(context.protocolToolCallId());
            return ToolExecutionResult.ok("ok:" + context.protocolToolCallId(), Map.of("status", "ok"));
        }
    }

    private static RunExecutor buildExecutor(RunContext ctx, ToolExecutionBridge bridge) {
        RunWorkerProperties workerProps = TestProperties.runWorker().cancelPollSeconds(0.1).toolConcurrency(2).build();
        RunExecutionControlRegistry controlRegistry = new RunExecutionControlRegistry();
        ToolRoundCoordinator toolRoundCoordinator = new ToolRoundCoordinator(
                ctx.runMapper(),
                ctx.runToolCallMapper(),
                ctx.runInputRequestMapper(),
                ctx.conversationMessageMapper(),
                ctx.sessionMapper(),
                ctx.executionMessageWriter(),
                bridge,
                ctx.eventPublisher(),
                ctx.subagentRunCoordinator(),
                ctx.contextAssembler(),
                ctx.contextSnapshotStore(),
                ctx.clock(),
                workerProps,
                LlmProperties.defaults(),
                ctx.transactionTemplate(),
                null,
                null,
                controlRegistry);
        return new RunExecutor(
                ctx.runMapper(),
                ctx.runToolCallMapper(),
                ctx.sessionMapper(),
                ctx.conversationMessageMapper(),
                ctx.executionMessageWriter(),
                ctx.modelProfileService(),
                ctx.openAiClient(),
                bridge,
                toolRoundCoordinator,
                ctx.eventPublisher(),
                ctx.autoTitleService(),
                ctx.clock(),
                workerProps,
                LlmProperties.defaults(),
                ToolProperties.defaults(),
                ctx.subagentRunCoordinator(),
                ctx.contextAssembler(),
                ctx.reasoningService(),
                ctx.transactionTemplate(),
                controlRegistry);
    }

    private static void seedParentAndSubRun(
            RunContext ctx, ModelProfileResponse profile, String subRunId, String parentCallId, long epoch) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(), ctx.jdbc(), subRunId, "ses_1", "usr_1",
                RunStatus.RUNNING, 1, "run_parent", "wrk_1", epoch, NOW.plusSeconds(120), NOW);
        ctx.jdbc().update(
                "UPDATE runs SET model_profile_id = ?, main_prompt_version_id = ?, "
                        + "parent_protocol_tool_call_id = ?, subagent_slug = 'analyst', subagent_name = '分析助手', "
                        + "context_cutoff_sequence = 7 WHERE id = ?",
                profile.id(), "sysprompt_main_initial", parentCallId, subRunId);
        RunEntity subSnap = ctx.runMapper().selectById(subRunId);
        subSnap.setModelSnapshot(new ModelSnapshot(
                profile.id(), "llmprov_seed", "openai_compatible", LlmProtocol.CHAT_COMPLETIONS,
                "M1", "gpt-4o-mini", "General", true, 1, 128000, TokenizerEncoding.O200K_BASE,
                true, true, false, 4096, 120, 300, 4, null));
        subSnap.setSubagentSystemPrompt("你是专业分析助手");
        ctx.snapshotService().saveSnapshot(subSnap);
        Long maxExecSeq = ctx.jdbc().queryForObject(
                "SELECT COALESCE(MAX(sequence), 0) FROM execution_messages WHERE session_id = 'ses_1'", Long.class);
        long seq = Math.max(EXEC_SEQ.incrementAndGet(), (maxExecSeq != null ? maxExecSeq : 0L) + 1L);
        RunIntegrationTestSupport.seedExecutionMessage(
                ctx.jdbc(), "emsg_u_" + subRunId, "ses_1", subRunId, seq,
                "user", "[{\"type\":\"text\",\"text\":\"请分析目标部门\"}]", NOW);
        ctx.jdbc().update(
                "UPDATE sessions SET last_message_sequence = (SELECT COALESCE(MAX(sequence), 0) "
                        + "FROM conversation_messages WHERE session_id = 'ses_1') WHERE id = 'ses_1'");
    }

    private static void seedParentWaiting(RunContext ctx, String parentCallId) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(), ctx.jdbc(), "run_parent", "ses_1", "usr_1",
                RunStatus.WAITING_FOR_SUBAGENTS, NOW);
        long seq = EXEC_SEQ.incrementAndGet();
        RunIntegrationTestSupport.seedExecutionMessage(
                ctx.jdbc(), "emsg_p_call", "ses_1", "run_parent", seq,
                "assistant", "[]", NOW);
        RunToolCallEntity parentCall = new RunToolCallEntity();
        parentCall.setId("rtc_p_1");
        parentCall.setRunId("run_parent");
        parentCall.setSessionId("ses_1");
        parentCall.setProtocolToolCallId(parentCallId);
        parentCall.setOrdinal(1L);
        parentCall.setToolId(SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID);
        parentCall.setToolKind(ToolKind.BUILTIN);
        parentCall.setFunctionName("dispatch_subagents");
        parentCall.setExecutionEpoch(1L);
        parentCall.setCallMessageId("emsg_p_call");
        parentCall.setStatus(RunToolCallStatus.EXECUTING);
        parentCall.setRequiresApproval(false);
        parentCall.setRoundNo(0L);
        ctx.runToolCallMapper().insert(parentCall);
    }

    private static FlexibleToolBridge defaultUserInputBridge() {
        return new FlexibleToolBridge((run, tc) -> {
            if (BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME.equals(tc.toolName())) {
                return ToolExecutionBridge.PreparedToolCall.ready(
                        BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME,
                        BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID,
                        "builtin",
                        false,
                        false,
                        ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                        Map.of(
                                "question", "请选择分析周期",
                                "options", List.of("Q1", "Q2"),
                                "allow_multiple", true),
                        null,
                        (c, t) -> ToolExecutionBridge.ToolExecutionResult.error(
                                "user_input_suspend_required", "must suspend"));
            }
            if ("write_report".equals(tc.toolName())) {
                return ToolExecutionBridge.PreparedToolCall.ready(
                        "write_report", "mcp_write_report", "mcp", true, false,
                        ToolExecutionBridge.ToolInterceptTarget.BUILTIN, Map.of(), null,
                        (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("report_written", Map.of("status", "ok")));
            }
            return ToolExecutionBridge.PreparedToolCall.ready(
                    tc.toolName(), "builtin_" + tc.toolName(), "builtin", false, false,
                    ToolExecutionBridge.ToolInterceptTarget.BUILTIN, Map.of(), null,
                    (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok(
                            "tool_ok:" + c.protocolToolCallId(), Map.of("status", "ok")));
        });
    }

    @Test
    void subagentRequestUserInputSuspendsWithOptionsAndResumesViaSnapshotAndToolResult() throws Exception {
        assertTrue(MainAgentToolPolicy.allows(
                BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID, BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME));

        RunIntegrationTestSupport.withIsolatedPgAndRedis("sub_uinput_e2e", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            seedParentWaiting(ctx, "call_sub_1");
            seedParentAndSubRun(ctx, profile, "sub_1", "call_sub_1", 1L);
            ctx.trackRunRedisKeys("sub_1");

            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(new ToolCallSpec(
                            "tc_ask_1",
                            "request_user_input",
                            "{\"question\":\"请选择分析周期\",\"options\":[\"Q1\",\"Q2\"],\"allow_multiple\":true}")),
                    10, 10));

            RunExecutor executor = buildExecutor(ctx, defaultUserInputBridge());
            executor.execute(ctx.runMapper().selectById("sub_1"), false);

            RunEntity waitingSub = ctx.runMapper().selectById("sub_1");
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, waitingSub.getStatus());

            RunInputRequestEntity req = ctx.runInputRequestMapper().selectPendingByRunId("sub_1");
            assertNotNull(req);
            assertEquals("tc_ask_1", req.getProtocolToolCallId());
            assertEquals(List.of("Q1", "Q2"), req.getOptions());
            assertTrue(Boolean.TRUE.equals(req.getAllowMultiple()));
            assertEquals(RunInputRequestStatus.PENDING, req.getStatus());

            SubagentProjectionBundle bundle = ctx.subagentProjectionService()
                    .projectForParentRun(ctx.runMapper().selectById("run_parent"));
            assertEquals(1, bundle.pendingSubagentInputs().size());
            PendingSubagentInputResponse projected = bundle.pendingSubagentInputs().get(0);
            assertEquals("请选择分析周期", projected.questionText());
            assertEquals(List.of("Q1", "Q2"), projected.options());
            assertTrue(projected.allowMultiple());

            List<ConversationMessageEntity> mainMessages = ctx.conversationMessageMapper()
                    .listMainRunMessages("ses_1", null, 50);
            assertTrue(mainMessages.stream().noneMatch(m -> m.getId().equals(req.getQuestionMessageId())));
            assertTrue(ctx.contextSnapshotStore().load("sub_1").isPresent());

            ctx.runService().submitInteractions(
                    "ses_1", "usr_1", "sub_1",
                    new RunInteractionsSubmitRequest(
                            "req_ans_1",
                            List.of(),
                            List.of(new UserInputAnswerItem(req.getId(), "Q1、Q2"))));

            RunEntity queuedSub = ctx.runMapper().selectById("sub_1");
            assertEquals(RunStatus.QUEUED, queuedSub.getStatus());
            assertEquals(7L, queuedSub.getContextCutoffSequence());

            RunToolCallEntity inputCall = ctx.runToolCallMapper().selectByRunAndCallId("sub_1", "ses_1", "tc_ask_1");
            assertEquals(RunToolCallStatus.COMPLETED, inputCall.getStatus());
            assertNotNull(inputCall.getResultMessageId());

            List<ExecutionMessageEntity> toolMsgs = ctx.executionMessageMapper().selectList(
                    new LambdaQueryWrapper<ExecutionMessageEntity>()
                            .eq(ExecutionMessageEntity::getRunId, "sub_1")
                            .eq(ExecutionMessageEntity::getRole, ExecutionMessageRole.TOOL));
            assertEquals(1, toolMsgs.size());
            assertEquals("tc_ask_1", toolMsgs.get(0).getProtocolToolCallId());

            ctx.jdbc().update(
                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1', execution_epoch = 2, "
                            + "lease_expires_at = clock_timestamp() + INTERVAL '120 seconds', "
                            + "execution_deadline_at = clock_timestamp() + INTERVAL '120 seconds' WHERE id = 'sub_1'");
            ctx.openAiServer().enqueue(ResponseSpec.text("已按 Q1、Q2 完成分析。"));
            executor.execute(ctx.runMapper().selectById("sub_1"), false);

            JsonNode sent = ctx.objectMapper().readTree(ctx.openAiServer().lastRequestBody());
            JsonNode msgs = sent.path("messages");
            int toolCallIndex = -1;
            int toolResultCount = 0;
            for (int i = 0; i < msgs.size(); i++) {
                JsonNode m = msgs.get(i);
                if ("assistant".equals(m.path("role").asText()) && m.path("tool_calls").size() > 0) {
                    toolCallIndex = i;
                }
                if ("tool".equals(m.path("role").asText())
                        && "tc_ask_1".equals(m.path("tool_call_id").asText())) {
                    toolResultCount++;
                    assertEquals(toolCallIndex + 1, i);
                }
            }
            assertTrue(toolCallIndex >= 0);
            assertEquals(1, toolResultCount);
            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("sub_1").getStatus());
            assertEquals(RunStatus.QUEUED, ctx.runMapper().selectById("run_parent").getStatus());
        });
    }

    @Test
    void mainRunDirectMixedInteractionSuspendsAndResumesAtomically() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis("main_direct_interactions", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            RunResponse created = ctx.runService().createRun(
                    "ses_1", "usr_1", "auth_main_direct",
                    new RunSubmitRequest(
                            "req_main_direct_create", "请直接确认写入并选择周期",
                            List.of(), List.of(), null, profile.id()));
            String runId = created.id();
            ctx.trackRunRedisKeys(runId);
            RunEntity claimed = ctx.runMapper().claimNextQueuedRun("wrk_1", 30, 120);
            assertNotNull(claimed);
            assertEquals(runId, claimed.getId());

            FlexibleToolBridge bridge = defaultUserInputBridge();
            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(
                            new ToolCallSpec(
                                    "tc_main_ask",
                                    "request_user_input",
                                    "{\"question\":\"请选择分析周期\",\"options\":[\"Q1\",\"Q2\"],\"allow_multiple\":true}"),
                            new ToolCallSpec(
                                    "tc_main_report",
                                    "write_report",
                                    "{\"title\":\"主对话直接审批\"}"),
                            new ToolCallSpec(
                                    "tc_main_read",
                                    "knowledge_search",
                                    "{\"query\":\"周期口径\"}")),
                    10, 10));

            RunExecutor executor = buildExecutor(ctx, bridge);
            executor.execute(claimed, false);

            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById(runId).getStatus());
            RunInputRequestEntity req = ctx.runInputRequestMapper().selectPendingByRunId(runId);
            assertNotNull(req);
            assertEquals("tc_main_ask", req.getProtocolToolCallId());
            assertEquals(List.of("Q1", "Q2"), req.getOptions());
            assertTrue(Boolean.TRUE.equals(req.getAllowMultiple()));
            assertEquals(RunInputRequestStatus.PENDING, req.getStatus());
            assertEquals(
                    RunToolCallStatus.PENDING_APPROVAL,
                    ctx.runToolCallMapper().selectByRunAndCallId(runId, "ses_1", "tc_main_report").getStatus());
            assertEquals(
                    RunToolCallStatus.APPROVED,
                    ctx.runToolCallMapper().selectByRunAndCallId(runId, "ses_1", "tc_main_read").getStatus());
            assertTrue(bridge.executedCallIds.isEmpty());

            RunResponse waiting = ctx.runService().getRun("ses_1", "usr_1", runId);
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, waiting.status());
            assertEquals(2, waiting.pendingInteractions().size());
            assertTrue(waiting.pendingInteractions().stream()
                    .anyMatch(item -> item.type() == PendingInteractionType.TOOL_APPROVAL
                            && "tc_main_report".equals(item.id())));
            assertTrue(waiting.pendingInteractions().stream()
                    .anyMatch(item -> item.type() == PendingInteractionType.USER_INPUT
                            && req.getId().equals(item.id())));
            assertEquals(1L, ctx.runEventMapper().listAfterSequence(runId, "ses_1", 0L, 20).stream()
                    .filter(e -> e.getType() == RunEventType.RUN_WAITING_FOR_USER_ACTION)
                    .count());

            RunResponse submitted = ctx.runService().submitInteractions(
                    "ses_1", "usr_1", runId,
                    new RunInteractionsSubmitRequest(
                            "req_main_direct_submit",
                            List.of(new ToolApprovalDecisionItem(
                                    "tc_main_report", ApprovalDecision.APPROVE, null)),
                            List.of(new UserInputAnswerItem(req.getId(), "Q1、Q2"))));
            assertEquals(RunStatus.QUEUED, submitted.status());
            assertFalse(submitted.replayed());
            assertTrue(submitted.pendingInteractions().isEmpty());
            RunEntity queued = ctx.runMapper().selectById(runId);
            assertEquals(RunStatus.QUEUED, queued.getStatus());
            RunInputRequestEntity answered = ctx.runInputRequestMapper().selectById(req.getId());
            assertEquals(RunInputRequestStatus.ANSWERED, answered.getStatus());
            assertNotNull(answered.getAnswerMessageId());
            ConversationMessageEntity answerMessage =
                    ctx.conversationMessageMapper().selectById(answered.getAnswerMessageId());
            assertNotNull(answerMessage);
            assertEquals(queued.getContextCutoffSequence(), answerMessage.getSequence());
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId(runId, "ses_1", "tc_main_ask").getStatus());
            assertEquals(
                    RunToolCallStatus.APPROVED,
                    ctx.runToolCallMapper().selectByRunAndCallId(runId, "ses_1", "tc_main_report").getStatus());

            ctx.jdbc().update(
                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1', execution_epoch = 2, "
                            + "lease_expires_at = clock_timestamp() + INTERVAL '120 seconds', "
                            + "execution_deadline_at = clock_timestamp() + INTERVAL '120 seconds' WHERE id = ?",
                    runId);
            ctx.openAiServer().enqueue(ResponseSpec.text("已按 Q1、Q2 完成写入与读取。"));
            executor.execute(ctx.runMapper().selectById(runId), false);

            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById(runId).getStatus());
            assertTrue(bridge.executedCallIds.contains("tc_main_report"));
            assertTrue(bridge.executedCallIds.contains("tc_main_read"));
            assertFalse(bridge.executedCallIds.contains("tc_main_ask"));
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId(runId, "ses_1", "tc_main_report").getStatus());
            assertEquals(
                    1L,
                    ctx.runEventMapper().listAfterSequence(runId, "ses_1", 0L, 50).stream()
                            .filter(e -> e.getType() == RunEventType.RUN_WAITING_FOR_USER_ACTION)
                            .count());
        });
    }

    @Test
    void subagentMixedRoundSupportsDuplicateRejectionDeferredToolAndApprovalFirst() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg("sub_uinput_mixed", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            seedParentWaiting(ctx, "call_sub_mix");
            seedParentAndSubRun(ctx, profile, "sub_dup", "call_sub_mix", 1L);

            FlexibleToolBridge bridge = defaultUserInputBridge();
            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(
                            new ToolCallSpec("tc_ask_1", "request_user_input", "{\"question\":\"问题1\"}"),
                            new ToolCallSpec("tc_ask_2", "request_user_input", "{\"question\":\"问题2\"}"),
                            new ToolCallSpec("tc_read_1", "knowledge_search", "{\"query\":\"x\"}")),
                    10, 10));

            RunExecutor executor = buildExecutor(ctx, bridge);
            executor.execute(ctx.runMapper().selectById("sub_dup"), false);

            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById("sub_dup").getStatus());
            RunToolCallEntity dupCall = ctx.runToolCallMapper().selectByRunAndCallId("sub_dup", "ses_1", "tc_ask_2");
            assertEquals(RunToolCallStatus.FAILED, dupCall.getStatus());
            assertEquals("single_user_input_per_round", dupCall.getErrorCode());
            RunToolCallEntity deferredRead = ctx.runToolCallMapper().selectByRunAndCallId("sub_dup", "ses_1", "tc_read_1");
            assertEquals(RunToolCallStatus.APPROVED, deferredRead.getStatus());

            RunInputRequestEntity req = ctx.runInputRequestMapper().selectPendingByRunId("sub_dup");
            ctx.runService().submitInteractions(
                    "ses_1", "usr_1", "sub_dup",
                    new RunInteractionsSubmitRequest(
                            "req_ans_dup",
                            List.of(),
                            List.of(new UserInputAnswerItem(req.getId(), "答案1"))));
            ctx.jdbc().update(
                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1', execution_epoch = 2, "
                            + "lease_expires_at = clock_timestamp() + INTERVAL '120 seconds', "
                            + "execution_deadline_at = clock_timestamp() + INTERVAL '120 seconds' WHERE id = 'sub_dup'");
            ctx.openAiServer().enqueue(ResponseSpec.text("完成"));
            executor.execute(ctx.runMapper().selectById("sub_dup"), false);

            assertTrue(bridge.executedCallIds.contains("tc_read_1"));
            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("sub_dup").getStatus());

            // 混合批次：同轮同时包含待审批工具 + request_user_input + 普通工具，一次性挂起与单次批量提交
            seedParentAndSubRun(ctx, profile, "sub_apv", "call_sub_mix", 1L);
            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(
                            new ToolCallSpec("tc_apv_1", "write_report", "{}"),
                            new ToolCallSpec("tc_apv_ask", "request_user_input", "{\"question\":\"审批后确认\"}"),
                            new ToolCallSpec("tc_apv_read", "knowledge_search", "{\"query\":\"y\"}")),
                    10, 10));
            executor.execute(ctx.runMapper().selectById("sub_apv"), false);

            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById("sub_apv").getStatus());
            assertEquals(
                    RunToolCallStatus.PENDING_APPROVAL,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_apv", "ses_1", "tc_apv_1").getStatus());
            assertEquals(
                    RunToolCallStatus.EXECUTING,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_apv", "ses_1", "tc_apv_ask").getStatus());
            assertEquals(
                    RunToolCallStatus.APPROVED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_apv", "ses_1", "tc_apv_read").getStatus());
            RunInputRequestEntity mixedInputReq = ctx.runInputRequestMapper().selectPendingByRunId("sub_apv");
            assertNotNull(mixedInputReq);
            assertEquals(RunInputRequestStatus.PENDING, mixedInputReq.getStatus());

            List<RunEventEntity> suspendEvents = ctx.runEventMapper().listAfterSequence("sub_apv", "ses_1", 0L, 20);
            long waitingEventCount = suspendEvents.stream()
                    .filter(e -> e.getType() == RunEventType.RUN_WAITING_FOR_USER_ACTION)
                    .count();
            assertEquals(1L, waitingEventCount);

            // 父 Run 投影同时透出该子 Run 的审批与输入待处理项
            RunResponse subApi = ctx.runService().getRun("ses_1", "usr_1", "sub_apv");
            assertEquals(2, subApi.pendingInteractions().size());
            assertTrue(subApi.pendingInteractions().stream()
                    .anyMatch(item -> item.type() == PendingInteractionType.TOOL_APPROVAL
                            && "tc_apv_1".equals(item.id())));
            assertTrue(subApi.pendingInteractions().stream()
                    .anyMatch(item -> item.type() == PendingInteractionType.USER_INPUT
                            && mixedInputReq.getId().equals(item.id())));
            RunResponse parentMixApi = ctx.runService().getRun("ses_1", "usr_1", "run_parent");
            assertTrue(parentMixApi.subagentTasks().stream()
                    .anyMatch(t -> "sub_apv".equals(t.subRunId()) && t.pendingInteractions().size() == 2));

            // 完整性校验：缺少输入项时返回 400 且状态保持 WAITING_FOR_USER_ACTION
            DomainException incompleteEx = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInteractions(
                            "ses_1", "usr_1", "sub_apv",
                            new RunInteractionsSubmitRequest(
                                    "req_mix_incomplete",
                                    List.of(new ToolApprovalDecisionItem("tc_apv_1", ApprovalDecision.APPROVE, null)),
                                    List.of())));
            assertEquals(HttpStatus.BAD_REQUEST, incompleteEx.getStatus());
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById("sub_apv").getStatus());

            // 单次批量提交全部决策与输入应答
            RunInteractionsSubmitRequest fullSubmit = new RunInteractionsSubmitRequest(
                    "req_mix_full",
                    List.of(new ToolApprovalDecisionItem("tc_apv_1", ApprovalDecision.APPROVE, null)),
                    List.of(new UserInputAnswerItem(mixedInputReq.getId(), "确认执行")));
            RunResponse submitted = ctx.runService().submitInteractions("ses_1", "usr_1", "sub_apv", fullSubmit);
            assertEquals(RunStatus.QUEUED, submitted.status());
            assertFalse(submitted.replayed());

            // 重复 request_id 幂等重放
            RunResponse replayed = ctx.runService().submitInteractions("ses_1", "usr_1", "sub_apv", fullSubmit);
            assertTrue(replayed.replayed());
            assertEquals(RunStatus.QUEUED, replayed.status());

            // 恢复执行：PREPARE 直接执行已审批工具与普通工具，不再二次挂起 WAITING_FOR_INPUT
            ctx.jdbc().update(
                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1', execution_epoch = 2, "
                            + "lease_expires_at = clock_timestamp() + INTERVAL '120 seconds', "
                            + "execution_deadline_at = clock_timestamp() + INTERVAL '120 seconds' WHERE id = 'sub_apv'");
            ctx.openAiServer().enqueue(ResponseSpec.text("混合批次全部执行完毕"));
            executor.execute(ctx.runMapper().selectById("sub_apv"), false);

            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("sub_apv").getStatus());
            assertTrue(bridge.executedCallIds.contains("tc_apv_1"));
            assertTrue(bridge.executedCallIds.contains("tc_apv_read"));
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_apv", "ses_1", "tc_apv_ask").getStatus());
        });
    }

    @Test
    void pureApprovalBatchSuspendsOnceAndExecutesApprovedToolsOnPrepare() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg("sub_approval_batch", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            seedParentWaiting(ctx, "call_sub_approval_batch");
            seedParentAndSubRun(ctx, profile, "sub_approval_batch", "call_sub_approval_batch", 1L);

            FlexibleToolBridge bridge = defaultUserInputBridge();
            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(
                            new ToolCallSpec("tc_appr_1", "write_report", "{\"title\":\"周报\"}"),
                            new ToolCallSpec("tc_appr_2", "write_report", "{\"title\":\"月报\"}"),
                            new ToolCallSpec("tc_normal_1", "knowledge_search", "{\"query\":\"制度\"}")),
                    10, 10));

            RunExecutor executor = buildExecutor(ctx, bridge);
            executor.execute(ctx.runMapper().selectById("sub_approval_batch"), false);

            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById("sub_approval_batch").getStatus());
            assertEquals(
                    RunToolCallStatus.PENDING_APPROVAL,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_appr_1").getStatus());
            assertEquals(
                    RunToolCallStatus.PENDING_APPROVAL,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_appr_2").getStatus());
            assertEquals(
                    RunToolCallStatus.APPROVED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_normal_1").getStatus());
            assertTrue(ctx.runInputRequestMapper().listPendingByRunId("sub_approval_batch").isEmpty());
            assertTrue(bridge.executedCallIds.isEmpty());

            List<RunEventEntity> suspendEvents =
                    ctx.runEventMapper().listAfterSequence("sub_approval_batch", "ses_1", 0L, 50);
            assertEquals(
                    1L,
                    suspendEvents.stream()
                            .filter(e -> e.getType() == RunEventType.RUN_WAITING_FOR_USER_ACTION)
                            .count());
            RunResponse waitingApi = ctx.runService().getRun("ses_1", "usr_1", "sub_approval_batch");
            assertEquals(2, waitingApi.pendingInteractions().size());
            assertTrue(waitingApi.pendingInteractions().stream()
                    .allMatch(item -> item.type() == PendingInteractionType.TOOL_APPROVAL));

            // 完整性校验：缺少任一审批项时整批拒绝，Run 与工具调用保持等待态
            DomainException incompleteEx = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInteractions(
                            "ses_1", "usr_1", "sub_approval_batch",
                            new RunInteractionsSubmitRequest(
                                    "req_pure_incomplete",
                                    List.of(new ToolApprovalDecisionItem("tc_appr_1", ApprovalDecision.APPROVE, null)),
                                    List.of())));
            assertEquals(HttpStatus.BAD_REQUEST, incompleteEx.getStatus());
            assertEquals("run_interactions_batch_mismatch", incompleteEx.getCode());
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById("sub_approval_batch").getStatus());
            assertEquals(
                    RunToolCallStatus.PENDING_APPROVAL,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_appr_1").getStatus());

            RunInteractionsSubmitRequest fullSubmit = new RunInteractionsSubmitRequest(
                    "req_pure_full",
                    List.of(
                            new ToolApprovalDecisionItem("tc_appr_1", ApprovalDecision.APPROVE, null),
                            new ToolApprovalDecisionItem("tc_appr_2", ApprovalDecision.APPROVE, null)),
                    List.of());
            RunResponse submitted = ctx.runService().submitInteractions(
                    "ses_1", "usr_1", "sub_approval_batch", fullSubmit);
            assertEquals(RunStatus.QUEUED, submitted.status());
            assertFalse(submitted.replayed());
            assertTrue(submitted.pendingInteractions().isEmpty());
            assertTrue(bridge.executedCallIds.isEmpty());
            RunResponse replayed =
                    ctx.runService().submitInteractions("ses_1", "usr_1", "sub_approval_batch", fullSubmit);
            assertTrue(replayed.replayed());
            assertEquals(RunStatus.QUEUED, replayed.status());

            ctx.jdbc().update(
                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1', execution_epoch = 2, "
                            + "lease_expires_at = clock_timestamp() + INTERVAL '120 seconds', "
                            + "execution_deadline_at = clock_timestamp() + INTERVAL '120 seconds' "
                            + "WHERE id = 'sub_approval_batch'");
            ctx.openAiServer().enqueue(ResponseSpec.text("纯审批批次执行完毕"));
            executor.execute(ctx.runMapper().selectById("sub_approval_batch"), false);

            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("sub_approval_batch").getStatus());
            assertTrue(bridge.executedCallIds.contains("tc_appr_1"));
            assertTrue(bridge.executedCallIds.contains("tc_appr_2"));
            assertTrue(bridge.executedCallIds.contains("tc_normal_1"));
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_appr_1").getStatus());
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_approval_batch", "ses_1", "tc_appr_2").getStatus());
            List<RunEventEntity> finalEvents =
                    ctx.runEventMapper().listAfterSequence("sub_approval_batch", "ses_1", 0L, 100);
            assertEquals(
                    1L,
                    finalEvents.stream()
                            .filter(e -> e.getType() == RunEventType.RUN_WAITING_FOR_USER_ACTION)
                            .count());
            assertEquals(
                    2L,
                    finalEvents.stream()
                            .filter(e -> e.getType() == RunEventType.TOOL_APPROVAL_DECIDED)
                            .count());
            assertEquals(
                    1L,
                    finalEvents.stream()
                            .filter(e -> e.getType() == RunEventType.RUN_QUEUED)
                            .count());
        });
    }

    @Test
    void directCancelAndParentCascadeCancelCloseWaitingUserInput() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg("sub_uinput_cancel", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            seedParentWaiting(ctx, "call_sub_c1");
            seedParentAndSubRun(ctx, profile, "sub_direct", "call_sub_c1", 1L);
            seedParentAndSubRun(ctx, profile, "sub_cascade", "call_sub_c2", 1L);

            RunExecutor executor = buildExecutor(ctx, defaultUserInputBridge());

            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(new ToolCallSpec("tc_c_direct", "request_user_input", "{\"question\":\"Q1\"}")),
                    10, 10));
            executor.execute(ctx.runMapper().selectById("sub_direct"), false);
            RunInputRequestEntity directReq = ctx.runInputRequestMapper().selectPendingByRunId("sub_direct");
            assertNotNull(directReq);

            ctx.runService().cancelRun("ses_1", "usr_1", "sub_direct");
            assertEquals(
                    RunInputRequestStatus.CLOSED,
                    ctx.runInputRequestMapper().selectById(directReq.getId()).getStatus());
            assertEquals(
                    RunToolCallStatus.CANCELLED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_direct", "ses_1", "tc_c_direct").getStatus());

            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(new ToolCallSpec("tc_c_cascade", "request_user_input", "{\"question\":\"Q2\"}")),
                    10, 10));
            executor.execute(ctx.runMapper().selectById("sub_cascade"), false);
            RunInputRequestEntity cascadeReq = ctx.runInputRequestMapper().selectPendingByRunId("sub_cascade");
            assertNotNull(cascadeReq);

            ctx.subagentRunCoordinator().cascadeCancelChildren(ctx.runMapper().selectById("run_parent"), NOW.plusSeconds(10));
            assertEquals(
                    RunInputRequestStatus.CLOSED,
                    ctx.runInputRequestMapper().selectById(cascadeReq.getId()).getStatus());
            assertEquals(
                    RunToolCallStatus.CANCELLED,
                    ctx.runToolCallMapper().selectByRunAndCallId("sub_cascade", "ses_1", "tc_c_cascade").getStatus());
        });
    }

    @Test
    void fullParentToSubagentUserInputRoundTripViaWorkerClaim() throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis("sub_uinput_full_e2e", ctx -> {
            AuthContext admin = RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
            RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_1", "usr_1", "端到端测试会话", NOW);
            ModelProfileResponse profile = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

            SubagentEntity subagent = new SubagentEntity();
            subagent.setId("subagent_analyst");
            subagent.setSlug("analyst");
            subagent.setName("分析助手");
            subagent.setDescription("负责部门分析");
            subagent.setSystemPrompt("你是专业分析助手");
            subagent.setModelProfileId(profile.id());
            subagent.setAllowedToolIds(List.of());
            subagent.setVisibilityScope(VisibilityScope.COMPANY);
            subagent.setEnabled(true);
            subagent.setMaxLlmRequests(6);
            subagent.setTimeoutSeconds(90);
            subagent.setVersion(1);
            subagent.setCreatedBy("usr_admin");
            subagent.setCreatedAt(NOW);
            subagent.setUpdatedAt(NOW);
            ctx.subagentMapper().insert(subagent);

            FlexibleToolBridge bridge = new FlexibleToolBridge((run, tc) -> {
                if (SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(tc.toolName())) {
                    return ToolExecutionBridge.PreparedToolCall.ready(
                            SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                            SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                            "builtin", false, false,
                            ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                            Map.of("subagent_slug", "analyst", "task", "分析目标部门"),
                            null,
                            (c, t) -> ToolExecutionBridge.ToolExecutionResult.error(
                                    "subagent_async_dispatch_required", "must dispatch async"));
                }
                if (BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME.equals(tc.toolName())) {
                    return ToolExecutionBridge.PreparedToolCall.ready(
                            BuiltinToolIds.REQUEST_USER_INPUT_FUNCTION_NAME,
                            BuiltinToolIds.REQUEST_USER_INPUT_TOOL_ID,
                            "builtin", false, false,
                            ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                            Map.of(
                                    "question", "请选择分析周期",
                                    "options", List.of("Q1", "Q2"),
                                    "allow_multiple", true),
                            null,
                            (c, t) -> ToolExecutionBridge.ToolExecutionResult.error(
                                    "user_input_suspend_required", "must suspend"));
                }
                return ToolExecutionBridge.PreparedToolCall.ready(
                        tc.toolName(), "builtin_" + tc.toolName(), "builtin", false, false,
                        ToolExecutionBridge.ToolInterceptTarget.BUILTIN, Map.of(), null,
                        (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
            });
            RunExecutor executor = buildExecutor(ctx, bridge);

            // 1. 创建主 Run 并通过队列抢占执行，派发子任务后挂起为 WAITING_FOR_SUBAGENTS
            RunResponse createdParent = ctx.runService().createRun(
                    "ses_1", "usr_1", "auth_1",
                    new RunSubmitRequest("req_create_1", "请帮我分析目标部门", List.of(), List.of(), null, profile.id()));
            String parentRunId = createdParent.id();
            ctx.trackRunRedisKeys(parentRunId);

            RunEntity claimedParent1 = ctx.runMapper().claimNextQueuedRun("wrk_1", 30, 120);
            assertNotNull(claimedParent1);
            assertEquals(parentRunId, claimedParent1.getId());
            long parentCutoff = claimedParent1.getContextCutoffSequence();

            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(new ToolCallSpec(
                            "tc_dispatch_1",
                            "dispatch_subagents",
                            "{\"subagent_slug\":\"analyst\",\"task\":\"分析目标部门\"}")),
                    10, 10));
            executor.execute(claimedParent1, false);
            assertEquals(RunStatus.WAITING_FOR_SUBAGENTS, ctx.runMapper().selectById(parentRunId).getStatus());

            // 2. 抢占子 Run，发起 request_user_input 后挂起为 WAITING_FOR_INPUT
            RunEntity claimedSub1 = ctx.runMapper().claimNextQueuedRun("wrk_1", 30, 120);
            assertNotNull(claimedSub1);
            assertTrue(claimedSub1.isSubagent());
            String subRunId = claimedSub1.getId();
            ctx.trackRunRedisKeys(subRunId);
            assertEquals(parentCutoff, claimedSub1.getContextCutoffSequence());

            ctx.openAiServer().enqueue(ResponseSpec.toolCalls(
                    List.of(), List.of(),
                    List.of(new ToolCallSpec(
                            "tc_ask_e2e",
                            "request_user_input",
                            "{\"question\":\"请选择分析周期\",\"options\":[\"Q1\",\"Q2\"],\"allow_multiple\":true}")),
                    10, 10));
            executor.execute(claimedSub1, false);
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, ctx.runMapper().selectById(subRunId).getStatus());

            // 3. 通过 RunService.getRun 校验父 Run 投影与主对话隔离
            RunResponse parentApi = ctx.runService().getRun("ses_1", "usr_1", parentRunId);
            assertEquals(1, parentApi.pendingSubagentInputs().size());
            PendingSubagentInputResponse pending = parentApi.pendingSubagentInputs().get(0);
            assertEquals("请选择分析周期", pending.questionText());
            assertEquals(List.of("Q1", "Q2"), pending.options());
            assertTrue(pending.allowMultiple());

            List<ConversationMessageEntity> mainDuringWait = ctx.conversationMessageMapper()
                    .listMainRunMessages("ses_1", null, 50);
            assertEquals(1, mainDuringWait.size());
            assertEquals("user", mainDuringWait.get(0).getRole().value());

            // 4. 提交用户回答：验证工具闭合、子 Run 不覆盖 context_cutoff_sequence 且重新入队
            ctx.runService().submitInteractions(
                    "ses_1", "usr_1", subRunId,
                    new RunInteractionsSubmitRequest(
                            "req_ans_e2e",
                            List.of(),
                            List.of(new UserInputAnswerItem(pending.inputRequestId(), "Q1、Q2"))));
            RunEntity subQueued = ctx.runMapper().selectById(subRunId);
            assertEquals(RunStatus.QUEUED, subQueued.getStatus());
            assertEquals(parentCutoff, subQueued.getContextCutoffSequence());
            assertEquals(
                    RunToolCallStatus.COMPLETED,
                    ctx.runToolCallMapper().selectByRunAndCallId(subRunId, "ses_1", "tc_ask_e2e").getStatus());

            // 5. 再次通过 claimNextQueuedRun 抢占恢复子 Run：验证超时重置与快照增量恢复
            RunEntity claimedSub2 = ctx.runMapper().claimNextQueuedRun("wrk_1", 30, 300);
            assertNotNull(claimedSub2);
            assertEquals(subRunId, claimedSub2.getId());
            assertEquals(claimedSub2.getExecutionStartedAt().plusSeconds(90), claimedSub2.getExecutionDeadlineAt());

            ctx.openAiServer().enqueue(ResponseSpec.text("子智能体已完成 Q1、Q2 部门分析。"));
            executor.execute(claimedSub2, false);
            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById(subRunId).getStatus());
            assertEquals(RunStatus.QUEUED, ctx.runMapper().selectById(parentRunId).getStatus());

            JsonNode subResumeReq = ctx.objectMapper().readTree(ctx.openAiServer().lastRequestBody());
            JsonNode subMsgs = subResumeReq.path("messages");
            int askIdx = -1;
            int toolIdx = -1;
            for (int i = 0; i < subMsgs.size(); i++) {
                JsonNode m = subMsgs.get(i);
                if ("assistant".equals(m.path("role").asText()) && m.path("tool_calls").size() > 0) {
                    askIdx = i;
                }
                if ("tool".equals(m.path("role").asText()) && "tc_ask_e2e".equals(m.path("tool_call_id").asText())) {
                    toolIdx = i;
                }
            }
            assertTrue(askIdx >= 0);
            assertEquals(askIdx + 1, toolIdx);

            // 6. 抢占恢复父 Run，产出最终回复并校验主对话仅包含用户提问与父 Run 最终回复
            RunEntity claimedParent2 = ctx.runMapper().claimNextQueuedRun("wrk_1", 30, 300);
            assertNotNull(claimedParent2);
            assertEquals(parentRunId, claimedParent2.getId());

            ctx.openAiServer().enqueue(ResponseSpec.text("最终报告：已完成 Q1、Q2 部门分析。"));
            executor.execute(claimedParent2, false);
            assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById(parentRunId).getStatus());

            List<ConversationMessageEntity> mainAfterDone = ctx.conversationMessageMapper()
                    .listMainRunMessages("ses_1", null, 50);
            assertEquals(2, mainAfterDone.size());
        });
    }
}
