package com.athena.eval.worker;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.Hashes;
import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.entity.EvalDatasetVersionEntity;
import com.athena.eval.entity.EvalRunEntity;
import com.athena.eval.entity.EvalTrialEntity;
import com.athena.eval.entity.EvalVersionCaseEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalRunStatus;
import com.athena.eval.enums.EvalTrialStatus;
import com.athena.eval.enums.EvalTriggerSource;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalCasePayload;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalRunModels.BudgetConfig;
import com.athena.eval.model.EvalRunModels.ExecutionOverrides;
import com.athena.eval.model.EvalRunModels.JudgeConfig;
import com.athena.eval.model.EvalRunModels.RunSummaryMetrics;
import com.athena.file.entity.SessionFileEntity;
import com.athena.file.enums.FileExtractionStatus;
import com.athena.file.enums.SessionFileSource;
import com.athena.run.entity.RunEntity;
import com.athena.run.enums.RunStatus;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EvalTrialRunnerAttachmentTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void rejectsAttachmentFromSoftDeletedSourceSession() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPgAndMinio(
                "eval_att_deleted",
                Clock.fixed(NOW, ZoneOffset.UTC),
                null,
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_att_1", NOW);
                    String userId = admin.user().id();

                    SessionEntity deletedSession = new SessionEntity();
                    deletedSession.setId("sess_deleted");
                    deletedSession.setOwnerId(userId);
                    deletedSession.setTitle("Deleted Session");
                    deletedSession.setLastMessageSequence(0L);
                    deletedSession.setOrigin(SessionOrigin.USER);
                    deletedSession.setCreatedAt(NOW);
                    deletedSession.setUpdatedAt(NOW);
                    deletedSession.setDeletedAt(NOW);
                    ctx.sessionMapper().insert(deletedSession);

                    SessionFileEntity sourceFile = new SessionFileEntity();
                    sourceFile.setId("sfile_1");
                    sourceFile.setSessionId("sess_deleted");
                    sourceFile.setOwnerId(userId);
                    sourceFile.setSource(SessionFileSource.UPLOAD);
                    sourceFile.setFilename("secret.txt");
                    sourceFile.setMimeType("text/plain");
                    sourceFile.setSizeBytes(12L);
                    sourceFile.setContentSha256("sha_secret");
                    String deletedKey =
                            "session-files/sess_deleted_"
                                    + UUID.randomUUID().toString().replace("-", "")
                                    + "/sfile_1";
                    sourceFile.setObjectKey(deletedKey);
                    sourceFile.setIdempotencyKey("idem_1");
                    sourceFile.setRequestFingerprint("sha_secret");
                    sourceFile.setExtractionStatus(FileExtractionStatus.NONE);
                    sourceFile.setCreatedAt(NOW);
                    ctx.sessionFileMapper().insert(sourceFile);

                    EvalTrialEntity trial = seedTrialWithAttachment(ctx, userId, "sfile_1", "att_del");
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(ctx, (c, s, o) -> {}, null, ctx.clock());

                    runner.executeTrial(trial);

                    EvalTrialEntity persisted = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.FAILED, persisted.getStatus());
                    assertNotNull(persisted.getErrorMessage());
                    assertTrue(persisted.getErrorMessage().contains("eval_attachment_not_found"));
                });
    }

    @Test
    void clonesAttachmentFromActiveSourceSessionIntoEvalSession() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPgAndMinio(
                "eval_att_clone",
                Clock.fixed(NOW, ZoneOffset.UTC),
                null,
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_att_2", NOW);
                    String userId = admin.user().id();
                    EvalIntegrationTestSupport.ensureSystemPrompts(ctx.jdbc(), NOW);
                    EvalIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "Attach Model");

                    SessionEntity activeSession = new SessionEntity();
                    activeSession.setId("sess_active");
                    activeSession.setOwnerId(userId);
                    activeSession.setTitle("Active Session");
                    activeSession.setLastMessageSequence(0L);
                    activeSession.setOrigin(SessionOrigin.USER);
                    activeSession.setCreatedAt(NOW);
                    activeSession.setUpdatedAt(NOW);
                    ctx.sessionMapper().insert(activeSession);

                    byte[] payloadBytes = "hello eval attachment".getBytes(StandardCharsets.UTF_8);
                    String sha = Hashes.sha256Hex(payloadBytes);
                    String sourceKey =
                            "session-files/sess_active_"
                                    + UUID.randomUUID().toString().replace("-", "")
                                    + "/sfile_active";
                    ctx.objectStorageService().putBytes(sourceKey, payloadBytes, "text/plain");

                    SessionFileEntity sourceFile = new SessionFileEntity();
                    sourceFile.setId("sfile_active");
                    sourceFile.setSessionId("sess_active");
                    sourceFile.setOwnerId(userId);
                    sourceFile.setSource(SessionFileSource.UPLOAD);
                    sourceFile.setFilename("notes.txt");
                    sourceFile.setMimeType("text/plain");
                    sourceFile.setSizeBytes((long) payloadBytes.length);
                    sourceFile.setContentSha256(sha);
                    sourceFile.setObjectKey(sourceKey);
                    sourceFile.setIdempotencyKey("idem_active");
                    sourceFile.setRequestFingerprint(sha);
                    sourceFile.setExtractionStatus(FileExtractionStatus.NONE);
                    sourceFile.setCreatedAt(NOW);
                    ctx.sessionFileMapper().insert(sourceFile);

                    EvalTrialEntity trial =
                            seedTrialWithAttachment(ctx, userId, "sfile_active", "att_clone");
                    EvalTrialRunner runner =
                            EvalWorkerTestHelper.newTrialRunner(
                                    ctx,
                                    (claimed, stream, options) ->
                                            ctx.runMapper()
                                                    .update(
                                                            null,
                                                            new UpdateWrapper<RunEntity>()
                                                                    .eq("id", claimed.getId())
                                                                    .set(
                                                                            "status",
                                                                            RunStatus.COMPLETED.value())
                                                                    .set("finished_at", NOW)
                                                                    .set("updated_at", NOW)),
                                    null,
                                    ctx.clock());

                    runner.executeTrialPhase(trial);

                    EvalTrialEntity persisted = ctx.evalTrialMapper().selectById(trial.getId());
                    assertEquals(EvalTrialStatus.AWAITING_GRADING, persisted.getStatus());
                    assertNotNull(persisted.getSessionId());

                    List<SessionFileEntity> clonedFiles =
                            ctx.sessionFileMapper()
                                    .selectList(
                                            new LambdaQueryWrapper<SessionFileEntity>()
                                                    .eq(
                                                            SessionFileEntity::getSessionId,
                                                            persisted.getSessionId()));
                    assertEquals(1, clonedFiles.size());
                    byte[] clonedBytes =
                            ctx.objectStorageService()
                                    .getBytes(clonedFiles.getFirst().getObjectKey(), 1024);
                    assertArrayEquals(payloadBytes, clonedBytes);
                });
    }

    private static EvalTrialEntity seedTrialWithAttachment(
            EvalIntegrationTestSupport.EvalContext ctx,
            String userId,
            String fileId,
            String suffix) {
        EvalDatasetEntity ds = new EvalDatasetEntity();
        ds.setId("eds_" + suffix);
        ds.setSlug("slug_" + suffix);
        ds.setName("Attach DS");
        ds.setLatestVersionNo(1);
        ds.setDraftDirty(false);
        ds.setTags(List.of());
        ds.setCreatedBy(userId);
        ds.setCreatedAt(NOW);
        ds.setUpdatedAt(NOW);
        ctx.datasetMapper().insert(ds);

        EvalDatasetVersionEntity ver = new EvalDatasetVersionEntity();
        ver.setId("edv_" + suffix);
        ver.setDatasetId(ds.getId());
        ver.setVersionNo(1);
        ver.setSnapshotSha256("sha_" + suffix);
        ver.setCaseCount(1);
        ver.setCreatedBy(userId);
        ver.setCreatedAt(NOW);
        ctx.versionMapper().insert(ver);

        EvalCasePayload payload =
                new EvalCasePayload(
                        null,
                        "case_" + suffix,
                        "Attachment Case",
                        "cat",
                        EvalCaseSeverity.NORMAL,
                        new ContextSetup(
                                null,
                                List.of(),
                                List.of(),
                                List.of(new AttachmentRef(fileId)),
                                List.of()),
                        List.of(EvalTurn.user("请读取附件")),
                        List.of(),
                        ApprovalPolicy.EMPTY,
                        List.of());
        EvalVersionCaseEntity vc = new EvalVersionCaseEntity();
        vc.setId("evc_" + suffix);
        vc.setDatasetVersionId(ver.getId());
        vc.setDraftCaseId("dc_" + suffix);
        vc.setCaseKey("case_" + suffix);
        vc.setTitle("Attachment Case");
        vc.setCategory("cat");
        vc.setSeverity(EvalCaseSeverity.NORMAL);
        vc.setSortOrder(0);
        vc.setPayload(payload);
        ctx.versionCaseMapper().insert(vc);

        EvalRunEntity run = new EvalRunEntity();
        run.setId("erun_" + suffix);
        run.setName("Attach Run");
        run.setDatasetId(ds.getId());
        run.setDatasetVersionId(ver.getId());
        run.setBaseline(false);
        run.setExecutionOverrides(ExecutionOverrides.EMPTY);
        run.setJudgeConfig(JudgeConfig.EMPTY);
        run.setTrialsPerCase(1);
        run.setBudgetConfig(BudgetConfig.EMPTY);
        run.setStatus(EvalRunStatus.RUNNING);
        run.setSummaryMetrics(RunSummaryMetrics.initial(1));
        run.setTriggerSource(EvalTriggerSource.WEB);
        run.setTriggeredBy(userId);
        run.setCreatedAt(NOW);
        run.setUpdatedAt(NOW);
        ctx.evalRunMapper().insert(run);

        EvalTrialEntity trial = new EvalTrialEntity();
        trial.setId("etrial_" + suffix);
        trial.setEvalRunId(run.getId());
        trial.setDraftCaseId("dc_" + suffix);
        trial.setVersionCaseId(vc.getId());
        trial.setTrialIndex(1);
        trial.setStatus(EvalTrialStatus.RUNNING);
        trial.setRunIds(List.of());
        trial.setCreatedAt(NOW);
        ctx.evalTrialMapper().insert(trial);
        return trial;
    }
}
