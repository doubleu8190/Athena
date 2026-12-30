package com.athena.graph.stage3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.InterruptType;
import com.athena.run.controller.RunController;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionResponse;
import com.athena.run.model.RunModels.RunInterruptTarget;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 单票据中断审批与多票据分步恢复的 PostgreSQL 集成测试。 */
class RunInterruptDecisionPgIntegrationTest {

    @Test
    void multiTicketStepwiseApprovalKeepsWaitingUntilLastResolvedAndWakesWithAllDecisions()
            throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema(
                "s3_dec_multi",
                ctx -> {
                    ctx.seedUser("u_owner", "member");
                    ctx.seedSessionAndThread("sess_m", "thr_m", "br_m", "u_owner");
                    seedWaitingRunAndCheckpoint(ctx, "run_m", "thr_m", "br_m", "u_owner", "ckpt_m");
                    insertTicket(
                            ctx,
                            "tkt_m1",
                            "thr_m",
                            "run_m",
                            "ckpt_m",
                            InterruptType.TOOL_APPROVAL,
                            Map.of("function_name", "op_one"),
                            Map.of());
                    insertTicket(
                            ctx,
                            "tkt_m2",
                            "thr_m",
                            "run_m",
                            "ckpt_m",
                            InterruptType.HUMAN_TASK,
                            Map.of("title", "人工复核"),
                            Map.of());

                    RunInterruptDecisionResponse first =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_m", "u_owner", "run_m", "tkt_m1"),
                                            new RunInterruptDecisionRequest(
                                                    "APPROVE", null, "ok", null, null));
                    assertEquals("APPROVED", first.ticketStatus());
                    assertEquals("WAITING_FOR_INTERACTION", first.runStatus());
                    assertEquals(1, first.remainingPendingCount());

                    DomainException duplicate =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_m",
                                                                    "u_owner",
                                                                    "run_m",
                                                                    "tkt_m1"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.CONFLICT, duplicate.getStatus());
                    assertEquals("approval_ticket_already_resolved", duplicate.getCode());

