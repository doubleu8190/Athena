package com.athena.run.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.llm.enums.LlmProtocol;
import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelSnapshot;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.run.RunIntegrationTestSupport;
import com.athena.run.entity.RunEntity;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.enums.RunStatus;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class RunInteractionsBatchPgIntegrationTest {

    @Test
    void laterSandboxHashFailureRollsBackEarlierApprovalDecision() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg("inter_batch_atomic", ctx -> {
            Instant now = ctx.clock().instant();
            AuthContext admin = RunIntegrationTestSupport.seedUser(
                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
            ModelProfileResponse prof = RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_atomic", "usr_1", null, now);
            RunIntegrationTestSupport.seedRun(
                    ctx.transactionTemplate(),
                    ctx.jdbc(),
                    "run_atomic",
                    "ses_atomic",
                    "usr_1",
                    RunStatus.WAITING_FOR_USER_ACTION,
                    now);
            ctx.jdbc().update(
                    "UPDATE runs SET model_profile_id = ? WHERE id = 'run_atomic'", prof.id());
            RunEntity run = ctx.runMapper().selectById("run_atomic");
            run.setModelSnapshot(new ModelSnapshot(
                    prof.id(), "llmprov_seed", "openai_compatible", LlmProtocol.CHAT_COMPLETIONS,
                    "GPT-4o", "gpt-4o-mini", "General", true, 1, 128000, TokenizerEncoding.O200K_BASE,
                    true, true, false, 4096, 120, 300, 4, null));
            run.setInputFileIds(List.of("file_1"));
            ctx.snapshotService().saveSnapshot(run);

            String script = "print('atomic batch')\n";
            String sandboxArgs = ctx.objectMapper().writeValueAsString(
                    Map.of("runtime", "python", "purpose", "计算指标", "script", script));
            String callParts = RunIntegrationTestSupport.toPartsJson(List.of(
                    MessagePart.toolCalls(List.of(
                            OpenAiToolCall.function("call_normal_1", "write_crm", "{}"),
                            OpenAiToolCall.function("call_sandbox_2", "sandbox_execute", sandboxArgs)))));
            RunIntegrationTestSupport.seedExecutionMessage(
                    ctx.jdbc(), "emsg_atomic", "ses_atomic", "run_atomic", 1L, "assistant", callParts, now);
            RunIntegrationTestSupport.seedToolCall(
                    ctx.jdbc(),
                    "rtc_normal_1",
                    "run_atomic",
                    "ses_atomic",
                    "call_normal_1",
                    1L,
                    0L,
                    "mcp_write_crm",
                    ToolKind.MCP.value(),
                    "write_crm",
                    RunToolCallStatus.PENDING_APPROVAL.value(),
                    "emsg_atomic",
                    null,
                    null,
                    null,
                    now);
            RunIntegrationTestSupport.seedToolCall(
                    ctx.jdbc(),
                    "rtc_sandbox_2",
                    "run_atomic",
                    "ses_atomic",
                    "call_sandbox_2",
                    2L,
                    0L,
                    "builtin_sandbox_execute",
                    ToolKind.BUILTIN.value(),
                    "sandbox_execute",
                    RunToolCallStatus.PENDING_APPROVAL.value(),
                    "emsg_atomic",
                    null,
                    null,
                    null,
                    now);

            DomainException conflict = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInteractions(
                            "ses_atomic",
                            "usr_1",
                            "run_atomic",
                            new RunInteractionsSubmitRequest(
                                    "req_atomic_partial",
                                    List.of(
                                            new ToolApprovalDecisionItem(
                                                    "call_normal_1", ApprovalDecision.APPROVE, null),
                                            new ToolApprovalDecisionItem(
                                                    "call_sandbox_2", ApprovalDecision.APPROVE, "deadbeef")),
                                    List.of())));
            assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
            assertEquals("sandbox_approval_hash_mismatch", conflict.getCode());

            RunEntity runAfter = ctx.runMapper().selectById("run_atomic");
            assertEquals(RunStatus.WAITING_FOR_USER_ACTION, runAfter.getStatus());
            assertEquals(0L, runAfter.getEventSequence());
            RunToolCallEntity normalAfter = ctx.runToolCallMapper().selectById("rtc_normal_1");
            assertEquals(RunToolCallStatus.PENDING_APPROVAL, normalAfter.getStatus());
            assertNull(normalAfter.getApprovalDecision());
            assertNull(normalAfter.getApprovalDecidedAt());
            RunToolCallEntity sandboxAfter = ctx.runToolCallMapper().selectById("rtc_sandbox_2");
            assertEquals(RunToolCallStatus.PENDING_APPROVAL, sandboxAfter.getStatus());
            assertNull(sandboxAfter.getApprovalDecision());
            assertEquals(
                    0L,
                    ctx.jdbc().queryForObject(
                            "SELECT COUNT(*) FROM run_requests WHERE idempotency_key = ?",
                            Long.class,
                            "req_atomic_partial"));
            assertEquals(
                    0L,
                    ctx.jdbc().queryForObject(
                            "SELECT COUNT(*) FROM run_events WHERE run_id = ? "
                                    + "AND type IN ('tool_approval_decided', 'run_queued')",
                            Long.class,
                            "run_atomic"));
            assertTrue(ctx.runEventMapper().listAfterSequence("run_atomic", "ses_atomic", 0L, 20).isEmpty());
        });
    }

    @Test
    void sameRequestIdWithChangedBatchPayloadConflictsWithoutReapplying() throws Exception {
        RunIntegrationTestSupport.withIsolatedPg("inter_batch_idem", ctx -> {
            Instant now = ctx.clock().instant();
            AuthContext admin = RunIntegrationTestSupport.seedUser(
                    ctx.jdbc(), "usr_1", UserRole.SUPER_ADMIN, now);
            RunIntegrationTestSupport.seedDefaultModelProfile(ctx, admin, "GPT-4o");
            RunIntegrationTestSupport.seedSession(ctx.jdbc(), "ses_idem", "usr_1", null, now);
            RunIntegrationTestSupport.seedRun(
                    ctx.transactionTemplate(),
                    ctx.jdbc(),
                    "run_idem",
                    "ses_idem",
                    "usr_1",
                    RunStatus.WAITING_FOR_USER_ACTION,
                    now);
            RunIntegrationTestSupport.seedToolCall(
                    ctx.jdbc(),
                    "rtc_idem_1",
                    "run_idem",
                    "ses_idem",
                    "call_idem_1",
                    1L,
                    0L,
                    "mcp_write_crm",
                    ToolKind.MCP.value(),
                    "write_crm",
                    RunToolCallStatus.PENDING_APPROVAL.value(),
                    null,
                    null,
                    null,
                    null,
                    now);
            RunIntegrationTestSupport.seedToolCall(
                    ctx.jdbc(),
                    "rtc_idem_2",
                    "run_idem",
                    "ses_idem",
                    "call_idem_2",
                    2L,
                    0L,
                    "mcp_send_email",
                    ToolKind.MCP.value(),
                    "send_email",
                    RunToolCallStatus.PENDING_APPROVAL.value(),
                    null,
                    null,
                    null,
                    null,
                    now);

            RunInteractionsSubmitRequest original = new RunInteractionsSubmitRequest(
                    "req_batch_conflict",
                    List.of(
                            new ToolApprovalDecisionItem("call_idem_1", ApprovalDecision.APPROVE, null),
                            new ToolApprovalDecisionItem("call_idem_2", ApprovalDecision.REJECT, null)),
                    List.of());
            RunResponse first = ctx.runService().submitInteractions("ses_idem", "usr_1", "run_idem", original);
            assertEquals(RunStatus.QUEUED, first.status());
            assertFalse(first.replayed());

            RunResponse replay = ctx.runService().submitInteractions("ses_idem", "usr_1", "run_idem", original);
            assertEquals(RunStatus.QUEUED, replay.status());
            assertTrue(replay.replayed());

            RunInteractionsSubmitRequest changed = new RunInteractionsSubmitRequest(
                    "req_batch_conflict",
                    List.of(
                            new ToolApprovalDecisionItem("call_idem_1", ApprovalDecision.REJECT, null),
                            new ToolApprovalDecisionItem("call_idem_2", ApprovalDecision.APPROVE, null)),
                    List.of());
            DomainException conflict = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInteractions("ses_idem", "usr_1", "run_idem", changed));
            assertEquals(HttpStatus.CONFLICT, conflict.getStatus());
            assertEquals("run_request_conflict", conflict.getCode());

            assertEquals(RunStatus.QUEUED, ctx.runMapper().selectById("run_idem").getStatus());
            RunToolCallEntity firstCall = ctx.runToolCallMapper().selectById("rtc_idem_1");
            assertEquals(RunToolCallStatus.APPROVED, firstCall.getStatus());
            assertEquals(ApprovalDecision.APPROVE, firstCall.getApprovalDecision());
            RunToolCallEntity secondCall = ctx.runToolCallMapper().selectById("rtc_idem_2");
            assertEquals(RunToolCallStatus.CANCELLED, secondCall.getStatus());
            assertEquals(ApprovalDecision.REJECT, secondCall.getApprovalDecision());
            assertEquals(
                    1L,
                    ctx.jdbc().queryForObject(
                            "SELECT COUNT(*) FROM run_requests WHERE idempotency_key = ?",
                            Long.class,
                            "req_batch_conflict"));
            assertEquals(
                    1L,
                    ctx.jdbc().queryForObject(
                            "SELECT COUNT(*) FROM run_events WHERE run_id = ? AND type = 'run_queued'",
                            Long.class,
                            "run_idem"));
        });
    }
}
