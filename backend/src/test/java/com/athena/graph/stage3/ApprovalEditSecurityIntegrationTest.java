package com.athena.graph.stage3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ModelPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.common.store.StoreAccessContext;
import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.core.NodeContexts;
import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.RunInterruptTarget;
import com.athena.tool.pipeline.BoundArguments;
import com.athena.tool.pipeline.ToolInvocation;
import com.athena.tool.pipeline.ToolPostEditValidator;
import com.athena.tool.pipeline.ToolPostEditValidator.RevalidationOutcome;
import com.athena.web.DomainException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

class ApprovalEditSecurityIntegrationTest {

    @Test
    void editApproveEnforcesOwnerOnlyLockedIdentityFieldsAndAllowsEditableFields() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_edit", ctx -> {
            ctx.seedUser("u_emp", "member");
            ctx.seedUser("u_other", "dept_admin");
            ctx.seedSessionAndThread("sess_1", "thr_1", "br_1", "u_emp");

            Instant now = Instant.now();
            GraphRunEntity run = new GraphRunEntity();
            run.setId("run_1");
            run.setThreadId("thr_1");
            run.setBranchId("br_1");
            run.setGraphVersionId("gv_athena_conversation_v1");
            run.setOwnerId("u_emp");
            run.setOrigin("user");
            run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
            run.setTriggerPayload(Map.of());
            run.setStatus(GraphRunStatus.WAITING_FOR_INTERACTION);
            run.setExecutionEpoch(1L);
            run.setMaxAttempts(3);
            run.setUsage(com.athena.graph.checkpoint.model.GraphRunUsage.EMPTY);
            run.setQueuedAt(now);
            run.setCreatedAt(now);
            run.setUpdatedAt(now);
            ctx.graphRunMapper().insert(run);

            CheckpointEntity ckpt = new CheckpointEntity();
            ckpt.setThreadId("thr_1");
            ckpt.setCheckpointNs("");
            ckpt.setCheckpointId("ckpt_1");
            ckpt.setGraphVersionId("gv_athena_conversation_v1");
            ckpt.setRunId("run_1");
            ckpt.setSuperstep(1);
            ckpt.setStatus(CheckpointStatus.INTERRUPTED);
            ckpt.setChannelVersions(Map.of());
            ckpt.setVersionsSeen(Map.of());
            ckpt.setNextFrontier(NextFrontier.empty());
            ckpt.setMetadata(Map.of());
            ckpt.setCreatedAt(now);
            ctx.checkpointMapper().insert(ckpt);

            InterruptTicketEntity ticket = new InterruptTicketEntity();
            ticket.setId("tkt_edit");
            ticket.setThreadId("thr_1");
            ticket.setRunId("run_1");
            ticket.setCheckpointNs("");
            ticket.setCheckpointId("ckpt_1");
            ticket.setTaskId("task_1");
            ticket.setInterruptType(InterruptType.TOOL_APPROVAL);
            ticket.setPayload(Map.of(
                    "function_name", "adjust_bonus",
                    "proposed_arguments", Map.of("operator_id", "u_emp", "amount", 500)));
            ticket.setEditableSchema(Map.of(
                    "type", "object",
                    "properties", Map.of("amount", Map.of("type", "number"))));
            ticket.setStatus(InterruptTicketStatus.PENDING);
            ticket.setCreatedAt(now);
            ticket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(ticket);

