package com.athena.graph.stage3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.athena.graph.checkpoint.entity.CheckpointEntity;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.CheckpointStatus;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.model.NextFrontier;
import com.athena.common.policy.ApprovalOverrideRule;
import com.athena.common.policy.CapabilityPolicy;
import com.athena.common.policy.DataBoundary;
import com.athena.common.policy.ExecutionBudget;
import com.athena.common.policy.ModelPolicy;
import com.athena.common.policy.ToolPolicy;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.NodeContext;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionRequest;
import com.athena.graph.middleware.tool.IdentityParamBindingInterceptor.BoundArguments;
import com.athena.graph.middleware.tool.PostEditRevalidationInterceptor;
import com.athena.graph.middleware.tool.ToolApprovalInterruptException;
import com.athena.graph.middleware.tool.ToolInvocation;
import com.athena.graph.middleware.tool.ToolInvocationResult;
import com.athena.common.store.StoreAccessContext;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ApprovalEditSecurityIntegrationTest {

    @Test
    void editApproveRejectsLockedIdentityFieldsAndAllowsEditableFields() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_edit", ctx -> {
            ctx.seedUser("u_emp", "member");
            ctx.seedUser("u_mgr", "dept_admin");
            ctx.seedThreadAndRootBranch("thr_1", "br_1", "u_emp");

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
            ticket.setInitiatorId("u_emp");
            ticket.setInterruptType(InterruptType.TOOL_APPROVAL);
            ticket.setRoutingPolicy(com.athena.graph.checkpoint.model.InterruptRoutingPolicy.fromMap(
                    Map.of("mode", "EXPLICIT_USERS", "actor_ids", List.of("u_mgr"))));
            ticket.setAssignedActorIds(List.of("u_mgr"));
            ticket.setAssignedRoleIds(List.of());
            ticket.setApprovalMode("ANY");
            ticket.setRequiredActorIds(List.of());
            ticket.setTimeoutAction("EXPIRE");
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

            // 试图篡改受保护身份字段 operator_id -> 422 editable_field_violation
            DomainException ex = assertThrows(
                    DomainException.class,
                    () -> ctx.approvalTicketService().submitDecision(
                            "tkt_edit", "u_mgr", "dept_admin",
                            new ApprovalDecisionRequest(
                                    "req1", "EDIT_APPROVE",
                                    Map.of("operator_id", "attacker", "amount", 800),
                                    null, "越权改参", null)));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
            assertEquals("editable_field_violation", ex.getCode());

            // 合法修改 amount -> EDITED_APPROVED 并唤醒 Run
            var resp = ctx.approvalTicketService().submitDecision(
                    "tkt_edit", "u_mgr", "dept_admin",
                    new ApprovalDecisionRequest(
                            "req2", "EDIT_APPROVE",
                            Map.of("amount", 800),
                            null, "调整金额后通过", null));
            assertEquals("EDITED_APPROVED", resp.ticketStatus());
            assertEquals("QUEUED", resp.runStatus());
        });
    }

    @Test
    void postEditRevalidationEnforcesInitiatorBindingRevocationAndRiskEscalation() {
        PostEditRevalidationInterceptor interceptor = new PostEditRevalidationInterceptor(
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
                                true,
                                Map.of("mode", "ROLE_GROUP", "role_ids", List.of("SUPER_ADMIN"))))),
                new ModelPolicy(Set.of("*"), null),
                DataBoundary.unrestricted());

        NodeContext empCtx = new NodeContext(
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
                Map.of("operator_id", "u_mgr", "tier", "executive"),
                Map.of("operator_id", "u_emp", "tier", "normal"),
                Map.of(),
                Set.of("operator_id"),
                true,
                true,
                "u_mgr",
                Instant.now(),
                policy,
                empCtx,
                0,
                null);

        ToolApprovalInterruptException esc = assertThrows(
                ToolApprovalInterruptException.class,
                () -> interceptor.intercept(escalatedInvocation, inv -> ToolInvocationResult.ok("ok", null)));
        assertEquals("post_edit_risk_escalation", esc.interruptSpec().payload().get("reason"));
        assertTrue(esc.interruptSpec().interruptId().startsWith("tkt_esc_"));

        NodeContext revokedCtx = new NodeContext(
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
                "u_mgr",
                Instant.now(),
                policy,
                revokedCtx,
                0,
                null);
        ToolInvocationResult denied = interceptor.intercept(
                revokedInvocation, inv -> ToolInvocationResult.ok("ok", null));
        assertEquals("post_edit_access_denied", denied.errorCode());
    }

    @Test
    void emptyEditableSchemaFailsClosedAndAllConsensusPreservesEdits() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_p0_edit", ctx -> {
            ctx.seedUser("u_init", "member");
            ctx.seedUser("u_app1", "dept_admin");
            ctx.seedUser("u_app2", "super_admin");
            ctx.seedThreadAndRootBranch("thr_p0", "br_p0", "u_init");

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
            emptyTicket.setInitiatorId("u_init");
            emptyTicket.setInterruptType(InterruptType.TOOL_APPROVAL);
            emptyTicket.setRoutingPolicy(com.athena.graph.checkpoint.model.InterruptRoutingPolicy.fromMap(
                    Map.of("mode", "EXPLICIT_USERS", "actor_ids", List.of("u_app1"))));
            emptyTicket.setStatus(InterruptTicketStatus.PENDING);
            emptyTicket.setApprovalMode("ANY");
            emptyTicket.setAssignedActorIds(List.of("u_app1"));
            emptyTicket.setAssignedRoleIds(List.of());
            emptyTicket.setRequiredActorIds(List.of("u_app1"));
            emptyTicket.setTimeoutAction("EXPIRE");
            emptyTicket.setPayload(Map.of("proposed_arguments", Map.of("amount", 100)));
            emptyTicket.setEditableSchema(Map.of());
            emptyTicket.setCreatedAt(now);
            emptyTicket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(emptyTicket);

            DomainException failClosed = assertThrows(
                    DomainException.class,
                    () -> ctx.approvalTicketService().submitDecision(
                            "tkt_empty_schema",
                            "u_app1",
                            "dept_admin",
                            new ApprovalDecisionRequest("req_fc", "EDIT_APPROVE", Map.of("amount", 1), null, null, null)));
            assertEquals("editable_field_violation", failClosed.getCode());

            InterruptTicketEntity allTicket = new InterruptTicketEntity();
            allTicket.setId("tkt_all_consensus");
            allTicket.setThreadId("thr_p0");
            allTicket.setRunId("run_s3_p0");
            allTicket.setCheckpointNs("");
            allTicket.setCheckpointId("ckpt_1");
            allTicket.setTaskId("task_2");
            allTicket.setInitiatorId("u_init");
            allTicket.setInterruptType(InterruptType.TOOL_APPROVAL);
            allTicket.setRoutingPolicy(com.athena.graph.checkpoint.model.InterruptRoutingPolicy.fromMap(
                    Map.of("mode", "EXPLICIT_USERS", "actor_ids", List.of("u_app1", "u_app2"))));
            allTicket.setStatus(InterruptTicketStatus.PENDING);
            allTicket.setApprovalMode("ALL");
            allTicket.setAssignedActorIds(List.of("u_app1", "u_app2"));
            allTicket.setAssignedRoleIds(List.of());
            allTicket.setRequiredActorIds(List.of("u_app1", "u_app2"));
            allTicket.setTimeoutAction("EXPIRE");
            allTicket.setPayload(Map.of("proposed_arguments", Map.of("amount", 100, "currency", "CNY")));
            allTicket.setEditableSchema(Map.of(
                    "type", "object",
                    "properties", Map.of("amount", Map.of("type", "number"))));
            allTicket.setCreatedAt(now);
            allTicket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(allTicket);

            var r1 = ctx.approvalTicketService().submitDecision(
                    "tkt_all_consensus",
                    "u_app1",
                    "dept_admin",
                    new ApprovalDecisionRequest("req_a1", "EDIT_APPROVE", Map.of("amount", 50), null, "降额", null));
            assertEquals("PENDING", r1.ticketStatus());

            var r2 = ctx.approvalTicketService().submitDecision(
                    "tkt_all_consensus",
                    "u_app2",
                    "super_admin",
                    new ApprovalDecisionRequest("req_a2", "APPROVE", null, null, "同意", null));
            assertEquals("EDITED_APPROVED", r2.ticketStatus());

            InterruptTicketEntity resolved = ctx.interruptTicketMapper().selectById("tkt_all_consensus");
            assertEquals(InterruptTicketStatus.EDITED_APPROVED, resolved.getStatus());
            Map<?, ?> editedArgs = (Map<?, ?>) resolved.getDecision().get("edited_arguments");
            assertEquals(50, ((Number) editedArgs.get("amount")).intValue());
            assertEquals("CNY", editedArgs.get("currency"));
        });
    }
}
