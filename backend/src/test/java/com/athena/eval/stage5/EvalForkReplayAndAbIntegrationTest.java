package com.athena.eval.stage5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.GraphWorkerProperties;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.experiment.EvalExperimentModels.BranchDiffResponse;
import com.athena.eval.experiment.EvalExperimentModels.CheckpointSampleInput;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentReportResponse;
import com.athena.eval.experiment.EvalExperimentModels.ExperimentResponse;
import com.athena.eval.experiment.EvalExperimentModels.ForkReplayRequest;
import com.athena.eval.experiment.EvalExperimentModels.VariantSpec;
import com.athena.eval.experiment.EvalExperimentService;
import com.athena.eval.grader.EvalCelAssertionEngine;
import com.athena.eval.grader.GraphTrialEvidenceCollector;
import com.athena.graph.api.DefaultWorkflowCommandFacade;
import com.athena.graph.api.DefaultWorkflowQueryFacade;
import com.athena.eval.grader.RuleGraderEvaluator;
import com.athena.eval.grader.TrajectoryAssertionGrader;
import com.athena.eval.grader.TrialEvidence;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.mapper.EvalDatasetMapper;
import com.athena.eval.mapper.EvalDatasetVersionMapper;
import com.athena.eval.mapper.EvalExperimentMapper;
import com.athena.eval.mapper.EvalExperimentVariantMapper;
import com.athena.eval.mapper.EvalRunMapper;
import com.athena.eval.mapper.EvalTrialMapper;
import com.athena.eval.mapper.EvalVersionCaseMapper;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.snapshot.EvalCheckpointSnapshotService;
import com.athena.eval.snapshot.EvalSnapshotMaterializer;
import com.athena.eval.worker.EvalForkReplayExecutor;
import com.athena.eval.worker.EvalGraphCompatibilityValidator;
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
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.run.scheduler.GraphRunScheduler;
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
import com.athena.graph.dsl.StateGraphBuilder;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.conversation.projection.PostgresCqrsProjector;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.graph.runtime.CancellationToken;
import com.athena.graph.runtime.DefaultPregelRunner;
import com.athena.graph.runtime.ExecutionRuntimeContext;
import com.athena.graph.runtime.ExecutionRuntimeContexts;
import com.athena.graph.runtime.ExecutionRuntimeScope;
import com.athena.graph.runtime.GraphStreamSink;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.runtime.RunExecutionResult;
import com.athena.graph.runtime.RunTrigger;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.run.scheduler.RunDispatchOptions;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class EvalForkReplayAndAbIntegrationTest {

    @Test
    void forkReplayRunsTwoVersionsGeneratesReportDiffAndBlocksIncompatibleGraph() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("stage5ab", ctx -> {
            String userId = "ab_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            Instant now = Instant.now();
            AuthContext actor = new AuthContext(
                    new AuthUser(userId, userId, userId + "@test.local", UserStatus.ACTIVE, UserRole.SUPER_ADMIN,
                            AuthProvider.LOCAL, null, null, now, now),
                    "sess_ab");

            String graphDefId = Ids.newId("gd");
            String v1Id = "gv_v1_" + Ids.newId("g");
            String v2Id = "gv_v2_" + Ids.newId("g");
            String badVerId = "gv_bad_" + Ids.newId("g");

            GraphDefinitionEntity def = new GraphDefinitionEntity();
            def.setId(graphDefId);
            def.setSlug("ab-test-" + graphDefId);
            def.setName("AB Test Graph");
            def.setKind(GraphKind.CODE);
            def.setCreatedAt(now);
            def.setUpdatedAt(now);
            ctx.mapper(GraphDefinitionMapper.class).insert(def);
            insertVersion(ctx, graphDefId, v1Id, 1, now);
            insertVersion(ctx, graphDefId, v2Id, 2, now);
            insertVersion(ctx, graphDefId, badVerId, 3, now);

            CompiledGraph gV1 = new StateGraphBuilder()
                    .channel(LastValueChannel.of("working_context", String.class, ""))
                    .channel(LastValueChannel.of("final_reply", String.class, ""))
                    .addNode("decide", (s, c) -> new StateUpdate(Map.of("final_reply", "reply_from_v1")))
                    .entryPoint("decide")
                    .addEdge("decide", GraphConstants.END)
                    .compile(v1Id);
            CompiledGraph gV2 = new StateGraphBuilder()
                    .channel(LastValueChannel.of("working_context", String.class, ""))
                    .channel(LastValueChannel.of("final_reply", String.class, ""))
                    .addNode("decide", (s, c) -> new StateUpdate(Map.of("final_reply", "reply_from_v2")))
                    .entryPoint("decide")
                    .addEdge("decide", GraphConstants.END)
                    .compile(v2Id);
            CompiledGraph gBad = new StateGraphBuilder()
                    .channel(LastValueChannel.of("unrelated_channel", String.class, ""))
                    .addNode("decide", (s, c) -> new StateUpdate(Map.of("unrelated_channel", "x")))
                    .entryPoint("decide")
                    .addEdge("decide", GraphConstants.END)
                    .compile(badVerId);

            GraphVersionResolver resolver = new GraphVersionResolver(
                    ctx.mapper(GraphVersionMapper.class),
                    new CelExpressionEngine(),
                    new DeclarativeNodeActionRegistry(List.of()));
            resolver.registerCodeGraph(gV1);
            resolver.registerCodeGraph(gV2);
            resolver.registerCodeGraph(gBad);

            String srcSessionId = Ids.newId("ses");
            ctx.seedSession(srcSessionId, userId);
            String srcThreadId = Ids.newId("thr");
            String srcBranchId = Ids.newId("br");
            String srcCkptId = Ids.newId("ckpt");
            ThreadEntity srcThread = new ThreadEntity();
            srcThread.setId(srcThreadId);
            srcThread.setSessionId(srcSessionId);
            srcThread.setOwnerId(userId);
            srcThread.setActiveBranchId(null);
            srcThread.setDefaultGraphVersionId(v1Id);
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

            ctx.seedGraphRun("run_src", srcThreadId, srcBranchId, srcSessionId, userId, v1Id);
            CheckpointEntity srcCk = new CheckpointEntity();
            srcCk.setThreadId(srcThreadId);
            srcCk.setCheckpointNs("");
            srcCk.setCheckpointId(srcCkptId);
            srcCk.setGraphVersionId(v1Id);
            srcCk.setRunId("run_src");
            srcCk.setSuperstep(1);
            srcCk.setStatus(CheckpointStatus.COMMITTED);
            srcCk.setChannelVersions(Map.of("working_context", blobVer));
            srcCk.setVersionsSeen(Map.of());
            srcCk.setNextFrontier(new NextFrontier(List.of(), List.of("decide"), Map.of(), Map.of()));
            srcCk.setMetadata(Map.of());
            srcCk.setCreatedAt(now);
            ctx.mapper(CheckpointMapper.class).insert(srcCk);

            EvalCheckpointSnapshotService snapshotService = new EvalCheckpointSnapshotService(
                    ctx.mapper(CheckpointMapper.class),
                    ctx.mapper(CheckpointBlobMapper.class),
                    ctx.mapper(GraphArtifactMapper.class),
                    new GraphArtifactStore(ctx.mapper(GraphArtifactMapper.class), null),
                    ctx.mapper(RunStepMetricMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    ctx.mapper(EvalCheckpointSnapshotMapper.class),
                    ctx.mapper(EvalCaseDraftMapper.class),
                    Clock.systemUTC());
            EvalGraphCompatibilityValidator compatValidator = new EvalGraphCompatibilityValidator(resolver);
            com.athena.eval.experiment.EvalExperimentReportService reportService =
                    new com.athena.eval.experiment.EvalExperimentReportService(
                            ctx.mapper(EvalExperimentMapper.class),
                            ctx.mapper(EvalExperimentVariantMapper.class),
                            ctx.mapper(EvalVersionCaseMapper.class),
                            ctx.mapper(EvalRunMapper.class),
                            ctx.mapper(EvalTrialMapper.class));
            com.athena.graph.checkpoint.DefaultGraphCheckpointQueryPort checkpointQueryPort =
                    new com.athena.graph.checkpoint.DefaultGraphCheckpointQueryPort(
                            ctx.mapper(CheckpointMapper.class),
                            ctx.mapper(CheckpointBlobMapper.class),
                            ctx.mapper(RunStepMetricMapper.class),
                            ctx.mapper(InterruptTicketMapper.class));
            com.athena.eval.experiment.EvalBranchDiffService branchDiffService =
                    new com.athena.eval.experiment.EvalBranchDiffService(
                            ctx.mapper(EvalTrialMapper.class),
                            reportService,
                            checkpointQueryPort);
            EvalExperimentService experimentService = new EvalExperimentService(
                    ctx.mapper(EvalExperimentMapper.class),
                    ctx.mapper(EvalExperimentVariantMapper.class),
                    ctx.mapper(EvalDatasetMapper.class),
                    ctx.mapper(EvalDatasetVersionMapper.class),
                    ctx.mapper(EvalVersionCaseMapper.class),
                    ctx.mapper(EvalRunMapper.class),
                    ctx.mapper(EvalTrialMapper.class),
                    ctx.mapper(EvalCheckpointSnapshotMapper.class),
                    snapshotService,
                    compatValidator,
                    reportService,
                    branchDiffService,
                    null,
                    Clock.systemUTC());

            DomainException incompatible = assertThrows(DomainException.class, () ->
                    experimentService.createForkReplayExperiment(actor, new ForkReplayRequest(
                            "bad_exp",
                            null,
                            List.of(new CheckpointSampleInput(null, srcThreadId, srcCkptId, "", "decide", "c1", "Case 1", true, null)),
                            List.of(
                                    new VariantSpec("control", "V1", true, overridesFor(v1Id)),
                                    new VariantSpec("bad", "Bad", false, overridesFor(badVerId))),
                            List.of(),
                            1,
                            null,
                            null)));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, incompatible.getStatus());

            GraderSpec v2Assertion = GraderSpec.rule(
                    "expect_v2", EvalGraderRule.CEL_ASSERTION, Map.of("expr", "state.final_reply == 'reply_from_v2'"));
            ExperimentResponse exp = experimentService.createForkReplayExperiment(actor, new ForkReplayRequest(
                    "v1_vs_v2",
                    "compare",
                    List.of(new CheckpointSampleInput(null, srcThreadId, srcCkptId, "", "decide", "case_1", "Case 1", true, null)),
                    List.of(
                            new VariantSpec("control", "V1", true, overridesFor(v1Id)),
                            new VariantSpec("treatment", "V2", false, overridesFor(v2Id))),
                    List.of(v2Assertion),
                    1,
                    null,
                    null));
            assertEquals(2, exp.variants().size());

            LeasedCheckpointStore checkpointer = new LeasedCheckpointStore(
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
                            ctx.mapper(RunStepMetricMapper.class), null),
                    ctx.mapper(ThreadMapper.class),
                    null);
            DefaultPregelRunner runner = new DefaultPregelRunner(GraphWorkerProperties.defaults());
            EvalForkReplayExecutor forkExecutor = new EvalForkReplayExecutor(
                    ctx.mapper(EvalCheckpointSnapshotMapper.class),
                    new EvalSnapshotMaterializer(
                            ctx.mapper(EvalCheckpointSnapshotMapper.class),
                            new com.athena.session.service.SessionAccessService(ctx.mapper(SessionMapper.class)),
                            ctx.mapper(ThreadMapper.class),
                            ctx.mapper(ThreadBranchMapper.class),
                            ctx.mapper(CheckpointMapper.class),
                            ctx.mapper(CheckpointBlobMapper.class),
                            ctx.mapper(GraphArtifactMapper.class),
                            ctx.mapper(GraphRunMapper.class),
                            Clock.systemUTC()),
                    compatValidator,
                    new TimeTravelService(
                            ctx.mapper(ThreadMapper.class),
                            ctx.mapper(ThreadBranchMapper.class),
                            ctx.mapper(CheckpointMapper.class),
                            ctx.mapper(CheckpointBlobMapper.class),
                            ctx.mapper(GraphRunMapper.class),
                            ctx.mapper(ConversationMessageViewMapper.class),
                            ctx.mapper(GraphVersionMapper.class),
                            Clock.systemUTC()),
                    new DefaultWorkflowQueryFacade(
                            ctx.mapper(GraphRunMapper.class),
                            ctx.mapper(CheckpointMapper.class),
                            ctx.mapper(CheckpointBlobMapper.class),
                            ctx.mapper(RunStepMetricMapper.class),
                            ctx.mapper(InterruptTicketMapper.class),
                            ctx.mapper(ConversationMessageViewMapper.class),
                            ctx.mapper(ToolCallAuditMapper.class),
                            null,
                            null),
                    new DefaultWorkflowCommandFacade(null, null, ctx.mapper(GraphRunMapper.class)),
                    ctx.mapper(RunStepMetricMapper.class),
                    ctx.mapper(ToolCallAuditMapper.class),
                    new GraphRunScheduler(
                            null,
                            null,
                            null,
                            null,
                            GraphWorkerProperties.defaults(),
                            null,
                            null,
                            null) {
                        @Override
                        public void executeClaimedRun(
                                GraphRunEntity claimed,
                                RunDispatchOptions dispatchOptions) {
                            CompiledGraph g = resolver.resolve(claimed.getGraphVersionId()).orElseThrow();
                            ExecutionRuntimeContext rtCtx = ExecutionRuntimeContexts.minimal(
                                    claimed.getId(),
                                    claimed.getThreadId(),
                                    claimed.getBranchId(),
                                    claimed.getWorkerId(),
                                    claimed.getExecutionEpoch(),
                                    new CancellationToken(
                                            claimed.getId(), claimed.getWorkerId(), claimed.getExecutionEpoch()),
                                    GraphStreamSink.NOOP,
                                    Instant.now().plusSeconds(60));
                            RunExecutionResult res;
                            try {
                                res = ExecutionRuntimeScope.callWith(
                                        rtCtx,
                                        () -> runner.execute(
                                                g,
                                                new RunTrigger.ForkReplayTrigger(
                                                        claimed.getThreadId(),
                                                        claimed.getBranchId(),
                                                        claimed.getStartCheckpointId(),
                                                        Map.of()),
                                                checkpointer));
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                            GraphRunEntity runRow = ctx.mapper(GraphRunMapper.class).selectById(claimed.getId());
                            runRow.setStatus(res.status());
                            runRow.setHeadCheckpointId(res.headCheckpointId());
                            ctx.mapper(GraphRunMapper.class).updateById(runRow);
                        }
                    },
                    null,
                    Clock.systemUTC());

            GraphTrialEvidenceCollector collector = new GraphTrialEvidenceCollector(
                    new DefaultWorkflowQueryFacade(
                            ctx.mapper(GraphRunMapper.class),
                            ctx.mapper(CheckpointMapper.class),
                            ctx.mapper(CheckpointBlobMapper.class),
                            ctx.mapper(RunStepMetricMapper.class),
                            ctx.mapper(InterruptTicketMapper.class),
                            ctx.mapper(ConversationMessageViewMapper.class),
                            ctx.mapper(ToolCallAuditMapper.class),
                            null,
                            null));
            RuleGraderEvaluator grader = new RuleGraderEvaluator(new TrajectoryAssertionGrader(new EvalCelAssertionEngine()));

            for (var variant : exp.variants()) {
                EvalRunEntity run = ctx.mapper(EvalRunMapper.class).selectById(variant.evalRunId());
                List<EvalTrialEntity> trials = ctx.mapper(EvalTrialMapper.class).selectList(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<EvalTrialEntity>()
                                .eq(EvalTrialEntity::getEvalRunId, run.getId()));
                for (EvalTrialEntity trial : trials) {
                    EvalVersionCaseEntity vc = ctx.mapper(EvalVersionCaseMapper.class).selectById(trial.getVersionCaseId());
                    EvalForkReplayExecutor.ForkReplayOutcome out = forkExecutor.executeForkReplay(
                            trial, vc, userId, run.getExecutionOverrides(), RunDispatchOptions.DEFAULT, 60, Instant.now().plusSeconds(60));
                    trial.setThreadId(out.threadId());
                    trial.setBranchId(out.branchId());
                    trial.setBaseCheckpointId(out.baseCheckpointId());
                    trial.setHeadCheckpointId(out.headCheckpointId());
                    trial.setGraphVersionId(out.graphVersionId());
                    trial.setSuperstepCount(out.superstepCount());
                    trial.setVisitedNodes(out.visitedNodes());
                    trial.setRunIds(List.of(out.runId()));
                    TrialEvidence ev = collector.collect(trial, run, vc);
                    boolean passed = Boolean.TRUE.equals(grader.evaluate(trial.getId(), "expect_v2", v2Assertion, ev, Instant.now()).getPassed());
                    trial.setStatus(EvalTrialStatus.COMPLETED);
                    trial.setAutoPassed(passed);
                    trial.setFinalPassed(passed);
                    trial.setAutoScore(passed ? BigDecimal.ONE : BigDecimal.ZERO);
                    ctx.mapper(EvalTrialMapper.class).updateById(trial);
                }
                run.setStatus(EvalRunStatus.COMPLETED);
                ctx.mapper(EvalRunMapper.class).updateById(run);
            }
            experimentService.refreshExperimentSummary(exp.id());

            assertEquals(1, ctx.mapper(ThreadBranchMapper.class).listByThreadId(srcThreadId).size());

            ExperimentReportResponse report = experimentService.getExperimentReport(actor, exp.id());
            assertEquals(1, report.deltas().size());
            assertEquals(1, report.deltas().getFirst().improvedCount());

            BranchDiffResponse diff = experimentService.getCaseBranchDiff(actor, exp.id(), "case_1", "treatment");
            assertNotNull(diff);
            assertTrue(diff.channelDiffs().stream().anyMatch(d ->
                    "final_reply".equals(d.get("channel")) && "MODIFIED".equals(d.get("status"))));

            String markdown = experimentService.generateExperimentMarkdownSummary(actor, exp.id(), 0.5, 0);
            assertTrue(markdown.contains("v1_vs_v2"));
            assertTrue(markdown.contains("Gate Status**: PASSED"));
        });
    }

    private static ExecutionOverrides overridesFor(String graphVersionId) {
        return new ExecutionOverrides(
                null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, graphVersionId, null, null, null, "decide", false);
    }

    private static void insertVersion(
            EvalStage5PostgresSupport.Context ctx, String graphId, String id, int no, Instant now) {
        GraphVersionEntity v = new GraphVersionEntity();
        v.setId(id);
        v.setGraphId(graphId);
        v.setVersionNo(no);
        v.setSpec(new com.athena.graph.declarative.GraphSpecModels.GraphSpec(
                1, null, null, null, null, null, null, null, null, null));
        v.setIrSha256(Hashes.sha256Hex(id.getBytes(StandardCharsets.UTF_8)));
        v.setStatus(GraphVersionStatus.PUBLISHED);
        v.setPublishedAt(now);
        v.setCreatedAt(now);
        ctx.mapper(GraphVersionMapper.class).insert(v);
    }
}
