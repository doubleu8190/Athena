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
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionRequest;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionResponse;
import com.athena.graph.interrupt.ResolvedInterruptRoute;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class CrossRoleInterruptIntegrationTest {

    @Test
    void managerRoutingEscalatesUpDepartmentHierarchyAndFallsBackToSuperAdmin() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_route", ctx -> {
            ctx.seedUser("u_emp", "member");
            ctx.seedUser("u_mgr", "dept_admin");
            ctx.seedUser("u_orphan", "member");
            ctx.seedDepartment("d_root", null, "总部", "/d_root");
            ctx.seedDepartment("d_child", "d_root", "研发组", "/d_root/d_child");
            ctx.assignUserDept("u_emp", "d_child");
            ctx.assignDeptAdmin("u_mgr", "d_root");

            ResolvedInterruptRoute mgrRoute = ctx.routingResolver().resolve(
                    "u_emp",
                    new InterruptSpec("t_1", InterruptType.TOOL_APPROVAL, Map.of(), Map.of(),
                            Map.of("mode", "INITIATOR_MANAGER")));
            assertEquals(List.of("u_mgr"), mgrRoute.assignedActorIds());

            ResolvedInterruptRoute fallbackRoute = ctx.routingResolver().resolve(
                    "u_orphan",
                    new InterruptSpec("t_2", InterruptType.TOOL_APPROVAL, Map.of(), Map.of(),
                            Map.of("mode", "INITIATOR_MANAGER")));
            assertEquals(List.of("SUPER_ADMIN"), fallbackRoute.assignedRoleIds());
        });
    }

    @Test
    void allModeCoSignReassignAndTimeoutWorkEndToEnd() throws Exception {
        Stage3PostgresTestSupport.withIsolatedSchema("s3_cosign", ctx -> {
            ctx.seedUser("u_init", "member");
            ctx.seedUser("u_a", "dept_admin");
            ctx.seedUser("u_b", "dept_admin");
            ctx.seedUser("u_c", "dept_admin");
            ctx.seedThreadAndRootBranch("thr_1", "br_1", "u_init");

            Instant now = Instant.now();
            GraphRunEntity run = new GraphRunEntity();
            run.setId("run_1");
            run.setThreadId("thr_1");
            run.setBranchId("br_1");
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
            ticket.setId("tkt_all");
            ticket.setThreadId("thr_1");
            ticket.setRunId("run_1");
            ticket.setCheckpointNs("");
            ticket.setCheckpointId("ckpt_1");
            ticket.setTaskId("task_1");
            ticket.setInitiatorId("u_init");
            ticket.setInterruptType(InterruptType.TOOL_APPROVAL);
            ticket.setRoutingPolicy(com.athena.graph.checkpoint.model.InterruptRoutingPolicy.fromMap(
                    Map.of("mode", "EXPLICIT_USERS", "approval_mode", "ALL")));
            ticket.setAssignedActorIds(List.of("u_a", "u_b"));
            ticket.setAssignedRoleIds(List.of());
            ticket.setApprovalMode("ALL");
            ticket.setRequiredActorIds(List.of("u_a", "u_b"));
            ticket.setTimeoutAction("EXPIRE");
            ticket.setSummaryForInitiator("等待会签");
            ticket.setPayload(Map.of("function_name", "update_payroll"));
            ticket.setEditableSchema(Map.of());
            ticket.setStatus(InterruptTicketStatus.PENDING);
            ticket.setCreatedAt(now);
            ticket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(ticket);

            // 未命中路由的发起人无法审批
            DomainException forbidden = assertThrows(
                    DomainException.class,
                    () -> ctx.approvalTicketService().submitDecision(
                            "tkt_all", "u_init", "employee",
                            new ApprovalDecisionRequest("r0", "APPROVE", null, null, null, null)));
            assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());

            // u_a 转派给 u_c
            ctx.approvalTicketService().submitDecision(
                    "tkt_all", "u_a", "dept_admin",
                    new ApprovalDecisionRequest("r1", "REASSIGN", null, "u_c", "出差转派", null));

            // u_b 同意 -> 仍为 PENDING（等待 u_c）
            ApprovalDecisionResponse r2 = ctx.approvalTicketService().submitDecision(
                    "tkt_all", "u_b", "dept_admin",
                    new ApprovalDecisionRequest("r2", "APPROVE", null, null, "同意", null));
            assertEquals("PENDING", r2.ticketStatus());
            assertEquals("WAITING_FOR_INTERACTION", r2.runStatus());

            // u_c 同意 -> 会签完成，唤醒 Run 为 QUEUED
            ApprovalDecisionResponse r3 = ctx.approvalTicketService().submitDecision(
                    "tkt_all", "u_c", "dept_admin",
                    new ApprovalDecisionRequest("r3", "APPROVE", null, null, "通过", null));
            assertEquals("APPROVED", r3.ticketStatus());
            assertEquals("QUEUED", r3.runStatus());
            assertEquals(0, r3.remainingPendingCount());

            // 超时扫描测试
            InterruptTicketEntity expTicket = new InterruptTicketEntity();
            expTicket.setId("tkt_exp");
            expTicket.setThreadId("thr_1");
            expTicket.setRunId("run_1");
            expTicket.setCheckpointNs("");
            expTicket.setCheckpointId("ckpt_1");
            expTicket.setTaskId("task_2");
            expTicket.setInitiatorId("u_init");
            expTicket.setInterruptType(InterruptType.TOOL_APPROVAL);
            expTicket.setRoutingPolicy(com.athena.graph.checkpoint.model.InterruptRoutingPolicy.fromMap(
                    Map.of("mode", "SESSION_OWNER")));
            expTicket.setAssignedActorIds(List.of("u_init"));
            expTicket.setAssignedRoleIds(List.of());
            expTicket.setApprovalMode("ANY");
            expTicket.setRequiredActorIds(List.of());
            expTicket.setTimeoutAction("EXPIRE");
            expTicket.setPayload(Map.of());
            expTicket.setEditableSchema(Map.of());
            expTicket.setStatus(InterruptTicketStatus.PENDING);
            expTicket.setExpiresAt(now.minusSeconds(10));
            expTicket.setCreatedAt(now);
            expTicket.setUpdatedAt(now);
            ctx.interruptTicketMapper().insert(expTicket);

            int processed = ctx.timeoutScheduler().scanAndProcessExpiredTickets();
            assertTrue(processed >= 1);
            assertEquals(
                    InterruptTicketStatus.EXPIRED,
                    ctx.interruptTicketMapper().selectById("tkt_exp").getStatus());
        });
    }
}
