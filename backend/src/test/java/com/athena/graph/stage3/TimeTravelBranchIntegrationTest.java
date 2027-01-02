package com.athena.graph.stage3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Hashes;
import com.athena.graph.checkpoint.entity.CheckpointBlobEntity;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.model.BlobKey;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessageItem;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.web.DomainException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class TimeTravelBranchIntegrationTest {

    @Test
    void activeBranchFiltersSessionRunsAndUserEditForkQueuesUserMessage() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_branch_runs", ctx -> {
            String owner = "u_owner";
            String threadId = "thr_runs";
            String mainBranchId = "br_main_runs";
            String sessionId = "sess_runs_1";
            ctx.seedUser(owner, "member");
            Instant now = Instant.now();
            ctx.jdbc().update(
                    "INSERT INTO sessions (id, owner_id, title, created_at, updated_at) VALUES (?, ?, 'branch test', ?, ?)",
                    sessionId, owner, java.sql.Timestamp.from(now), java.sql.Timestamp.from(now));
            ctx.seedThreadAndRootBranch(threadId, mainBranchId, owner);
            ctx.jdbc().update(
                    "UPDATE threads SET session_id = ? WHERE id = ?", sessionId, threadId);
            GraphRunEntity mainRun = new GraphRunEntity();
            mainRun.setId("run_main_1");
            mainRun.setThreadId(threadId);
            mainRun.setBranchId(mainBranchId);
            mainRun.setGraphVersionId("gv_athena_conversation_v1");
            mainRun.setSessionId(sessionId);
            mainRun.setOwnerId(owner);
            mainRun.setOrigin("user");
            mainRun.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
            mainRun.setTriggerPayload(Map.of("user_text", "原始问题"));
            mainRun.setStatus(GraphRunStatus.COMPLETED);
            mainRun.setExecutionEpoch(1L);
            mainRun.setMaxAttempts(3);
            mainRun.setUsage(com.athena.graph.checkpoint.model.GraphRunUsage.EMPTY);
            mainRun.setQueuedAt(now);
            mainRun.setCreatedAt(now);
            mainRun.setUpdatedAt(now);
            ctx.graphRunMapper().insert(mainRun);

            CheckpointEntity ckpt1 = new CheckpointEntity();
            ckpt1.setThreadId(threadId);
            ckpt1.setCheckpointNs("");
            ckpt1.setCheckpointId("ckpt_runs_1");
            ckpt1.setGraphVersionId("gv_athena_conversation_v1");
            ckpt1.setRunId("run_main_1");
            ckpt1.setSuperstep(1);
            ckpt1.setStatus(CheckpointStatus.COMMITTED);
            ckpt1.setChannelVersions(Map.of());
            ckpt1.setVersionsSeen(Map.of());
            ckpt1.setNextFrontier(NextFrontier.empty());
            ckpt1.setMetadata(Map.of());
            ckpt1.setCreatedAt(now);
            ctx.checkpointMapper().insert(ckpt1);

            ForkResult edited = ctx.timeTravelService().forkAndResume(
                    owner,
                    false,
                    new ForkRequest(
                            threadId,
                            "ckpt_runs_1",
                            mainBranchId,
                            "edit-branch",
                            ForkReason.USER_EDIT,
                            null,
                            null,
                            null,
                            true,
                            Map.of("user_text", "修改后的问题"),
                            true,
                            
                            Map.of()));
            assertNotNull(edited.runId());
            assertEquals(edited.branchId(), edited.activeBranchId());

            // 验证普通用户携带 overridePromptVersionId 被拒绝（403 time_travel_patch_forbidden）
            var ex =
                    org.junit.jupiter.api.Assertions.assertThrows(
                            com.athena.web.DomainException.class,
                            () ->
                                    ctx.timeTravelService()
                                            .forkAndResume(
                                                    owner,
                                                    false,
                                                    new ForkRequest(
                                                            threadId,
                                                            "ckpt_runs_1",
                                                            mainBranchId,
                                                            "prompt-override-denied",
                                                            ForkReason.USER_RETRY,
                                                            null,
                                                            null,
                                                            null,
                                                            true,
                                                            Map.of("user_text", "hi"),
                                                            true,
                                                            Map.of(),
                                                            "",
                                                            "spv_draft_1",
                                                            false)));
            assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, ex.getStatus());
            assertEquals("time_travel_patch_forbidden", ex.getCode());

            // 验证含首尾空白的 checkpointNs 会被 trim 后写入 triggerPayload（不再被原始值覆盖）
            CheckpointEntity ckptWs = new CheckpointEntity();
            ckptWs.setThreadId(threadId);
            ckptWs.setCheckpointNs("   ");
            ckptWs.setCheckpointId("ckpt_runs_ws");
            ckptWs.setGraphVersionId("gv_athena_conversation_v1");
            ckptWs.setRunId("run_main_1");
            ckptWs.setSuperstep(2);
            ckptWs.setStatus(CheckpointStatus.COMMITTED);
            ckptWs.setChannelVersions(Map.of());
            ckptWs.setVersionsSeen(Map.of());
            ckptWs.setNextFrontier(NextFrontier.empty());
            ckptWs.setMetadata(Map.of());
            ckptWs.setCreatedAt(now);
            ctx.checkpointMapper().insert(ckptWs);
            ForkResult trimmedFork =
                    ctx.timeTravelService()
                            .forkAndResume(
                                    owner,
                                    true,
                                    new ForkRequest(
                                            threadId,
                                            "ckpt_runs_ws",
                                            mainBranchId,
                                            "admin-trim-ns",
                                            ForkReason.USER_RETRY,
                                            null,
                                            null,
                                            null,
                                            true,
                                            Map.of("user_text", "hi"),
                                            false,
                                            Map.of(),
                                            "   ",
                                            null,
                                            false));
            assertNotNull(trimmedFork.runId());
            var savedRun = ctx.graphRunMapper().selectById(trimmedFork.runId());
            org.junit.jupiter.api.Assertions.assertNull(
                    savedRun.getTriggerPayload().get("checkpoint_ns"));

            GraphRunEntity forkedRun = ctx.graphRunMapper().selectById(edited.runId());
            assertNotNull(forkedRun);
            assertEquals(GraphRunStatus.QUEUED, forkedRun.getStatus());
            assertEquals(GraphRunTriggerType.USER_MESSAGE, forkedRun.getTriggerType());
            assertEquals("修改后的问题", forkedRun.getTriggerPayload().get("user_text"));

            List<GraphRunEntity> activeBranchRuns = ctx.graphRunMapper()
                    .listBySessionAndBranchCursor(
                            new com.athena.graph.checkpoint.mapper.GraphRunMapper.SessionBranchRunCursorQuery(
                                    sessionId, owner, edited.branchId(), null, null, 10));
            assertEquals(1, activeBranchRuns.size());
            assertEquals(edited.runId(), activeBranchRuns.getFirst().getId());

            ctx.timeTravelService().activateBranch(threadId, mainBranchId, owner, false);
            List<GraphRunEntity> mainBranchRuns = ctx.graphRunMapper()
                    .listBySessionAndBranchCursor(
                            new com.athena.graph.checkpoint.mapper.GraphRunMapper.SessionBranchRunCursorQuery(
                                    sessionId, owner, mainBranchId, null, null, 10));
            assertEquals(1, mainBranchRuns.size());
            assertEquals("run_main_1", mainBranchRuns.getFirst().getId());
        });
    }

    @Test
    void forkAncestorChainAndStatePatchIsolationWorkOnPostgres() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_tt", ctx -> {
            String owner = "u_owner";
            String threadId = "thr_1";
            String mainBranchId = "br_main";
            ctx.seedUser(owner, "member");
            ctx.seedThreadAndRootBranch(threadId, mainBranchId, owner);

            Instant now = Instant.now();
            GraphRunEntity run1 = new GraphRunEntity();
            run1.setId("run_1");
            run1.setThreadId(threadId);
            run1.setBranchId(mainBranchId);
            run1.setGraphVersionId("gv_athena_conversation_v1");
            run1.setOwnerId(owner);
            run1.setOrigin("user");
            run1.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
            run1.setTriggerPayload(Map.of());
            run1.setStatus(GraphRunStatus.COMPLETED);
            run1.setExecutionEpoch(1L);
            run1.setMaxAttempts(3);
            run1.setUsage(com.athena.graph.checkpoint.model.GraphRunUsage.EMPTY);
            run1.setQueuedAt(now);
            run1.setCreatedAt(now);
            run1.setUpdatedAt(now);
            ctx.graphRunMapper().insert(run1);

            long blobVer1 = ctx.checkpointBlobMapper().nextBlobVersion();
            byte[] bytes1 = "{\"summary\":\"main_v1\"}".getBytes(StandardCharsets.UTF_8);
            CheckpointBlobEntity blob1 = new CheckpointBlobEntity();
            blob1.setThreadId(threadId);
            blob1.setCheckpointNs("");
            blob1.setChannelName("working_context");
            blob1.setVersion(blobVer1);
            blob1.setCodec("jackson:java.util.Map");
            blob1.setSchemaVersion(1);
            blob1.setPayloadSha256(Hashes.sha256Hex(bytes1));
            blob1.setByteSize((long) bytes1.length);
            blob1.setPayloadBytes(bytes1);
            blob1.setCreatedAt(now);
            ctx.checkpointBlobMapper().insert(blob1);

            CheckpointEntity ckpt1 = new CheckpointEntity();
            ckpt1.setThreadId(threadId);
            ckpt1.setCheckpointNs("");
            ckpt1.setCheckpointId("ckpt_1");
            ckpt1.setGraphVersionId("gv_athena_conversation_v1");
            ckpt1.setRunId("run_1");
            ckpt1.setSuperstep(1);
            ckpt1.setStatus(CheckpointStatus.COMMITTED);
            ckpt1.setChannelVersions(Map.of("working_context", blobVer1));
            ckpt1.setVersionsSeen(Map.of());
            ckpt1.setNextFrontier(NextFrontier.empty());
            ckpt1.setMetadata(Map.of());
            ckpt1.setCreatedAt(now);
            ctx.checkpointMapper().insert(ckpt1);

            insertMessage(ctx, "cmv_1", threadId, mainBranchId, "run_1", "ckpt_1", 1L, "USER", "问题1");
            insertMessage(ctx, "cmv_2", threadId, mainBranchId, "run_1", "ckpt_1", 2L, "ASSISTANT", "回答1");
            insertMessage(ctx, "cmv_3", threadId, mainBranchId, "run_1", "ckpt_2", 3L, "USER", "问题2");

            // 非管理员尝试 statePatch 应抛出 403
            DomainException denied = assertThrows(
                    DomainException.class,
                    () -> ctx.timeTravelService().forkAndResume(
                            owner,
                            false,
                            new ForkRequest(
                                    threadId, "ckpt_1", mainBranchId, "bad", ForkReason.ADMIN_DEBUG,
                                    Map.of("working_context", Map.of("summary", "patched")),
                                    null, null, false, null, false, Map.of())));
            assertEquals(HttpStatus.FORBIDDEN, denied.getStatus());

            // 管理员带 statePatch 分叉，原分支 working_context 不受影响
            ForkResult forked = ctx.timeTravelService().forkAndResume(
                    owner,
                    true,
                    new ForkRequest(
                            threadId, "ckpt_1", mainBranchId, "patch-branch", ForkReason.ADMIN_DEBUG,
                            Map.of("working_context", Map.of("summary", "branch_b_v2")),
                            null, null, false, null, true, Map.of()));
            assertEquals(2L, forked.forkAfterSequence());
            assertNotEquals("ckpt_1", forked.headCheckpointId());
            assertEquals(forked.branchId(), forked.activeBranchId());

            insertMessage(ctx, "cmv_4", threadId, forked.branchId(), "run_1", forked.headCheckpointId(), 3L, "USER", "分支问题2");

            List<BranchMessageItem> mainMsgs =
                    ctx.timeTravelService().listBranchMessages(threadId, mainBranchId, owner, false).messages();
            List<BranchMessageItem> forkMsgs =
                    ctx.timeTravelService().listBranchMessages(threadId, forked.branchId(), owner, false).messages();

            assertEquals(3, mainMsgs.size());
            assertEquals(3, forkMsgs.size());
            assertEquals("问题1", forkMsgs.get(0).parts().getFirst().get("text"));
            assertEquals("回答1", forkMsgs.get(1).parts().getFirst().get("text"));
            assertEquals("分支问题2", forkMsgs.get(2).parts().getFirst().get("text"));
            assertTrue(mainMsgs.get(0).siblingBranches().size() >= 2);

            CheckpointEntity patchCkpt = ctx.checkpointMapper().selectByKey(threadId, "", forked.headCheckpointId());
            assertNotNull(patchCkpt);
            long newBlobVer = patchCkpt.getChannelVersions().get("working_context");
            assertNotEquals(blobVer1, newBlobVer);
            CheckpointBlobEntity origBlob = ctx.checkpointBlobMapper()
                    .selectByKeys(threadId, "", List.of(new BlobKey("working_context", blobVer1))).getFirst();
            CheckpointBlobEntity patchedBlob = ctx.checkpointBlobMapper()
                    .selectByKeys(threadId, "", List.of(new BlobKey("working_context", newBlobVer))).getFirst();
            assertTrue(new String(origBlob.getPayloadBytes(), StandardCharsets.UTF_8).contains("main_v1"));
            assertTrue(new String(patchedBlob.getPayloadBytes(), StandardCharsets.UTF_8).contains("branch_b_v2"));
        });
    }

    private static void insertMessage(
            Stage3PostgresTestSupport.Context ctx,
            String id,
            String threadId,
            String branchId,
            String runId,
            String ckptId,
            long seq,
            String role,
            String text) {
        ConversationMessageViewEntity m = new ConversationMessageViewEntity();
        m.setId(id);
        m.setThreadId(threadId);
        m.setBranchId(branchId);
        m.setRunId(runId);
        m.setCheckpointId(ckptId);
        m.setSequence(seq);
        m.setRole(role);
        m.setStatus("COMPLETED");
        m.setParts(List.of(com.athena.graph.projection.MessagePart.text(text)));
        m.setMetadata(Map.of());
        m.setCreatedAt(Instant.now());
        m.setCompletedAt(Instant.now());
        ctx.messageViewMapper().insert(m);
    }
}
