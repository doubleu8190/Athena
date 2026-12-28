package com.athena.approval;

import com.athena.approval.ApprovalModels.ApprovalActionItem;
import com.athena.approval.ApprovalModels.ApprovalInboxResponse;
import com.athena.approval.ApprovalModels.ApprovalTicketDetail;
import com.athena.approval.ApprovalModels.ApprovalTicketSummary;
import com.athena.graph.checkpoint.entity.InterruptTicketActionEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.InterruptTicketActionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.web.DomainException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

final class ApprovalQueryHandler {

    private static final int MAX_INBOX_LIMIT = 100;
    private static final String APPROVAL_MODE_ANY = "ANY";
    private static final String ROLE_SUPER_ADMIN = "SUPER_ADMIN";

    private final InterruptTicketMapper ticketMapper;
    private final InterruptTicketActionMapper actionMapper;

    ApprovalQueryHandler(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper) {
        this.ticketMapper = ticketMapper;
        this.actionMapper = actionMapper;
    }

    ApprovalInboxResponse listInbox(InboxQuery query) {
        String normalizedTab = normalizeTab(query.tab());
        String normalizedRole = normalizeRole(query.actorRole());
        int boundedLimit = Math.max(1, Math.min(query.limit(), MAX_INBOX_LIMIT));
        long pendingCount = ticketMapper.countPendingByActorOrRole(query.actorId(), normalizedRole);
        List<InterruptTicketEntity> rows = ticketMapper.selectInbox(
                query.actorId(),
                normalizedRole,
                normalizedTab,
                query.status() == null ? null : query.status().trim().toUpperCase(Locale.ROOT),
                query.interruptType() == null ? null : query.interruptType().trim().toUpperCase(Locale.ROOT),
                boundedLimit);
        List<ApprovalTicketSummary> items = rows.stream()
                .map(row -> toSummary(row, query.actorId(), normalizedRole))
                .toList();
        return new ApprovalInboxResponse(pendingCount, items);
    }

