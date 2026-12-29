package com.athena.graph.timetravel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Ids;
import com.athena.config.properties.RunWorkerProperties;
import com.athena.graph.GraphPostgresTestSupport;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.checkpoint.model.InterruptRoutingPolicy;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.BuiltInGraphIds;
import com.athena.graph.core.GraphConstants;
import com.athena.graph.core.InterruptType;
import com.athena.graph.declarative.CelExpressionEngine;
import com.athena.graph.declarative.GraphVersionResolver;
import com.athena.graph.nodes.DeclarativeNodeActionRegistry;
import com.athena.graph.studio.BuiltInCodeGraphBootstrap;
import com.athena.graph.studio.StudioGraphService;
import com.athena.graph.studio.StudioResourceCatalogPort;
import com.athena.graph.timetravel.ThreadRunCommandService.CreateThreadRunCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.CreatedThreadRun;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionResult;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.run.graph.SpringGraphReferenceLookup;
import com.athena.web.DomainException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

class GraphVersionBindingAndUpgradeIntegrationTest {

    @Test
    void forkPersistsBranchGraphVersionAndSubsequentRunsStayOnBranchVersion() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "gv_branch_bind",
                db -> {
                    String userId = "user_" + Ids.newId("u");
                    db.seedUser(userId);

                    CelExpressionEngine celEngine = new CelExpressionEngine();
                    DeclarativeNodeActionRegistry nodeRegistry =
                            new DeclarativeNodeActionRegistry(List.of());
                    SpringGraphReferenceLookup lookup =
                            new SpringGraphReferenceLookup(
                                    db.graphVersionMapper(), null, null, null, null, null);
                    GraphVersionResolver resolver =
                            new GraphVersionResolver(
                                    db.graphVersionMapper(), celEngine, nodeRegistry);
                    StudioGraphService studio =
                            createStudioService(db, celEngine, nodeRegistry, lookup, resolver);

                    String slug = "gv_test_" + Ids.newId("g");
                    Map<String, Object> v1 =
                            createAndPublish(
                                    studio, userId, slug, "测试图", specWithChannels(slug, 1, true));
                    String v1Id = String.valueOf(v1.get("version_id"));
                    String graphId = String.valueOf(v1.get("graph_id"));
                    studio.saveDraft(
                            userId, graphId, specWithChannels(slug, 1, true), Map.of(), "v2");
                    Map<String, Object> v2 = studio.publishDraft(userId, graphId, "v2");
                    String v2Id = String.valueOf(v2.get("version_id"));

                    // 严格按 ID 解析不回退 slug
                    assertTrue(resolver.resolveByVersionId(slug).isEmpty());
                    assertTrue(resolver.resolveByVersionId(v1Id).isPresent());

                    GraphVersionBindingResolver bindingResolver =
                            new GraphVersionBindingResolver(db.graphDefinitionMapper());
                    GraphVersionCompatibilityChecker compatChecker =
                            new GraphVersionCompatibilityChecker(
                                    db.graphVersionMapper(), db.graphDefinitionMapper(), resolver);
                    TimeTravelService timeTravel =
                            new TimeTravelService(
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.checkpointMapper(),
                                    db.checkpointBlobMapper(),
                                    db.graphRunMapper(),
                                    db.conversationMessageViewMapper(),
                                    db.graphVersionMapper(),
                                    bindingResolver,
                                    compatChecker,
                                    Clock.systemUTC());
                    ThreadRunCommandService commandService =
                            new ThreadRunCommandService(
                                    timeTravel,
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.graphRunMapper(),
                                    db.interruptTicketMapper(),
                                    db.checkpointMapper(),
                                    bindingResolver,
                                    compatChecker,
                                    Clock.systemUTC());

                    Instant now = Instant.now();
                    ThreadEntity thread = new ThreadEntity();
                    thread.setId(Ids.newId("thr"));
                    thread.setOwnerId(userId);
                    thread.setDefaultGraphVersionId(v1Id);
                    thread.setCreatedAt(now);
                    thread.setUpdatedAt(now);
                    db.threadMapper().insert(thread);

                    ThreadBranchEntity mainBranch = new ThreadBranchEntity();
                    mainBranch.setId(Ids.newId("br"));
                    mainBranch.setThreadId(thread.getId());
                    mainBranch.setName("main");
                    mainBranch.setStatus(ThreadBranchStatus.ACTIVE);
                    mainBranch.setCreatedAt(now);
                    mainBranch.setUpdatedAt(now);
                    db.threadBranchMapper().insert(mainBranch);

                    thread.setActiveBranchId(mainBranch.getId());
                    db.threadMapper().updateById(thread);

                    String ckptId = Ids.newId("ck");
                    CheckpointEntity ckpt = new CheckpointEntity();
                    ckpt.setThreadId(thread.getId());
                    ckpt.setCheckpointNs(GraphConstants.ROOT_NAMESPACE);
                    ckpt.setCheckpointId(ckptId);
                    ckpt.setGraphVersionId(v1Id);
                    ckpt.setRunId(
                            insertCompletedRun(
                                    db, thread.getId(), mainBranch.getId(), v1Id, userId, now));
                    ckpt.setSuperstep(0);
                    ckpt.setStatus(CheckpointStatus.COMMITTED);
                    ckpt.setChannelVersions(Map.of("working_context", 1L));
                    ckpt.setVersionsSeen(Map.of());
                    ckpt.setNextFrontier(NextFrontier.empty());
                    ckpt.setMetadata(Map.of());
                    ckpt.setCreatedAt(now);
                    db.checkpointMapper().insert(ckpt);
                    db.threadBranchMapper()
                            .updateHeadCheckpoint(thread.getId(), mainBranch.getId(), ckptId);

                    ForkResult forked =
                            timeTravel.forkAndResume(
                                    userId,
                                    true,
                                    new ForkRequest(
                                            thread.getId(),
                                            ckptId,
                                            mainBranch.getId(),
                                            "v2-branch",
                                            ForkReason.USER_RETRY,
                                            Map.of(),
                                            null,
                                            v2Id,
                                            false,
                                            Map.of(),
                                            true,
                                            null,
                                            Map.of(),
                                            "",
                                            null,
                                            true));

                    ThreadBranchEntity persistedForkBranch =
                            db.threadBranchMapper().selectById(forked.branchId());
                    assertEquals(v2Id, persistedForkBranch.getGraphVersionId());

                    CreatedThreadRun forkedNextRun =
                            commandService.createQueuedUserRun(
                                    new CreateThreadRunCommand(
                                            thread.getId(),
                                            userId,
                                            true,
                                            forked.branchId(),
                                            null,
                                            "hi v2",
                                            "USER_MESSAGE",
                                            Map.of(),
                                            Map.of(),
                                            null,
                                            null,
                                            Map.of()));
                    assertEquals(v2Id, forkedNextRun.graphVersionId());

                    CreatedThreadRun mainNextRun =
                            commandService.createQueuedUserRun(
                                    new CreateThreadRunCommand(
                                            thread.getId(),
                                            userId,
                                            true,
                                            mainBranch.getId(),
                                            null,
                                            "hi v1",
                                            "USER_MESSAGE",
                                            Map.of(),
                                            Map.of(),
                                            null,
                                            null,
                                            Map.of()));
                    assertEquals(v1Id, mainNextRun.graphVersionId());
                });
    }

    @Test
    void upgradeBranchGraphVersionEnforcesGuardsAndCompatibility() throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "gv_upgrade",
                db -> {
                    String userId = "user_" + Ids.newId("u");
                    db.seedUser(userId);

                    CelExpressionEngine celEngine = new CelExpressionEngine();
                    DeclarativeNodeActionRegistry nodeRegistry =
                            new DeclarativeNodeActionRegistry(List.of());
                    SpringGraphReferenceLookup lookup =
                            new SpringGraphReferenceLookup(
                                    db.graphVersionMapper(), null, null, null, null, null);
                    GraphVersionResolver resolver =
                            new GraphVersionResolver(
                                    db.graphVersionMapper(), celEngine, nodeRegistry);
                    StudioGraphService studio =
                            createStudioService(db, celEngine, nodeRegistry, lookup, resolver);

                    String slug = "gv_up_" + Ids.newId("g");
                    Map<String, Object> v1 =
                            createAndPublish(
                                    studio, userId, slug, "升级图", specWithChannels(slug, 1, true));
                    String v1Id = String.valueOf(v1.get("version_id"));
                    String graphId = String.valueOf(v1.get("graph_id"));

                    // v2 删除了 risk_level，并变更 working_context schema_version
                    Map<String, Object> v2Draft =
                            studio.saveDraft(
                                    userId,
                                    graphId,
                                    specWithChannels(slug, 2, false),
                                    Map.of(),
                                    "breaking");
                    String v2DraftId = String.valueOf(v2Draft.get("version_id"));

                    GraphVersionBindingResolver bindingResolver =
                            new GraphVersionBindingResolver(db.graphDefinitionMapper());
                    GraphVersionCompatibilityChecker compatChecker =
                            new GraphVersionCompatibilityChecker(
                                    db.graphVersionMapper(), db.graphDefinitionMapper(), resolver);
                    TimeTravelService timeTravel =
                            new TimeTravelService(
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.checkpointMapper(),
                                    db.checkpointBlobMapper(),
                                    db.graphRunMapper(),
                                    db.conversationMessageViewMapper(),
                                    db.graphVersionMapper(),
                                    bindingResolver,
                                    compatChecker,
                                    Clock.systemUTC());
                    ThreadRunCommandService commandService =
                            new ThreadRunCommandService(
                                    timeTravel,
                                    db.threadMapper(),
                                    db.threadBranchMapper(),
                                    db.graphRunMapper(),
                                    db.interruptTicketMapper(),
                                    db.checkpointMapper(),
                                    bindingResolver,
                                    compatChecker,
                                    Clock.systemUTC());

                    Instant now = Instant.now();
                    ThreadEntity thread = new ThreadEntity();
                    thread.setId(Ids.newId("thr"));
                    thread.setOwnerId(userId);
                    thread.setDefaultGraphVersionId(v1Id);
                    thread.setCreatedAt(now);
                    thread.setUpdatedAt(now);
                    db.threadMapper().insert(thread);

                    ThreadBranchEntity branch = new ThreadBranchEntity();
                    branch.setId(Ids.newId("br"));
                    branch.setThreadId(thread.getId());
                    branch.setName("main");
                    branch.setGraphVersionId(v1Id);
                    branch.setStatus(ThreadBranchStatus.ACTIVE);
                    branch.setCreatedAt(now);
                    branch.setUpdatedAt(now);
                    db.threadBranchMapper().insert(branch);

                    thread.setActiveBranchId(branch.getId());
                    db.threadMapper().updateById(thread);

                    String completedRunId =
                            insertCompletedRun(
                                    db, thread.getId(), branch.getId(), v1Id, userId, now);
                    String ckptId = Ids.newId("ck");
                    CheckpointEntity ckpt = new CheckpointEntity();
                    ckpt.setThreadId(thread.getId());
                    ckpt.setCheckpointNs(GraphConstants.ROOT_NAMESPACE);
                    ckpt.setCheckpointId(ckptId);
                    ckpt.setGraphVersionId(v1Id);
                    ckpt.setRunId(completedRunId);
                    ckpt.setSuperstep(1);
                    ckpt.setStatus(CheckpointStatus.COMMITTED);
                    ckpt.setChannelVersions(Map.of("working_context", 1L, "risk_level", 1L));
                    ckpt.setVersionsSeen(Map.of());
                    ckpt.setNextFrontier(NextFrontier.empty());
                    ckpt.setMetadata(Map.of());
                    ckpt.setCreatedAt(now);
                    db.checkpointMapper().insert(ckpt);
                    db.threadBranchMapper()
                            .updateHeadCheckpoint(thread.getId(), branch.getId(), ckptId);

                    // 1. DRAFT 版本拒绝升级
                    DomainException draftEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            commandService.upgradeBranchGraphVersion(
                                                    new UpgradeBranchGraphVersionCommand(
                                                            thread.getId(),
                                                            branch.getId(),
                                                            userId,
                                                            true,
                                                            v2DraftId,
                                                            false)));
                    assertEquals("target_graph_version_not_published", draftEx.getCode());

                    // 发布 v2
                    Map<String, Object> v2 = studio.publishDraft(userId, graphId, "breaking");
                    String v2Id = String.valueOf(v2.get("version_id"));

                    // 2. 存在活跃 run 时拒绝升级
                    GraphRunEntity activeRun = new GraphRunEntity();
                    activeRun.setId(Ids.newId("run"));
                    activeRun.setThreadId(thread.getId());
                    activeRun.setBranchId(branch.getId());
                    activeRun.setGraphVersionId(v1Id);
                    activeRun.setOwnerId(userId);
                    activeRun.setOrigin("user");
                    activeRun.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
                    activeRun.setTriggerPayload(Map.of());
                    activeRun.setStatus(GraphRunStatus.QUEUED);
                    activeRun.setExecutionEpoch(0L);
                    activeRun.setMaxAttempts(3);
                    activeRun.setUsage(GraphRunUsage.EMPTY);
                    activeRun.setQueuedAt(now);
                    activeRun.setCreatedAt(now);
                    activeRun.setUpdatedAt(now);
                    db.graphRunMapper().insert(activeRun);

                    DomainException activeEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            commandService.upgradeBranchGraphVersion(
                                                    new UpgradeBranchGraphVersionCommand(
                                                            thread.getId(),
                                                            branch.getId(),
                                                            userId,
                                                            true,
                                                            v2Id,
                                                            true)));
                    assertEquals(HttpStatus.CONFLICT, activeEx.getStatus());
                    assertEquals("branch_has_active_run", activeEx.getCode());

                    // 结束活跃 run
                    db.jdbc()
                            .update(
                                    "UPDATE graph_runs SET status = 'COMPLETED', finished_at ="
                                        + " NOW() WHERE id = ?",
                                    activeRun.getId());

                    // 3. 存在 PENDING interrupt_ticket 时拒绝升级
                    InterruptTicketEntity ticket = new InterruptTicketEntity();
                    ticket.setId(Ids.newId("tkt"));
                    ticket.setThreadId(thread.getId());
                    ticket.setRunId(completedRunId);
                    ticket.setCheckpointNs(GraphConstants.ROOT_NAMESPACE);
                    ticket.setCheckpointId(ckptId);
                    ticket.setTaskId("task_1");
                    ticket.setInterruptType(InterruptType.USER_INPUT);
                    ticket.setRoutingPolicy(InterruptRoutingPolicy.EMPTY);
                    ticket.setAssignedActorIds(List.of(userId));
                    ticket.setAssignedRoleIds(List.of());
                    ticket.setRequiredActorIds(List.of());
                    ticket.setInitiatorId(userId);
                    ticket.setApprovalMode("ANY");
                    ticket.setTimeoutAction("EXPIRE");
                    ticket.setPayload(Map.of());
                    ticket.setEditableSchema(Map.of());
                    ticket.setStatus(InterruptTicketStatus.PENDING);
                    ticket.setCreatedAt(now);
                    ticket.setUpdatedAt(now);
                    db.interruptTicketMapper().insert(ticket);

                    DomainException pendingEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            commandService.upgradeBranchGraphVersion(
                                                    new UpgradeBranchGraphVersionCommand(
                                                            thread.getId(),
                                                            branch.getId(),
                                                            userId,
                                                            true,
                                                            v2Id,
                                                            true)));
                    assertEquals("branch_has_pending_interrupt", pendingEx.getCode());

                    // 解决 ticket
                    db.jdbc()
                            .update(
                                    "UPDATE interrupt_tickets SET status = 'APPROVED', resolved_at"
                                        + " = NOW() WHERE id = ?",
                                    ticket.getId());

                    // 4. 存在兼容性差异且未确认时拒绝升级
                    DomainException confirmEx =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            commandService.upgradeBranchGraphVersion(
                                                    new UpgradeBranchGraphVersionCommand(
                                                            thread.getId(),
                                                            branch.getId(),
                                                            userId,
                                                            true,
                                                            v2Id,
                                                            false)));
                    assertEquals(
                            "graph_version_migration_confirmation_required", confirmEx.getCode());

                    // 5. 显式确认后升级成功，下一轮 run 生效
                    UpgradeBranchGraphVersionResult upgraded =
                            commandService.upgradeBranchGraphVersion(
                                    new UpgradeBranchGraphVersionCommand(
                                            thread.getId(),
                                            branch.getId(),
                                            userId,
                                            true,
                                            v2Id,
                                            true));
                    assertEquals(v1Id, upgraded.previousGraphVersionId());
                    assertEquals(v2Id, upgraded.graphVersionId());
                    assertTrue(upgraded.warnings().size() >= 2);

                    CreatedThreadRun nextRun =
                            commandService.createQueuedUserRun(
                                    new CreateThreadRunCommand(
                                            thread.getId(),
                                            userId,
                                            true,
                                            branch.getId(),
                                            null,
                                            "after upgrade",
                                            "USER_MESSAGE",
                                            Map.of(),
                                            Map.of(),
                                            null,
                                            null,
                                            Map.of()));
                    assertEquals(v2Id, nextRun.graphVersionId());
                });
    }

    @Test
    void builtInCodeGraphBootstrapFreezesOldVersionAndAppendsNewFingerprintVersion()
            throws Exception {
        GraphPostgresTestSupport.withIsolatedSchema(
                "gv_builtin_freeze",
                db -> {
                    BuiltInCodeGraphBootstrap bootstrap =
                            new BuiltInCodeGraphBootstrap(
                                    db.graphDefinitionMapper(), db.graphVersionMapper());
                    bootstrap.syncBuiltInCodeGraphs();

                    GraphDefinitionEntity defBefore =
                            db.graphDefinitionMapper()
                                    .selectBySlug(
                                            BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
                    assertNotNull(defBefore);
                    assertEquals(BuiltInGraphIds.CONVERSATION_GRAPH_ID, defBefore.getId());
                    Integer legacySlugCount =
                            db.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM graph_definitions WHERE slug ="
                                                + " 'athena-conversation'",
                                            Integer.class);
                    assertEquals(0, legacySlugCount);
                    String initialActiveId = defBefore.getActiveVersionId();
                    GraphVersionEntity v1 = db.graphVersionMapper().selectById(initialActiveId);
                    assertNotNull(v1);
                    String originalHash = v1.getIrSha256();
                    assertEquals(GraphVersionStatus.PUBLISHED, v1.getStatus());
                    assertNotNull(v1.getSpec());
                    assertTrue(
                            v1.getSpec()
                                    .channels()
                                    .containsKey(BuiltInGraphIds.CONVERSATION_PLAN_CHANNEL));
                    assertFalse(v1.getSpec().channels().containsKey("plan"));
                    assertEquals(
                            BuiltInGraphIds.computeConversationRecursionLimit(
                                    RunWorkerProperties.defaults().subagentDefaultMaxLlmRequests()),
                            v1.getSpec().recursionLimit());

                    java.util.List<String> legacyPlaceholderSlugs =
                            java.util.List.of(
                                    "builtin_supervisor_map_reduce",
                                    "builtin_swarm_handoff",
                                    "builtin_plan_and_execute",
                                    "builtin_actor_critic");
                    for (String slug : legacyPlaceholderSlugs) {
                        assertEquals(
                                null,
                                db.graphDefinitionMapper().selectBySlug(slug),
                                "占位 CODE 图不应再由 BuiltInCodeGraphBootstrap 写入: " + slug);
                    }

                    // 验证既有定义名称与描述在再次引导时自动同步
                    db.jdbc()
                            .update(
                                    "UPDATE graph_definitions SET name = '旧名称', description = '旧描述'"
                                        + " WHERE slug = ?",
                                    BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
                    bootstrap.syncBuiltInCodeGraphs();
                    GraphDefinitionEntity syncedDef =
                            db.graphDefinitionMapper()
                                    .selectBySlug(
                                            BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
                    assertEquals("Athena 主对话图", syncedDef.getName());
                    assertEquals("内置代码编排主对话图（只读快照）", syncedDef.getDescription());

                    // 模拟代码变更后主对话图快照结构发生变化，产生新的内容指纹
                    BuiltInCodeGraphBootstrap updatedBootstrap =
                            new BuiltInCodeGraphBootstrap(
                                    db.graphDefinitionMapper(), db.graphVersionMapper()) {
                                @Override
                                public Map<String, Object> conversationSnapshotSpec() {
                                    Map<String, Object> copy =
                                            new java.util.LinkedHashMap<>(
                                                    super.conversationSnapshotSpec());
                                    copy.put("recursion_limit", 64);
                                    return copy;
                                }
                            };
                    updatedBootstrap.syncBuiltInCodeGraphs();

                    GraphDefinitionEntity def =
                            db.graphDefinitionMapper()
                                    .selectBySlug(
                                            BuiltInCodeGraphBootstrap.CONVERSATION_GRAPH_SLUG);
                    assertNotNull(def);
                    assertNotEquals(v1.getId(), def.getActiveVersionId());

                    String v1HashInDb =
                            db.jdbc()
                                    .queryForObject(
                                            "SELECT ir_sha256 FROM graph_versions WHERE id = ?",
                                            String.class,
                                            v1.getId());
                    assertEquals(originalHash, v1HashInDb);

                    GraphVersionEntity activeV2 =
                            db.graphVersionMapper().selectById(def.getActiveVersionId());
                    assertNotNull(activeV2);
                    assertEquals(GraphVersionStatus.PUBLISHED, activeV2.getStatus());
                    assertNotEquals(originalHash, activeV2.getIrSha256());
                });
    }

    private static StudioGraphService createStudioService(
            GraphPostgresTestSupport.GraphTestContext db,
            CelExpressionEngine celEngine,
            DeclarativeNodeActionRegistry nodeRegistry,
            SpringGraphReferenceLookup lookup,
            GraphVersionResolver resolver) {
        return new StudioGraphService(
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
    }

    private static Map<String, Object> createAndPublish(
            StudioGraphService studio,
            String userId,
            String slug,
            String name,
            Map<String, Object> spec) {
        studio.createGraph(userId, slug, name, "test", spec);
        String graphId =
                String.valueOf(
                        ((List<?>) studio.listGraphs(null, slug, 10, 0).get("items")).getFirst()
                                        instanceof Map<?, ?> m
                                ? m.get("id")
                                : "");
        return studio.publishDraft(userId, graphId, "init");
    }

    private static Map<String, Object> specWithChannels(
            String slug, int workingSchemaVersion, boolean includeRisk) {
        Map<String, Object> channels =
                includeRisk
                        ? Map.of(
                                "working_context",
                                        Map.of(
                                                "type",
                                                "last_value",
                                                "schema_version",
                                                workingSchemaVersion),
                                "risk_level", Map.of("type", "last_value", "schema_version", 1))
                        : Map.of(
                                "working_context",
                                Map.of(
                                        "type",
                                        "last_value",
                                        "schema_version",
                                        workingSchemaVersion));
        return Map.of(
                "schema_version",
                1,
                "slug",
                slug,
                "name",
                "测试图",
                "entry_node",
                "start_compact",
                "recursion_limit",
                16,
                "channels",
                channels,
                "nodes",
                List.of(
                        Map.of(
                                "id", "start_compact",
                                "type", "context_compact_node",
                                "label", "压缩",
                                "config", Map.of("output_channel", "working_context"))),
                "edges",
                List.of(
                        Map.of(
                                "id",
                                "e1",
                                "from",
                                "start_compact",
                                "to",
                                "__END__",
                                "kind",
                                "STATIC")));
    }

    private static String insertCompletedRun(
            GraphPostgresTestSupport.GraphTestContext db,
            String threadId,
            String branchId,
            String graphVersionId,
            String ownerId,
            Instant now) {
        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(threadId);
        run.setBranchId(branchId);
        run.setGraphVersionId(graphVersionId);
        run.setOwnerId(ownerId);
        run.setOrigin("user");
        run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
        run.setTriggerPayload(Map.of());
        run.setStatus(GraphRunStatus.COMPLETED);
        run.setExecutionEpoch(1L);
        run.setMaxAttempts(3);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setStartedAt(now);
        run.setFinishedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        db.graphRunMapper().insert(run);
        return run.getId();
    }
}
