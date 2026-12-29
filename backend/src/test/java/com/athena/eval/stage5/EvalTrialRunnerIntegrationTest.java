package com.athena.eval.stage5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.EvalProperties;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.config.properties.LlmProperties;
import com.athena.config.properties.McpProperties;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.grader.EvalGraderEngine;
import com.athena.eval.grader.GraphTrialEvidenceCollector;
import com.athena.eval.grader.LlmJudgeGrader;
import com.athena.eval.grader.RuleGraderEvaluator;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalGraderResultMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.service.EvalRunComparisonService;
import com.athena.eval.service.EvalRunService;
import com.athena.eval.snapshot.EvalCheckpointSnapshotService;
import com.athena.eval.snapshot.EvalSnapshotMaterializer;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotCreateRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;
import com.athena.eval.worker.EvalForkReplayExecutor;
import com.athena.eval.worker.EvalGraphCompatibilityValidator;
import com.athena.eval.worker.EvalTrialFixtureManager;
import com.athena.eval.worker.EvalTrialRunner;
import com.athena.graph.api.DefaultWorkflowCommandFacade;
import com.athena.graph.api.DefaultWorkflowQueryFacade;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.LeasedCheckpointStore;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.CheckpointWriteMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.CompiledGraph;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.LastValueChannel;
import com.athena.graph.core.StateCodecRegistry;
import com.athena.graph.core.StateUpdate;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphSpecModels.GraphSpec;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.studio.BuiltInCodeGraphBootstrap;
import com.athena.graph.timetravel.GraphVersionBindingResolver;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.llm.mapper.LlmDefaultModelProfileMapper;
import com.athena.llm.mapper.LlmModelProfileVersionMapper;
import com.athena.llm.mapper.LlmProviderMapper;
import com.athena.llm.service.ModelProfileService;
import com.athena.run.graph.AthenaGraphRunRuntimeFactory;
import com.athena.run.graph.AthenaToolPipelineFactory;
import com.athena.run.mapper.RunRequestMapper;
import com.athena.run.scheduler.GraphExecutionControlRegistry;
import com.athena.run.scheduler.GraphRunScheduler;
import com.athena.run.service.RunQueryService;
import com.athena.run.service.RunService;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.service.SessionAccessService;
import com.athena.systemprompt.mapper.SystemPromptSettingMapper;
import com.athena.tool.pipeline.ToolEffectLedgerMapper;

import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

class EvalTrialRunnerIntegrationTest {