                    RunInterruptDecisionResponse second =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_m", "u_owner", "run_m", "tkt_m2"),
                                            new RunInterruptDecisionRequest(
                                                    "REJECT", null, "退回修改", null, null));
                    assertEquals("REJECTED", second.ticketStatus());
                    assertEquals("QUEUED", second.runStatus());
                    assertEquals(0, second.remainingPendingCount());

                    InterruptTicketEntity rejected = ctx.interruptTicketMapper().selectById("tkt_m2");
                    assertEquals("rejected", rejected.getDecision().get("decision"));
                    assertEquals("REJECT", rejected.getDecision().get("action"));

                    GraphRunEntity resumed = ctx.graphRunMapper().selectById("run_m");
                    assertEquals(GraphRunStatus.QUEUED, resumed.getStatus());
                    Object payloadsObj = resumed.getTriggerPayload().get("resume_payloads");
                    assertNotNull(payloadsObj);
                    Map<?, ?> payloads = (Map<?, ?>) payloadsObj;
                    assertTrue(payloads.containsKey("tkt_m1"));
                    assertTrue(payloads.containsKey("tkt_m2"));

                    DomainException notWaiting =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_m",
                                                                    "u_owner",
                                                                    "run_m",
                                                                    "tkt_m1"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.CONFLICT, notWaiting.getStatus());
                    assertEquals("run_not_waiting_for_interaction", notWaiting.getCode());
                });
    }

    @Test
    void validatesScriptHashUserInputEmptyAnswerAndPlanReviewDefaultEditableField()
            throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema(
                "s3_dec_val",
                ctx -> {
                    ctx.seedUser("u_owner", "member");
                    ctx.seedSessionAndThread("sess_v", "thr_v", "br_v", "u_owner");
                    seedWaitingRunAndCheckpoint(ctx, "run_v", "thr_v", "br_v", "u_owner", "ckpt_v");
                    insertTicket(
                            ctx,
                            "tkt_sha",
                            "thr_v",
                            "run_v",
                            "ckpt_v",
                            InterruptType.TOOL_APPROVAL,
                            Map.of("script_sha256", "abc123"),
                            Map.of());
                    insertTicket(
                            ctx,
                            "tkt_input",
                            "thr_v",
                            "run_v",
                            "ckpt_v",
                            InterruptType.USER_INPUT,
                            Map.of("question", "请输入口径"),
                            Map.of());
                    insertTicket(
                            ctx,
                            "tkt_plan",
                            "thr_v",
                            "run_v",
                            "ckpt_v",
                            InterruptType.PLAN_REVIEW,
                            Map.of("plan", "1. 初始步骤"),
                            Map.of());

                    DomainException unsupported =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_v",
                                                                    "u_owner",
                                                                    "run_v",
                                                                    "tkt_sha"),
                                                            new RunInterruptDecisionRequest(
                                                                    "UNKNOWN_ACTION",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals("unsupported_approval_action", unsupported.getCode());

                    DomainException missingEdited =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_v",
                                                                    "u_owner",
                                                                    "run_v",
                                                                    "tkt_plan"),
                                                            new RunInterruptDecisionRequest(
                                                                    "EDIT_APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals("edited_payload_required", missingEdited.getCode());

                    DomainException hashMismatch =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_v",
                                                                    "u_owner",
                                                                    "run_v",
                                                                    "tkt_sha"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    "wrong_hash")));
                    assertEquals(HttpStatus.CONFLICT, hashMismatch.getStatus());
                    assertEquals("sandbox_script_hash_mismatch", hashMismatch.getCode());

                    RunInterruptDecisionResponse shaOk =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_v", "u_owner", "run_v", "tkt_sha"),
                                            new RunInterruptDecisionRequest(
                                                    "APPROVE", null, null, null, "abc123"));
                    assertEquals("APPROVED", shaOk.ticketStatus());

                    DomainException emptyAnswer =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_v",
                                                                    "u_owner",
                                                                    "run_v",
                                                                    "tkt_input"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    "   ",
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, emptyAnswer.getStatus());
                    assertEquals("user_input_answer_empty", emptyAnswer.getCode());

                    RunInterruptDecisionResponse inputOk =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_v", "u_owner", "run_v", "tkt_input"),
                                            new RunInterruptDecisionRequest(
                                                    "APPROVE", null, null, "按自然月统计", null));
                    assertEquals("APPROVED", inputOk.ticketStatus());

                    RunInterruptDecisionResponse planOk =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_v", "u_owner", "run_v", "tkt_plan"),
                                            new RunInterruptDecisionRequest(
                                                    "EDIT_APPROVE",
                                                    Map.of("plan", "1. 修订步骤"),
                                                    null,
                                                    null,
                                                    null));
                    assertEquals("EDITED_APPROVED", planOk.ticketStatus());
                    assertEquals("QUEUED", planOk.runStatus());
                    InterruptTicketEntity planTicket =
                            ctx.interruptTicketMapper().selectById("tkt_plan");
                    assertEquals("1. 修订步骤", planTicket.getDecision().get("plan"));
                });
    }

    @Test
    void coversCrossRunNotFoundEditApproveHashUserInputEmptyAndEventPayload() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema(
                "s3_dec_edges",
                ctx -> {
                    ctx.seedUser("u_owner", "member");
                    ctx.seedSessionAndThread("sess_e1", "thr_e1", "br_e1", "u_owner");
                    ctx.seedSessionAndThread("sess_e2", "thr_e2", "br_e2", "u_owner");
                    seedWaitingRunAndCheckpoint(ctx, "run_e1", "thr_e1", "br_e1", "u_owner", "ckpt_e1");
                    seedWaitingRunAndCheckpoint(ctx, "run_e2", "thr_e2", "br_e2", "u_owner", "ckpt_e2");
                    insertTicket(
                            ctx,
                            "tkt_e1_sha",
                            "thr_e1",
                            "run_e1",
                            "ckpt_e1",
                            InterruptType.TOOL_APPROVAL,
                            Map.of(
                                    "script_sha256",
                                    "sha_expected",
                                    "proposed_arguments",
                                    Map.of("amount", 10)),
                            Map.of("properties", Map.of("amount", Map.of("type", "number"))));
                    insertTicket(
                            ctx,
                            "tkt_e1_input",
                            "thr_e1",
                            "run_e1",
                            "ckpt_e1",
                            InterruptType.USER_INPUT,
                            Map.of("question", "输入备注"),
                            Map.of("properties", Map.of("note", Map.of("type", "string"))));
                    insertTicket(
                            ctx,
                            "tkt_e2_other",
                            "thr_e2",
                            "run_e2",
                            "ckpt_e2",
                            InterruptType.TOOL_APPROVAL,
                            Map.of("function_name", "other_op"),
                            Map.of());

                    DomainException missing =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_e1",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_missing"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.NOT_FOUND, missing.getStatus());
                    assertEquals("approval_ticket_not_found", missing.getCode());

                    DomainException crossRun =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_e1",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_e2_other"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.NOT_FOUND, crossRun.getStatus());
                    assertEquals("approval_ticket_not_found", crossRun.getCode());

                    DomainException editHashMismatch =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_e1",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_e1_sha"),
                                                            new RunInterruptDecisionRequest(
                                                                    "EDIT_APPROVE",
                                                                    Map.of("amount", 20),
                                                                    null,
                                                                    null,
                                                                    "wrong_sha")));
                    assertEquals(HttpStatus.CONFLICT, editHashMismatch.getStatus());
                    assertEquals("sandbox_script_hash_mismatch", editHashMismatch.getCode());

                    DomainException editInputEmpty =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_e1",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_e1_input"),
                                                            new RunInterruptDecisionRequest(
                                                                    "EDIT_APPROVE",
                                                                    Map.of("note", "补充"),
                                                                    null,
                                                                    "   ",
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, editInputEmpty.getStatus());
                    assertEquals("user_input_answer_empty", editInputEmpty.getCode());

                    DomainException rejectUserInput =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_e1",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_e1_input"),
                                                            new RunInterruptDecisionRequest(
                                                                    "REJECT",
                                                                    null,
                                                                    "拒绝输入",
                                                                    null,
                                                                    null)));
                    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, rejectUserInput.getStatus());
                    assertEquals("unsupported_approval_action", rejectUserInput.getCode());

                    ctx.seedSessionAndThread("sess_other", "thr_other", "br_other", "u_owner");
                    DomainException crossSession =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInterruptDecision(
                                                            new RunInterruptTarget(
                                                                    "sess_other",
                                                                    "u_owner",
                                                                    "run_e1",
                                                                    "tkt_e1_sha"),
                                                            new RunInterruptDecisionRequest(
                                                                    "APPROVE",
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    "sha_expected")));
                    assertEquals(HttpStatus.NOT_FOUND, crossSession.getStatus());

                    ctx.runService()
                            .submitInterruptDecision(
                                    new RunInterruptTarget(
                                            "sess_e1", "u_owner", "run_e1", "tkt_e1_sha"),
                                    new RunInterruptDecisionRequest(
                                            "EDIT_APPROVE",
                                            Map.of("amount", 20),
                                            null,
                                            null,
                                            "sha_expected"));
                    assertEquals(1, ctx.publishedInterruptEvents().size());
                    Map<String, String> event = ctx.publishedInterruptEvents().getFirst();
                    assertEquals("interrupt_resolved", event.get("kind"));
                    assertEquals("run_e1", event.get("run_id"));
                    String payloadJson = event.get("payload_json");
                    assertTrue(payloadJson.contains("\"ticket_id\":\"tkt_e1_sha\""));
                    assertTrue(payloadJson.contains("\"status\":\"EDITED_APPROVED\""));
                    assertTrue(payloadJson.contains("\"resolved_by\":\"u_owner\""));
                    assertTrue(payloadJson.contains("\"remaining_pending_count\":1"));

                    RunInterruptDecisionResponse editInputFromPayload =
                            ctx.runService()
                                    .submitInterruptDecision(
                                            new RunInterruptTarget(
                                                    "sess_e1", "u_owner", "run_e1", "tkt_e1_input"),
                                            new RunInterruptDecisionRequest(
                                                    "EDIT_APPROVE",
                                                    Map.of("note", "补充", "answer", "来自编辑载荷"),
                                                    null,
                                                    null,
                                                    null));
                    assertEquals("EDITED_APPROVED", editInputFromPayload.ticketStatus());
                    InterruptTicketEntity resolvedInput =
                            ctx.interruptTicketMapper().selectById("tkt_e1_input");
                    assertEquals("来自编辑载荷", resolvedInput.getDecision().get("answer"));
                });
    }

    @Test
    void coversSubmitInteractionsBoundariesAndDuplicateRejection() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema(
                "s3_batch_edges",
                ctx -> {
                    ctx.seedUser("u_owner", "member");
                    ctx.seedSessionAndThread("sess_b", "thr_b", "br_b", "u_owner");
                    seedWaitingRunAndCheckpoint(ctx, "run_b", "thr_b", "br_b", "u_owner", "ckpt_b");

                    DomainException noPending =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_np", List.of(), List.of())));
                    assertEquals("no_pending_interactions", noPending.getCode());

                    insertTicket(
                            ctx,
                            "tkt_b1",
                            "thr_b",
                            "run_b",
                            "ckpt_b",
                            InterruptType.TOOL_APPROVAL,
                            Map.of(
                                    "protocol_tool_call_id",
                                    "call_b1",
                                    "script_sha256",
                                    "sha_b1"),
                            Map.of());
                    insertTicket(
                            ctx,
                            "tkt_b2",
                            "thr_b",
                            "run_b",
                            "ckpt_b",
                            InterruptType.TOOL_APPROVAL,
                            Map.of("protocol_tool_call_id", "call_b2"),
                            Map.of());

                    DomainException emptyBatch =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_eb", List.of(), List.of())));
                    assertEquals("no_interactions_submitted", emptyBatch.getCode());

                    DomainException missingTicket =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_mt",
                                                                    List.of(
                                                                            new ToolApprovalDecisionItem(
                                                                                    "call_missing",
                                                                                    ApprovalDecision.APPROVE,
                                                                                    null)),
                                                                    List.of())));
                    assertEquals("interaction_ticket_not_found", missingTicket.getCode());

                    DomainException badHash =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_bh",
                                                                    List.of(
                                                                            new ToolApprovalDecisionItem(
                                                                                    "call_b1",
                                                                                    ApprovalDecision.APPROVE,
                                                                                    "bad_sha")),
                                                                    List.of())));
                    assertEquals("sandbox_script_hash_mismatch", badHash.getCode());

                    DomainException duplicateInBatch =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_dup",
                                                                    List.of(
                                                                            new ToolApprovalDecisionItem(
                                                                                    "tkt_b1",
                                                                                    ApprovalDecision.APPROVE,
                                                                                    "sha_b1"),
                                                                            new ToolApprovalDecisionItem(
                                                                                    "call_b1",
                                                                                    ApprovalDecision.REJECT,
                                                                                    null)),
                                                                    List.of())));
                    assertEquals(HttpStatus.CONFLICT, duplicateInBatch.getStatus());
                    assertEquals("approval_ticket_already_resolved", duplicateInBatch.getCode());
                    assertEquals(
                            InterruptTicketStatus.PENDING,
                            ctx.interruptTicketMapper().selectById("tkt_b1").getStatus());
                    assertTrue(ctx.publishedInterruptEvents().isEmpty());

                    insertTicket(
                            ctx,
                            "tkt_b_in",
                            "thr_b",
                            "run_b",
                            "ckpt_b",
                            InterruptType.USER_INPUT,
                            Map.of("question", "补充信息"),
                            Map.of());

                    DomainException missingInput =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_mi",
                                                                    List.of(),
                                                                    List.of(
                                                                            new UserInputAnswerItem(
                                                                                    "tkt_missing",
                                                                                    "abc")))));
                    assertEquals("interaction_ticket_not_found", missingInput.getCode());

                    DomainException emptyInput =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_ei",
                                                                    List.of(),
                                                                    List.of(
                                                                            new UserInputAnswerItem(
                                                                                    "tkt_b_in",
                                                                                    "   ")))));
                    assertEquals("user_input_answer_empty", emptyInput.getCode());

                    DomainException dupInput =
                            assertThrows(
                                    DomainException.class,
                                    () ->
                                            ctx.runService()
                                                    .submitInteractions(
                                                            "sess_b",
                                                            "u_owner",
                                                            "run_b",
                                                            new RunInteractionsSubmitRequest(
                                                                    "req_di",
                                                                    List.of(),
                                                                    List.of(
                                                                            new UserInputAnswerItem(
                                                                                    "tkt_b_in",
                                                                                    "ok"),
                                                                            new UserInputAnswerItem(
                                                                                    "tkt_b_in",
                                                                                    "dup")))));
                    assertEquals("approval_ticket_already_resolved", dupInput.getCode());
                    assertEquals(
                            InterruptTicketStatus.PENDING,
                            ctx.interruptTicketMapper().selectById("tkt_b_in").getStatus());

                    RunResponse partial =
                            ctx.runService()
                                    .submitInteractions(
                                            "sess_b",
                                            "u_owner",
                                            "run_b",
                                            new RunInteractionsSubmitRequest(
                                                    "req_ok1",
                                                    List.of(
                                                            new ToolApprovalDecisionItem(
                                                                    "call_b1",
                                                                    ApprovalDecision.APPROVE,
                                                                    "sha_b1")),
                                                    List.of()));
                    assertEquals("waiting_for_interaction", partial.status().value());
                    assertEquals(2, partial.pendingInteractions().size());
                });
    }

    @Test
    void runControllerSubmitInterruptDecisionEnforcesValidationAndSnakeCaseContract()
            throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema(
                "s3_http_dec",
                ctx -> {
                    ctx.seedUser("u_owner", "member");
                    ctx.seedSessionAndThread("sess_h", "thr_h", "br_h", "u_owner");
                    seedWaitingRunAndCheckpoint(ctx, "run_h", "thr_h", "br_h", "u_owner", "ckpt_h");
                    insertTicket(
                            ctx,
                            "tkt_h1",
                            "thr_h",
                            "run_h",
                            "ckpt_h",
                            InterruptType.TOOL_APPROVAL,
                            Map.of(
                                    "script_sha256",
                                    "sha_http",
                                    "proposed_arguments",
                                    Map.of("amount", 10)),
                            Map.of("properties", Map.of("amount", Map.of("type", "number"))));

                    RunController controller = new RunController(ctx.runService(), null, null);
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(controller)
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(
                                                    JacksonConfig.sharedJsonMapper()))
                                    .build();
                    Instant now = Instant.now();
                    AuthContext auth =
                            new AuthContext(
                                    new AuthUser(
                                            "u_owner",
                                            "owner@example.com",
                                            "owner",
                                            UserStatus.ACTIVE,
                                            UserRole.MEMBER,
                                            AuthProvider.LOCAL,
                                            null,
                                            null,
                                            now,
                                            now),
                                    "sess_tok");

                    AuthContext otherAuth =
                            new AuthContext(
                                    new AuthUser(
                                            "u_other",
                                            "other@example.com",
                                            "other",
                                            UserStatus.ACTIVE,
                                            UserRole.MEMBER,
                                            AuthProvider.LOCAL,
                                            null,
                                            null,
                                            now,
                                            now),
                                    "sess_tok_other");

                    mvc.perform(
                                    post("/api/v1/sessions/sess_h/runs/run_h/interrupts/tkt_h1/decision")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    otherAuth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"APPROVE\"}"))
                            .andExpect(status().isNotFound());

                    mvc.perform(
                                    post("/api/v1/sessions/sess_h/runs/run_h/interrupts/tkt_h1/decision")
                                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"action\":\"   \"}"))
                            .andExpect(status().isUnprocessableEntity());

                    mvc.perform(
                                    post("/api/v1/sessions/sess_h/runs/run_h/interrupts/tkt_h1/decision")
                                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"action\":\"EDIT_APPROVE\","
                                                            + "\"edited_payload\":{\"amount\":99},"
                                                            + "\"expected_script_sha256\":\"sha_http\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.ticket_id").value("tkt_h1"))
                            .andExpect(jsonPath("$.run_id").value("run_h"))
                            .andExpect(jsonPath("$.ticket_status").value("EDITED_APPROVED"))
                            .andExpect(jsonPath("$.run_status").value("queued"))
                            .andExpect(jsonPath("$.remaining_pending_count").value(0));
                });
    }

    private static void seedWaitingRunAndCheckpoint(
            Stage3PostgresTestSupport.Context ctx,
            String runId,
            String threadId,
            String branchId,
            String ownerId,
            String checkpointId) {
        Instant now = Instant.now();
        GraphRunEntity run = new GraphRunEntity();
        run.setId(runId);
        run.setThreadId(threadId);
        run.setBranchId(branchId);
        run.setGraphVersionId("gv_athena_conversation_v1");
        run.setOwnerId(ownerId);
        run.setOrigin("user");
        run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
        run.setTriggerPayload(Map.of());
        run.setStatus(GraphRunStatus.WAITING_FOR_INTERACTION);
        run.setExecutionEpoch(1L);
        run.setMaxAttempts(3);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        ctx.graphRunMapper().insert(run);

        CheckpointEntity ckpt = new CheckpointEntity();
        ckpt.setThreadId(threadId);
        ckpt.setCheckpointNs("");
        ckpt.setCheckpointId(checkpointId);
        ckpt.setGraphVersionId("gv_athena_conversation_v1");
        ckpt.setRunId(runId);
        ckpt.setSuperstep(1);
        ckpt.setStatus(CheckpointStatus.INTERRUPTED);
        ckpt.setChannelVersions(Map.of());
        ckpt.setVersionsSeen(Map.of());
        ckpt.setNextFrontier(NextFrontier.empty());
        ckpt.setMetadata(Map.of());
        ckpt.setCreatedAt(now);
        ctx.checkpointMapper().insert(ckpt);
    }

    private static void insertTicket(
            Stage3PostgresTestSupport.Context ctx,
            String id,
            String threadId,
            String runId,
            String checkpointId,
            InterruptType type,
            Map<String, Object> payload,
            Map<String, Object> editableSchema) {
        Instant now = Instant.now();
        InterruptTicketEntity ticket = new InterruptTicketEntity();
        ticket.setId(id);
        ticket.setThreadId(threadId);
        ticket.setRunId(runId);
        ticket.setCheckpointNs("");
        ticket.setCheckpointId(checkpointId);
        ticket.setTaskId("task_" + id);
        ticket.setInterruptType(type);
        ticket.setPayload(payload);
        ticket.setEditableSchema(editableSchema);
        ticket.setStatus(InterruptTicketStatus.PENDING);
        ticket.setCreatedAt(now);
        ticket.setUpdatedAt(now);
        ctx.interruptTicketMapper().insert(ticket);
    }
}
