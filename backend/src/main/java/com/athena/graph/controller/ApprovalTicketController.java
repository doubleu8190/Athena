package com.athena.graph.controller;

import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionRequest;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionResponse;
import com.athena.graph.interrupt.ApprovalModels.ApprovalInboxResponse;
import com.athena.graph.interrupt.ApprovalModels.ApprovalTicketDetail;
import com.athena.graph.interrupt.ApprovalTicketService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/approvals")
public class ApprovalTicketController {

    private final ApprovalTicketService approvalTicketService;

    public ApprovalTicketController(ApprovalTicketService approvalTicketService) {
        this.approvalTicketService = approvalTicketService;
    }

    @GetMapping("/inbox")
    public ApprovalInboxResponse listInbox(
            HttpServletRequest request,
            @RequestParam(value = "tab", defaultValue = "pending") String tab,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "interrupt_type", required = false) String interruptType,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        String role = ctx.user().role() == null ? "" : ctx.user().role().name();
        return approvalTicketService.listInbox(ctx.user().id(), role, tab, status, interruptType, limit);
    }

    @GetMapping("/{ticket_id}")
    public ApprovalTicketDetail getTicket(
            HttpServletRequest request,
            @PathVariable("ticket_id") String ticketId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        String role = ctx.user().role() == null ? "" : ctx.user().role().name();
        return approvalTicketService.getTicketDetail(ticketId, ctx.user().id(), role);
    }

    @PostMapping("/{ticket_id}/decision")
    public ApprovalDecisionResponse submitDecision(
            HttpServletRequest request,
            @PathVariable("ticket_id") String ticketId,
            @RequestBody ApprovalDecisionRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        String role = ctx.user().role() == null ? "" : ctx.user().role().name();
        return approvalTicketService.submitDecision(ticketId, ctx.user().id(), role, body);
    }
}
