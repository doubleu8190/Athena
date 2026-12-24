package com.athena.run.worker;


import com.athena.common.execution.ExecutionStopReason;
import com.athena.config.TestProperties;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.access.enums.VisibilityScope;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.ToolProperties;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.entity.ExecutionMessageEntity;
import com.athena.message.enums.ExecutionMessageRole;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ResponseSpec;
import com.athena.run.RunIntegrationTestSupport.LocalStreamingOpenAiServer.ToolCallSpec;
import com.athena.run.RunIntegrationTestSupport.RunContext;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunEventEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunEventType;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels;
import com.athena.run.model.RunSnapshotModels.RunUsage;
import com.athena.run.service.RunStreamProtocol;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels;
import com.athena.tool.runtime.RetrievalOptions;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RunExecutorTest {

    private static final Instant NOW = RunIntegrationTestSupport.DEFAULT_NOW;

    private static final class TestToolExecutionBridge implements ToolExecutionBridge {
        private List<Map<String, Object>> tools = List.of();
        private BiFunction<ToolRunView, ToolExecutionContext, PreparedToolCall> prepareFn =
                (run, ctx) ->
                        PreparedToolCall.ready(
                                ctx.toolName(),
                                "builtin_" + ctx.toolName(),
                                "builtin",
                                false,
                                false,
                                ToolInterceptTarget.BUILTIN,
                                Map.of(),
                                null,
                                (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
        private BiFunction<PreparedToolCall, ToolExecutionContext, ToolExecutionResult>
                execPreparedFn =
                        (prep, ctx) ->
                                ToolExecutionResult.ok(
                                        "ok:" + ctx.protocolToolCallId(),
                                        Map.of("status", "ok", "truncated", false));
        private BiFunction<ToolRunView, ToolExecutionContext, ToolExecutionResult> execFn =
                (run, ctx) ->
                        ToolExecutionResult.ok(
                                "ok:" + ctx.protocolToolCallId(),
                                Map.of("status", "ok", "truncated", false));
        final List<ToolExecutionContext> executedContexts = new CopyOnWriteArrayList<>();

        @Override
        public List<Map<String, Object>> listToolsForRun(ToolRunView run, ToolOptions options) {
            return tools;
        }

        @Override
        public PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context) {
            return prepareFn.apply(run, context);
        }

        @Override
        public ToolExecutionResult executePreparedToolCall(
                PreparedToolCall prepared, ToolExecutionContext executionContext) {
            executedContexts.add(executionContext);
            return execPreparedFn.apply(prepared, executionContext);
        }

        @Override
        public ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context) {
            executedContexts.add(context);
            return execFn.apply(run, context);
        }
    }

    private static RunExecutor buildExecutor(
            RunContext ctx, ToolExecutionBridge bridge, int toolConcurrency) {
        return buildExecutor(ctx, bridge, toolConcurrency, new RunExecutionControlRegistry());
    }

    private static RunExecutor buildExecutor(
            RunContext ctx,
            ToolExecutionBridge bridge,
            int toolConcurrency,
            RunExecutionControlRegistry controlRegistry) {
        RunWorkerProperties workerProps =
                TestProperties.runWorker()
                        .cancelPollSeconds(0.1)
                        .toolConcurrency(toolConcurrency)
                        .build();
        ToolRoundCoordinator toolRoundCoordinator =
                new ToolRoundCoordinator(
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

    private static RunEntity seedRunningRun(
            RunContext ctx,
            String runId,
            String sessionId,
            String ownerId,
            String modelProfileId,
            long epoch) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(),
                ctx.jdbc(),
                runId,
                sessionId,
                ownerId,
                RunStatus.RUNNING,
                0,
                null,
                "wrk_1",
                epoch,
                NOW.plusSeconds(120),
                NOW);
        ctx.jdbc()
                .update(
                        "UPDATE runs SET model_profile_id = ?, main_prompt_version_id = ?,"
                                + " context_cutoff_sequence = 1"
                                + " WHERE id = ?",
                        modelProfileId,
                        "sysprompt_main_initial",
                        runId);
        ctx.jdbc()
                .update(
                        "UPDATE sessions SET last_message_sequence = 1 WHERE id = ?", sessionId);
        RunEntity run = ctx.runMapper().selectById(runId);
        ctx.snapshotService().hydrate(run);
        return run;
    }

    private static RunEntity seedRunningSubagentRun(
            RunContext ctx,
            String runId,
            String parentRunId,
            String sessionId,
            String ownerId,
            String modelProfileId,
            long epoch) {
        RunIntegrationTestSupport.seedRun(
                ctx.transactionTemplate(),
                ctx.jdbc(),
                runId,
                sessionId,
                ownerId,
                RunStatus.RUNNING,
                1,
                parentRunId,
                "wrk_1",
                epoch,
                NOW.plusSeconds(120),
                NOW);
        ctx.jdbc()
                .update(
                        "UPDATE runs SET model_profile_id = ?, subagent_slug = ?, subagent_name = ?"
                                + " WHERE id = ?",
                        modelProfileId,
                        "research_helper",
                        "研究助手",
                        runId);
        RunIntegrationTestSupport.seedExecutionMessage(
                ctx.jdbc(),
                "emsg_user_" + runId,
                sessionId,
                runId,
                1L,
                "user",
                "[{\"type\":\"text\",\"text\":\"执行研究任务\"}]",
                NOW);
        RunEntity run = ctx.runMapper().selectById(runId);
        ctx.snapshotService().hydrate(run);
        return run;
    }

    private static void seedSubagent(RunContext ctx, String id, String slug, String name) {
        SubagentEntity sa = new SubagentEntity();
        sa.setId(id);
        sa.setSlug(slug);
        sa.setName(name);
        sa.setDescription("desc " + slug);
        sa.setSystemPrompt("你是专业助手 " + name);
        sa.setVisibilityScope(VisibilityScope.COMPANY);
        sa.setAllowedToolIds(List.of("builtin_knowledge_search"));
        sa.setEnabled(true);
        sa.setVersion(1);
        sa.setCreatedBy("usr_admin");
        sa.setCreatedAt(NOW);
        sa.setUpdatedAt(NOW);
        ctx.subagentMapper().insert(sa);
    }

    @Test
    void approvalResumeExtractsRealArgumentsAndLoadsExecutionMessages() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_appresume",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_call",
                            "ses_1",
                            "run_1",
                            1L,
                            "assistant",
                            "[{\"type\":\"tool_calls\",\"tool_calls\":[{\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"kb_search\",\"arguments\":\"{\\\"query\\\":\\\"athena\\\"}\"}}]}]",
                            NOW);
                    RunToolCallEntity approvedCall = new RunToolCallEntity();
                    approvedCall.setId("rtc_1");
                    approvedCall.setRunId("run_1");
                    approvedCall.setSessionId("ses_1");
                    approvedCall.setProtocolToolCallId("call_abc");
                    approvedCall.setOrdinal(1L);
                    approvedCall.setToolId("builtin_kb_search");
                    approvedCall.setToolKind(ToolKind.BUILTIN);
                    approvedCall.setFunctionName("kb_search");
                    approvedCall.setExecutionEpoch(1L);
                    approvedCall.setCallMessageId("emsg_call");
                    approvedCall.setStatus(RunToolCallStatus.APPROVED);
                    approvedCall.setRequiresApproval(true);
                    approvedCall.setRoundNo(0L);
                    ctx.runToolCallMapper().insert(approvedCall);

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.execFn =
                            (r, c) ->
                                    ToolExecutionBridge.ToolExecutionResult.ok(
                                            "检索到 3 条结果",
                                            Map.of("status", "completed", "truncated", false));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            List.of("根据检索结果，Athena 是企业级智能体平台。"), 20, 15));

                    buildExecutor(ctx, bridge, 1).execute(run, false);

                    assertEquals(1, bridge.executedContexts.size());
                    assertEquals(
                            "{\"query\":\"athena\"}",
                            bridge.executedContexts.get(0).argumentsJson());
                    assertEquals("call_abc", bridge.executedContexts.get(0).protocolToolCallId());
                    assertEquals("rtc_1", bridge.executedContexts.get(0).toolCallRecordId());

                    JsonNode sentReq = ctx.objectMapper().readTree(ctx.openAiServer().lastRequestBody());
                    String sentJson = sentReq.toString();
                    assertTrue(sentJson.contains("call_abc"));
                    assertTrue(sentJson.contains("检索到 3 条结果"));

                    RunEntity done = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.COMPLETED, done.getStatus());
                    assertNotNull(done.getResponseMessageId());
                    List<RunEventEntity> events =
                            ctx.runEventMapper().listAfterSequence("run_1", "ses_1", 0L, 20);
                    assertTrue(
                            events.stream()
                                    .anyMatch(e -> e.getType() == RunEventType.RUN_COMPLETED));
                });
    }

    @Test
    void abortsWithoutOverwritingStateWhenLeaseLostBeforeLlm() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_leaselost",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    // 模拟另一个 worker 接管了租约
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET worker_id = 'wrk_other', execution_epoch = 3"
                                            + " WHERE id = 'run_1'");

                    buildExecutor(ctx, new TestToolExecutionBridge(), 1).execute(run, false);

                    assertEquals(0, ctx.openAiServer().requestCount());
                    assertEquals(RunStatus.RUNNING, ctx.runMapper().selectById("run_1").getStatus());
                    assertEquals("wrk_other", ctx.runMapper().selectById("run_1").getWorkerId());
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void streamRegistrationControlsDeltasAndKeepsTheExecutionEpoch(boolean streamAllowed)
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_exec_stream_" + streamAllowed,
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);
                    ctx.trackRunRedisKeys("run_1");
                    if (streamAllowed) {
                        assertTrue(ctx.epochRegistry().register("run_1", "wrk_1", 2L));
                    }

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.reasoningAndText(
                                            List.of("推理"), List.of("正文"), 5, 5));

                    buildExecutor(ctx, new TestToolExecutionBridge(), 4)
                            .execute(run, streamAllowed);

                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("run_1").getStatus());
                    var records =
                            ctx.redis()
                                    .opsForStream()
                                    .range(
                                            RunStreamProtocol.streamKey("run_1"),
                                            org.springframework.data.domain.Range.unbounded());
                    long deltaCount =
                            records == null
                                    ? 0L
                                    : records.stream()
                                            .filter(
                                                    r -> {
                                                        Object kind = r.getValue().get("kind");
                                                        return "text_delta".equals(kind)
                                                                || "reasoning_delta".equals(kind);
                                                    })
                                            .count();
                    if (streamAllowed) {
                        assertTrue(deltaCount >= 2L);
                    } else {
                        assertEquals(0L, deltaCount);
                    }
                    assertEquals(1, ctx.reasoningService().listRounds("ses_1", "usr_1", "run_1", 0, 10).items().size());
                });
    }

    @Test
    void persistsResolvedMcpToolIdAndKindWhenApprovalRequiredAndHandlesValidationFailure()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_approval",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.prepareFn =
                            (r, c) -> {
                                if ("tc_bad".equals(c.protocolToolCallId())) {
                                    return ToolExecutionBridge.PreparedToolCall.failed(
                                            "mcp_tool_99",
                                            "mcp",
                                            true,
                                            ToolExecutionBridge.ToolExecutionResult.error(
                                                    "tool_arguments_invalid", "缺少必填参数 \"title\""));
                                }
                                return ToolExecutionBridge.PreparedToolCall.ready(
                                        "mcp_tool_99",
                                        "mcp_tool_99",
                                        "mcp",
                                        true,
                                        false,
                                        ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                        Map.of(),
                                        Map.of("can_approve", true),
                                        (ec, t) -> null);
                            };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "tc_bad", "crm__create_ticket", "{}"),
                                                    new ToolCallSpec(
                                                            "tc_good",
                                                            "crm__create_ticket",
                                                            "{\"title\":\"网络故障\"}")),
                                            10,
                                            5));

                    buildExecutor(ctx, bridge, 1).execute(run, false);

                    assertEquals(
                            RunStatus.WAITING_FOR_APPROVAL,
                            ctx.runMapper().selectById("run_1").getStatus());
                    List<RunToolCallEntity> calls =
                            ctx.runToolCallMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<RunToolCallEntity>()
                                                    .eq(RunToolCallEntity::getRunId, "run_1")
                                                    .orderByAsc(RunToolCallEntity::getOrdinal));
                    assertEquals(2, calls.size());
                    assertEquals("tc_bad", calls.get(0).getProtocolToolCallId());
                    assertEquals(RunToolCallStatus.FAILED, calls.get(0).getStatus());
                    assertEquals("tool_arguments_invalid", calls.get(0).getErrorCode());

                    assertEquals("tc_good", calls.get(1).getProtocolToolCallId());
                    assertEquals("mcp_tool_99", calls.get(1).getToolId());
                    assertEquals(ToolKind.MCP, calls.get(1).getToolKind());
                    assertEquals(RunToolCallStatus.PENDING_APPROVAL, calls.get(1).getStatus());
                    assertEquals(Map.of("can_approve", true), calls.get(1).getSafeSkillProjection());
                });
    }

    @Test
    void mainRunDispatchesMultipleSubagentsAsynchronouslyAndSuspendsImmediately() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_subdispatch",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);
                    seedSubagent(ctx, "sa_1", "analyst", "分析助手");
                    seedSubagent(ctx, "sa_2", "reviewer", "评审助手");

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.prepareFn =
                            (r, c) ->
                                    ToolExecutionBridge.PreparedToolCall.ready(
                                            "dispatch_subagents",
                                            SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                            "builtin",
                                            false,
                                            false,
                                            ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                            Map.of(),
                                            null,
                                            (ec, t) -> null);

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c1",
                                                            "dispatch_subagents",
                                                            "{\"subagent_slug\":\"analyst\",\"task\":\"查"
                                                                    + " 2024\"}"),
                                                    new ToolCallSpec(
                                                            "c2",
                                                            "dispatch_subagents",
                                                            "{\"subagent_slug\":\"reviewer\",\"task\":\"查"
                                                                    + " 2025\"}")),
                                            100,
                                            40));

                    buildExecutor(ctx, bridge, 2).execute(run, false);

                    RunEntity suspended = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.WAITING_FOR_SUBAGENTS, suspended.getStatus());
                    assertEquals(100L, suspended.getUsage().inputTokens());
                    assertEquals(40L, suspended.getUsage().outputTokens());
                    assertEquals(2L, ctx.runMapper().countByParentRunId("run_1"));
                });
    }

    @Test
    void subagentRunIsolatesConversationMessagesAndNotifiesTerminalOnCompletion() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_subrun",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");

                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "run_parent",
                            "ses_1",
                            "usr_1",
                            RunStatus.WAITING_FOR_SUBAGENTS,
                            NOW);
                    RunIntegrationTestSupport.seedRun(
                            ctx.transactionTemplate(),
                            ctx.jdbc(),
                            "sub_1",
                            "ses_1",
                            "usr_1",
                            RunStatus.RUNNING,
                            1,
                            "run_parent",
                            "wrk_1",
                            2L,
                            NOW.plusSeconds(120),
                            NOW);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET model_profile_id = ?, main_prompt_version_id ="
                                            + " ?,"
                                            + " parent_protocol_tool_call_id = 'call_sub_1',"
                                            + " subagent_slug = 'analyst', subagent_name = '分析助手'"
                                            + " WHERE id = 'sub_1'",
                                    profile.id(),
                                    "sysprompt_main_initial");
                    RunEntity subSnap = ctx.runMapper().selectById("sub_1");
                    subSnap.setModelSnapshot(
                            new com.athena.llm.model.LlmModels.ModelSnapshot(
                                    profile.id(),
                                    "llmprov_seed",
                                    "openai_compatible",
                                    com.athena.llm.enums.LlmProtocol.CHAT_COMPLETIONS,
                                    "M1",
                                    "gpt-4o-mini",
                                    "General",
                                    true,
                                    1,
                                    128000,
                                    com.athena.llm.enums.TokenizerEncoding.O200K_BASE,
                                    true,
                                    true,
                                    false,
                                    4096,
                                    120,
                                    300,
                                    4,
                                    null));
                    subSnap.setSubagentSystemPrompt("你是专业分析助手");
                    ctx.snapshotService().saveSnapshot(subSnap);

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_p_call",
                            "ses_1",
                            "run_parent",
                            1L,
                            "assistant",
                            "[]",
                            NOW);
                    RunToolCallEntity parentCall = new RunToolCallEntity();
                    parentCall.setId("rtc_p_1");
                    parentCall.setRunId("run_parent");
                    parentCall.setSessionId("ses_1");
                    parentCall.setProtocolToolCallId("call_sub_1");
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

                    RunIntegrationTestSupport.seedExecutionMessage(
                            ctx.jdbc(),
                            "emsg_sub_task",
                            "ses_1",
                            "sub_1",
                            2L,
                            "user",
                            "[{\"type\":\"text\",\"text\":\"请分析利润率\"}]",
                            NOW);

                    long convCountBefore = ctx.conversationMessageMapper().selectCount(null);
                    ctx.openAiServer()
                            .enqueue(ResponseSpec.textChunks(List.of("利润率结论"), 12, 6));

                    RunEntity subRun = ctx.runMapper().selectById("sub_1");
                    ctx.snapshotService().hydrate(subRun);
                    buildExecutor(ctx, new TestToolExecutionBridge(), 2).execute(subRun, false);

                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("sub_1").getStatus());
                    assertEquals(
                            RunStatus.QUEUED, ctx.runMapper().selectById("run_parent").getStatus());
                    assertEquals(
                            RunToolCallStatus.COMPLETED,
                            ctx.runToolCallMapper().selectById("rtc_p_1").getStatus());
                    // 严格隔离主会话公开消息
                    assertEquals(convCountBefore, ctx.conversationMessageMapper().selectCount(null));

                    JsonNode sent = ctx.objectMapper().readTree(ctx.openAiServer().lastRequestBody());
                    JsonNode msgs = sent.path("messages");
                    assertEquals(2, msgs.size());
                    assertEquals("system", msgs.get(0).path("role").asText());
                    String systemContent = msgs.get(0).path("content").asText();
                    assertTrue(systemContent.startsWith("你是专业分析助手"));
                    assertTrue(systemContent.contains("request_user_input"));
                    assertEquals("user", msgs.get(1).path("role").asText());
                    assertEquals("请分析利润率", msgs.get(1).path("content").asText());
                });
    }

    @Test
    void resumedRunWithExhaustedRoundsFailsImmediatelyWithoutCallingLlm() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_exhausted",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET max_llm_requests = 3, llm_request_count = 3"
                                            + " WHERE id = 'run_1'");
                    run = ctx.runMapper().selectById("run_1");

                    buildExecutor(ctx, new TestToolExecutionBridge(), 1).execute(run, false);

                    assertEquals(0, ctx.openAiServer().requestCount());
                    RunEntity failed = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.FAILED, failed.getStatus());
                    assertEquals(RunModels.ERROR_MAX_LLM_REQUESTS_EXCEEDED, failed.getErrorCode());
                });
    }

    @Test
    void subagentDispatchAppliesEvalToolMockInterceptorWithoutSpawningSubagent() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_evalmock",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.prepareFn =
                            (r, c) ->
                                    ToolExecutionBridge.PreparedToolCall.ready(
                                            "dispatch_subagents",
                                            SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                            "builtin",
                                            false,
                                            false,
                                            ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                            Map.of("subagent_slug", "analyst", "task", "分析 Q4 财报"),
                                            null,
                                            (ec, t) -> null);

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c_sub_mock",
                                                            "dispatch_subagents",
                                                            "{\"subagent_slug\":\"analyst\",\"task\":\"分析"
                                                                    + " Q4 财报\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            List.of("根据子助手模拟结果，Q4 收入增长 20%。"), 20, 10));

                    ToolOptions toolOptions =
                            new ToolOptions(
                                    null,
                                    null,
                                    null,
                                    RetrievalOptions.DEFAULT,
                                    (name, args) -> {
                                        if ("dispatch_subagents".equals(name)
                                                && "analyst".equals(args.get("subagent_slug"))) {
                                            return new ToolExecutionBridge.ToolExecutionResult(
                                                    true,
                                                    "模拟子助手结果：Q4 收入增长 20%",
                                                    null,
                                                    Map.of("status", "success", "truncated", false),
                                                    true);
                                        }
                                        return null;
                                    });
                    RunExecutionOptions options =
                            new RunExecutionOptions(
                                    RunExecutionOptions.DEFAULT.model(),
                                    RunExecutionOptions.PromptOptions.DEFAULT,
                                    toolOptions,
                                    size -> true);

                    buildExecutor(ctx, bridge, 2).execute(run, false, options);

                    assertEquals(0L, ctx.runMapper().countByParentRunId("run_1"));
                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("run_1").getStatus());
                    RunToolCallEntity saved =
                            ctx.runToolCallMapper()
                                    .selectOne(
                                            new LambdaQueryWrapper<RunToolCallEntity>()
                                                    .eq(RunToolCallEntity::getRunId, "run_1"));
                    assertEquals(RunToolCallStatus.COMPLETED, saved.getStatus());
                    assertEquals(Boolean.TRUE, saved.getMocked());
                });
    }

    @Test
    void tripsSameArgsAndSameToolCircuitBreakersAndCompletesGracefully() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_breaker",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.execPreparedFn =
                            (prep, c) ->
                                    ToolExecutionBridge.ToolExecutionResult.error(
                                            "knowledge_search_unavailable", "检索服务超时");

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c1",
                                                            "knowledge_search",
                                                            "{\"query\":\"x\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c2",
                                                            "knowledge_search",
                                                            "{\"query\":\"x\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c3",
                                                            "knowledge_search",
                                                            "{\"query\":\"x\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c4",
                                                            "knowledge_search",
                                                            "{\"query\":\"y\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c5",
                                                            "knowledge_search",
                                                            "{\"query\":\"z\"}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(List.of("检索服务暂不可用，请稍后重试。"), 10, 5));

                    buildExecutor(ctx, bridge, 2).execute(run, false);

                    // c1, c2 失败；c3 同参数软熔断不执行；c4 换参数失败；c5 整工具熔断不执行
                    assertEquals(3, bridge.executedContexts.size());
                    List<RunToolCallEntity> calls =
                            ctx.runToolCallMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<RunToolCallEntity>()
                                                    .eq(RunToolCallEntity::getRunId, "run_1")
                                                    .orderByAsc(RunToolCallEntity::getOrdinal));
                    assertEquals(5, calls.size());
                    assertEquals("tool_retry_circuit_open", calls.get(2).getErrorCode());
                    assertEquals(Boolean.TRUE, calls.get(2).getOutcome().get("circuit_broken"));
                    assertEquals("tool_retry_circuit_open", calls.get(4).getErrorCode());
                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("run_1").getStatus());
                });
    }

    @Test
    void executesToolBatchInParallelRespectsConcurrencyLimitAndPreservesOrder() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_parallel",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    AtomicInteger inFlight = new AtomicInteger(0);
                    AtomicInteger maxInFlight = new AtomicInteger(0);
                    CountDownLatch twoConcurrent = new CountDownLatch(2);
                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.tools =
                            List.of(
                                    Map.of(
                                            "type",
                                            "function",
                                            "function",
                                            Map.of("name", "knowledge_search")));
                    bridge.execPreparedFn =
                            (prep, c) -> {
                                int cur = inFlight.incrementAndGet();
                                maxInFlight.accumulateAndGet(cur, Math::max);
                                twoConcurrent.countDown();
                                try {
                                    Thread.sleep(40L);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                } finally {
                                    inFlight.decrementAndGet();
                                }
                                return ToolExecutionBridge.ToolExecutionResult.ok(
                                        "result_" + c.protocolToolCallId(),
                                        Map.of("status", "ok", "truncated", false));
                            };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "tc_1", "knowledge_search", "{}"),
                                                    new ToolCallSpec(
                                                            "tc_2", "knowledge_search", "{}"),
                                                    new ToolCallSpec(
                                                            "tc_3", "knowledge_search", "{}"),
                                                    new ToolCallSpec(
                                                            "tc_4", "knowledge_search", "{}")),
                                            10,
                                            5));
                    ctx.openAiServer().enqueue(ResponseSpec.textChunks(List.of("全部完成"), 10, 5));

                    buildExecutor(ctx, bridge, 2).execute(run, false);

                    assertTrue(twoConcurrent.await(2, TimeUnit.SECONDS));
                    assertEquals(2, maxInFlight.get(), "峰值并发工具数应受 toolConcurrency=2 限制");
                    assertEquals(RunStatus.COMPLETED, ctx.runMapper().selectById("run_1").getStatus());

                    // 第二轮请求中 tool 消息必须严格按 tc_1..tc_4 顺序回传
                    JsonNode secondReq =
                            ctx.objectMapper().readTree(ctx.openAiServer().requestBodies().get(1));
                    List<String> toolCallOrder = new java.util.ArrayList<>();
                    for (JsonNode m : secondReq.path("messages")) {
                        if ("tool".equals(m.path("role").asText())) {
                            toolCallOrder.add(m.path("tool_call_id").asText());
                        }
                    }
                    assertEquals(List.of("tc_1", "tc_2", "tc_3", "tc_4"), toolCallOrder);
                });
    }

    @Test
    void cancelsInFlightParallelToolsWhenRunMarkedCancelling() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_cancel",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);

                    CountDownLatch bothStarted = new CountDownLatch(2);
                    AtomicInteger interruptedCount = new AtomicInteger(0);
                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.execPreparedFn =
                            (prep, c) -> {
                                bothStarted.countDown();
                                try {
                                    Thread.sleep(10_000L);
                                } catch (InterruptedException e) {
                                    interruptedCount.incrementAndGet();
                                    Thread.currentThread().interrupt();
                                }
                                return ToolExecutionBridge.ToolExecutionResult.ok(
                                        "late", Map.of("status", "ok", "truncated", false));
                            };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec("c1", "knowledge_search", "{}"),
                                                    new ToolCallSpec(
                                                            "c2", "knowledge_search", "{}")),
                                            10,
                                            5));

                    RunExecutor exec = buildExecutor(ctx, bridge, 2);
                    Thread worker = Thread.ofVirtual().start(() -> exec.execute(run, false));
                    assertTrue(bothStarted.await(3, TimeUnit.SECONDS));

                    ctx.jdbc()
                            .update("UPDATE runs SET status = 'cancelling' WHERE id = 'run_1'");
                    worker.join(3000L);

                    assertFalse(worker.isAlive(), "取消后 RunExecutor 应迅速退出");
                    assertEquals(2, interruptedCount.get(), "所有在途并行工具线程应被中断");
                    assertEquals(RunStatus.CANCELLED, ctx.runMapper().selectById("run_1").getStatus());
                });
    }

    @Test
    void cancelsStreamingRunWhenMarkedCancelling() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_stream_cancel",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 2L);
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            Collections.nCopies(20, "x"), 12, 8, 100L));

                    RunExecutor exec = buildExecutor(ctx, new TestToolExecutionBridge(), 1);
                    Thread worker = Thread.ofVirtual().start(() -> exec.execute(run, false));
                    try {
                        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (ctx.openAiServer().requestCount() == 0
                                && System.nanoTime() < deadlineNanos) {
                            Thread.sleep(10);
                        }
                        assertTrue(
                                ctx.openAiServer().requestCount() > 0,
                                "stream request should start before cancellation");
                        Thread.sleep(150);

                        ctx.runService().cancelRun("ses_1", "usr_1", "run_1");
                        worker.join(3_000);

                        assertFalse(worker.isAlive(), "worker should exit after stream cancellation");
                        assertEquals(
                                RunStatus.CANCELLED,
                                ctx.runMapper().selectById("run_1").getStatus());
                        List<RunEventEntity> events =
                                ctx.runEventMapper().listAfterSequence("run_1", "ses_1", 0L, 50);
                        assertFalse(
                                events.stream()
                                        .anyMatch(e -> e.getType() == RunEventType.RUN_COMPLETED),
                                "cancelled streaming run must not publish RUN_COMPLETED");
                    } finally {
                        if (worker.isAlive()) {
                            worker.interrupt();
                            worker.join(2_000);
                        }
                    }
                });
    }

    @Test
    void cancellationStatusQueriesDoNotScaleWithChunkCount() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_cancel_chunks",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_small", "usr_1", "小流", NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_large", "usr_1", "大流", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            Collections.nCopies(50, "x"), 12, 8, 10L));
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            Collections.nCopies(500, "x"), 12, 8, 1L));

                    RunExecutor exec = buildExecutor(ctx, new TestToolExecutionBridge(), 1);
                    RunEntity smallRun =
                            seedRunningRun(
                                    ctx, "run_small", "ses_small", "usr_1", profile.id(), 1L);
                    ctx.resetStatusQueryCount();
                    exec.execute(smallRun, false);
                    Thread.sleep(150);
                    long smallQueryCount = ctx.statusQueryCount();
                    assertEquals(
                            RunStatus.COMPLETED,
                            ctx.runMapper().selectById("run_small").getStatus());

                    RunEntity largeRun =
                            seedRunningRun(
                                    ctx, "run_large", "ses_large", "usr_1", profile.id(), 1L);
                    ctx.resetStatusQueryCount();
                    exec.execute(largeRun, false);
                    Thread.sleep(150);
                    long largeQueryCount = ctx.statusQueryCount();
                    assertEquals(
                            RunStatus.COMPLETED,
                            ctx.runMapper().selectById("run_large").getStatus());

                    assertTrue(
                            smallQueryCount > 0,
                            "status query counter should observe RunMapper.selectStatusById");
                    assertTrue(
                            largeQueryCount < 100L,
                            "cancellation status queries must not scale with chunk count, actual="
                                    + largeQueryCount);
                    assertTrue(
                            largeQueryCount - smallQueryCount <= 10L,
                            "50 and 500 chunk streams should issue comparable status query counts, small="
                                    + smallQueryCount
                                    + ", large="
                                    + largeQueryCount);
                });
    }

    @Test
    void cancelsSubagentStreamWhenParentRunIsMarkedCancelling() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_subagent_cancel",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    seedRunningRun(ctx, "run_parent", "ses_1", "usr_1", profile.id(), 2L);
                    RunEntity child =
                            seedRunningSubagentRun(
                                    ctx,
                                    "run_child",
                                    "run_parent",
                                    "ses_1",
                                    "usr_1",
                                    profile.id(),
                                    2L);
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.textChunks(
                                            Collections.nCopies(20, "x"), 12, 8, 100L));

                    RunExecutor exec = buildExecutor(ctx, new TestToolExecutionBridge(), 1);
                    Thread worker = Thread.ofVirtual().start(() -> exec.execute(child, false));
                    try {
                        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                        while (ctx.openAiServer().requestCount() == 0
                                && System.nanoTime() < deadlineNanos) {
                            Thread.sleep(10);
                        }
                        assertTrue(
                                ctx.openAiServer().requestCount() > 0,
                                "subagent stream request should start before cancellation");
                        Thread.sleep(150);

                        ctx.jdbc()
                                .update(
                                        "UPDATE runs SET status = 'cancelling' WHERE id = 'run_parent'");
                        worker.join(3_000);

                        assertFalse(
                                worker.isAlive(),
                                "subagent worker should exit after parent cancellation");
                        assertEquals(
                                RunStatus.CANCELLED,
                                ctx.runMapper().selectById("run_child").getStatus());
                    } finally {
                        if (worker.isAlive()) {
                            worker.interrupt();
                            worker.join(2_000);
                        }
                    }
                });
    }

    @Test
    void savesContextSnapshotBeforeWaitingForApprovalReusesOnResumeAndDeletesOnComplete()
            throws Exception {
        RunIntegrationTestSupport.withIsolatedPgAndRedis(
                "run_exec_snapshot",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 1L);
                    ctx.trackRunRedisKeys("run_1");

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    bridge.prepareFn =
                            (r, c) ->
                                    ToolExecutionBridge.PreparedToolCall.ready(
                                            "danger_op",
                                            "tool_danger",
                                            "builtin",
                                            true,
                                            false,
                                            ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                            Map.of(),
                                            null,
                                            (ec, t) -> null);
                    bridge.execFn =
                            (r, c) ->
                                    ToolExecutionBridge.ToolExecutionResult.ok(
                                            "approved ok",
                                            Map.of("status", "ok", "truncated", false));

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "c_app", "danger_op", "{\"x\":1}")),
                                            10,
                                            5));
                    ctx.openAiServer()
                            .enqueue(ResponseSpec.textChunks(List.of("final answer"), 15, 10));

                    RunExecutor executor = buildExecutor(ctx, bridge, 2);
                    executor.execute(run, false);

                    assertEquals(
                            RunStatus.WAITING_FOR_APPROVAL,
                            ctx.runMapper().selectById("run_1").getStatus());
                    assertTrue(ctx.contextSnapshotStore().load("run_1").isPresent());

                    // 审批通过并恢复执行
                    ctx.jdbc()
                            .update(
                                    "UPDATE run_tool_calls SET status = 'approved' WHERE run_id ="
                                            + " 'run_1'");
                    ctx.jdbc()
                            .update(
                                    "UPDATE runs SET status = 'running', worker_id = 'wrk_1',"
                                            + " execution_epoch = 2 WHERE id = 'run_1'");
                    RunEntity resumed = ctx.runMapper().selectById("run_1");
                    ctx.snapshotService().hydrate(resumed);

                    executor.execute(resumed, false);

                    RunEntity done = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.COMPLETED, done.getStatus());
                    assertEquals(25L, done.getUsage().inputTokens());
                    assertEquals(15L, done.getUsage().outputTokens());
                    assertFalse(
                            ctx.contextSnapshotStore().load("run_1").isPresent(),
                            "Run 完成后应清理 Redis 上下文快照");
                });
    }

    @Test
    void marksAccumulatedUsageIncompleteWhenSecondLlmRoundFails() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_usage_incomplete",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 1L);

                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "tc_1",
                                                            "knowledge_search",
                                                            "{\"query\":\"athena\"}")),
                                            100,
                                            40));
                    ctx.openAiServer()
                            .enqueueError(500, "{\"error\":{\"message\":\"upstream_failure\"}}");

                    buildExecutor(ctx, bridge, 1).execute(run, false);

                    RunEntity failed = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.FAILED, failed.getStatus());
                    assertNotNull(failed.getUsage());
                    assertEquals(100L, failed.getUsage().inputTokens());
                    assertEquals(40L, failed.getUsage().outputTokens());
                    assertEquals(140L, failed.getUsage().totalTokens());
                    assertEquals(Boolean.FALSE, failed.getUsage().complete());
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SHUTDOWN", "LEASE_LOST"})
    void nonUserAbortDuringLlmStreamLeavesRunRunningWithoutCancelEvent(String reasonName)
            throws Exception {
        ExecutionStopReason stopReason = ExecutionStopReason.valueOf(reasonName);
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_abort_llm_" + reasonName.toLowerCase(),
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 1L);

                    RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
                    RunExecutor executor = buildExecutor(ctx, new TestToolExecutionBridge(), 1, registry);
                    ctx.openAiServer()
                            .enqueue(
                                    new ResponseSpec(
                                            200,
                                            null,
                                            List.of(),
                                            List.of("chunk1", "chunk2", "chunk3"),
                                            List.of(),
                                            "stop",
                                            10,
                                            5,
                                            15,
                                            1000));

                    Thread execThread = Thread.ofVirtual().start(() -> {
                        registry.register(run, Thread.currentThread());
                        try {
                            executor.execute(run, false);
                        } finally {
                            registry.unregister(run.getId(), run.effectiveEpoch(1L));
                        }
                    });

                    long deadline = System.currentTimeMillis() + 5000;
                    while (ctx.openAiServer().requestCount() == 0
                            && System.currentTimeMillis() < deadline) {
                        Thread.sleep(20);
                    }
                    assertTrue(ctx.openAiServer().requestCount() > 0);
                    Thread.sleep(100);
                    registry.signalCancel(run.getId(), stopReason);
                    execThread.join(5000);
                    assertFalse(execThread.isAlive());

                    RunEntity after = ctx.runMapper().selectById("run_1");
                    assertEquals(RunStatus.RUNNING, after.getStatus());
                    List<RunEventEntity> events = ctx.runEventMapper().selectList(
                            new LambdaQueryWrapper<RunEventEntity>()
                                    .eq(RunEventEntity::getRunId, "run_1"));
                    assertFalse(events.stream().anyMatch(e -> e.getType() == RunEventType.RUN_CANCELLED));
                    assertFalse(events.stream().anyMatch(e -> e.getType() == RunEventType.RUN_FAILED));
                });
    }

    @Test
    void shutdownDuringSequentialToolExecutionLeavesRunRunning() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_shutdown_seq_tool",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    RunEntity run =
                            seedRunningRun(ctx, "run_1", "ses_1", "usr_1", profile.id(), 1L);

                    RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    CountDownLatch toolStarted = new CountDownLatch(1);
                    bridge.execPreparedFn = (prep, execCtx) -> {
                        toolStarted.countDown();
                        try {
                            Thread.sleep(5000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return ToolExecutionBridge.ToolExecutionResult.ok(
                                "late", Map.of("status", "ok", "truncated", false));
                    };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(new ToolCallSpec("tc_1", "slow_tool", "{}")),
                                            10,
                                            5));

                    RunExecutor executor = buildExecutor(ctx, bridge, 1, registry);
                    Thread execThread = Thread.ofVirtual().start(() -> {
                        registry.register(run, Thread.currentThread());
                        try {
                            executor.execute(run, false);
                        } finally {
                            registry.unregister(run.getId(), run.effectiveEpoch(1L));
                        }
                    });

                    assertTrue(toolStarted.await(5, TimeUnit.SECONDS));
                    registry.signalCancel(run.getId(), ExecutionStopReason.SHUTDOWN);
                    execThread.join(5000);
                    assertFalse(execThread.isAlive());

                    assertEquals(RunStatus.RUNNING, ctx.runMapper().selectById("run_1").getStatus());
                    List<RunEventEntity> events = ctx.runEventMapper().selectList(
                            new LambdaQueryWrapper<RunEventEntity>()
                                    .eq(RunEventEntity::getRunId, "run_1"));
                    assertFalse(events.stream().anyMatch(e -> e.getType() == RunEventType.RUN_CANCELLED));
                });
    }

    @Test
    void leaseLostDuringConcurrentToolBatchDoesNotCancelParentOrChildren() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_lease_lost_concurrent_sub",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    SubagentEntity subagent = new SubagentEntity();
                    subagent.setId("sub_1");
                    subagent.setSlug("researcher");
                    subagent.setName("研究员");
                    subagent.setDescription("desc");
                    subagent.setSystemPrompt("sys");
                    subagent.setModelProfileId(profile.id());
                    subagent.setVisibilityScope(VisibilityScope.COMPANY);
                    subagent.setEnabled(true);
                    subagent.setCreatedBy("usr_admin");
                    subagent.setCreatedAt(NOW);
                    subagent.setUpdatedAt(NOW);
                    ctx.subagentMapper().insert(subagent);

                    RunEntity parent =
                            seedRunningRun(ctx, "run_p", "ses_1", "usr_1", profile.id(), 1L);

                    RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    CountDownLatch toolsStarted = new CountDownLatch(2);
                    bridge.prepareFn = (view, tc) -> {
                        if (SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(tc.toolName())) {
                            return ToolExecutionBridge.PreparedToolCall.ready(
                                    tc.toolName(),
                                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                    "builtin",
                                    false,
                                    false,
                                    ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                    Map.of(),
                                    null,
                                    (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
                        }
                        return ToolExecutionBridge.PreparedToolCall.ready(
                                tc.toolName(),
                                "builtin_" + tc.toolName(),
                                "builtin",
                                false,
                                false,
                                ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                Map.of(),
                                null,
                                (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
                    };
                    bridge.execPreparedFn = (prep, execCtx) -> {
                        toolsStarted.countDown();
                        try {
                            Thread.sleep(5000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return ToolExecutionBridge.ToolExecutionResult.ok(
                                "late", Map.of("status", "ok", "truncated", false));
                    };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "tc_sub",
                                                            SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                                                            "{\"subagent_slug\":\"researcher\",\"task\":\"go\"}"),
                                                    new ToolCallSpec("tc_1", "slow_a", "{}"),
                                                    new ToolCallSpec("tc_2", "slow_b", "{}")),
                                            10,
                                            5));

                    RunExecutor executor = buildExecutor(ctx, bridge, 2, registry);
                    Thread execThread = Thread.ofVirtual().start(() -> {
                        registry.register(parent, Thread.currentThread());
                        try {
                            executor.execute(parent, false);
                        } finally {
                            registry.unregister(parent.getId(), parent.effectiveEpoch(1L));
                        }
                    });

                    assertTrue(toolsStarted.await(5, TimeUnit.SECONDS));
                    List<RunEntity> children = ctx.runMapper().listByParentRunId("run_p");
                    assertEquals(1, children.size());
                    assertEquals(RunStatus.QUEUED, children.getFirst().getStatus());

                    registry.signalCancel(parent.getId(), ExecutionStopReason.LEASE_LOST);
                    execThread.join(5000);
                    assertFalse(execThread.isAlive());

                    assertEquals(RunStatus.RUNNING, ctx.runMapper().selectById("run_p").getStatus());
                    assertEquals(
                            RunStatus.QUEUED,
                            ctx.runMapper().selectById(children.getFirst().getId()).getStatus());
                });
    }

    @Test
    void userCancelledDuringConcurrentToolBatchCancelsParentAndChildren() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg(
                "run_exec_user_cancel_concurrent_sub",
                ctx -> {
                    AuthContext admin =
                            RunIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "usr_admin", UserRole.SUPER_ADMIN, NOW);
                    RunIntegrationTestSupport.seedUser(ctx.jdbc(), "usr_1", UserRole.MEMBER, NOW);
                    RunIntegrationTestSupport.seedSession(
                            ctx.jdbc(), "ses_1", "usr_1", "测试会话", NOW);
                    ModelProfileResponse profile =
                            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "M1");
                    SubagentEntity subagent = new SubagentEntity();
                    subagent.setId("sub_1");
                    subagent.setSlug("researcher");
                    subagent.setName("研究员");
                    subagent.setDescription("desc");
                    subagent.setSystemPrompt("sys");
                    subagent.setModelProfileId(profile.id());
                    subagent.setVisibilityScope(VisibilityScope.COMPANY);
                    subagent.setEnabled(true);
                    subagent.setCreatedBy("usr_admin");
                    subagent.setCreatedAt(NOW);
                    subagent.setUpdatedAt(NOW);
                    ctx.subagentMapper().insert(subagent);

                    RunEntity parent =
                            seedRunningRun(ctx, "run_p", "ses_1", "usr_1", profile.id(), 1L);

                    RunExecutionControlRegistry registry = new RunExecutionControlRegistry();
                    TestToolExecutionBridge bridge = new TestToolExecutionBridge();
                    CountDownLatch toolsStarted = new CountDownLatch(2);
                    bridge.prepareFn = (view, tc) -> {
                        if (SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME.equals(tc.toolName())) {
                            return ToolExecutionBridge.PreparedToolCall.ready(
                                    tc.toolName(),
                                    SubagentModels.DISPATCH_SUBAGENTS_TOOL_ID,
                                    "builtin",
                                    false,
                                    false,
                                    ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                    Map.of(),
                                    null,
                                    (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
                        }
                        return ToolExecutionBridge.PreparedToolCall.ready(
                                tc.toolName(),
                                "builtin_" + tc.toolName(),
                                "builtin",
                                false,
                                false,
                                ToolExecutionBridge.ToolInterceptTarget.BUILTIN,
                                Map.of(),
                                null,
                                (c, t) -> ToolExecutionBridge.ToolExecutionResult.ok("ok", Map.of("status", "ok")));
                    };
                    bridge.execPreparedFn = (prep, execCtx) -> {
                        toolsStarted.countDown();
                        try {
                            Thread.sleep(5000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return ToolExecutionBridge.ToolExecutionResult.ok(
                                "late", Map.of("status", "ok", "truncated", false));
                    };

                    ctx.openAiServer()
                            .enqueue(
                                    ResponseSpec.toolCalls(
                                            List.of(),
                                            List.of(),
                                            List.of(
                                                    new ToolCallSpec(
                                                            "tc_sub",
                                                            SubagentModels.DISPATCH_SUBAGENTS_FUNCTION_NAME,
                                                            "{\"subagent_slug\":\"researcher\",\"task\":\"go\"}"),
                                                    new ToolCallSpec("tc_1", "slow_a", "{}"),
                                                    new ToolCallSpec("tc_2", "slow_b", "{}")),
                                            10,
                                            5));

                    RunExecutor executor = buildExecutor(ctx, bridge, 2, registry);
                    Thread execThread = Thread.ofVirtual().start(() -> {
                        registry.register(parent, Thread.currentThread());
                        try {
                            executor.execute(parent, false);
                        } finally {
                            registry.unregister(parent.getId(), parent.effectiveEpoch(1L));
                        }
                    });

                    assertTrue(toolsStarted.await(5, TimeUnit.SECONDS));
                    List<RunEntity> children = ctx.runMapper().listByParentRunId("run_p");
                    assertEquals(1, children.size());

                    registry.signalCancel(parent.getId(), ExecutionStopReason.USER_CANCELLED);
                    execThread.join(5000);
                    assertFalse(execThread.isAlive());

                    assertEquals(RunStatus.CANCELLED, ctx.runMapper().selectById("run_p").getStatus());
                    assertEquals(
                            RunStatus.CANCELLED,
                            ctx.runMapper().selectById(children.getFirst().getId()).getStatus());
                    List<RunEventEntity> events = ctx.runEventMapper().selectList(
                            new LambdaQueryWrapper<RunEventEntity>()
                                    .eq(RunEventEntity::getRunId, "run_p"));
                    assertTrue(events.stream().anyMatch(e -> e.getType() == RunEventType.RUN_CANCELLED));
                });
    }
}
