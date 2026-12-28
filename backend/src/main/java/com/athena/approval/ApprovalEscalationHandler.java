package com.athena.approval;

import com.athena.config.properties.ApprovalProperties;
import com.athena.graph.checkpoint.entity.InterruptTicketActionEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.InterruptTicketActionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.checkpoint.model.ResolvedInterruptRoute;
import com.athena.graph.core.InterruptSpec;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.lang.Nullable;

final class ApprovalEscalationHandler {

    private static final String ACTION_REJECT = "REJECT";
    private static final String ACTION_ESCALATE = "ESCALATE";
    private static final String ACTION_EXPIRE = "EXPIRE";
    private static final String ROLE_SUPER_ADMIN = "SUPER_ADMIN";

    private final InterruptTicketMapper ticketMapper;
    private final InterruptTicketActionMapper actionMapper;
    private final InterruptRoutingResolver routingResolver;
    private final ApprovalProperties properties;
    private final ActionRecorder actionRecorder;
    private final ResolutionResumer resolutionResumer;

    ApprovalEscalationHandler(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            InterruptRoutingResolver routingResolver,
            ApprovalProperties properties,
            ActionRecorder actionRecorder,
            ResolutionResumer resolutionResumer) {
        this.ticketMapper = ticketMapper;
        this.actionMapper = actionMapper;
        this.routingResolver = routingResolver;
        this.properties = properties == null ? ApprovalProperties.defaults() : properties;
        this.actionRecorder = actionRecorder;
        this.resolutionResumer = resolutionResumer;
    }

    void processExpired(InterruptTicketEntity ticket, Instant now) {
        String timeoutAction = ticket.getTimeoutAction() == null
                ? ACTION_EXPIRE
                : ticket.getTimeoutAction().trim().toUpperCase(Locale.ROOT);
        if (ACTION_ESCALATE.equals(timeoutAction)) {
            handleEscalate(ticket, now);
            return;
        }
        InterruptTicketStatus targetStatus = ACTION_REJECT.equals(timeoutAction)
                ? InterruptTicketStatus.REJECTED
                : InterruptTicketStatus.EXPIRED;
        String actionType = ACTION_REJECT.equals(timeoutAction) ? ACTION_REJECT : ACTION_EXPIRE;
        resolveTimedOutTicket(new TimeoutResolution(
                ticket, targetStatus, actionType, "timeout", "审批超时自动处理", now));
    }

    private void handleEscalate(InterruptTicketEntity ticket, Instant now) {
        Map<String, Object> escalationPolicy = ticket.getEscalationPolicy() == null
                ? Map.of()
                : ticket.getEscalationPolicy().toMap();
        int maxEscalations = escalationPolicy.get("max_escalations") instanceof Number number
                && number.intValue() > 0
                        ? number.intValue()
                        : properties.maxEscalations();
        if (countEscalationActions(ticket.getId()) >= maxEscalations) {
            String fallbackAction = escalationPolicy.get("fallback_action") instanceof String text
                    ? text.trim().toUpperCase(Locale.ROOT)
                    : ACTION_EXPIRE;
            InterruptTicketStatus terminalStatus = ACTION_REJECT.equals(fallbackAction)
                    ? InterruptTicketStatus.REJECTED
                    : InterruptTicketStatus.EXPIRED;
            resolveTimedOutTicket(new TimeoutResolution(
                    ticket,
                    terminalStatus,
                    terminalStatus.value(),
                    "escalation_limit_reached",
                    "升级次数已达上限，自动结束",
                    now));
            return;
        }
        escalateToNextRoute(ticket, escalationPolicy, now);
    }

    private void escalateToNextRoute(
            InterruptTicketEntity ticket, Map<String, Object> escalationPolicy, Instant now) {
        long extendSeconds = escalationPolicy.get("extend_seconds") instanceof Number number
                && number.longValue() > 0L
                        ? number.longValue()
                        : properties.escalationExtendSeconds();
        Map<String, Object> nextRouting = new LinkedHashMap<>(escalationPolicy);
        nextRouting.putIfAbsent("mode", InterruptRoutingResolver.MODE_ROLE_GROUP);
        nextRouting.putIfAbsent("role_ids", List.of(ROLE_SUPER_ADMIN));
        InterruptSpec spec = new InterruptSpec(
                ticket.getId(),
                ticket.getInterruptType(),
                ApprovalQueryHandler.nullSafeMap(ticket.getPayload()),
                ApprovalQueryHandler.nullSafeMap(ticket.getEditableSchema()),
                nextRouting);
        ResolvedInterruptRoute escalated = routingResolver.resolve(ticket.getInitiatorId(), spec);
        ticketMapper.updateRoutingAndExpiry(
                ticket.getId(),
                escalated.assignedActorIds(),
                escalated.assignedRoleIds(),
                escalated.requiredActorIds(),
                now.plusSeconds(extendSeconds),
                "已超时升级：" + escalated.summaryForInitiator(),
                now);
        actionRecorder.record(new ActionRecordCommand(
                ticket.getId(), ticket.getInitiatorId(), ACTION_ESCALATE, null, null, "审批超时自动升级", now));
    }

    private void resolveTimedOutTicket(TimeoutResolution resolution) {
        InterruptTicketEntity ticket = resolution.ticket();
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("decision", resolution.targetStatus() == InterruptTicketStatus.REJECTED ? "rejected" : "expired");
        decision.put("reason", resolution.reason());
        decision.put("resolved_at", resolution.now().toString());
        ticketMapper.resolveTicket(
                ticket.getId(), resolution.targetStatus().value(), null, decision, resolution.now());
        actionRecorder.record(new ActionRecordCommand(
                ticket.getId(),
                ticket.getInitiatorId(),
                resolution.actionType(),
                null,
                null,
                resolution.actionComment(),
                resolution.now()));
        resolutionResumer.resume(ticket, resolution.targetStatus(), null, resolution.now());
    }

    private long countEscalationActions(String ticketId) {
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticketId);
        if (actions == null || actions.isEmpty()) {
            return 0L;
        }
        return actions.stream()
                .filter(action -> ACTION_ESCALATE.equalsIgnoreCase(action.getActionType()))
                .count();
    }

    record ActionRecordCommand(
            String ticketId,
            String actorId,
            String actionType,
            @Nullable Map<String, Object> editedPayload,
            @Nullable String targetActorId,
            @Nullable String comment,
            Instant createdAt) {
    }

    private record TimeoutResolution(
            InterruptTicketEntity ticket,
            InterruptTicketStatus targetStatus,
            String actionType,
            String reason,
            String actionComment,
            Instant now) {
    }

    @FunctionalInterface
    interface ActionRecorder {
        void record(ActionRecordCommand command);
    }

    @FunctionalInterface
    interface ResolutionResumer {
        void resume(
                InterruptTicketEntity resolvedTicket,
                InterruptTicketStatus finalStatus,
                @Nullable String resolvedBy,
                Instant now);
    }
}