    @Test
    void forkReplayTrialRunsFullRealPipelineAndPersistsCompletedTrial() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("trial_fork", ctx -> {
            String userId = "trial_fork_u_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            AuthContext actor = superAdminActor(userId, now);

            CompiledGraph forkGraph =
                    new StateGraphBuilder()
                            .channel(LastValueChannel.of("working_context", String.class, ""))
                            .channel(LastValueChannel.of("final_reply", String.class, ""))
                            .addNode(
                                    "decide",
                                    (s, c) -> StateUpdate.of(Map.of("final_reply", "fork_done")))
                            .entryPoint("decide")
                            .addEdge("decide", GraphConstants.END)
                            .compile("gv_trial_fork_" + Ids.newId("g"));

            RuntimeWiring wiring = buildRealWiring(ctx, forkGraph, false, userId, now);

            String srcSessionId = Ids.newId("ses");
            ctx.seedSession(srcSessionId, userId);
            String srcThreadId = Ids.newId("thr");
            String srcBranchId = Ids.newId("br");
            String srcCkptId = Ids.newId("ckpt");
            ThreadEntity srcThread = new ThreadEntity();
            srcThread.setId(srcThreadId);
            srcThread.setSessionId(srcSessionId);
            srcThread.setOwnerId(userId);
            srcThread.setDefaultGraphVersionId(forkGraph.graphVersionId());
            srcThread.setCreatedAt(now);
            srcThread.setUpdatedAt(now);
            ctx.mapper(ThreadMapper.class).insert(srcThread);

            ThreadBranchEntity srcBranch = new ThreadBranchEntity();
            srcBranch.setId(srcBranchId);
            srcBranch.setThreadId(srcThreadId);
            srcBranch.setName("main");
            srcBranch.setForkCheckpointId(srcCkptId);
            srcBranch.setHeadCheckpointId(srcCkptId);
            srcBranch.setStatus(ThreadBranchStatus.ACTIVE);
            srcBranch.setCreatedAt(now);
            srcBranch.setUpdatedAt(now);
            ctx.mapper(ThreadBranchMapper.class).insert(srcBranch);
            srcThread.setActiveBranchId(srcBranchId);
            ctx.mapper(ThreadMapper.class).updateById(srcThread);

            long blobVer = ctx.mapper(CheckpointBlobMapper.class).nextBlobVersion();
            CheckpointBlobEntity blob = new CheckpointBlobEntity();
            blob.setThreadId(srcThreadId);
            blob.setCheckpointNs("");
            blob.setChannelName("working_context");
            blob.setVersion(blobVer);
            byte[] baselineBytes = JacksonConfig.sharedJsonMapper().writeValueAsBytes("baseline");
            blob.setCodec("json");
            blob.setSchemaVersion(1);
            blob.setPayloadSha256(Hashes.sha256Hex(baselineBytes));
            blob.setByteSize((long) baselineBytes.length);
            blob.setPayloadBytes(baselineBytes);
            blob.setCreatedAt(now);
            ctx.mapper(CheckpointBlobMapper.class).insert(blob);

            ctx.seedGraphRun(
                    "run_src_fork",
                    srcThreadId,
                    srcBranchId,
                    srcSessionId,
                    userId,
                    forkGraph.graphVersionId());
            CheckpointEntity srcCk = new CheckpointEntity();
            srcCk.setThreadId(srcThreadId);
            srcCk.setCheckpointNs("");
            srcCk.setCheckpointId(srcCkptId);
            srcCk.setGraphVersionId(forkGraph.graphVersionId());
            srcCk.setRunId("run_src_fork");
            srcCk.setSuperstep(1);
            srcCk.setStatus(CheckpointStatus.COMMITTED);
            srcCk.setChannelVersions(Map.of("working_context", blobVer));
            srcCk.setVersionsSeen(Map.of());
            srcCk.setNextFrontier(new NextFrontier(List.of(), List.of("decide"), Map.of(), Map.of()));
            srcCk.setMetadata(Map.of());
            srcCk.setCreatedAt(now);
            ctx.mapper(CheckpointMapper.class).insert(srcCk);

            CheckpointSnapshotResponse snapshot =
                    wiring.snapshotService()
                            .createSnapshot(
                                    actor,
                                    new CheckpointSnapshotCreateRequest(
                                            srcThreadId,
                                            srcCkptId,
                                            "",
                                            "decide",
                                            true,
                                            null,
                                            null,
                                            null,
                                            "fork_trial_snap",
                                            null,
                                            null,
                                            null));

            EvalTrialEntity trial =
                    seedEvalRunAndTrial(
                            ctx,
                            userId,
                            now,
                            EvalCaseKind.CHECKPOINT_FORK,
                            new EvalCasePayload(
                                    null,
                                    "fork_case",
                                    "fork trial test",
                                    null,
                                    null,
                                    EvalCaseKind.CHECKPOINT_FORK,
                                    snapshot.id(),
                                    ContextSetup.EMPTY,
                                    List.of(),
                                    List.of(),
                                    ApprovalPolicy.EMPTY,
                                    List.of()),
                            new ExecutionOverrides(
                                    null, null, null, null, null, null, null, null, null, null,
                                    null, null, null, null, null, forkGraph.graphVersionId(),
                                    null, null, null, null, null, null));

            wiring.trialRunner().executeTrial(trial);

            EvalTrialEntity persisted =
                    ctx.mapper(EvalTrialMapper.class).selectById(trial.getId());
            assertEquals(EvalTrialStatus.COMPLETED, persisted.getStatus());
            assertEquals(Boolean.TRUE, persisted.getAutoPassed());
            assertEquals(Boolean.TRUE, persisted.getFinalPassed());
            assertEquals(1, persisted.getRunIds().size());
            assertNotNull(persisted.getHeadCheckpointId());
            assertEquals(forkGraph.graphVersionId(), persisted.getGraphVersionId());

            GraphRunEntity forkRun =
                    ctx.mapper(GraphRunMapper.class).selectById(persisted.getRunIds().get(0));
            assertNotNull(forkRun);
            assertEquals(GraphRunStatus.COMPLETED, forkRun.getStatus());

            EvalRunEntity persistedEvalRun =
                    ctx.mapper(EvalRunMapper.class).selectById(trial.getEvalRunId());
            assertEquals(EvalRunStatus.COMPLETED, persistedEvalRun.getStatus());
        });
    }

    @Test
    void multiTurnTrialDrivesRealRunServiceAndSchedulerAndPersistsCompletedTrial()
            throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("trial_turn", ctx -> {
            String userId = "trial_turn_u_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();

            CompiledGraph convGraph =
                    new StateGraphBuilder()
                            .channel(LastValueChannel.of("final_reply", String.class, ""))
                            .addNode(
                                    "respond",
                                    (s, c) -> StateUpdate.of(Map.of("final_reply", "turn_done")))
                            .entryPoint("respond")
                            .addEdge("respond", GraphConstants.END)
                            .compile("gv_trial_conv_" + Ids.newId("g"));

            RuntimeWiring wiring = buildRealWiring(ctx, convGraph, true, userId, now);
            String modelProfileId = seedModelProfile(ctx, now);

            EvalCasePayload payload =
                    new EvalCasePayload(
                            null,
                            "conv_case",
                            "conversation trial test",
                            null,
                            null,
                            EvalCaseKind.CONVERSATION,
                            null,
                            ContextSetup.EMPTY,
                            List.of(EvalTurn.user("hello eval")),
                            List.of(),
                            ApprovalPolicy.EMPTY,
                            List.of());
            EvalTrialEntity trial =
                    seedEvalRunAndTrial(
                            ctx,
                            userId,
                            now,
                            EvalCaseKind.CONVERSATION,
                            payload,
                            new ExecutionOverrides(
                                    modelProfileId, null, null, null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null, null, null,
                                    null, null, null));

            wiring.trialRunner().executeTrial(trial);

            EvalTrialEntity persisted =
                    ctx.mapper(EvalTrialMapper.class).selectById(trial.getId());
            assertEquals(EvalTrialStatus.COMPLETED, persisted.getStatus());
            assertEquals(Boolean.TRUE, persisted.getAutoPassed());
            assertEquals(Boolean.TRUE, persisted.getFinalPassed());
            assertEquals(1, persisted.getRunIds().size());
            assertNotNull(persisted.getSessionId());

            GraphRunEntity executedRun =
                    ctx.mapper(GraphRunMapper.class).selectById(persisted.getRunIds().get(0));
            assertNotNull(executedRun);
            assertEquals(GraphRunStatus.COMPLETED, executedRun.getStatus());
            assertNotNull(executedRun.getHeadCheckpointId());
            assertEquals(trial.getId(), executedRun.getEvalTrialId());
            assertTrue(executedRun.getExecutionEpoch() >= 1L);

            EvalRunEntity persistedEvalRun =
                    ctx.mapper(EvalRunMapper.class).selectById(trial.getEvalRunId());
            assertEquals(EvalRunStatus.COMPLETED, persistedEvalRun.getStatus());
        });
    }

    @Test
    void conversationTrialRejectsTurnsBeyondMaxTurnsBudget() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("trial_maxturns", ctx -> {
            String userId = "trial_maxturns_u_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            CompiledGraph convGraph =
                    new StateGraphBuilder()
                            .channel(LastValueChannel.of("final_reply", String.class, ""))
                            .addNode(
                                    "respond",
                                    (s, c) -> StateUpdate.of(Map.of("final_reply", "turn_done")))
                            .entryPoint("respond")
                            .addEdge("respond", GraphConstants.END)
                            .compile("gv_trial_maxturns_" + Ids.newId("g"));
            RuntimeWiring wiring = buildRealWiring(ctx, convGraph, true, userId, now);
            String modelProfileId = seedModelProfile(ctx, now);

            EvalCasePayload payload =
                    new EvalCasePayload(
                            null,
                            "conv_max_turns",
                            "budget max turns test",
                            null,
                            null,
                            EvalCaseKind.CONVERSATION,
                            null,
                            ContextSetup.EMPTY,
                            List.of(EvalTurn.user("first turn"), EvalTurn.user("second turn")),
                            List.of(),
                            ApprovalPolicy.EMPTY,
                            List.of());
            BudgetConfig budget = new BudgetConfig(null, null, null, null, null, 1, null, null);
            EvalTrialEntity trial =
                    seedEvalRunAndTrial(
                            ctx,
                            userId,
                            now,
                            EvalCaseKind.CONVERSATION,
                            payload,
                            new ExecutionOverrides(
                                    modelProfileId, null, null, null, null, null, null, null, null,
                                    null, null, null, null, null, null, null, null, null, null,
                                    null, null, null),
                            budget);

            wiring.trialRunner().executeTrial(trial);

            EvalTrialEntity persisted =
                    ctx.mapper(EvalTrialMapper.class).selectById(trial.getId());
            assertEquals(EvalTrialStatus.FAILED, persisted.getStatus());
            assertEquals("eval_trial_max_turns_exceeded", persisted.getErrorMessage());
            assertEquals(Boolean.FALSE, persisted.getFinalPassed());
            assertTrue(persisted.getRunIds().isEmpty());
            assertEquals(null, persisted.getSessionId());
        });
    }

    private record RuntimeWiring(
            EvalCheckpointSnapshotService snapshotService,
            EvalTrialRunner trialRunner) {}

    private static RuntimeWiring buildRealWiring(
            EvalStage5PostgresSupport.Context ctx,
            CompiledGraph graph,
            boolean bindAsDefaultConversationGraph,
            String createdBy,
            Instant now) {
        String graphDefId;
        if (bindAsDefaultConversationGraph) {
            GraphDefinitionEntity existing =
                    ctx.mapper(GraphDefinitionMapper.class)
                            .selectBySlug(BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
            if (existing != null) {
                graphDefId = existing.getId();
            } else {
                graphDefId = Ids.newId("gd");
                GraphDefinitionEntity def = new GraphDefinitionEntity();
                def.setId(graphDefId);
                def.setSlug(BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
                def.setName("Trial Test Graph");
                def.setKind(GraphKind.DECLARATIVE);
                def.setCreatedAt(now);
                def.setUpdatedAt(now);
                ctx.mapper(GraphDefinitionMapper.class).insert(def);
            }
        } else {
            graphDefId = Ids.newId("gd");
            GraphDefinitionEntity def = new GraphDefinitionEntity();
            def.setId(graphDefId);
            def.setSlug("trial-graph-" + graphDefId);
            def.setName("Trial Test Graph");
            def.setKind(GraphKind.CODE);
            def.setCreatedAt(now);
            def.setUpdatedAt(now);
            ctx.mapper(GraphDefinitionMapper.class).insert(def);
        }

        GraphVersionEntity ver = new GraphVersionEntity();
        ver.setId(graph.graphVersionId());
        ver.setGraphId(graphDefId);
        ver.setVersionNo(bindAsDefaultConversationGraph ? 999 : 1);
        ver.setSpec(
                new GraphSpec(
                        1,
                        null,
                        null,
                        bindAsDefaultConversationGraph ? "respond" : "decide",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null));
        ver.setIrSha256("sha_" + graph.graphVersionId());
        ver.setStatus(GraphVersionStatus.PUBLISHED);
        ver.setCreatedBy(createdBy);
        ver.setPublishedAt(now);
        ver.setCreatedAt(now);
        ctx.mapper(GraphVersionMapper.class).insert(ver);

        GraphDefinitionEntity updateDef = new GraphDefinitionEntity();
        updateDef.setId(graphDefId);
        updateDef.setActiveVersionId(graph.graphVersionId());
        updateDef.setKind(GraphKind.DECLARATIVE);
        updateDef.setUpdatedAt(now);
        ctx.mapper(GraphDefinitionMapper.class).updateById(updateDef);

        GraphVersionResolver resolver =
                new GraphVersionResolver(
                        ctx.mapper(GraphVersionMapper.class),
                        new CelExpressionEngine(),
                        new DeclarativeNodeActionRegistry(List.of()));
        resolver.registerCodeGraph(graph);

        GraphArtifactStore artifactStore =
                new GraphArtifactStore(ctx.mapper(GraphArtifactMapper.class), null);
        AthenaToolPipelineFactory pipelineFactory =
                new AthenaToolPipelineFactory(null, null, null, artifactStore);
        AthenaGraphRunRuntimeFactory runtimeFactory =
                new AthenaGraphRunRuntimeFactory(
                        null,
                        null,
                        null,
                        pipelineFactory,
                        artifactStore,
                        ctx.mapper(ToolEffectLedgerMapper.class),
                        null,
                        RunWorkerProperties.defaults(),
                        null,
                        resolver,
                        null,
                        null,
                        null,
                        null,
                        null,
                        ctx.mapper(GraphVersionMapper.class),
                        ctx.mapper(GraphDefinitionMapper.class));
        LeasedCheckpointStore checkpointer =
                new LeasedCheckpointStore(
                        ctx.mapper(GraphRunMapper.class),
                        ctx.mapper(ThreadBranchMapper.class),
                        ctx.mapper(CheckpointMapper.class),
                        ctx.mapper(CheckpointBlobMapper.class),
                        ctx.mapper(CheckpointWriteMapper.class),
                        ctx.mapper(InterruptTicketMapper.class),
                        ctx.tx(),
                        new StateCodecRegistry(),
                        new PostgresCqrsProjector(
                                ctx.mapper(ConversationMessageViewMapper.class),
                                ctx.mapper(ToolCallAuditMapper.class),
                                ctx.mapper(RunStepMetricMapper.class),
                                null),
                        ctx.mapper(ThreadMapper.class),
                        null);
        DefaultPregelRunner pregelRunner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
        GraphRunScheduler scheduler =
                new GraphRunScheduler(
                        ctx.mapper(GraphRunMapper.class),
                        checkpointer,
                        pregelRunner,
                        new GraphExecutionControlRegistry(),
                        GraphWorkerProperties.defaults(),
                        null,
                        artifactStore,
                        runtimeFactory);

        SessionAccessService sessionAccessService =
                new SessionAccessService(ctx.mapper(SessionMapper.class));
        DefaultWorkflowQueryFacade queryFacade =
                new DefaultWorkflowQueryFacade(
                        ctx.mapper(GraphRunMapper.class),
                        ctx.mapper(CheckpointMapper.class),
                        ctx.mapper(CheckpointBlobMapper.class),
                        ctx.mapper(RunStepMetricMapper.class),
                        ctx.mapper(InterruptTicketMapper.class),
                        ctx.mapper(ConversationMessageViewMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        null,
                        null);
        DefaultWorkflowCommandFacade commandFacade =
                new DefaultWorkflowCommandFacade(null, null, ctx.mapper(GraphRunMapper.class));
        TimeTravelService timeTravelService =
                new TimeTravelService(
                        ctx.mapper(ThreadMapper.class),
                        ctx.mapper(ThreadBranchMapper.class),
                        ctx.mapper(CheckpointMapper.class),
                        ctx.mapper(CheckpointBlobMapper.class),
                        ctx.mapper(GraphRunMapper.class),
                        ctx.mapper(ConversationMessageViewMapper.class),
                        ctx.mapper(GraphVersionMapper.class),
                        Clock.systemUTC());
        EvalCheckpointSnapshotService snapshotService =
                new EvalCheckpointSnapshotService(
                        ctx.mapper(CheckpointMapper.class),
                        ctx.mapper(CheckpointBlobMapper.class),
                        ctx.mapper(GraphArtifactMapper.class),
                        artifactStore,
                        ctx.mapper(RunStepMetricMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        ctx.mapper(EvalCheckpointSnapshotMapper.class),
                        ctx.mapper(EvalCaseDraftMapper.class),
                        Clock.systemUTC());
        EvalSnapshotMaterializer materializer =
                new EvalSnapshotMaterializer(
                        ctx.mapper(EvalCheckpointSnapshotMapper.class),
                        sessionAccessService,
                        ctx.mapper(ThreadMapper.class),
                        ctx.mapper(ThreadBranchMapper.class),
                        ctx.mapper(CheckpointMapper.class),
                        ctx.mapper(CheckpointBlobMapper.class),
                        ctx.mapper(GraphArtifactMapper.class),
                        ctx.mapper(GraphRunMapper.class),
                        Clock.systemUTC());
        EvalForkReplayExecutor forkExecutor =
                new EvalForkReplayExecutor(
                        ctx.mapper(EvalCheckpointSnapshotMapper.class),
                        materializer,
                        new EvalGraphCompatibilityValidator(resolver),
                        timeTravelService,
                        queryFacade,
                        commandFacade,
                        ctx.mapper(RunStepMetricMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        scheduler,
                        null,
                        Clock.systemUTC());
        EvalRunComparisonService comparisonService =
                new EvalRunComparisonService(
                        ctx.mapper(EvalTrialMapper.class),
                        ctx.mapper(EvalVersionCaseMapper.class));
        EvalRunService evalRunService =
                new EvalRunService(
                        null,
                        ctx.mapper(EvalVersionCaseMapper.class),
                        ctx.mapper(EvalRunMapper.class),
                        ctx.mapper(EvalTrialMapper.class),
                        ctx.mapper(EvalGraderResultMapper.class),
                        ctx.mapper(ConversationMessageViewMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        Clock.systemUTC(),
                        null,
                        null,
                        comparisonService);
        EvalTrialFixtureManager fixtureManager =
                new EvalTrialFixtureManager(
                        sessionAccessService,
                        null,
                        null,
                        ctx.mapper(EvalTrialMapper.class),
                        null,
                        null,
                        Clock.systemUTC());
        ModelProfileService modelProfileService =
                new ModelProfileService(
                        ctx.mapper(LlmModelProfileVersionMapper.class),
                        ctx.mapper(LlmProviderMapper.class),
                        null,
                        ctx.mapper(LlmDefaultModelProfileMapper.class),
                        null,
                        null,
                        null,
                        McpProperties.defaults(),
                        LlmProperties.defaults(),
                        Clock.systemUTC());
        RunQueryService runQueryService =
                new RunQueryService(
                        ctx.mapper(GraphRunMapper.class),
                        ctx.mapper(ThreadMapper.class),
                        ctx.mapper(InterruptTicketMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        ctx.mapper(RunStepMetricMapper.class),
                        artifactStore);
        RunService runService =
                new RunService(
                        sessionAccessService,
                        ctx.mapper(ThreadMapper.class),
                        ctx.mapper(ThreadBranchMapper.class),
                        ctx.mapper(GraphRunMapper.class),
                        ctx.mapper(InterruptTicketMapper.class),
                        ctx.mapper(RunRequestMapper.class),
                        ctx.mapper(SystemPromptSettingMapper.class),
                        modelProfileService,
                        null,
                        null,
                        timeTravelService,
                        runQueryService,
                        new GraphVersionBindingResolver(ctx.mapper(GraphDefinitionMapper.class)),
                        Clock.systemUTC());

        EvalTrialRunner trialRunner =
                new EvalTrialRunner(
                        ctx.mapper(EvalRunMapper.class),
                        ctx.mapper(EvalTrialMapper.class),
                        ctx.mapper(EvalVersionCaseMapper.class),
                        evalRunService,
                        new EvalGraderEngine(
                                new RuleGraderEvaluator(),
                                new LlmJudgeGrader(null, null),
                                ctx.mapper(EvalGraderResultMapper.class),
                                Clock.systemUTC()),
                        fixtureManager,
                        runService,
                        queryFacade,
                        commandFacade,
                        scheduler,
                        ctx.mapper(ConversationMessageViewMapper.class),
                        ctx.mapper(ToolCallAuditMapper.class),
                        EvalProperties.defaults(),
                        Clock.systemUTC(),
                        null,
                        null,
                        forkExecutor,
                        new GraphTrialEvidenceCollector(queryFacade));
        return new RuntimeWiring(snapshotService, trialRunner);
    }

    private static AuthContext superAdminActor(String userId, Instant now) {
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId,
                        userId + "@test.local",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        now,
                        now),
                "sess_" + userId);
    }

    private static String seedModelProfile(EvalStage5PostgresSupport.Context ctx, Instant now) {
        String id = "mp_trial_" + Ids.newId("m");
        ctx.jdbc()
                .update(
                        "INSERT INTO llm_providers (id, name, driver_key, base_url,"
                                + " api_key_ciphertext, api_key_nonce,"
                                + " api_key_encryption_key_version, enabled, created_at,"
                                + " updated_at) VALUES (?, 'Trial Provider', 'standard_openai',"
                                + " 'https://llm.local/v1', ?::bytea, ?::bytea, 1, true, ?, ?)"
                                + " ON CONFLICT (id) DO NOTHING",
                        "llmprov_" + id,
                        new byte[] {1},
                        new byte[] {2},
                        Timestamp.from(now),
                        Timestamp.from(now));
        ctx.jdbc()
                .update(
                        "INSERT INTO llm_model_profile_versions (id, provider_id, name, protocol,"
                                + " base_url, model, context_window_tokens, tokenizer_encoding,"
                                + " max_output_tokens, request_timeout_seconds,"
                                + " execution_timeout_seconds, max_concurrency, created_at,"
                                + " updated_at) VALUES (?, ?, 'trial-model', 'chat_completions',"
                                + " 'https://llm.local/v1', 'gpt-4o', 128000, 'o200k_base', 4096,"
                                + " 60, 120, 4, ?, ?)",
                        id,
                        "llmprov_" + id,
                        Timestamp.from(now),
                        Timestamp.from(now));
        return id;
    }

    private static EvalTrialEntity seedEvalRunAndTrial(
            EvalStage5PostgresSupport.Context ctx,
            String userId,
            Instant now,
            EvalCaseKind caseKind,
            EvalCasePayload payload,
            ExecutionOverrides overrides) {
        return seedEvalRunAndTrial(
                ctx, userId, now, caseKind, payload, overrides, BudgetConfig.EMPTY);
    }

    private static EvalTrialEntity seedEvalRunAndTrial(
            EvalStage5PostgresSupport.Context ctx,
            String userId,
            Instant now,
            EvalCaseKind caseKind,
            EvalCasePayload payload,
            ExecutionOverrides overrides,
            BudgetConfig budget) {
        String datasetId = Ids.newId("eds");
        EvalDatasetEntity dataset = new EvalDatasetEntity();
        dataset.setId(datasetId);
        dataset.setSlug("slug-" + datasetId);
        dataset.setName("ds-" + datasetId);
        dataset.setCreatedBy(userId);
        dataset.setCreatedAt(now);
        dataset.setUpdatedAt(now);
        ctx.mapper(EvalDatasetMapper.class).insert(dataset);

        String versionId = Ids.newId("edv");
        EvalDatasetVersionEntity version = new EvalDatasetVersionEntity();
        version.setId(versionId);
        version.setDatasetId(datasetId);
        version.setVersionNo(1);
        version.setSnapshotSha256("0".repeat(64));
        version.setCreatedBy(userId);
        version.setCreatedAt(now);
        ctx.mapper(EvalDatasetVersionMapper.class).insert(version);

        String draftCaseId = Ids.newId("edc");
        String versionCaseId = Ids.newId("evc");
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId(versionCaseId);
        vc.setDatasetVersionId(versionId);
        vc.setDraftCaseId(draftCaseId);
        vc.setCaseKey("case-" + versionCaseId);
        vc.setTitle("trial test case");
        vc.setCaseKind(caseKind);
        vc.setPayload(payload);
        ctx.mapper(EvalVersionCaseMapper.class).insert(vc);

        String evalRunId = Ids.newId("ern");
        EvalRunEntity evalRun = new EvalRunEntity();
        evalRun.setId(evalRunId);
        evalRun.setDatasetId(datasetId);
        evalRun.setDatasetVersionId(versionId);
        evalRun.setName("run-" + evalRunId);
        evalRun.setStatus(EvalRunStatus.RUNNING);
        evalRun.setTriggerSource(EvalTriggerSource.WEB);
        evalRun.setTriggeredBy(userId);
        evalRun.setBudgetConfig(budget != null ? budget : BudgetConfig.EMPTY);
        evalRun.setExecutionOverrides(overrides);
        evalRun.setCreatedAt(now);
        evalRun.setUpdatedAt(now);
        ctx.mapper(EvalRunMapper.class).insert(evalRun);

        String trialId = Ids.newId("etr");
        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId(trialId);
        trial.setEvalRunId(evalRunId);
        trial.setDraftCaseId(draftCaseId);
        trial.setVersionCaseId(versionCaseId);
        trial.setTrialIndex(0);
        trial.setStatus(EvalTrialStatus.RUNNING);
        trial.setCreatedAt(now);
        ctx.mapper(EvalTrialMapper.class).insert(trial);

        return trial;
    }
}
