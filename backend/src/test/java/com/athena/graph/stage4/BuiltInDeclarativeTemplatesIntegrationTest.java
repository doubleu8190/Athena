package com.athena.graph.stage4;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Ids;
import com.athena.common.execution.ExecutionControl;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.config.properties.SecurityProperties;
import com.athena.conversation.nodes.ContextCompactNodeHandlerProvider;
import com.athena.conversation.nodes.LlmNodeHandlerProvider;
import com.athena.conversation.nodes.LlmNodeRuntime;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.InterruptType;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.DeclarativeGraphCompiler;
import com.athena.graph.declarative.GraphReferenceLookup;
import com.athena.graph.declarative.GraphSpecModels.CompileResult;
import com.athena.graph.declarative.GraphSpecModels.DiagnosticSeverity;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphRegistry;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.runtime.IdempotencyScope;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.studio.BuiltInDeclarativeTemplateCatalog;
import com.athena.graph.studio.BuiltInDeclarativeTemplateCatalog.GraphTemplateEntry;
import com.athena.graph.studio.StudioGraphService;
import com.athena.graph.studio.StudioResourceCatalogPort;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmContentPart;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmMessage;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmRole;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import com.athena.run.graph.AthenaToolPipelineFactory;
import com.athena.run.graph.SpringGraphReferenceLookup;
import com.athena.run.scheduler.GraphExecutionControlRegistry;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class BuiltInDeclarativeTemplatesIntegrationTest {

    private static final RuntimeModelProfile TEST_PROFILE = new RuntimeModelProfile(
            "prof_test",
            "prov_test",
            "openai",
            LlmProtocol.CHAT_COMPLETIONS,
            "Test Model",
            "http://127.0.0.1:1/v1",
            "gpt-test",
            "sk-test",
            128_000,
            TokenizerEncoding.O200K_BASE,
            true,
            true,
            true,
            4096,
            30,
            120,
            4,
            null,
            0.0,
            false,
            1);

    @Test
    void allBuiltInTemplatesCompileStrictlyWithoutErrors() {
        CelExpressionEngine celEngine = new CelExpressionEngine();
        DeclarativeNodeActionRegistry nodeRegistry = new DeclarativeNodeActionRegistry(
                List.of(new LlmNodeHandlerProvider(), new ContextCompactNodeHandlerProvider()));
        DeclarativeGraphCompiler compiler = new DeclarativeGraphCompiler(celEngine, nodeRegistry);

        List<GraphTemplateEntry> templates = BuiltInDeclarativeTemplateCatalog.templates();
        assertEquals(4, templates.size());

        for (GraphTemplateEntry entry : templates) {
            GraphSpec spec = compiler.fromMap(entry.spec());
            CompileResult result = compiler.compile(
                    "tpl_check_" + entry.slug(), spec, GraphReferenceLookup.permissive(), true);
            assertTrue(result.valid(), "模板编译失败: " + entry.slug() + " -> " + result.diagnostics());
            assertTrue(
                    result.diagnostics().stream().noneMatch(d -> d.severity() == DiagnosticSeverity.ERROR),
                    "模板存在 ERROR 诊断: " + entry.slug());
            assertNotNull(result.compiledGraph());
            assertFalse(result.compiledGraph().nodes().isEmpty());
            assertFalse(result.compiledGraph().edges().isEmpty());
        }
    }

    @Test
    void catalogExposesTemplatesAndAllFourExecuteEndToEnd() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema("builtin_tpl_e2e", db -> {
            String userId = "tpl_admin_" + Ids.newId("u");
            db.seedUser(userId);

            CelExpressionEngine celEngine = new CelExpressionEngine();
            DeclarativeNodeActionRegistry nodeRegistry = new DeclarativeNodeActionRegistry(
                    List.of(new LlmNodeHandlerProvider(), new ContextCompactNodeHandlerProvider()));
            SpringGraphReferenceLookup lookup = new SpringGraphReferenceLookup(
                    db.graphVersionMapper(), null, null, new SecurityProperties(null, null, null), null, null);
            GraphVersionResolver resolver = new GraphVersionResolver(
                    db.graphVersionMapper(), celEngine, nodeRegistry);
            StudioGraphService studio = new StudioGraphService(
                    db.graphDefinitionMapper(),
                    db.graphVersionMapper(),
                    db.threadMapper(),
                    db.threadBranchMapper(),
                    db.graphRunMapper(),
                    celEngine,
                    nodeRegistry,
                    lookup,
                    resolver,
                    StudioResourceCatalogPort.EMPTY);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> catalogTemplates =
                    (List<Map<String, Object>>) studio.getCatalog().get("templates");
            assertNotNull(catalogTemplates);
            assertEquals(4, catalogTemplates.size());

            verifySupervisorMapReduce(db, studio, resolver, userId);
            verifySwarmHandoff(db, studio, resolver, userId);
            verifyPlanAndExecute(db, studio, resolver, userId);
            verifyActorCritic(db, studio, resolver, userId);
            verifyActorCriticSuperstepCap(db, studio, resolver, userId);
        });
    }

    @Test
    void declarativeTemplateExecutesViaRuntimeFactoryAndScheduler() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema("builtin_tpl_sched", db -> {
            String userId = "tpl_sched_" + Ids.newId("u");
            db.seedUser(userId);

            CelExpressionEngine celEngine = new CelExpressionEngine();
            DeclarativeNodeActionRegistry nodeRegistry = new DeclarativeNodeActionRegistry(
                    List.of(new LlmNodeHandlerProvider(), new ContextCompactNodeHandlerProvider()));
            SpringGraphReferenceLookup lookup = new SpringGraphReferenceLookup(
                    db.graphVersionMapper(), null, null, new SecurityProperties(null, null, null), null, null);
            GraphVersionResolver resolver = new GraphVersionResolver(
                    db.graphVersionMapper(), celEngine, nodeRegistry);
            StudioGraphService studio = new StudioGraphService(
                    db.graphDefinitionMapper(),
                    db.graphVersionMapper(),
                    db.threadMapper(),
                    db.threadBranchMapper(),
                    db.graphRunMapper(),
                    celEngine,
                    nodeRegistry,
                    lookup,
                    resolver,
                    StudioResourceCatalogPort.EMPTY);

            RunBundle bundle = publishAndCreateRun(
                    db, studio, resolver, userId, "supervisor_map_reduce", Map.of("user_text", "调度链路评估"));

            LlmClient llmClient = new ScriptedLlmClient(req -> {
                String sys = firstSystemMessage(req);
                String user = firstUserMessage(req);
                if (sys.contains("协调器")) {
                    assertTrue(user.contains("调度链路评估"), "协调器应收到初始用户输入: " + user);
                    return "已拆解调度链路任务";
                }
                if (sys.contains("方案分析专家") || sys.contains("风险与边界检查专家")) {
                    assertTrue(user.contains("已拆解调度链路任务"), "专家应收到协调器输出: " + user);
                    return sys.contains("方案分析专家") ? "方案分析完成" : "风险评估完成";
                }
                assertTrue(user.contains("方案分析完成") && user.contains("风险评估完成"), "汇聚器应收到专家输出: " + user);
                return "调度链路最终汇总";
            });

            ToolExecutionBridge stubBridge = new StubToolExecutionBridge();
            AthenaToolPipelineFactory pipelineFactory = new AthenaToolPipelineFactory(
                    stubBridge, null, null, db.artifactStore());
            AthenaGraphRunRuntimeFactory runtimeFactory = new AthenaGraphRunRuntimeFactory(
                    new StubModelProfileService(),
                    llmClient,
                    stubBridge,
                    pipelineFactory,
                    db.artifactStore(),
                    db.toolEffectLedgerMapper(),
                    null,
                    RunWorkerProperties.defaults(),
                    null,
                    resolver,
                    null,
                    null,
                    null,
                    null,
                    null,
                    db.graphVersionMapper(),
                    db.graphDefinitionMapper());
            GraphRunScheduler scheduler = new GraphRunScheduler(
                    db.graphRunMapper(),
                    db.checkpointer(),
                    new DefaultPregelRunner(GraphWorkerProperties.defaults()),
                    new GraphRegistry(),
                    new GraphExecutionControlRegistry(),
                    GraphWorkerProperties.defaults(),
                    db.graphStore(),
                    db.artifactStore(),
                    runtimeFactory);

            var claimed = db.graphRunMapper().selectById(bundle.runId());
            assertNotNull(claimed);
            scheduler.executeClaimedRun(claimed);

            var finished = db.graphRunMapper().selectById(bundle.runId());
            assertNotNull(finished);
            assertEquals(GraphRunStatus.COMPLETED, finished.getStatus());
        });
    }

    private static void verifySupervisorMapReduce(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId) {
        RunBundle bundle = publishAndCreateRun(
                db, studio, resolver, userId, "supervisor_map_reduce", Map.of("user_text", "评估新架构方案"));
        LlmClient llmClient = new ScriptedLlmClient(req -> {
            String sys = firstSystemMessage(req);
            String user = firstUserMessage(req);
            if (sys.contains("协调器")) {
                assertTrue(user.contains("评估新架构方案"), "协调器应收到初始用户输入: " + user);
                return "拆解为方案分析与风险评估两个子维度";
            }
            if (sys.contains("方案分析专家")) {
                assertTrue(user.contains("拆解为方案分析与风险评估两个子维度"), "方案分析专家应收到协调器输出: " + user);
                return "方案分析结论：采用声明式模板";
            }
            if (sys.contains("风险与边界检查专家")) {
                assertTrue(user.contains("拆解为方案分析与风险评估两个子维度"), "风险专家应收到协调器输出: " + user);
                return "风险结论：需校验 CEL 表达式";
            }
            assertTrue(
                    user.contains("方案分析结论：采用声明式模板") && user.contains("风险结论：需校验 CEL 表达式"),
                    "汇聚器应收到两位专家的输出: " + user);
            return "最终汇总结论";
        });

        RunExecutionResult result = executeRun(
                db,
                bundle,
                llmClient,
                new RunTrigger.InitialInputTrigger(
                        bundle.threadId(), bundle.branchId(), null, Map.of("user_text", "评估新架构方案")));
        assertEquals(GraphRunStatus.COMPLETED, result.status());
        List<?> specialistResults = assertInstanceOf(List.class, result.finalState().get("specialist_results"));
        assertEquals(2, specialistResults.size());
        assertEquals("最终汇总结论", result.finalState().get("final_summary"));
    }

    private static void verifySwarmHandoff(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId) {
        RunBundle bundle = publishAndCreateRun(
                db, studio, resolver, userId, "swarm_handoff", Map.of("user_text", "处理复杂合规问题"));
        LlmClient llmClient = new ScriptedLlmClient(req -> {
            String sys = firstSystemMessage(req);
            String user = firstUserMessage(req);
            if (sys.contains("分诊节点")) {
                assertTrue(user.contains("处理复杂合规问题"), "分诊节点应收到初始用户输入: " + user);
                return "HANDOFF:SPECIALIST 请领域专家核查";
            }
            if (sys.contains("领域专家节点")) {
                assertTrue(user.contains("HANDOFF:SPECIALIST"), "领域专家应收到分诊输出: " + user);
                return "HANDOFF:REVIEWER 请复核专家最终确认";
            }
            assertTrue(user.contains("HANDOFF:REVIEWER"), "复核专家应收到领域专家输出: " + user);
            return "复核完成：合规通过";
        });

        RunExecutionResult result = executeRun(
                db,
                bundle,
                llmClient,
                new RunTrigger.InitialInputTrigger(
                        bundle.threadId(), bundle.branchId(), null, Map.of("user_text", "处理复杂合规问题")));
        assertEquals(GraphRunStatus.COMPLETED, result.status());
        assertEquals("复核完成：合规通过", result.finalState().get("result"));
    }

    private static void verifyPlanAndExecute(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId) {
        RunBundle bundle = publishAndCreateRun(
                db, studio, resolver, userId, "plan_and_execute", Map.of("user_text", "上线发布流程"));
        AtomicInteger plannerCalls = new AtomicInteger();
        AtomicInteger executorCalls = new AtomicInteger();
        AtomicInteger replanCalls = new AtomicInteger();
        LlmClient llmClient = new ScriptedLlmClient(req -> {
            String sys = firstSystemMessage(req);
            String user = firstUserMessage(req);
            if (sys.contains("执行规划器")) {
                int round = plannerCalls.incrementAndGet();
                if (round == 1) {
                    assertTrue(user.contains("上线发布流程"), "规划器首轮应收到初始用户输入: " + user);
                }
                return "plan-v" + round;
            }
            if (sys.contains("执行器")) {
                assertEquals("人工修订后的发布计划", user, "执行器应读取审批修订后的计划");
                return "executed-round-" + executorCalls.incrementAndGet();
            }
            if (sys.contains("重规划评估节点")) {
                int round = replanCalls.incrementAndGet();
                assertTrue(user.contains("executed-round-" + round), "重规划节点应收到执行结果: " + user);
                return round == 1 ? "CONTINUE 执行第二步" : "DONE 全部步骤完成";
            }
            assertTrue(user.contains("DONE 全部步骤完成"), "整理节点应收到评估结论: " + user);
            return "最终答复：发布完成";
        });

        RunExecutionResult first = executeRun(
                db,
                bundle,
                llmClient,
                new RunTrigger.InitialInputTrigger(
                        bundle.threadId(), bundle.branchId(), null, Map.of("user_text", "上线发布流程")));
        assertEquals(GraphRunStatus.WAITING_FOR_INTERACTION, first.status());
        assertFalse(first.interrupts().isEmpty());
        assertEquals(InterruptType.PLAN_REVIEW, first.interrupts().getFirst().spec().type());

        String firstInterruptId = first.interrupts().getFirst().spec().interruptId();
        String firstNs = first.interrupts().getFirst().checkpointNs();
        Map<String, Object> rejectPayload = Map.of("action", "REJECT", "comment", "补充回滚方案");
        RunBundle rejectBundle = resumeAndReclaim(db, bundle, firstInterruptId, firstNs, rejectPayload);
        RunExecutionResult afterReject = executeRun(
                db,
                rejectBundle,
                llmClient,
                new RunTrigger.ResumeInterruptTrigger(
                        bundle.threadId(),
                        bundle.branchId(),
                        first.headCheckpointId(),
                        Map.of(firstInterruptId, rejectPayload),
                        Map.of(firstInterruptId, firstNs)));
        assertEquals(GraphRunStatus.WAITING_FOR_INTERACTION, afterReject.status());
        assertEquals(2, plannerCalls.get());

        String secondInterruptId = afterReject.interrupts().getFirst().spec().interruptId();
        String secondNs = afterReject.interrupts().getFirst().checkpointNs();
        Map<String, Object> approvePayload = Map.of(
                "action", "APPROVE",
                "edited_arguments", Map.of("plan", "人工修订后的发布计划"));
        RunBundle approveBundle = resumeAndReclaim(db, rejectBundle, secondInterruptId, secondNs, approvePayload);
        RunExecutionResult finalRes = executeRun(
                db,
                approveBundle,
                llmClient,
                new RunTrigger.ResumeInterruptTrigger(
                        bundle.threadId(),
                        bundle.branchId(),
                        afterReject.headCheckpointId(),
                        Map.of(secondInterruptId, approvePayload),
                        Map.of(secondInterruptId, secondNs)));
        assertEquals(GraphRunStatus.COMPLETED, finalRes.status());
        assertEquals(2, executorCalls.get());
        assertEquals(2, replanCalls.get());
        assertEquals("人工修订后的发布计划", finalRes.finalState().get("plan"));
        assertEquals("最终答复：发布完成", finalRes.finalState().get("final_answer"));
    }

    private static RunBundle resumeAndReclaim(
            GraphPostgresTestSupport.GraphTestContext db,
            RunBundle bundle,
            String interruptId,
            String checkpointNs,
            Map<String, Object> payload) {
        db.graphRunMapper().resumeWaitingRun(
                bundle.runId(),
                Map.of(
                        "resume_payloads", Map.of(interruptId, payload),
                        "interrupt_namespaces", Map.of(interruptId, checkpointNs)),
                Instant.now());
        var reclaimed = db.graphRunMapper().claimRunById(bundle.runId(), "tpl-wrk", 60, 120);
        assertNotNull(reclaimed);
        return new RunBundle(
                bundle.runId(),
                bundle.threadId(),
                bundle.branchId(),
                bundle.versionId(),
                reclaimed.getExecutionEpoch(),
                bundle.compiled());
    }

    private static void verifyActorCritic(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId) {
        RunBundle bundle = publishAndCreateRun(
                db, studio, resolver, userId, "actor_critic", Map.of("user_text", "起草发布说明"));
        AtomicInteger actorCalls = new AtomicInteger();
        AtomicInteger criticCalls = new AtomicInteger();
        LlmClient llmClient = new ScriptedLlmClient(req -> {
            String sys = firstSystemMessage(req);
            String user = firstUserMessage(req);
            if (sys.contains("生成器")) {
                int round = actorCalls.incrementAndGet();
                if (round == 1) {
                    assertTrue(user.contains("起草发布说明"), "生成器首轮应收到初始用户输入: " + user);
                } else {
                    assertTrue(user.contains("VERDICT:REVISE 补充变更影响范围"), "生成器修订轮应收到评审意见: " + user);
                }
                return "draft-v" + round;
            }
            int round = criticCalls.incrementAndGet();
            assertTrue(user.contains("draft-v" + round), "评审器应收到本轮草稿: " + user);
            return round == 1 ? "VERDICT:REVISE 补充变更影响范围" : "VERDICT:PASS 质量达标";
        });

        RunExecutionResult result = executeRun(
                db,
                bundle,
                llmClient,
                new RunTrigger.InitialInputTrigger(
                        bundle.threadId(), bundle.branchId(), null, Map.of("user_text", "起草发布说明")));
        assertEquals(GraphRunStatus.COMPLETED, result.status());
        assertEquals(2, actorCalls.get());
        assertEquals(2, criticCalls.get());
        assertEquals("draft-v2", result.finalState().get("draft"));
        assertTrue(String.valueOf(result.finalState().get("critique")).contains("VERDICT:PASS"));
    }

    private static void verifyActorCriticSuperstepCap(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId) {
        RunBundle bundle = publishAndCreateRun(
                db, studio, resolver, userId, "actor_critic", Map.of("user_text", "持续修订测试"));
        AtomicInteger actorCalls = new AtomicInteger();
        LlmClient alwaysReviseClient = new ScriptedLlmClient(req -> {
            String sys = firstSystemMessage(req);
            if (sys.contains("生成器")) {
                return "draft-" + actorCalls.incrementAndGet();
            }
            return "VERDICT:REVISE 仍需继续改进";
        });

        RunExecutionResult result = executeRun(
                db,
                bundle,
                alwaysReviseClient,
                new RunTrigger.InitialInputTrigger(
                        bundle.threadId(), bundle.branchId(), null, Map.of("user_text", "持续修订测试")));
        assertEquals(GraphRunStatus.COMPLETED, result.status());
        assertTrue(actorCalls.get() >= 2, "达到步数上限前应至少执行两轮生成");
        assertTrue(result.superstepsExecuted() <= 10, "应在 meta.superstep >= 8 时收敛结束");
    }

    private static RunBundle publishAndCreateRun(
            GraphPostgresTestSupport.GraphTestContext db,
            StudioGraphService studio,
            GraphVersionResolver resolver,
            String userId,
            String templateSlug,
            Map<String, Object> inputPayload) {
        GraphTemplateEntry tpl = BuiltInDeclarativeTemplateCatalog.templates().stream()
                .filter(entry -> entry.slug().equals(templateSlug))
                .findFirst()
                .orElseThrow();
        String graphSlug = templateSlug + "_" + Ids.newId("g");
        Map<String, Object> spec = new LinkedHashMap<>(tpl.spec());
        spec.put("slug", graphSlug);
        spec.put("name", tpl.name());
        Map<String, Object> created = studio.createGraph(userId, graphSlug, tpl.name(), tpl.description(), spec);
        String graphId = String.valueOf(created.get("id"));
        Map<String, Object> published = studio.publishDraft(userId, graphId, "v1");
        String versionId = String.valueOf(published.get("version_id"));
        Map<String, Object> testRun = studio.createTestRun(userId, graphId, versionId, "prof_test", inputPayload);
        String runId = String.valueOf(testRun.get("run_id"));
        var claimed = db.graphRunMapper().claimRunById(runId, "tpl-wrk", 60, 120);
        assertNotNull(claimed);
        CompiledGraph compiled = resolver.resolveByVersionId(versionId).orElseThrow();
        return new RunBundle(
                runId,
                String.valueOf(testRun.get("thread_id")),
                String.valueOf(testRun.get("branch_id")),
                versionId,
                claimed.getExecutionEpoch(),
                compiled);
    }

    private static RunExecutionResult executeRun(
            GraphPostgresTestSupport.GraphTestContext db,
            RunBundle bundle,
            LlmClient llmClient,
            RunTrigger trigger) {
        LlmNodeRuntime llmRuntime = new LlmNodeRuntime(
                "sess_tpl_test",
                TEST_PROFILE.id(),
                llmClient,
                new StubModelProfileService(),
                null);
        ExecutionRuntimeContext ctx = new ExecutionRuntimeContext(
                bundle.runId(),
                bundle.threadId(),
                bundle.branchId(),
                "tpl-wrk",
                bundle.epoch(),
                new CancellationToken(bundle.runId(), "tpl-wrk", bundle.epoch()),
                GraphStreamSink.NOOP,
                null,
                db.graphStore(),
                null,
                db.artifactStore(),
                bundle.compiled().defaultPolicy(),
                null,
                null,
                bundle.versionId(),
                IdempotencyScope.root(bundle.threadId(), bundle.runId()),
                Map.of(LlmNodeRuntime.class, llmRuntime));
        DefaultPregelRunner runner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
        try {
            return ExecutionRuntimeScope.callWith(
                    ctx,
                    () -> runner.execute(bundle.compiled(), trigger, db.checkpointer()));
        } catch (Exception e) {
            throw new IllegalStateException("执行声明式模板失败: " + bundle.compiled().graphVersionId(), e);
        }
    }

    private static String firstSystemMessage(LlmRequest request) {
        return firstMessageByRole(request, LlmRole.SYSTEM);
    }

    private static String firstUserMessage(LlmRequest request) {
        return firstMessageByRole(request, LlmRole.USER);
    }

    private static String firstMessageByRole(LlmRequest request, LlmRole role) {
        for (LlmMessage message : request.messages()) {
            if (message.role() != role) {
                continue;
            }
            for (LlmContentPart part : message.parts()) {
                if (part instanceof LlmContentPart.TextPart text && text.text() != null) {
                    return text.text();
                }
            }
        }
        return "";
    }

    private static final class StubToolExecutionBridge implements ToolExecutionBridge {

        @Override
        public List<LlmToolDefinition> listToolsForRun(ToolRunView run, ToolOptions options) {
            return List.of();
        }

        @Override
        public PreparedToolCall prepareToolCall(ToolRunView run, ToolExecutionContext context) {
            return PreparedToolCall.failed(
                    context.toolName(),
                    "builtin",
                    false,
                    ToolExecutionResult.error("tool_not_found", "unknown"));
        }

        @Override
        public ToolExecutionResult executePreparedToolCall(
                PreparedToolCall prepared, ToolExecutionContext executionContext) {
            return ToolExecutionResult.error("tool_not_found", "unknown");
        }

        @Override
        public ToolExecutionResult executeToolCall(ToolRunView run, ToolExecutionContext context) {
            return ToolExecutionResult.error("tool_not_found", "unknown");
        }
    }

    private record RunBundle(
            String runId,
            String threadId,
            String branchId,
            String versionId,
            long epoch,
            CompiledGraph compiled) {
    }

    private static final class StubModelProfileService extends ModelProfileService {

        private StubModelProfileService() {
            super(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    (com.athena.config.properties.McpProperties) null,
                    null,
                    null);
        }

        @Override
        public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
            return TEST_PROFILE;
        }
    }

    private static final class ScriptedLlmClient implements LlmClient {

        private final Function<LlmRequest, String> responder;

        private ScriptedLlmClient(Function<LlmRequest, String> responder) {
            this.responder = responder;
        }

        @Override
        public Duration getCancelPollInterval() {
            return Duration.ofSeconds(1);
        }

        @Override
        public LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request) {
            throw new UnsupportedOperationException("complete not used in declarative template test");
        }

        @Override
        public LlmStreamResult stream(
                RuntimeModelProfile runtime,
                LlmRequest request,
                LlmStreamListener listener,
                ExecutionControl control) {
            String text = responder.apply(request);
            return new LlmStreamResult(
                    text,
                    "",
                    List.of(),
                    LlmFinishReason.STOP,
                    new LlmUsage(10, 0, 10, 20));
        }
    }
}
