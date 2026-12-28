package com.athena.approval;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.config.properties.ApprovalProperties;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketActionEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketActionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.RunStreamNotifier;
import com.athena.approval.ApprovalModels.ApprovalDecisionRequest;
import com.athena.approval.ApprovalModels.ApprovalDecisionResponse;
import com.athena.approval.ApprovalModels.ApprovalInboxResponse;
import com.athena.approval.ApprovalModels.ApprovalTicketDetail;
import com.athena.org.entity.UserEntity;
import com.athena.org.service.UserLookupService;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApprovalTicketService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTicketService.class);

    private static final String ACTION_ID_PREFIX = "ita";
    private static final String ACTION_APPROVE = "APPROVE";
    private static final String ACTION_EDIT_APPROVE = "EDIT_APPROVE";
    private static final String ACTION_REJECT = "REJECT";
    private static final String ACTION_REASSIGN = "REASSIGN";

    private static final String APPROVAL_MODE_ALL = "ALL";

    private record TicketActionInput(
            String ticketId,
            String actorId,
            String actionType,
            Map<String, Object> editedPayload,
            String targetActorId,
            String comment,
            Instant createdAt) {
    }

    private record ApprovalDecisionSpec(
            InterruptTicketEntity ticket,
            String actorId,
            ApprovalDecisionRequest request,
            boolean edited,
            Map<String, Object> validatedEditedArgs,
            Instant resolvedAt) {
    }

    private final InterruptTicketMapper ticketMapper;
    private final InterruptTicketActionMapper actionMapper;
    private final GraphRunMapper graphRunMapper;
    private final InterruptRoutingResolver routingResolver;
    private final UserLookupService userLookupService;
    private final RunStreamNotifier runStreamNotifier;
    private final Clock clock;
    private final ApprovalQueryHandler queryHandler;
    private final ApprovalEscalationHandler escalationHandler;

    @Autowired
    public ApprovalTicketService(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            GraphRunMapper graphRunMapper,
            InterruptRoutingResolver routingResolver,
            UserLookupService userLookupService,
            RunStreamNotifier runStreamNotifier,
            ApprovalProperties approvalProperties) {
        this(
                ticketMapper,
                actionMapper,
                graphRunMapper,
                routingResolver,
                userLookupService,
                runStreamNotifier,
                approvalProperties,
                Clock.systemUTC());
    }

    public ApprovalTicketService(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            GraphRunMapper graphRunMapper,
            InterruptRoutingResolver routingResolver,
            UserLookupService userLookupService,
            RunStreamNotifier runStreamNotifier,
            Clock clock) {
        this(
                ticketMapper,
                actionMapper,
                graphRunMapper,
                routingResolver,
                userLookupService,
                runStreamNotifier,
                ApprovalProperties.defaults(),
                clock);
    }

    private ApprovalTicketService(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            GraphRunMapper graphRunMapper,
            InterruptRoutingResolver routingResolver,
            UserLookupService userLookupService,
            RunStreamNotifier runStreamNotifier,
            ApprovalProperties approvalProperties,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.actionMapper = actionMapper;
        this.graphRunMapper = graphRunMapper;
        this.routingResolver = routingResolver;
        this.userLookupService = userLookupService;
        this.runStreamNotifier = runStreamNotifier;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.queryHandler = new ApprovalQueryHandler(ticketMapper, actionMapper);
        this.escalationHandler = new ApprovalEscalationHandler(
                ticketMapper,
                actionMapper,
                routingResolver,
                approvalProperties,
                cmd -> insertAction(new TicketActionInput(
                        cmd.ticketId(),
                        cmd.actorId(),
                        cmd.actionType(),
                        cmd.editedPayload(),
                        cmd.targetActorId(),
                        cmd.comment(),
                        cmd.createdAt())),
                this::maybeResumeRunAfterResolution);
    }

    public ApprovalInboxResponse listInbox(
            String actorId,
            String actorRole,
            String tab,
            String status,
            String interruptType,
            int limit) {
        return queryHandler.listInbox(new ApprovalQueryHandler.InboxQuery(
                actorId, actorRole, tab, status, interruptType, limit));
    }

    public ApprovalTicketDetail getTicketDetail(String ticketId, String actorId, String actorRole) {
        return queryHandler.getTicketDetail(ticketId, actorId, actorRole);
    }

    @Transactional(rollbackFor = Exception.class)
    public ApprovalDecisionResponse submitDecision(
            String ticketId, String actorId, String actorRole, ApprovalDecisionRequest request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "approval_action_required");
        }
        InterruptTicketEntity ticket = ticketMapper.selectByIdForUpdate(ticketId);
        if (ticket == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "approval_ticket_not_found");
        }
        if (ticket.getStatus() != InterruptTicketStatus.PENDING) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }
        if (!isActorAuthorized(ticket, actorId, normalizeRole(actorRole))) {
            throw new DomainException(HttpStatus.FORBIDDEN, "approval_ticket_forbidden");
        }

        String action = request.action().trim().toUpperCase(Locale.ROOT);
        Instant now = clock.instant();
        return switch (action) {
            case ACTION_REASSIGN -> handleReassign(ticket, actorId, request, now);
            case ACTION_APPROVE -> handleApproveOrEdit(ticket, actorId, request, false, now);
            case ACTION_EDIT_APPROVE -> handleApproveOrEdit(ticket, actorId, request, true, now);
            case ACTION_REJECT -> handleReject(ticket, actorId, request.comment(), now);
            default -> throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_approval_action");
        };
    }

    @Transactional(rollbackFor = Exception.class)
    public void processExpiredTicket(String ticketId, Instant now) {
        InterruptTicketEntity ticket = ticketMapper.selectByIdForUpdate(ticketId);
        if (ticket == null || ticket.getStatus() != InterruptTicketStatus.PENDING) {
            return;
        }
        if (ticket.getExpiresAt() == null || ticket.getExpiresAt().isAfter(now)) {
            return;
        }
        escalationHandler.processExpired(ticket, now);
    }

    private ApprovalDecisionResponse handleReassign(
            InterruptTicketEntity ticket, String actorId, ApprovalDecisionRequest request, Instant now) {
        String targetActorId = request.targetActorId() == null ? "" : request.targetActorId().trim();
        if (targetActorId.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "reassign_target_required");
        }
        UserEntity targetUser = userLookupService.findById(targetActorId);
        if (targetUser == null || targetUser.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "reassign_target_not_found");
        }
        Set<String> updatedActors = new LinkedHashSet<>(nullSafeList(ticket.getAssignedActorIds()));
        updatedActors.remove(actorId);
        updatedActors.add(targetActorId);
        List<String> updatedRequired = new ArrayList<>(nullSafeList(ticket.getRequiredActorIds()));
        if (APPROVAL_MODE_ALL.equalsIgnoreCase(ticket.getApprovalMode())) {
            updatedRequired.remove(actorId);
            if (!updatedRequired.contains(targetActorId)) {
                updatedRequired.add(targetActorId);
            }
        }
        ticketMapper.updateRoutingAndExpiry(
                ticket.getId(),
                List.copyOf(updatedActors),
                nullSafeList(ticket.getAssignedRoleIds()),
                updatedRequired,
                ticket.getExpiresAt(),
                ticket.getSummaryForInitiator(),
                now);
        insertAction(new TicketActionInput(
                ticket.getId(), actorId, ACTION_REASSIGN, null, targetActorId, request.comment(), now));
        return buildPendingResponse(ticket);
    }

    private ApprovalDecisionResponse handleApproveOrEdit(
            InterruptTicketEntity ticket,
            String actorId,
            ApprovalDecisionRequest request,
            boolean isEdit,
            Instant now) {
        Map<String, Object> validatedEditedArgs = null;
        if (isEdit) {
            if (request.editedPayload() == null || request.editedPayload().isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "edited_payload_required");
            }
            validatedEditedArgs = validateAndMergeEditedPayload(ticket, request.editedPayload());
        }

        String actionType = isEdit ? ACTION_EDIT_APPROVE : ACTION_APPROVE;
        insertAction(new TicketActionInput(
                ticket.getId(),
                actorId,
                actionType,
                isEdit ? request.editedPayload() : null,
                null,
                request.comment(),
                now));

        boolean effectiveEdit = isEdit;
        if (APPROVAL_MODE_ALL.equalsIgnoreCase(ticket.getApprovalMode())) {
            if (!hasAllRequiredApprovals(ticket, actorId)) {
                return buildPendingResponse(ticket);
            }
            Map<String, Object> mergedAllEdits = collectAllConsensusEdits(ticket.getId());
            if (!mergedAllEdits.isEmpty()) {
                effectiveEdit = true;
                validatedEditedArgs = validateAndMergeEditedPayload(ticket, mergedAllEdits);
            }
        }

        InterruptTicketStatus finalStatus = effectiveEdit
                ? InterruptTicketStatus.EDITED_APPROVED
                : InterruptTicketStatus.APPROVED;
        Map<String, Object> decision = buildApprovalDecisionPayload(new ApprovalDecisionSpec(
                ticket, actorId, request, effectiveEdit, validatedEditedArgs, now));
        int updated = ticketMapper.resolveTicket(ticket.getId(), finalStatus.value(), actorId, decision, now);
        if (updated == 0) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }
        return maybeResumeRunAfterResolution(ticket, finalStatus, actorId, now);
    }

    private boolean hasAllRequiredApprovals(InterruptTicketEntity ticket, String actorId) {
        List<String> required = nullSafeList(ticket.getRequiredActorIds());
        List<String> approved = actionMapper.listApprovedActorIdsByTicketId(ticket.getId());
        Set<String> approvedSet = new LinkedHashSet<>(approved == null ? List.of() : approved);
        approvedSet.add(actorId);
        return !required.isEmpty() && approvedSet.containsAll(required);
    }

    private ApprovalDecisionResponse buildPendingResponse(InterruptTicketEntity ticket) {
        int remaining = ticketMapper.selectPendingByRunId(ticket.getRunId()).size();
        GraphRunEntity run = graphRunMapper.selectById(ticket.getRunId());
        return new ApprovalDecisionResponse(
                ticket.getId(),
                ticket.getRunId(),
                InterruptTicketStatus.PENDING.value(),
                run == null ? null : run.getStatus().value(),
                remaining);
    }

    private static Map<String, Object> buildApprovalDecisionPayload(ApprovalDecisionSpec spec) {
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("decision", spec.edited() ? "edited_approved" : "approved");
        decision.put("approved_by", spec.actorId());
        decision.put("ticket_id", spec.ticket().getId());
        decision.put("resolved_at", spec.resolvedAt().toString());
        if (spec.request().comment() != null && !spec.request().comment().isBlank()) {
            decision.put("comment", spec.request().comment().trim());
        }
        if (spec.ticket().getInterruptType() == InterruptType.USER_INPUT) {
            decision.put("answer", extractUserInputAnswer(spec.request()));
        }
        if (spec.edited() && spec.validatedEditedArgs() != null) {
            decision.put("edited_arguments", spec.validatedEditedArgs());
            if (spec.ticket().getInterruptType() == InterruptType.PLAN_REVIEW
                    && spec.validatedEditedArgs().get("plan") != null) {
                decision.put("plan", spec.validatedEditedArgs().get("plan"));
            }
        }
        return decision;
    }

    private static String extractUserInputAnswer(ApprovalDecisionRequest request) {
        String answer = request.answer();
        if ((answer == null || answer.isBlank()) && request.editedPayload() != null) {
            Object raw = request.editedPayload().get("answer");
            answer = raw == null ? null : String.valueOf(raw);
        }
        return answer == null ? "" : answer;
    }

    private ApprovalDecisionResponse handleReject(
            InterruptTicketEntity ticket, String actorId, String comment, Instant now) {
        insertAction(new TicketActionInput(ticket.getId(), actorId, ACTION_REJECT, null, null, comment, now));
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("decision", "rejected");
        decision.put("approved_by", actorId);
        decision.put("ticket_id", ticket.getId());
        decision.put("resolved_at", now.toString());
        if (comment != null && !comment.isBlank()) {
            decision.put("comment", comment.trim());
        }
        int updated = ticketMapper.resolveTicket(
                ticket.getId(), InterruptTicketStatus.REJECTED.value(), actorId, decision, now);
        if (updated == 0) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }
        return maybeResumeRunAfterResolution(ticket, InterruptTicketStatus.REJECTED, actorId, now);
    }

    private ApprovalDecisionResponse maybeResumeRunAfterResolution(
            InterruptTicketEntity resolvedTicket,
            InterruptTicketStatus finalStatus,
            String resolvedBy,
            Instant now) {
        List<InterruptTicketEntity> remaining = ticketMapper.selectPendingByRunIdForUpdate(resolvedTicket.getRunId());
        int remainingCount = remaining == null ? 0 : remaining.size();
        GraphRunEntity run = graphRunMapper.selectById(resolvedTicket.getRunId());

        if (remainingCount == 0 && run != null) {
            List<InterruptTicketEntity> allRunTickets = ticketMapper.selectByRunId(resolvedTicket.getRunId());
            Map<String, Object> resumePayloads = new LinkedHashMap<>();
            Map<String, String> interruptNamespaces = new LinkedHashMap<>();
            for (InterruptTicketEntity ticket : allRunTickets) {
                if (ticket.getDecision() != null) {
                    resumePayloads.put(ticket.getId(), ticket.getDecision());
                    interruptNamespaces.put(
                            ticket.getId(),
                            ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
                }
            }
            Map<String, Object> triggerPayload = new LinkedHashMap<>();
            triggerPayload.put("resume_payloads", resumePayloads);
            triggerPayload.put("interrupt_namespaces", interruptNamespaces);
            graphRunMapper.resumeWaitingRun(resolvedTicket.getRunId(), triggerPayload, now);
            run = graphRunMapper.selectById(resolvedTicket.getRunId());
        }

        emitInterruptResolvedEvent(resolvedTicket, finalStatus, resolvedBy, remainingCount);
        return new ApprovalDecisionResponse(
                resolvedTicket.getId(),
                resolvedTicket.getRunId(),
                finalStatus.value(),
                run == null ? null : run.getStatus().value(),
                remainingCount);
    }

    private Map<String, Object> validateAndMergeEditedPayload(
            InterruptTicketEntity ticket, Map<String, Object> editedPayload) {
        Set<String> allowedKeys = resolveAllowedEditableFields(ticket);
        validateEditableKeys(allowedKeys, editedPayload);
        Map<String, Object> baseArgs = extractBaseArguments(ticket);
        baseArgs.putAll(editedPayload);
        return baseArgs;
    }

    private static Set<String> resolveAllowedEditableFields(InterruptTicketEntity ticket) {
        Map<String, Object> editableSchema = nullSafeMap(ticket.getEditableSchema());
        Set<String> allowedKeys = new LinkedHashSet<>();
        if (editableSchema.get("properties") instanceof Map<?, ?> propsMap && !propsMap.isEmpty()) {
            for (Object key : propsMap.keySet()) {
                allowedKeys.add(String.valueOf(key));
            }
        }
        if (allowedKeys.isEmpty() && ticket.getInterruptType() == InterruptType.PLAN_REVIEW) {
            allowedKeys.add("plan");
        }
        return allowedKeys;
    }

    private static void validateEditableKeys(Set<String> allowedKeys, Map<String, Object> editedPayload) {
        if (allowedKeys.isEmpty()) {
            String firstKey = editedPayload.keySet().stream().findFirst().orElse("");
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "editable_field_violation",
                    firstKey,
                    "edited_payload");
        }
        for (String key : editedPayload.keySet()) {
            if (!allowedKeys.contains(key)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "editable_field_violation",
                        key,
                        "edited_payload." + key);
            }
        }
    }

    private static Map<String, Object> extractBaseArguments(InterruptTicketEntity ticket) {
        Map<String, Object> baseArgs = new LinkedHashMap<>();
        Map<String, Object> payload = nullSafeMap(ticket.getPayload());
        if (payload.get("effective_arguments") instanceof Map<?, ?> effectiveMap) {
            effectiveMap.forEach((key, value) -> baseArgs.put(String.valueOf(key), value));
        } else if (payload.get("proposed_arguments") instanceof Map<?, ?> proposedMap) {
            proposedMap.forEach((key, value) -> baseArgs.put(String.valueOf(key), value));
        }
        return baseArgs;
    }

    private Map<String, Object> collectAllConsensusEdits(String ticketId) {
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticketId);
        Map<String, Object> merged = new LinkedHashMap<>();
        if (actions == null) {
            return merged;
        }
        for (InterruptTicketActionEntity action : actions) {
            if (ACTION_EDIT_APPROVE.equalsIgnoreCase(action.getActionType())
                    && action.getEditedPayload() != null
                    && !action.getEditedPayload().isEmpty()) {
                merged.putAll(action.getEditedPayload());
            }
        }
        return merged;
    }

    private void emitInterruptResolvedEvent(
            InterruptTicketEntity ticket,
            InterruptTicketStatus finalStatus,
            String resolvedBy,
            int remainingPendingCount) {
        if (runStreamNotifier == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ticket_id", ticket.getId());
            payload.put("status", finalStatus.value());
            payload.put("resolved_by", resolvedBy == null ? "" : resolvedBy);
            payload.put("remaining_pending_count", remainingPendingCount);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("mode", "updates");
            fields.put("kind", "interrupt_resolved");
            fields.put("run_id", ticket.getRunId());
            fields.put("checkpoint_ns", ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            fields.put("payload_json", JacksonConfig.sharedJsonMapper().writeValueAsString(payload));
            runStreamNotifier.publishInterruptEvent(ticket.getRunId(), fields);
        } catch (Exception ex) {
            log.debug("interrupt_resolved_emit_failed ticket_id={} err={}", ticket.getId(), ex.getMessage());
        }
    }

    private void insertAction(TicketActionInput input) {
        InterruptTicketActionEntity action = new InterruptTicketActionEntity();
        action.setId(Ids.newId(ACTION_ID_PREFIX));
        action.setTicketId(input.ticketId());
        action.setActorId(input.actorId());
        action.setActionType(input.actionType());
        action.setEditedPayload(input.editedPayload());
        action.setTargetActorId(input.targetActorId());
        action.setComment(input.comment());
        action.setCreatedAt(input.createdAt());
        actionMapper.insert(action);
    }

    private static boolean isActorAuthorized(
            InterruptTicketEntity ticket, String actorId, String normalizedRole) {
        return ApprovalQueryHandler.isActorAuthorized(ticket, actorId, normalizedRole);
    }

    private static String normalizeRole(String role) {
        return ApprovalQueryHandler.normalizeRole(role);
    }

    private static List<String> nullSafeList(List<String> list) {
        return ApprovalQueryHandler.nullSafeList(list);
    }

    private static Map<String, Object> nullSafeMap(Map<String, Object> map) {
        return ApprovalQueryHandler.nullSafeMap(map);
    }
}
