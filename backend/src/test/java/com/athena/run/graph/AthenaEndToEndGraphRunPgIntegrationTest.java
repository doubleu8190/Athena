package com.athena.run.graph;

import com.athena.common.ThrowingTriConsumer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.execution.ExecutionControl;
import com.athena.config.JacksonConfig;
import com.athena.config.typehandler.JsonbListMapTypeHandler;
import com.athena.config.typehandler.JsonbMapTypeHandler;
import com.athena.config.typehandler.StringArrayTypeHandler;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.RunStreamProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.LeasedCheckpointStore;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.CheckpointWriteMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;
import com.athena.graph.checkpoint.typehandler.ChannelVersionsTypeHandler;
import com.athena.graph.checkpoint.typehandler.NextFrontierTypeHandler;
import com.athena.graph.checkpoint.typehandler.VersionsSeenTypeHandler;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.StreamMode;
import com.athena.run.scheduler.GraphExecutionControlRegistry;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.memory.store.GraphStoreItemMapper;
import com.athena.memory.store.PostgresGraphStore;
import com.athena.llm.client.LlmClient;
import com.athena.llm.client.LlmCompleteResult;
import com.athena.llm.client.LlmFinishReason;
import com.athena.llm.client.LlmRequest;
import com.athena.llm.client.LlmStreamListener;
import com.athena.llm.client.LlmStreamResult;
import com.athena.llm.client.LlmToolCall;
import com.athena.llm.client.LlmToolDefinition;
import com.athena.llm.client.LlmUsage;
import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.llm.model.LlmModels.RuntimeModelProfile;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.enums.RunStatus;
import com.athena.run.graph.GraphContextLoader.LoadedPromptContext;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.message.service.MessageService.ConversationListQuery;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunListQuery;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.run.service.RunService;
import com.athena.run.service.RunStreamNotificationHub;
import com.athena.run.service.RunStreamService;
import com.athena.run.service.SessionHistoryRecallService;
import com.athena.run.worker.RunExecutionOptions.PromptOptions;
import com.athena.session.mapper.SessionMapper;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.runtime.ToolExecutionBridge;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolRunView;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MybatisEnumTypeHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.TypeHandlerRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class AthenaEndToEndGraphRunPgIntegrationTest {

    @Test
    void runsEndToEndSubmitIdempotencyCancelRetryInterruptResumeRecallAndStreamModes()
            throws Exception {
        withIsolatedSchema(
                "athena_e2e_graph",
                (jdbc, tx, sqlSession) -> {
                    seedUserAndSession(jdbc, "u_e2e", "s_e2e");
                    Env env = buildEnv(jdbc, tx, sqlSession);

                    verifySubmitAndIdempotency(env);
                    verifyRunCompletesAndRecalls(env);
                    verifyCancelAndRetryIdempotency(env);
                    verifyStreamModeAuthorization(env);
                    verifyAskUserInterruptAndResume(env);
                    verifyInterruptDecisionEndToEndResume(env);
                    verifyExplicitBranchIsolation(env);
                });
    }

    private void verifySubmitAndIdempotency(Env env) {
        RunSubmitRequest req = new RunSubmitRequest("req_1", "你好 Athena", null, null, null, "mp_stub", null);
        RunResponse first = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                req);
        assertEquals(RunStatus.QUEUED, first.status());

        RunResponse replay = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                req);
        assertEquals(first.id(), replay.id());

        RunSubmitRequest conflictReq =
                new RunSubmitRequest("req_1", "不同内容", null, null, null, "mp_stub", null);
        DomainException idempotencyErr = assertThrows(
                DomainException.class,
                () -> env.runService.createRun(
                "s_e2e",
                "u_e2e",
                conflictReq));
        assertEquals(HttpStatus.CONFLICT, idempotencyErr.getStatus());

        RunSubmitRequest activeReq =
                new RunSubmitRequest("req_2", "第二个并发提交", null, null, null, "mp_stub", null);
        DomainException activeErr = assertThrows(
                DomainException.class,
                () -> env.runService.createRun(
                "s_e2e",
                "u_e2e",
                activeReq));
        assertEquals(HttpStatus.CONFLICT, activeErr.getStatus());
    }

    private void verifyRunCompletesAndRecalls(Env env) {
        env.llmStep.set(0);
        GraphRunEntity claimed = env.graphRunMapper.claimNextQueuedRun("w_e2e", 30);
        assertNotNull(claimed);
        env.scheduler.executeClaimedRun(claimed);

        GraphRunEntity finished = env.graphRunMapper.selectById(claimed.getId());
        assertEquals(GraphRunStatus.COMPLETED, finished.getStatus());

        List<ConversationMessageViewEntity> messages =
                env.messageViewMapper.listByThreadAndBranch(finished.getThreadId(), finished.getBranchId());
        assertTrue(messages.size() >= 2);
        assertFalse(env.stepMetricMapper.listByRunId(finished.getId()).isEmpty());

        Map<String, Object> recall =
                env.recallService.search("s_e2e", "u_e2e", "E2E完成", "messages", 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recalledMsgs = (List<Map<String, Object>>) recall.get("messages");
        assertFalse(recalledMsgs.isEmpty());
    }

    private void verifyCancelAndRetryIdempotency(Env env) {
        RunResponse queued = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_cancel", "会被取消", null, null, null, "mp_stub", null));
        RunResponse cancelled = env.runService.cancelRun("s_e2e", "u_e2e", queued.id());
        assertEquals(RunStatus.CANCELLED, cancelled.status());

        RunRetryRequest retryReq = new RunRetryRequest("req_retry_1", false);
        RunResponse retried1 = env.runService.retryRun("s_e2e", "u_e2e", queued.id(), retryReq);
        RunResponse retried2 = env.runService.retryRun("s_e2e", "u_e2e", queued.id(), retryReq);
        assertEquals(retried1.id(), retried2.id());

        GraphRunEntity claimedRetry = env.graphRunMapper.claimRunById(retried1.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(claimedRetry);
        assertEquals(GraphRunStatus.COMPLETED, env.graphRunMapper.selectById(retried1.id()).getStatus());
    }

    private void verifyStreamModeAuthorization(Env env) {
        DomainException forbidden = assertThrows(
                DomainException.class,
                () -> env.streamService.parseModes("messages,trace", false));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());

        Set<StreamMode> adminModes = env.streamService.parseModes("messages,updates,trace", true);
        assertTrue(adminModes.contains(StreamMode.TRACE));
        assertTrue(adminModes.contains(StreamMode.MESSAGES));
    }

    private void verifyAskUserInterruptAndResume(Env env) {
        env.mode = "ask_user";
        env.llmStep.set(0);
        RunResponse submitted = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_ask", "先询问再回答", null, null, null, "mp_stub", null));

        GraphRunEntity attempt1 = env.graphRunMapper.claimRunById(submitted.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(attempt1);
        RunResponse waiting = env.runService.getRun("s_e2e", "u_e2e", submitted.id());
        assertEquals(RunStatus.WAITING_FOR_USER_ACTION, waiting.status());
        assertEquals(1, waiting.pendingInteractions().size());

        env.jdbc.update(
                "UPDATE graph_runs SET created_at = created_at - interval '2 days',"
                        + " started_at = started_at - interval '2 days',"
                        + " updated_at = updated_at - interval '2 days' WHERE id = ?",
                submitted.id());
        env.scheduler.reclaimExpiredLeases();
        RunResponse stillWaiting = env.runService.getRun("s_e2e", "u_e2e", submitted.id());
        assertEquals(RunStatus.WAITING_FOR_USER_ACTION, stillWaiting.status());

        String ticketId = waiting.pendingInteractions().getFirst().id();
        env.runService.submitInteractions(
                "s_e2e",
                "u_e2e",
                submitted.id(),
                new RunInteractionsSubmitRequest(
                        "req_answer_1",
                        List.of(),
                        List.of(new UserInputAnswerItem(ticketId, "选方案B"))));

        GraphRunEntity attempt2 = env.graphRunMapper.claimRunById(submitted.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(attempt2);
        assertEquals(GraphRunStatus.COMPLETED, env.graphRunMapper.selectById(submitted.id()).getStatus());
    }

    private void verifyInterruptDecisionEndToEndResume(Env env) {
        env.mode = "ask_user";
        env.llmStep.set(0);
        RunResponse submitted =
                env.runService.createRun(
                        "s_e2e",
                        "u_e2e",
                        new RunSubmitRequest(
                                "req_ask_decision",
                                "经单票据决策接口恢复",
                                null,
                                null,
                                null,
                                "mp_stub",
                                null));

        GraphRunEntity attempt1 = env.graphRunMapper.claimRunById(submitted.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(attempt1);
        RunResponse waiting = env.runService.getRun("s_e2e", "u_e2e", submitted.id());
        assertEquals(RunStatus.WAITING_FOR_USER_ACTION, waiting.status());
        String ticketId = waiting.pendingInteractions().getFirst().id();

        env.runService.submitInterruptDecision(
                new com.athena.run.model.RunModels.RunInterruptTarget(
                        "s_e2e", "u_e2e", submitted.id(), ticketId),
                new com.athena.run.model.RunModels.RunInterruptDecisionRequest(
                        "APPROVE", null, null, "经新接口确认", null));

        GraphRunEntity attempt2 = env.graphRunMapper.claimRunById(submitted.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(attempt2);
        assertEquals(
                GraphRunStatus.COMPLETED,
                env.graphRunMapper.selectById(submitted.id()).getStatus());
    }

    private void verifyExplicitBranchIsolation(Env env) {
        com.athena.graph.checkpoint.entity.ThreadEntity thread = env.threadMapper.selectBySessionId("s_e2e");
        assertNotNull(thread);
        String originalActiveBranchId = thread.getActiveBranchId();
        assertNotNull(originalActiveBranchId);

        com.athena.graph.checkpoint.entity.ThreadBranchEntity altBranch =
                new com.athena.graph.checkpoint.entity.ThreadBranchEntity();
        altBranch.setId("br_e2e_alt");
        altBranch.setThreadId(thread.getId());
        altBranch.setName("alt-branch");
        altBranch.setGraphVersionId(thread.getDefaultGraphVersionId());
        altBranch.setStatus(com.athena.graph.checkpoint.enums.ThreadBranchStatus.ACTIVE);
        altBranch.setCreatedAt(java.time.Instant.now());
        altBranch.setUpdatedAt(java.time.Instant.now());
        env.threadBranchMapper.insert(altBranch);

        env.mode = "direct";
        env.llmStep.set(0);
        RunResponse runOnMain = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_br_main", "主分支并发提交", null, null, null, "mp_stub", originalActiveBranchId));
        assertEquals(originalActiveBranchId, runOnMain.branchId());

        // 相同 request_id 更换 branch_id 触发 409 幂等冲突
        DomainException crossBranchConflict = assertThrows(
                DomainException.class,
                () -> env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_br_main", "主分支并发提交", null, null, null, "mp_stub", altBranch.getId())));
        assertEquals(HttpStatus.CONFLICT, crossBranchConflict.getStatus());

        // 主分支处于 QUEUED 活跃态时，向备选分支显式提交 Run 仍应成功，且不修改 threads.active_branch_id
        RunResponse runOnAlt = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_br_alt", "备选分支并发提交", null, null, null, "mp_stub", altBranch.getId()));
        assertEquals(altBranch.getId(), runOnAlt.branchId());
        assertEquals(originalActiveBranchId, env.threadMapper.selectBySessionId("s_e2e").getActiveBranchId());

        // 带首尾空白的相同 branch_id 应命中同一幂等指纹并重放原 Run
        RunResponse trimmedReplay = env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest(
                        "req_br_main", "主分支并发提交", null, null, null, "mp_stub", " " + originalActiveBranchId + " "));
        assertEquals(runOnMain.id(), trimmedReplay.id());

        // 按 branch_id 过滤 listRuns 只返回目标分支 Run；缺省 branch_id 默认回退到 active_branch_id
        var altRuns = env.runService.listRuns(
                new RunListQuery("s_e2e", "u_e2e", altBranch.getId(), null, 10));
        assertEquals(1, altRuns.items().size());
        assertEquals(runOnAlt.id(), altRuns.items().getFirst().id());
        var defaultRuns = env.runService.listRuns(
                new RunListQuery("s_e2e", "u_e2e", null, null, 10));
        assertTrue(defaultRuns.items().stream().allMatch(r -> originalActiveBranchId.equals(r.branchId())));

        // 执行备选分支 Run 并验证按 branch_id 查询消息隔离
        GraphRunEntity claimedAlt = env.graphRunMapper.claimRunById(runOnAlt.id(), "w_e2e", 30);
        env.scheduler.executeClaimedRun(claimedAlt);
        var altMessages = env.messageService.listConversation(
                new ConversationListQuery("s_e2e", "u_e2e", altBranch.getId(), null, 20));
        assertTrue(altMessages.items().stream().allMatch(m -> runOnAlt.id().equals(m.runId())));

        // 已归档分支提交 Run 返回 409 branch_not_active
        com.athena.graph.checkpoint.entity.ThreadBranchEntity archivedBranch =
                new com.athena.graph.checkpoint.entity.ThreadBranchEntity();
        archivedBranch.setId("br_e2e_archived");
        archivedBranch.setThreadId(thread.getId());
        archivedBranch.setName("archived-branch");
        archivedBranch.setGraphVersionId(thread.getDefaultGraphVersionId());
        archivedBranch.setStatus(com.athena.graph.checkpoint.enums.ThreadBranchStatus.ARCHIVED);
        archivedBranch.setCreatedAt(java.time.Instant.now());
        archivedBranch.setUpdatedAt(java.time.Instant.now());
        env.threadBranchMapper.insert(archivedBranch);
        DomainException archivedErr = assertThrows(
                DomainException.class,
                () -> env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_br_archived", "归档分支提交", null, null, null, "mp_stub", archivedBranch.getId())));
        assertEquals(HttpStatus.CONFLICT, archivedErr.getStatus());
        assertEquals("branch_not_active", archivedErr.getCode());

        // 非本会话的 branch_id 在创建 Run / 查询 Run / 查询消息时均返回 404 branch_not_found
        DomainException createNotFound = assertThrows(
                DomainException.class,
                () -> env.runService.createRun(
                "s_e2e",
                "u_e2e",
                new RunSubmitRequest("req_br_missing", "不存在分支", null, null, null, "mp_stub", "br_foreign")));
        assertEquals(HttpStatus.NOT_FOUND, createNotFound.getStatus());
        DomainException listRunsNotFound = assertThrows(
                DomainException.class,
                () -> env.runService.listRuns(new RunListQuery("s_e2e", "u_e2e", "br_foreign", null, 10)));
        assertEquals(HttpStatus.NOT_FOUND, listRunsNotFound.getStatus());
        DomainException listMsgsNotFound = assertThrows(
                DomainException.class,
                () -> env.messageService.listConversation(
                        new ConversationListQuery("s_e2e", "u_e2e", "br_foreign", null, 20)));
        assertEquals(HttpStatus.NOT_FOUND, listMsgsNotFound.getStatus());

        // 清理主分支遗留的排队 Run，保持后续状态干净
        env.runService.cancelRun("s_e2e", "u_e2e", runOnMain.id());
    }

    private static Env buildEnv(JdbcTemplate jdbc, TransactionTemplate tx, SqlSessionTemplate sqlSession) {
        SessionMapper sessionMapper = sqlSession.getMapper(SessionMapper.class);
        ThreadMapper threadMapper = sqlSession.getMapper(ThreadMapper.class);
        ThreadBranchMapper threadBranchMapper = sqlSession.getMapper(ThreadBranchMapper.class);
        GraphRunMapper graphRunMapper = sqlSession.getMapper(GraphRunMapper.class);
        CheckpointMapper checkpointMapper = sqlSession.getMapper(CheckpointMapper.class);
        CheckpointBlobMapper checkpointBlobMapper = sqlSession.getMapper(CheckpointBlobMapper.class);
        CheckpointWriteMapper checkpointWriteMapper = sqlSession.getMapper(CheckpointWriteMapper.class);
        GraphArtifactMapper artifactMapper = sqlSession.getMapper(GraphArtifactMapper.class);
        InterruptTicketMapper ticketMapper = sqlSession.getMapper(InterruptTicketMapper.class);
        ToolEffectLedgerMapper ledgerMapper = sqlSession.getMapper(ToolEffectLedgerMapper.class);
        GraphStoreItemMapper storeMapper = sqlSession.getMapper(GraphStoreItemMapper.class);
        ConversationMessageViewMapper messageViewMapper =
                sqlSession.getMapper(ConversationMessageViewMapper.class);
        ToolCallAuditMapper auditMapper = sqlSession.getMapper(ToolCallAuditMapper.class);
        RunStepMetricMapper stepMetricMapper = sqlSession.getMapper(RunStepMetricMapper.class);
        RunRequestMapper runRequestMapper = sqlSession.getMapper(RunRequestMapper.class);
        SystemPromptSettingMapper promptSettingMapper =
                sqlSession.getMapper(SystemPromptSettingMapper.class);

        GraphArtifactStore artifactStore = new GraphArtifactStore(artifactMapper, null);
        PostgresGraphStore graphStore = new PostgresGraphStore(storeMapper, null);
        PostgresCqrsProjector projector =
                new PostgresCqrsProjector(
                        messageViewMapper, auditMapper, stepMetricMapper, threadBranchMapper);
        LeasedCheckpointStore checkpointer = new LeasedCheckpointStore(
                graphRunMapper,
                threadBranchMapper,
                checkpointMapper,
                checkpointBlobMapper,
                checkpointWriteMapper,
                ticketMapper,
                tx,
                new StateCodecRegistry(),
                projector);

        ModelProfileService stubProfileService = new StubModelProfileService();
        AtomicInteger llmStep = new AtomicInteger(0);
        Env env = new Env();
        LlmClient stubLlm = new LlmClient() {
            @Override
            public Duration getCancelPollInterval() {
                return Duration.ofSeconds(1);
            }

            @Override
            public LlmCompleteResult complete(RuntimeModelProfile runtime, LlmRequest request) {
                return new LlmCompleteResult("summary", LlmFinishReason.STOP, new LlmUsage(0, 0, 0));
            }

            @Override
            public LlmStreamResult stream(
                    RuntimeModelProfile runtime,
                    LlmRequest request,
                    LlmStreamListener listener,
                    ExecutionControl control) {
                int step = llmStep.getAndIncrement();
                if ("ask_user".equals(env.mode) && step == 0) {
                    LlmToolCall ask = new LlmToolCall(
                            "tc_ask_1", "request_user_input", "{\"question\":\"请选择方案\"}");
                    return new LlmStreamResult("", "", List.of(ask), LlmFinishReason.TOOL_CALLS, new LlmUsage(0, 0, 0));
                }
                listener.onContentDelta("E2E完成");
                return new LlmStreamResult("E2E完成", "", List.of(), LlmFinishReason.STOP, new LlmUsage(0, 0, 0));
            }
        };
        ToolExecutionBridge stubBridge = new StubToolExecutionBridge();
        GraphContextLoader stubContextLoader = new GraphContextLoader(null, null, null, null, null, null, null) {
            @Override
            public LoadedPromptContext loadMainContext(GraphRunEntity run, PromptOptions promptOptions) {
                return new LoadedPromptContext("SYS", "");
            }

            @Override
            public String loadSubagentSystemPrompt(String subagentPrompt) {
                return "SUB";
            }
        };
        AthenaToolPipelineFactory pipelineFactory = new AthenaToolPipelineFactory(
                stubBridge, null, null, artifactStore);
        AthenaGraphRunRuntimeFactory runtimeFactory = new AthenaGraphRunRuntimeFactory(
                stubProfileService,
                stubLlm,
                stubBridge,
                pipelineFactory,
                artifactStore,
                ledgerMapper,
                stubContextLoader,
                RunWorkerProperties.defaults(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                sqlSession.getMapper(com.athena.graph.checkpoint.mapper.GraphVersionMapper.class),
                sqlSession.getMapper(com.athena.graph.checkpoint.mapper.GraphDefinitionMapper.class));
        GraphRunScheduler scheduler = new GraphRunScheduler(
                graphRunMapper,
                checkpointer,
                new DefaultPregelRunner(GraphWorkerProperties.defaults()),
                new GraphExecutionControlRegistry(),
                GraphWorkerProperties.defaults(),
                graphStore,
                artifactStore,
                runtimeFactory);

        env.runService = new RunService(
                new com.athena.session.service.SessionAccessService(sessionMapper),
                threadMapper,
                threadBranchMapper,
                graphRunMapper,
                ticketMapper,
                runRequestMapper,
                promptSettingMapper,
                stubProfileService,
                null,
                null,
                null,
                new com.athena.run.service.RunQueryService(
                        graphRunMapper,
                        threadMapper,
                        ticketMapper,
                        auditMapper,
                        artifactStore),
                com.athena.graph.timetravel.GraphVersionBindingResolver.fallbackOnly(),
                Clock.systemUTC(),
                new com.athena.run.service.RedisRunStreamNotifier(null));
        env.streamService = new RunStreamService(
                new com.athena.session.service.SessionAccessService(sessionMapper),
                graphRunMapper,
                ticketMapper,
                null,
                new RunStreamNotificationHub(),
                JacksonConfig.sharedJsonMapper(),
                RunStreamProperties.defaults());
        env.recallService = new SessionHistoryRecallService(messageViewMapper, auditMapper, artifactStore);
        env.messageService = new com.athena.message.service.MessageService(
                messageViewMapper,
                threadMapper,
                threadBranchMapper,
                stepMetricMapper,
                new com.athena.session.service.SessionAccessService(sessionMapper));
        env.threadMapper = threadMapper;
        env.threadBranchMapper = threadBranchMapper;
        env.graphRunMapper = graphRunMapper;
        env.messageViewMapper = messageViewMapper;
        env.stepMetricMapper = stepMetricMapper;
        env.scheduler = scheduler;
        env.jdbc = jdbc;
        env.llmStep = llmStep;
        return env;
    }

    private static final class Env {
        RunService runService;
        RunStreamService streamService;
        SessionHistoryRecallService recallService;
        com.athena.message.service.MessageService messageService;
        ThreadMapper threadMapper;
        ThreadBranchMapper threadBranchMapper;
        GraphRunMapper graphRunMapper;
        ConversationMessageViewMapper messageViewMapper;
        RunStepMetricMapper stepMetricMapper;
        GraphRunScheduler scheduler;
        JdbcTemplate jdbc;
        AtomicInteger llmStep;
        String mode = "direct";
    }

    private static final class StubModelProfileService extends ModelProfileService {
        StubModelProfileService() {
            super(null, null, null, null, null, null, null, McpProperties.defaults(), LlmProperties.defaults(), Clock.systemUTC());
        }

        @Override
        public ModelSnapshot buildModelSnapshot(String profileId) {
            return new ModelSnapshot(
                    "mp_stub", "prov_1", "openai", LlmProtocol.CHAT_COMPLETIONS,
                    "stub", "stub-model", "default", false, 1, 128000,
                    TokenizerEncoding.O200K_BASE, true, true, true, 4096, 30, 60, 4, null);
        }

        @Override
        public RuntimeModelProfile resolveRuntimeCredentials(String profileId) {
            return new RuntimeModelProfile(
                    "mp_stub", "prov_1", "openai", LlmProtocol.CHAT_COMPLETIONS,
                    "stub", "http://127.0.0.1:1", "stub-model", "sk-test", 128000,
                    TokenizerEncoding.O200K_BASE, true, true, true, 4096, 30, 60, 4, null, null, false, 1);
        }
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

    private static void seedUserAndSession(JdbcTemplate jdbc, String userId, String sessionId) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update(
                "INSERT INTO users (id, status, auth_provider, created_at, updated_at)"
                        + " VALUES (?, 'active', 'mock', ?, ?)",
                userId, now, now);
        jdbc.update(
                "INSERT INTO sessions (id, owner_id, title, origin, created_at, updated_at)"
                        + " VALUES (?, ?, 'E2E', 'user', ?, ?)",
                sessionId, userId, now, now);
    }

    private static void withIsolatedSchema(
            String prefix,
            ThrowingTriConsumer<JdbcTemplate, TransactionTemplate, SqlSessionTemplate> action)
            throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties defaults = Objects.requireNonNull(yaml.getObject());
        StandardEnvironment env = new StandardEnvironment();
        String url = env.resolvePlaceholders(defaults.getProperty("spring.datasource.url"));
        String user = env.resolvePlaceholders(defaults.getProperty("spring.datasource.username"));
        String pass = env.resolvePlaceholders(defaults.getProperty("spring.datasource.password"));

        if (!ensurePostgresReachable(url, user, pass)) {
            return;
        }

        DriverManagerDataSource adminDs = new DriverManagerDataSource(url, user, pass);
        JdbcTemplate adminJdbc = new JdbcTemplate(adminDs);
        String schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "");
        adminJdbc.execute("CREATE SCHEMA " + schema);
        try {
            String sep = url.contains("?") ? "&" : "?";
            DriverManagerDataSource ds =
                    new DriverManagerDataSource(
                            url + sep + "currentSchema=" + schema + ",public", user, pass);
            Flyway.configure()
                    .dataSource(ds)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .load()
                    .migrate();
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            action.accept(new JdbcTemplate(ds), tx, createSqlSession(ds));
        } finally {
            adminJdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static SqlSessionTemplate createSqlSession(DriverManagerDataSource ds) throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.setDefaultEnumTypeHandler(MybatisEnumTypeHandler.class);
        TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
        registry.register(JsonbMapTypeHandler.class);
        registry.register(StringArrayTypeHandler.class);
        registry.register(JsonbListMapTypeHandler.class);
        registry.register(ChannelVersionsTypeHandler.class);
        registry.register(VersionsSeenTypeHandler.class);
        registry.register(NextFrontierTypeHandler.class);

        configuration.addMapper(SessionMapper.class);
        configuration.addMapper(ThreadMapper.class);
        configuration.addMapper(ThreadBranchMapper.class);
        configuration.addMapper(GraphRunMapper.class);
        configuration.addMapper(CheckpointMapper.class);
        configuration.addMapper(CheckpointBlobMapper.class);
        configuration.addMapper(CheckpointWriteMapper.class);
        configuration.addMapper(GraphArtifactMapper.class);
        configuration.addMapper(InterruptTicketMapper.class);
        configuration.addMapper(ToolEffectLedgerMapper.class);
        configuration.addMapper(GraphStoreItemMapper.class);
        configuration.addMapper(ConversationMessageViewMapper.class);
        configuration.addMapper(ToolCallAuditMapper.class);
        configuration.addMapper(RunStepMetricMapper.class);
        configuration.addMapper(RunRequestMapper.class);
        configuration.addMapper(SystemPromptSettingMapper.class);
        configuration.addMapper(com.athena.graph.checkpoint.mapper.GraphVersionMapper.class);
        configuration.addMapper(com.athena.graph.checkpoint.mapper.GraphDefinitionMapper.class);

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.POSTGRE_SQL));

        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(ds);
        factoryBean.setConfiguration(configuration);
        factoryBean.setPlugins(interceptor);
        GlobalConfig globalConfig = new GlobalConfig();
        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
        dbConfig.setIdType(IdType.INPUT);
        globalConfig.setDbConfig(dbConfig);
        factoryBean.setGlobalConfig(globalConfig);

        SqlSessionFactory factory = Objects.requireNonNull(factoryBean.getObject());
        return new SqlSessionTemplate(factory);
    }

    private static boolean ensurePostgresReachable(String url, String user, String pass) {
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", pass);
        props.setProperty("connectTimeout", "2");
        props.setProperty("loginTimeout", "2");
        try (Connection ignored = DriverManager.getConnection(url, props)) {
            return true;
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL unavailable: " + e.getMessage());
            return false;
        }
    }
}