            // 非 Run 归属用户提交被拒绝
            DomainException notOwner = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInterruptDecision(
                            new RunInterruptTarget("sess_1", "u_other", "run_1", "tkt_edit"),
                            new RunInterruptDecisionRequest(
                                    "APPROVE", null, "越权审批", null, null)));
            assertEquals(HttpStatus.NOT_FOUND, notOwner.getStatus());

            // 试图篡改受保护身份字段 operator_id -> 422 editable_field_violation
            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInterruptDecision(
                            new RunInterruptTarget("sess_1", "u_emp", "run_1", "tkt_edit"),
                            new RunInterruptDecisionRequest(
                                    "EDIT_APPROVE",
                                    Map.of("operator_id", "attacker", "amount", 800),
                                    "越权改参",
                                    null,
                                    null)));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
            assertEquals("editable_field_violation", ex.getCode());

            // 合法修改 amount -> EDITED_APPROVED 并唤醒 Run
            var resp = ctx.runService().submitInterruptDecision(
                    new RunInterruptTarget("sess_1", "u_emp", "run_1", "tkt_edit"),
                    new RunInterruptDecisionRequest(
                            "EDIT_APPROVE",
                            Map.of("amount", 800),
                            "调整金额后通过",
                            null,
                            null));
            assertEquals("EDITED_APPROVED", resp.ticketStatus());
            assertEquals("QUEUED", resp.runStatus());
        });
    }

    @Test
    void postEditRevalidationEnforcesInitiatorBindingRevocationAndRiskEscalation() {
        ToolPostEditValidator validator = new ToolPostEditValidator(
                (args, schema) -> null,
                inv -> BoundArguments.ok(
                        Map.of(
                                "operator_id", "u_emp",
                                "tier", inv.arguments().getOrDefault("tier", "normal")),
                        Set.of("operator_id")),
                (actorId, inv) -> !"u_revoked".equals(actorId),
                null);

        CapabilityPolicy policy = new CapabilityPolicy(
                new ExecutionBudget(24, 8, 100000, java.time.Duration.ofSeconds(30)),
                new ToolPolicy(
                        Set.of("*"),
                        Set.of(),
                        true,
                        List.of(new ApprovalOverrideRule(
                                "adjust_bonus",
                                Map.of("tier", "executive"),
                                true))),
                new ModelPolicy(Set.of("*"), null),
                DataBoundary.unrestricted());

        NodeContext empCtx = NodeContexts.of(
                "thr_1", "run_1", "", "ckpt_1", "task_1", 1,
                Map.of(), () -> false, policy, null,
                StoreAccessContext.user("u_emp", "", Set.of(), Set.of()),
                null, null);

        ToolInvocation escalatedInvocation = new ToolInvocation(
                "adjust_bonus",
                "adjust_bonus",
                "call_1",
                "mcp",
                0,
                "srv_hr",
                Set.of(),
                "write",
                true,
                false,
                Map.of(),
                Map.of("operator_id", "u_emp", "tier", "executive"),
                Map.of("operator_id", "u_emp", "tier", "normal"),
                Map.of(),
                Set.of("operator_id"),
                true,
                true,
                "u_emp",
                Instant.now(),
                policy,
                empCtx,
                0,
                null);

        RevalidationOutcome.Escalated esc = assertInstanceOf(
                RevalidationOutcome.Escalated.class, validator.revalidate(escalatedInvocation));
        assertEquals("post_edit_risk_escalation", esc.interruptSpec().payload().get("reason"));
        assertTrue(esc.interruptSpec().interruptId().startsWith("tkt_esc_"));

        NodeContext revokedCtx = NodeContexts.of(
                "thr_1", "run_1", "", "ckpt_1", "task_2", 1,
                Map.of(), () -> false, policy, null,
                StoreAccessContext.user("u_revoked", "", Set.of(), Set.of()),
                null, null);
        ToolInvocation revokedInvocation = new ToolInvocation(
                "adjust_bonus",
                "adjust_bonus",
                "call_2",
                "mcp",
                0,
                "srv_hr",
                Set.of(),
                "write",
                true,
                false,
                Map.of(),
                Map.of("operator_id", "u_revoked", "tier", "normal"),
                Map.of("operator_id", "u_revoked", "tier", "normal"),
                Map.of(),
                Set.of("operator_id"),
                true,
                true,
                "u_emp",
                Instant.now(),
                policy,
                revokedCtx,
                0,
                null);
        RevalidationOutcome.Failed denied = assertInstanceOf(
                RevalidationOutcome.Failed.class, validator.revalidate(revokedInvocation));
        assertEquals("post_edit_access_denied", denied.errorResult().errorCode());
    }

    @Test
    void emptyEditableSchemaFailsClosed() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_p0_edit", ctx -> {
            ctx.seedUser("u_init", "member");
            ctx.seedSessionAndThread("sess_p0", "thr_p0", "br_p0", "u_init");

            Instant now = Instant.now();
            GraphRunEntity run = new GraphRunEntity();
            run.setId("run_s3_p0");
            run.setThreadId("thr_p0");
            run.setBranchId("br_p0");
            run.setGraphVersionId("gv_athena_conversation_v1");
            run.setOwnerId("u_init");
            run.setOrigin("user");
            run.setTriggerType(GraphRunTriggerType.USER_MESSAGE);
            run.setTriggerPayload(Map.of());
            run.setStatus(GraphRunStatus.WAITING_FOR_INTERACTION);
            run.setExecutionEpoch(1L);
            run.setMaxAttempts(3);
            run.setUsage(com.athena.graph.checkpoint.model.GraphRunUsage.EMPTY);
            run.setQueuedAt(now);
            run.setCreatedAt(now);
            run.setUpdatedAt(now);
            ctx.graphRunMapper().insert(run);

            CheckpointEntity ckpt = new CheckpointEntity();
            ckpt.setThreadId("thr_p0");
            ckpt.setCheckpointNs("");
            ckpt.setCheckpointId("ckpt_1");
            ckpt.setGraphVersionId("gv_athena_conversation_v1");
            ckpt.setRunId("run_s3_p0");
            ckpt.setSuperstep(1);
            ckpt.setStatus(CheckpointStatus.INTERRUPTED);
            ckpt.setChannelVersions(Map.of());
            ckpt.setVersionsSeen(Map.of());
            ckpt.setNextFrontier(NextFrontier.empty());
            ckpt.setMetadata(Map.of());
            ckpt.setCreatedAt(now);
            ctx.checkpointMapper().insert(ckpt);

            InterruptTicketEntity emptyTicket = new InterruptTicketEntity();
            emptyTicket.setId("tkt_empty_schema");
            emptyTicket.setThreadId("thr_p0");
            emptyTicket.setRunId("run_s3_p0");
            emptyTicket.setCheckpointNs("");
            emptyTicket.setCheckpointId("ckpt_1");
            emptyTicket.setTaskId("task_1");
            emptyTicket.setInterruptType(InterruptType.TOOL_APPROVAL);
            emptyTicket.setStatus(InterruptTicketStatus.PENDING);
            emptyTicket.setPayload(Map.of("proposed_arguments", Map.of("amount", 100)));
            emptyTicket.setEditableSchema(Map.of());
            emptyTicket.setCreatedAt(now);
            emptyTicket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(emptyTicket);

            DomainException failClosed = assertThrows(
                    DomainException.class,
                    () -> ctx.runService().submitInterruptDecision(
                            new RunInterruptTarget(
                                    "sess_p0", "u_init", "run_s3_p0", "tkt_empty_schema"),
                            new RunInterruptDecisionRequest(
                                    "EDIT_APPROVE", Map.of("amount", 1), null, null, null)));
            assertEquals("editable_field_violation", failClosed.getCode());
        });
    }
}
