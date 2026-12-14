package com.athena.eval.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.eval.EvalIntegrationTestSupport;
import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.entity.EvalDatasetEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.model.EvalModels.DatasetCreateRequest;
import com.athena.eval.model.EvalModels.DatasetResponse;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ToolResultStatus;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class EvalSessionImportServiceTest {

    private static final Instant NOW = EvalIntegrationTestSupport.DEFAULT_NOW;

    @Test
    void previewAndImportRedactsPiiAndSetsSourceSessionId() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sess_import",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_imp_1", NOW);
                    String userId = admin.user().id();
                    DatasetResponse ds =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "import_ds", "Import DS", null, List.of()));

                    String profileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "Imp Model 1")
                                    .id();
                    seedSession(ctx.sessionMapper(), "sess_prod_1", userId, "客户 13812345678 咨询", SessionOrigin.USER);
                    String runId =
                            seedRunWithMessages(
                                    ctx,
                                    "sess_prod_1",
                                    userId,
                                    "run_prod_1",
                                    profileId,
                                    "msg_1",
                                    () -> {
                                        insertMessage(
                                                ctx.messageMapper(),
                                                "msg_1",
                                                "sess_prod_1",
                                                "run_prod_1",
                                                ConversationMessageRole.USER,
                                                1L,
                                                List.of(new TextPart("请把报告发到 alice@corp.com")));
                                        insertMessage(
                                                ctx.messageMapper(),
                                                "msg_2",
                                                "sess_prod_1",
                                                "run_prod_1",
                                                ConversationMessageRole.ASSISTANT,
                                                2L,
                                                List.of(new TextPart("好的，已查找到相关知识库文档。")));
                                    });

                    EvalIntegrationTestSupport.seedCallExecutionMessage(
                            ctx.jdbc(), "emsg_imp_1", "sess_prod_1", runId, 1L, NOW);
                    RunToolCallEntity tc = new RunToolCallEntity();
                    tc.setId("rtcall_1");
                    tc.setRunId(runId);
                    tc.setSessionId("sess_prod_1");
                    tc.setProtocolToolCallId("call_1");
                    tc.setToolKind(ToolKind.BUILTIN);
                    tc.setToolId("knowledge_search");
                    tc.setFunctionName("knowledge_search");
                    tc.setOrdinal(1L);
                    tc.setRoundNo(1L);
                    tc.setExecutionEpoch(1L);
                    tc.setCallMessageId("emsg_imp_1");
                    tc.setRequiresApproval(false);
                    tc.setStatus(RunToolCallStatus.COMPLETED);
                    tc.setStartedAt(NOW);
                    tc.setFinishedAt(NOW);
                    ctx.toolCallMapper().insert(tc);

                    SessionImportPreviewResponse preview =
                            ctx.sessionImportService().previewSessionImport(admin, "sess_prod_1");
                    assertTrue(preview.suggestedTitle().contains("[REDACTED_PHONE]"));
                    assertFalse(preview.suggestedTitle().contains("13812345678"));
                    assertEquals(2, preview.suggestedGraders().size());
                    assertEquals(List.of("knowledge_search"), preview.observedTools());

                    SessionImportResponse imported =
                            ctx.sessionImportService()
                                    .importSessionAsCase(
                                            admin,
                                            ds.id(),
                                            new SessionImportRequest(
                                                    "sess_prod_1",
                                                    "imported_case_1",
                                                    null,
                                                    "support",
                                                    EvalCaseSeverity.CRITICAL,
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    true));

                    assertNotNull(imported.evalCase());
                    assertEquals("sess_prod_1", imported.evalCase().sourceSessionId());
                    assertEquals(EvalCaseSeverity.CRITICAL, imported.evalCase().severity());

                    EvalCaseDraftEntity persisted =
                            ctx.caseDraftMapper().selectById(imported.evalCase().id());
                    assertNotNull(persisted);
                    assertEquals("sess_prod_1", persisted.getSourceSessionId());
                    EvalDatasetEntity refreshedDs = ctx.datasetMapper().selectById(ds.id());
                    assertTrue(Boolean.TRUE.equals(refreshedDs.getDraftDirty()));
                });
    }

    @Test
    void rejectsEvalOriginAndMissingAndEmptySessions() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sess_reject",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_imp_2", NOW);
                    String userId = admin.user().id();

                    DomainException missing =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.sessionImportService()
                                                    .previewSessionImport(admin, "sess_missing"));
                    assertEquals(HttpStatus.NOT_FOUND, missing.getStatus());

                    seedSession(ctx.sessionMapper(), "sess_eval_1", userId, "Eval Session", SessionOrigin.EVAL);
                    DomainException evalOrigin =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.sessionImportService()
                                                    .previewSessionImport(admin, "sess_eval_1"));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, evalOrigin.getStatus());
                    assertEquals("eval_session_origin_invalid", evalOrigin.getCode());

                    seedSession(ctx.sessionMapper(), "sess_empty_1", userId, "Empty Session", SessionOrigin.USER);
                    DomainException empty =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.sessionImportService()
                                                    .previewSessionImport(admin, "sess_empty_1"));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, empty.getStatus());
                    assertEquals("eval_session_empty", empty.getCode());
                });
    }

    @Test
    void rejectsDuplicateCaseKeyOnImport() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sess_dup",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_imp_3", NOW);
                    String userId = admin.user().id();
                    DatasetResponse ds =
                            ctx.datasetService()
                                    .createDataset(
                                            admin,
                                            new DatasetCreateRequest(
                                                    "dup_ds", "Dup DS", null, List.of()));
                    String profileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "Imp Model 3")
                                    .id();
                    seedSession(ctx.sessionMapper(), "sess_dup_1", userId, "Normal Session", SessionOrigin.USER);
                    seedRunWithMessages(
                            ctx,
                            "sess_dup_1",
                            userId,
                            "run_dup_1",
                            profileId,
                            "msg_dup_1",
                            () ->
                                    insertMessage(
                                            ctx.messageMapper(),
                                            "msg_dup_1",
                                            "sess_dup_1",
                                            "run_dup_1",
                                            ConversationMessageRole.USER,
                                            1L,
                                            List.of(new TextPart("hello"))));

                    SessionImportRequest req =
                            new SessionImportRequest(
                                    "sess_dup_1",
                                    "dup_case_key",
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    null,
                                    true);
                    ctx.sessionImportService().importSessionAsCase(admin, ds.id(), req);

                    DomainException conflict =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.sessionImportService()
                                                    .importSessionAsCase(admin, ds.id(), req));
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
                    assertEquals("eval_case_key_exists", conflict.getCode());
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    void extractsAndRedactsSuggestedMcpToolMocksFromSession() throws Exception {
        EvalIntegrationTestSupport.withIsolatedPg(
                "eval_sess_mcp_mock",
                ctx -> {
                    AuthContext admin =
                            EvalIntegrationTestSupport.seedAdmin(ctx.jdbc(), "usr_imp_4", NOW);
                    String userId = admin.user().id();
                    String profileId =
                            EvalIntegrationTestSupport.seedDefaultModelProfile(
                                            ctx, admin, "Imp Model 4")
                                    .id();
                    seedSession(ctx.sessionMapper(), "sess_mcp_1", userId, "MCP Query", SessionOrigin.USER);
                    String runId =
                            seedRunWithMessages(
                                    ctx,
                                    "sess_mcp_1",
                                    userId,
                                    "run_mcp_1",
                                    profileId,
                                    "msg_m1",
                                    () -> {
                                        insertMessage(
                                                ctx.messageMapper(),
                                                "msg_m1",
                                                "sess_mcp_1",
                                                "run_mcp_1",
                                                ConversationMessageRole.USER,
                                                1L,
                                                List.of(new TextPart("查询客户手机号 13900139000")));
                                        insertMessage(
                                                ctx.messageMapper(),
                                                "msg_m2",
                                                "sess_mcp_1",
                                                "run_mcp_1",
                                                ConversationMessageRole.ASSISTANT,
                                                2L,
                                                List.of(
                                                        new ToolCallPart(
                                                                "call_mcp_1",
                                                                "mcp_crm_lookup",
                                                                Map.of("phone", "13900139000")),
                                                        new ToolResultPart(
                                                                "call_mcp_1",
                                                                ToolResultStatus.SUCCESS,
                                                                "Customer email is bob@company.com",
                                                                List.of()),
                                                        new TextPart("已查询到客户信息。")));
                                    });

                    EvalIntegrationTestSupport.seedCallExecutionMessage(
                            ctx.jdbc(), "emsg_mcp_1", "sess_mcp_1", runId, 1L, NOW);
                    RunToolCallEntity tc = new RunToolCallEntity();
                    tc.setId("rtcall_mcp_1");
                    tc.setRunId(runId);
                    tc.setSessionId("sess_mcp_1");
                    tc.setProtocolToolCallId("call_mcp_1");
                    tc.setToolKind(ToolKind.MCP);
                    tc.setToolId("mcp_tool_crm");
                    tc.setFunctionName("mcp_crm_lookup");
                    tc.setOrdinal(1L);
                    tc.setRoundNo(1L);
                    tc.setExecutionEpoch(1L);
                    tc.setCallMessageId("emsg_mcp_1");
                    tc.setRequiresApproval(false);
                    tc.setStatus(RunToolCallStatus.COMPLETED);
                    tc.setStartedAt(NOW);
                    tc.setFinishedAt(NOW);
                    ctx.toolCallMapper().insert(tc);

                    SessionImportPreviewResponse preview =
                            ctx.sessionImportService().previewSessionImport(admin, "sess_mcp_1");

                    assertEquals(1, preview.suggestedToolMocks().size());
                    Map<String, Object> rule =
                            (Map<String, Object>) preview.suggestedToolMocks().getFirst();
                    assertEquals("mcp_crm_lookup", rule.get("tool_name"));
                    Map<String, Object> match = (Map<String, Object>) rule.get("match");
                    Map<String, Object> args = (Map<String, Object>) match.get("args");
                    assertEquals("[REDACTED_PHONE]", args.get("phone"));
                    Map<String, Object> response = (Map<String, Object>) rule.get("response");
                    assertEquals("success", response.get("status"));
                    assertTrue(response.get("output").toString().contains("[REDACTED_EMAIL]"));
                    assertFalse(response.get("output").toString().contains("bob@company.com"));
                });
    }

    private static void seedSession(
            com.athena.session.mapper.SessionMapper mapper,
            String id,
            String ownerId,
            String title,
            SessionOrigin origin) {
        SessionEntity session = new SessionEntity();
        session.setId(id);
        session.setOwnerId(ownerId);
        session.setTitle(title);
        session.setLastMessageSequence(0L);
        session.setOrigin(origin);
        session.setCreatedAt(NOW);
        session.setUpdatedAt(NOW);
        mapper.insert(session);
    }

    private static String seedRunWithMessages(
            EvalIntegrationTestSupport.EvalContext ctx,
            String sessionId,
            String ownerId,
            String runId,
            String modelProfileId,
            String triggerMessageId,
            Runnable insertMessages) {
        ctx.transactionTemplate()
                .executeWithoutResult(
                        status -> {
                            RunEntity run = new RunEntity();
                            run.setId(runId);
                            run.setSessionId(sessionId);
                            run.setOwnerId(ownerId);
                            run.setStatus(RunStatus.COMPLETED);
                            run.setTriggerMessageId(triggerMessageId);
                            run.setModelProfileId(modelProfileId);
                            run.setMainPromptVersionId("sysprompt_main_initial");
                            run.setCompressionPromptVersionId("sysprompt_compression_initial");
                            run.setOrigin(SessionOrigin.USER);
                            run.setDepth(0);
                            run.setRootRunId(runId);
                            run.setContextCutoffSequence(0L);
                            run.setEventSequence(0L);
                            run.setExecutionEpoch(1L);
                            run.setLlmRequestCount(1L);
                            run.setQueuedAt(NOW);
                            run.setCreatedAt(NOW);
                            run.setUpdatedAt(NOW);
                            ctx.runMapper().insert(run);
                            insertMessages.run();
                        });
        return runId;
    }

    private static void insertMessage(
            com.athena.message.mapper.ConversationMessageMapper mapper,
            String id,
            String sessionId,
            String runId,
            ConversationMessageRole role,
            long sequence,
            List<MessagePart> parts) {
        ConversationMessageEntity msg = new ConversationMessageEntity();
        msg.setId(id);
        msg.setSessionId(sessionId);
        msg.setRunId(runId);
        msg.setContextTurnId("turn_" + runId);
        msg.setRole(role);
        msg.setStatus(ConversationMessageStatus.COMPLETED);
        msg.setSequence(sequence);
        msg.setParts(parts);
        msg.setMetadata(Map.of());
        msg.setCreatedAt(NOW);
        msg.setCompletedAt(NOW);
        mapper.insert(msg);
    }
}