    ApprovalTicketDetail getTicketDetail(String ticketId, String actorId, String actorRole) {
        InterruptTicketEntity ticket = ticketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "approval_ticket_not_found");
        }
        String normalizedRole = normalizeRole(actorRole);
        boolean isSuperAdmin = ROLE_SUPER_ADMIN.equals(normalizedRole);
        boolean actionable = isActorAuthorized(ticket, actorId, normalizedRole);
        boolean isInitiator = actorId != null && actorId.equals(ticket.getInitiatorId());
        if (!actionable && !isInitiator && !isSuperAdmin) {
            throw new DomainException(HttpStatus.FORBIDDEN, "approval_ticket_forbidden");
        }
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticket.getId());
        List<String> approvedActors = actionMapper.listApprovedActorIdsByTicketId(ticket.getId());
        boolean maskPayload = isInitiator && !actionable && !isSuperAdmin;
        return buildTicketDetail(ticket, actions, approvedActors, new TicketViewAccess(maskPayload, actionable));
    }

    static boolean isActorAuthorized(
            InterruptTicketEntity ticket, String actorId, String normalizedRole) {
        if (actorId != null && nullSafeList(ticket.getAssignedActorIds()).contains(actorId)) {
            return true;
        }
        return normalizedRole != null
                && !normalizedRole.isBlank()
                && nullSafeList(ticket.getAssignedRoleIds()).stream()
                        .anyMatch(normalizedRole::equalsIgnoreCase);
    }

    static String normalizeRole(@Nullable String role) {
        if (role == null || role.isBlank()) {
            return "";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    static List<String> nullSafeList(@Nullable List<String> list) {
        return list == null ? List.of() : list;
    }

    static Map<String, Object> nullSafeMap(@Nullable Map<String, Object> map) {
        return map == null ? Map.of() : map;
    }

    private static ApprovalTicketDetail buildTicketDetail(
            InterruptTicketEntity ticket,
            @Nullable List<InterruptTicketActionEntity> actions,
            @Nullable List<String> approvedActors,
            TicketViewAccess viewAccess) {
        Map<String, Object> payload = viewAccess.maskPayload()
                ? maskPayloadForInitiator(ticket)
                : nullSafeMap(ticket.getPayload());
        Map<String, Object> editableSchema = viewAccess.maskPayload()
                ? Map.of()
                : nullSafeMap(ticket.getEditableSchema());
        List<ApprovalActionItem> actionItems = actions == null
                ? List.of()
                : actions.stream().map(ApprovalQueryHandler::toActionItem).toList();
        return new ApprovalTicketDetail(
                ticket.getId(),
                ticket.getThreadId(),
                ticket.getRunId(),
                ticket.getCheckpointNs(),
                ticket.getCheckpointId(),
                ticket.getInitiatorId(),
                ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                ticket.getStatus() == null ? null : ticket.getStatus().value(),
                ticket.getApprovalMode() == null ? APPROVAL_MODE_ANY : ticket.getApprovalMode(),
                nullSafeList(ticket.getAssignedActorIds()),
                nullSafeList(ticket.getAssignedRoleIds()),
                nullSafeList(ticket.getRequiredActorIds()),
                approvedActors == null ? List.of() : approvedActors,
                ticket.getSummaryForInitiator(),
                viewAccess.actionable() && ticket.getStatus() == InterruptTicketStatus.PENDING,
                payload,
                editableSchema,
                ticket.getDecision(),
                ticket.getTimeoutAction(),
                ticket.getExpiresAt(),
                ticket.getResolvedBy(),
                ticket.getResolvedAt(),
                ticket.getCreatedAt(),
                actionItems);
    }

    private static ApprovalTicketSummary toSummary(
            InterruptTicketEntity ticket, String actorId, String normalizedRole) {
        boolean actionable = ticket.getStatus() == InterruptTicketStatus.PENDING
                && isActorAuthorized(ticket, actorId, normalizedRole);
        String toolName = ticket.getPayload() != null
                && ticket.getPayload().get("function_name") instanceof String name
                        ? name
                        : null;
        return new ApprovalTicketSummary(
                ticket.getId(),
                ticket.getThreadId(),
                ticket.getRunId(),
                ticket.getCheckpointNs(),
                ticket.getCheckpointId(),
                ticket.getInitiatorId(),
                ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                ticket.getStatus() == null ? null : ticket.getStatus().value(),
                ticket.getApprovalMode() == null ? APPROVAL_MODE_ANY : ticket.getApprovalMode(),
                ticket.getSummaryForInitiator(),
                actionable,
                toolName,
                ticket.getExpiresAt(),
                ticket.getResolvedBy(),
                ticket.getResolvedAt(),
                ticket.getCreatedAt());
    }

    private static ApprovalActionItem toActionItem(InterruptTicketActionEntity entity) {
        return new ApprovalActionItem(
                entity.getId(),
                entity.getTicketId(),
                entity.getActorId(),
                entity.getActionType(),
                entity.getEditedPayload(),
                entity.getTargetActorId(),
                entity.getComment(),
                entity.getCreatedAt());
    }

    private static Map<String, Object> maskPayloadForInitiator(InterruptTicketEntity ticket) {
        Map<String, Object> masked = new LinkedHashMap<>();
        masked.put("summary_for_initiator", ticket.getSummaryForInitiator());
        if (ticket.getPayload() != null && ticket.getPayload().get("function_name") != null) {
            masked.put("function_name", ticket.getPayload().get("function_name"));
        }
        if (ticket.getPayload() != null && ticket.getPayload().get("question") != null) {
            masked.put("question", ticket.getPayload().get("question"));
        }
        return masked;
    }

    private static String normalizeTab(@Nullable String tab) {
        if (tab == null || tab.isBlank()) {
            return "pending";
        }
        String lower = tab.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "initiated", "resolved" -> lower;
            default -> "pending";
        };
    }

    record InboxQuery(
            String actorId,
            String actorRole,
            @Nullable String tab,
            @Nullable String status,
            @Nullable String interruptType,
            int limit) {
    }

    private record TicketViewAccess(boolean maskPayload, boolean actionable) {
    }
}
