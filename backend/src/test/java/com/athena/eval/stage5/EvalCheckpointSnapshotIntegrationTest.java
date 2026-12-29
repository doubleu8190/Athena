package com.athena.eval.stage5;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Hashes;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.mapper.EvalCheckpointSnapshotMapper;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseValidator;
import com.athena.eval.snapshot.EvalCheckpointSnapshotService;
import com.athena.eval.snapshot.EvalSnapshotMaterializer;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointPreviewResponse;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotCreateRequest;
import com.athena.eval.snapshot.EvalSnapshotModels.CheckpointSnapshotResponse;
import com.athena.eval.snapshot.EvalSnapshotModels.MaterializedCheckpoint;
import com.athena.graph.artifact.GraphArtifactStore;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphArtifactEntity;
import com.athena.graph.checkpoint.entity.GraphDefinitionEntity;
import com.athena.graph.checkpoint.entity.GraphVersionEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphKind;
import com.athena.graph.checkpoint.enums.GraphVersionStatus;
import com.athena.graph.checkpoint.enums.ThreadBranchStatus;
import com.athena.graph.checkpoint.mapper.CheckpointBlobMapper;
import com.athena.graph.checkpoint.mapper.CheckpointMapper;
import com.athena.graph.checkpoint.mapper.GraphArtifactMapper;
import com.athena.graph.checkpoint.mapper.GraphDefinitionMapper;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.GraphVersionMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.session.mapper.SessionMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EvalCheckpointSnapshotIntegrationTest {

    @Test
    void exportRedactAndMaterializeCheckpointWithoutTouchingSourceThread() throws Exception {
        EvalStage5PostgresSupport.withIsolatedSchema("stage5snap", ctx -> {
            String userId = "eval_admin_" + Ids.newId("u");
            ctx.seedUser(userId);
            AuthContext actor = new AuthContext(
                    new AuthUser(userId, userId, userId + "@test.local", UserStatus.ACTIVE, UserRole.SUPER_ADMIN,
                            AuthProvider.LOCAL, null, null, nowInstant(), nowInstant()),
                    "sess_test");

            Instant now = Instant.now();
            String graphDefId = Ids.newId("gd");
            String graphVerId = Ids.newId("gv");
            GraphDefinitionEntity def = new GraphDefinitionEntity();
            def.setId(graphDefId);
            def.setSlug("snap-test-" + graphDefId);
            def.setName("Snapshot Test Graph");
            def.setKind(GraphKind.DECLARATIVE);
            def.setCreatedAt(now);
            def.setUpdatedAt(now);
            ctx.mapper(GraphDefinitionMapper.class).insert(def);

            GraphVersionEntity ver = new GraphVersionEntity();
            ver.setId(graphVerId);
            ver.setGraphId(graphDefId);
            ver.setVersionNo(1);
            ver.setSpec(new com.athena.graph.declarative.GraphSpecModels.GraphSpec(
                    1, null, null, null, null, null, null, null, null, null));
            ver.setIrSha256(Hashes.sha256Hex("v1".getBytes(StandardCharsets.UTF_8)));
            ver.setStatus(GraphVersionStatus.PUBLISHED);
            ver.setPublishedAt(now);
            ver.setCreatedAt(now);
            ctx.mapper(GraphVersionMapper.class).insert(ver);

            String sessionId = Ids.newId("ses");
            ctx.seedSession(sessionId, userId);
            String threadId = Ids.newId("thr");
            String branchId = Ids.newId("br");
            String ckptId = Ids.newId("ckpt");
            ThreadEntity thread = new ThreadEntity();
            thread.setId(threadId);
            thread.setSessionId(sessionId);
            thread.setOwnerId(userId);
            thread.setActiveBranchId(null);
            thread.setDefaultGraphVersionId(graphVerId);
            thread.setCreatedAt(now);
            thread.setUpdatedAt(now);
            ctx.mapper(ThreadMapper.class).insert(thread);

            ThreadBranchEntity br = new ThreadBranchEntity();
            br.setId(branchId);
            br.setThreadId(threadId);
            br.setName("main");
            br.setForkCheckpointId(ckptId);
            br.setHeadCheckpointId(ckptId);
            br.setStatus(ThreadBranchStatus.ACTIVE);
            br.setCreatedAt(now);
            br.setUpdatedAt(now);
            ctx.mapper(ThreadBranchMapper.class).insert(br);
            thread.setActiveBranchId(branchId);
            ctx.mapper(ThreadMapper.class).updateById(thread);

            String artId = "art_" + Ids.newId("a").replace("_", "");
            GraphArtifactEntity art = new GraphArtifactEntity();
            art.setId(artId);
            art.setThreadId(threadId);
            art.setContentSha256(Hashes.sha256Hex("raw".getBytes(StandardCharsets.UTF_8)));
            art.setMimeType("text/plain");
            art.setByteSize(32L);
            art.setInlineText("Contact alice@example.com phone 13800138000");
            art.setCreatedAt(now);
            ctx.mapper(GraphArtifactMapper.class).insert(art);

            byte[] blobBytes = JacksonConfig.sharedJsonMapper().writeValueAsBytes(
                    Map.of("summary", "Email bob@company.org", "artifact_ref", artId));
            long blobVer = ctx.mapper(CheckpointBlobMapper.class).nextBlobVersion();
            CheckpointBlobEntity blob = new CheckpointBlobEntity();
            blob.setThreadId(threadId);
            blob.setCheckpointNs("");
            blob.setChannelName("working_context");
            blob.setVersion(blobVer);
            blob.setCodec("json");
            blob.setSchemaVersion(1);
            blob.setPayloadSha256(Hashes.sha256Hex(blobBytes));
            blob.setByteSize((long) blobBytes.length);
            blob.setPayloadBytes(blobBytes);
            blob.setCreatedAt(now);
            ctx.mapper(CheckpointBlobMapper.class).insert(blob);

            ctx.seedGraphRun("run_src", threadId, branchId, sessionId, userId, graphVerId);
            CheckpointEntity ck = new CheckpointEntity();
            ck.setThreadId(threadId);
            ck.setCheckpointNs("");
            ck.setCheckpointId(ckptId);
            ck.setGraphVersionId(graphVerId);
            ck.setRunId("run_src");
            ck.setSuperstep(2);
            ck.setStatus(CheckpointStatus.COMMITTED);
            ck.setChannelVersions(Map.of("working_context", blobVer));
            ck.setVersionsSeen(Map.of());
            ck.setNextFrontier(NextFrontier.empty());
            ck.setMetadata(Map.of("note", "sk-1234567890abcdefghijklmnop"));
            ck.setCreatedAt(now);
            ctx.mapper(CheckpointMapper.class).insert(ck);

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

            ctx.jdbc().update(
                    "INSERT INTO tool_call_audit (id, thread_id, branch_id, run_id, checkpoint_ns,"
                            + " checkpoint_id, tool_id, function_name, tool_kind, status,"
                            + " proposed_arguments, output_text) VALUES (?, ?, ?, ?, '', ?, ?, ?,"
                            + " 'mcp', 'COMPLETED', '{}'::jsonb, 'OK')",
                    Ids.newId("tca"), threadId, branchId, "run_src", ckptId, "lookup_order",
                    "lookup_order");

            CheckpointPreviewResponse preview = snapshotService.previewCheckpoint(
                    actor, new CheckpointPreviewRequest(threadId, ckptId, "", true, null));
            assertFalse(preview.redactionHits().isEmpty());
            assertTrue(String.valueOf(preview.channels().get("working_context")).contains("[REDACTED_EMAIL]"));
            assertEquals(1, preview.artifacts().size());
            GraderSpec suggestedTool =
                    preview.suggestedGraders().stream()
                            .filter(g -> g.rule() == EvalGraderRule.TOOL_CALLED)
                            .findFirst()
                            .orElseThrow();
            assertEquals("lookup_order", suggestedTool.safeParams().get("tool_name"));
            assertFalse(suggestedTool.safeParams().containsKey("tools"));
            EvalCaseValidator.validateGraders(preview.suggestedGraders());

            CheckpointSnapshotResponse snap = snapshotService.createSnapshot(
                    actor,
                    new CheckpointSnapshotCreateRequest(
                            threadId, ckptId, "", "finalize", true, null, null, null, null, null, null, null));
            assertNotNull(snap.id());
            assertEquals(List.of("working_context"), snap.channelKeys());

            EvalSnapshotMaterializer materializer = new EvalSnapshotMaterializer(
                    ctx.mapper(EvalCheckpointSnapshotMapper.class),
                    new com.athena.session.service.SessionAccessService(ctx.mapper(SessionMapper.class)),
                    ctx.mapper(ThreadMapper.class),
                    ctx.mapper(ThreadBranchMapper.class),
                    ctx.mapper(CheckpointMapper.class),
                    ctx.mapper(CheckpointBlobMapper.class),
                    ctx.mapper(GraphArtifactMapper.class),
                    ctx.mapper(GraphRunMapper.class),
                    Clock.systemUTC());

            MaterializedCheckpoint mat = materializer.materialize(snap.id(), userId, "etrial_1", null);
            assertNotEquals(threadId, mat.threadId());
            List<ThreadBranchEntity> srcBranches = ctx.mapper(ThreadBranchMapper.class).listByThreadId(threadId);
            assertEquals(1, srcBranches.size());

            CheckpointEntity matCk = ctx.mapper(CheckpointMapper.class)
                    .selectByKey(mat.threadId(), "", mat.baseCheckpointId());
            assertNotNull(matCk);
            assertEquals(List.of("finalize"), matCk.getNextFrontier().gotos());

            Long matBlobVer = matCk.getChannelVersions().get("working_context");
            assertNotNull(matBlobVer);
            List<CheckpointBlobEntity> matBlobs = ctx.mapper(CheckpointBlobMapper.class)
                    .selectByKeys(mat.threadId(), "", List.of(new BlobKey("working_context", matBlobVer)));
            assertEquals(1, matBlobs.size());
            CheckpointBlobEntity matBlob = matBlobs.getFirst();
            String matBlobJson = new String(matBlob.getPayloadBytes(), StandardCharsets.UTF_8);
            assertFalse(matBlobJson.contains(artId), "物化后的 Blob 不应残留旧 art_* 引用: " + matBlobJson);
            assertTrue(matBlobJson.contains("eart_"), "物化后的 Blob 应包含重写后的 eart_* 引用: " + matBlobJson);
            @SuppressWarnings("unchecked")
            Map<String, Object> matBlobMap = JacksonConfig.sharedJsonMapper().readValue(matBlobJson, Map.class);
            String newArtId = String.valueOf(matBlobMap.get("artifact_ref"));
            assertTrue(newArtId.startsWith("eart_"));
            GraphArtifactEntity matArt = ctx.mapper(GraphArtifactMapper.class)
                    .selectByThreadAndId(mat.threadId(), newArtId);
            assertNotNull(matArt);
            assertTrue(matArt.getInlineText().contains("[REDACTED_EMAIL]"));
        });
    }

    private static Instant nowInstant() {
        return Instant.now();
    }
}
