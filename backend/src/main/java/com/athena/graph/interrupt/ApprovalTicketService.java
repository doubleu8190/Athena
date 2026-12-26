package com.athena.graph.interrupt;

import com.athena.web.DomainException;
import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketActionEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketActionMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.core.InterruptSpec;
import com.athena.graph.core.InterruptType;
import com.athena.graph.interrupt.ApprovalModels.ApprovalActionItem;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionRequest;
import com.athena.graph.interrupt.ApprovalModels.ApprovalDecisionResponse;
import com.athena.graph.interrupt.ApprovalModels.ApprovalInboxResponse;
import com.athena.graph.interrupt.ApprovalModels.ApprovalTicketDetail;
import com.athena.graph.interrupt.ApprovalModels.ApprovalTicketSummary;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.run.service.RunStreamProtocol;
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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApprovalTicketService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTicketService.class);

    private final InterruptTicketMapper ticketMapper;
    private final InterruptTicketActionMapper actionMapper;
    private final GraphRunMapper graphRunMapper;
    private final InterruptRoutingResolver routingResolver;
    private final UserMapper userMapper;
    private final StringRedisTemplate redisTemplate;
    private final Clock clock;

    @Autowired
    public ApprovalTicketService(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            GraphRunMapper graphRunMapper,
            InterruptRoutingResolver routingResolver,
            @Nullable UserMapper userMapper,
            @Nullable StringRedisTemplate redisTemplate) {
        this(
                ticketMapper,
                actionMapper,
                graphRunMapper,
                routingResolver,
                userMapper,
                redisTemplate,
                Clock.systemUTC());
    }

    public ApprovalTicketService(
            InterruptTicketMapper ticketMapper,
            InterruptTicketActionMapper actionMapper,
            GraphRunMapper graphRunMapper,
            InterruptRoutingResolver routingResolver,
            UserMapper userMapper,
            StringRedisTemplate redisTemplate,
            Clock clock) {
        this.ticketMapper = ticketMapper;
        this.actionMapper = actionMapper;
        this.graphRunMapper = graphRunMapper;
        this.routingResolver = routingResolver;
        this.userMapper = userMapper;
        this.redisTemplate = redisTemplate;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ApprovalInboxResponse listInbox(
            String actorId,
            String actorRole,
            String tab,
            String status,
            String interruptType,
            int limit) {
        String normalizedTab = normalizeTab(tab);
        String normalizedRole = normalizeRole(actorRole);
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        long pendingCount = ticketMapper.countPendingByActorOrRole(actorId, normalizedRole);
        List<InterruptTicketEntity> rows = ticketMapper.selectInbox(
                actorId,
                normalizedRole,
                normalizedTab,
                status == null ? null : status.trim().toUpperCase(Locale.ROOT),
                interruptType == null ? null : interruptType.trim().toUpperCase(Locale.ROOT),
                boundedLimit);
        List<ApprovalTicketSummary> items = rows.stream()
                .map(row -> toSummary(row, actorId, normalizedRole))
                .toList();
        return new ApprovalInboxResponse(pendingCount, items);
    }

    public ApprovalTicketDetail getTicketDetail(String ticketId, String actorId, String actorRole) {
        InterruptTicketEntity ticket = ticketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "approval_ticket_not_found");
        }
        String normalizedRole = normalizeRole(actorRole);
        boolean isSuperAdmin = "SUPER_ADMIN".equals(normalizedRole);
        boolean actionable = isActorAuthorized(ticket, actorId, normalizedRole);
        boolean isInitiator = actorId != null && actorId.equals(ticket.getInitiatorId());
        if (!actionable && !isInitiator && !isSuperAdmin) {
            throw new DomainException(HttpStatus.FORBIDDEN, "approval_ticket_forbidden");
        }
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticket.getId());
        List<String> approvedActors = actionMapper.listApprovedActorIdsByTicketId(ticket.getId());
        boolean maskPayload = isInitiator && !actionable && !isSuperAdmin;
        return buildTicketDetail(ticket, actions, approvedActors, maskPayload, actionable);
    }

    private static ApprovalTicketDetail buildTicketDetail(
            InterruptTicketEntity ticket,
            List<InterruptTicketActionEntity> actions,
            List<String> approvedActors,
            boolean maskPayload,
            boolean actionable) {
        Map<String, Object> payload = maskPayload ? maskPayloadForInitiator(ticket) : nullSafeMap(ticket.getPayload());
        Map<String, Object> editableSchema = maskPayload ? Map.of() : nullSafeMap(ticket.getEditableSchema());
        List<ApprovalActionItem> actionItems = actions == null
                ? List.of()
                : actions.stream().map(ApprovalTicketService::toActionItem).toList();
        return new ApprovalTicketDetail(
                ticket.getId(),
                ticket.getThreadId(),
                ticket.getRunId(),
                ticket.getCheckpointNs(),
                ticket.getCheckpointId(),
                ticket.getInitiatorId(),
                ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                ticket.getStatus() == null ? null : ticket.getStatus().value(),
                ticket.getApprovalMode() == null ? "ANY" : ticket.getApprovalMode(),
                nullSafeList(ticket.getAssignedActorIds()),
                nullSafeList(ticket.getAssignedRoleIds()),
                nullSafeList(ticket.getRequiredActorIds()),
                approvedActors == null ? List.of() : approvedActors,
                ticket.getSummaryForInitiator(),
                actionable && ticket.getStatus() == InterruptTicketStatus.PENDING,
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

    @Transactional(rollbackFor = Exception.class)
    public ApprovalDecisionResponse submitDecision(
            String ticketId, String actorId, String actorRole, ApprovalDecisionRequest req) {
        if (req == null || req.action() == null || req.action().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "approval_action_required");
        }
        InterruptTicketEntity ticket = ticketMapper.selectByIdForUpdate(ticketId);
        if (ticket == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "approval_ticket_not_found");
        }
        if (ticket.getStatus() != InterruptTicketStatus.PENDING) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }
        String normalizedRole = normalizeRole(actorRole);
        if (!isActorAuthorized(ticket, actorId, normalizedRole)) {
            throw new DomainException(HttpStatus.FORBIDDEN, "approval_ticket_forbidden");
        }

        String action = req.action().trim().toUpperCase(Locale.ROOT);
        Instant now = clock.instant();

        if ("REASSIGN".equals(action)) {
            return handleReassign(ticket, actorId, req, now);
        }

        return switch (action) {
            case "APPROVE" -> handleApproveOrEdit(ticket, actorId, req, false, now);
            case "EDIT_APPROVE" -> handleApproveOrEdit(ticket, actorId, req, true, now);
            case "REJECT" -> handleReject(ticket, actorId, req.comment(), now);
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
        String timeoutAction = ticket.getTimeoutAction() == null
                ? "EXPIRE"
                : ticket.getTimeoutAction().trim().toUpperCase(Locale.ROOT);
        if ("ESCALATE".equals(timeoutAction)) {
            handleEscalate(ticket, now);
            return;
        }
        InterruptTicketStatus targetStatus = "REJECT".equals(timeoutAction)
                ? InterruptTicketStatus.REJECTED
                : InterruptTicketStatus.EXPIRED;
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("decision", targetStatus == InterruptTicketStatus.REJECTED ? "rejected" : "expired");
        decision.put("reason", "approval_timeout");
        decision.put("resolved_at", now.toString());
        ticketMapper.resolveTicket(ticket.getId(), targetStatus.value(), null, decision, now);
        insertAction(ticket.getId(), ticket.getInitiatorId(), timeoutAction, null, null, "审批超时自动处理", now);
        maybeResumeRunAfterResolution(ticket, targetStatus, null, now);
    }

    private ApprovalDecisionResponse handleReassign(
            InterruptTicketEntity ticket, String actorId, ApprovalDecisionRequest req, Instant now) {
        String targetActorId = req.targetActorId() == null ? "" : req.targetActorId().trim();
        if (targetActorId.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "reassign_target_required");
        }
        if (userMapper != null) {
            UserEntity targetUser = userMapper.selectById(targetActorId);
            if (targetUser == null || targetUser.getDeletedAt() != null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "reassign_target_not_found");
            }
        }
        Set<String> updatedActors = new LinkedHashSet<>(nullSafeList(ticket.getAssignedActorIds()));
        updatedActors.remove(actorId);
        updatedActors.add(targetActorId);
        List<String> updatedRequired = new ArrayList<>(nullSafeList(ticket.getRequiredActorIds()));
        if ("ALL".equalsIgnoreCase(ticket.getApprovalMode())) {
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
        insertAction(ticket.getId(), actorId, "REASSIGN", null, targetActorId, req.comment(), now);

        int remaining = ticketMapper.selectPendingByRunId(ticket.getRunId()).size();
        GraphRunEntity run = graphRunMapper.selectById(ticket.getRunId());
        return new ApprovalDecisionResponse(
                ticket.getId(),
                ticket.getRunId(),
                InterruptTicketStatus.PENDING.value(),
                run == null ? null : run.getStatus().value(),
                remaining);
    }

    private ApprovalDecisionResponse handleApproveOrEdit(
            InterruptTicketEntity ticket,
            String actorId,
            ApprovalDecisionRequest req,
            boolean isEdit,
            Instant now) {
        Map<String, Object> validatedEditedArgs = null;
        if (isEdit) {
            if (req.editedPayload() == null || req.editedPayload().isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "edited_payload_required");
            }
            validatedEditedArgs = validateAndMergeEditedPayload(ticket, req.editedPayload());
        }

        String actionType = isEdit ? "EDIT_APPROVE" : "APPROVE";
        insertAction(ticket.getId(), actorId, actionType, isEdit ? req.editedPayload() : null, null, req.comment(), now);

        if ("ALL".equalsIgnoreCase(ticket.getApprovalMode())) {
            List<String> required = nullSafeList(ticket.getRequiredActorIds());
            List<String> approved = actionMapper.listApprovedActorIdsByTicketId(ticket.getId());
            Set<String> approvedSet = new LinkedHashSet<>(approved == null ? List.of() : approved);
            approvedSet.add(actorId);
            boolean allApproved = !required.isEmpty() && approvedSet.containsAll(required);
            if (!allApproved) {
                int remaining = ticketMapper.selectPendingByRunId(ticket.getRunId()).size();
                GraphRunEntity run = graphRunMapper.selectById(ticket.getRunId());
                return new ApprovalDecisionResponse(
                        ticket.getId(),
                        ticket.getRunId(),
                        InterruptTicketStatus.PENDING.value(),
                        run == null ? null : run.getStatus().value(),
                        remaining);
            }
            Map<String, Object> mergedAllEdits = collectAllConsensusEdits(ticket.getId());
            if (!mergedAllEdits.isEmpty()) {
                isEdit = true;
                validatedEditedArgs = validateAndMergeEditedPayload(ticket, mergedAllEdits);
            }
        }

        InterruptTicketStatus finalStatus = isEdit
                ? InterruptTicketStatus.EDITED_APPROVED
                : InterruptTicketStatus.APPROVED;
        Map<String, Object> decision = buildApprovalDecisionPayload(
                ticket, actorId, req, isEdit, validatedEditedArgs, now);
        int updated = ticketMapper.resolveTicket(ticket.getId(), finalStatus.value(), actorId, decision, now);
        if (updated == 0) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }
        return maybeResumeRunAfterResolution(ticket, finalStatus, actorId, now);
    }

    private static Map<String, Object> buildApprovalDecisionPayload(
            InterruptTicketEntity ticket,
            String actorId,
            ApprovalDecisionRequest req,
            boolean isEdit,
            Map<String, Object> validatedEditedArgs,
            Instant now) {
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put("decision", isEdit ? "edited_approved" : "approved");
        decision.put("approved_by", actorId);
        decision.put("ticket_id", ticket.getId());
        decision.put("resolved_at", now.toString());
        if (req.comment() != null && !req.comment().isBlank()) {
            decision.put("comment", req.comment().trim());
        }
        if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
            decision.put("answer", extractUserInputAnswer(req));
        }
        if (isEdit && validatedEditedArgs != null) {
            decision.put("edited_arguments", validatedEditedArgs);
            if (ticket.getInterruptType() == InterruptType.PLAN_REVIEW && validatedEditedArgs.get("plan") != null) {
                decision.put("plan", validatedEditedArgs.get("plan"));
            }
        }
        return decision;
    }

    private static String extractUserInputAnswer(ApprovalDecisionRequest req) {
        String answer = req.answer();
        if ((answer == null || answer.isBlank()) && req.editedPayload() != null) {
            Object raw = req.editedPayload().get("answer");
            answer = raw == null ? null : String.valueOf(raw);
        }
        return answer == null ? "" : answer;
    }

    private ApprovalDecisionResponse handleReject(
            InterruptTicketEntity ticket, String actorId, String comment, Instant now) {
        insertAction(ticket.getId(), actorId, "REJECT", null, null, comment, now);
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

    private void handleEscalate(InterruptTicketEntity ticket, Instant now) {
        Map<String, Object> esc = ticket.getEscalationPolicy() == null ? Map.of() : ticket.getEscalationPolicy();
        int maxEscalations = esc.get("max_escalations") instanceof Number n && n.intValue() > 0
                ? n.intValue()
                : 1;
        long previousEscalations = countEscalationActions(ticket.getId());
        if (previousEscalations >= maxEscalations) {
            String fallbackAction = esc.get("fallback_action") instanceof String s
                    ? s.trim().toUpperCase(Locale.ROOT)
                    : "EXPIRE";
            InterruptTicketStatus terminalStatus = "REJECT".equals(fallbackAction)
                    ? InterruptTicketStatus.REJECTED
                    : InterruptTicketStatus.EXPIRED;
            Map<String, Object> decision = new LinkedHashMap<>();
            decision.put("decision", terminalStatus == InterruptTicketStatus.REJECTED ? "rejected" : "expired");
            decision.put("reason", "escalation_limit_reached");
            decision.put("resolved_at", now.toString());
            ticketMapper.resolveTicket(ticket.getId(), terminalStatus.value(), null, decision, now);
            insertAction(
                    ticket.getId(),
                    ticket.getInitiatorId(),
                    terminalStatus.value(),
                    null,
                    null,
                    "升级次数已达上限，自动结束",
                    now);
            maybeResumeRunAfterResolution(ticket, terminalStatus, null, now);
            return;
        }
        long extendSeconds = esc.get("extend_seconds") instanceof Number n && n.longValue() > 0L
                ? n.longValue()
                : 3600L;
        Map<String, Object> nextRouting = new LinkedHashMap<>(esc);
        nextRouting.putIfAbsent("mode", InterruptRoutingResolver.MODE_ROLE_GROUP);
        nextRouting.putIfAbsent("role_ids", List.of("SUPER_ADMIN"));
        InterruptSpec spec = new InterruptSpec(
                ticket.getId(),
                ticket.getInterruptType(),
                nullSafeMap(ticket.getPayload()),
                nullSafeMap(ticket.getEditableSchema()),
                nextRouting);
        ResolvedInterruptRoute escalated = routingResolver.resolve(ticket.getInitiatorId(), spec);
        Instant newExpiry = now.plusSeconds(extendSeconds);
        ticketMapper.updateRoutingAndExpiry(
                ticket.getId(),
                escalated.assignedActorIds(),
                escalated.assignedRoleIds(),
                escalated.requiredActorIds(),
                newExpiry,
                "已超时升级：" + escalated.summaryForInitiator(),
                now);
        insertAction(ticket.getId(), ticket.getInitiatorId(), "ESCALATE", null, null, "审批超时自动升级", now);
    }

    private long countEscalationActions(String ticketId) {
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticketId);
        if (actions == null || actions.isEmpty()) {
            return 0L;
        }
        return actions.stream()
                .filter(a -> "ESCALATE".equalsIgnoreCase(a.getActionType()))
                .count();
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
            for (InterruptTicketEntity t : allRunTickets) {
                if (t.getDecision() != null) {
                    resumePayloads.put(t.getId(), t.getDecision());
                    interruptNamespaces.put(t.getId(), t.getCheckpointNs() == null ? "" : t.getCheckpointNs());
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> validateAndMergeEditedPayload(
            InterruptTicketEntity ticket, Map<String, Object> editedPayload) {
        Map<String, Object> editableSchema = nullSafeMap(ticket.getEditableSchema());
        Object rawProps = editableSchema.get("properties");
        Set<String> allowedKeys = new LinkedHashSet<>();
        if (rawProps instanceof Map<?, ?> propsMap && !propsMap.isEmpty()) {
            for (Object key : propsMap.keySet()) {
                allowedKeys.add(String.valueOf(key));
            }
        }
        if (allowedKeys.isEmpty() && ticket.getInterruptType() == InterruptType.PLAN_REVIEW) {
            allowedKeys.add("plan");
        }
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
        Map<String, Object> baseArgs = new LinkedHashMap<>();
        Map<String, Object> payload = nullSafeMap(ticket.getPayload());
        if (payload.get("effective_arguments") instanceof Map<?, ?> effMap) {
            effMap.forEach((k, v) -> baseArgs.put(String.valueOf(k), v));
        } else if (payload.get("proposed_arguments") instanceof Map<?, ?> propMap) {
            propMap.forEach((k, v) -> baseArgs.put(String.valueOf(k), v));
        }
        baseArgs.putAll(editedPayload);
        return baseArgs;
    }

    private Map<String, Object> collectAllConsensusEdits(String ticketId) {
        List<InterruptTicketActionEntity> actions = actionMapper.listByTicketId(ticketId);
        Map<String, Object> merged = new LinkedHashMap<>();
        if (actions == null) {
            return merged;
        }
        for (InterruptTicketActionEntity action : actions) {
            if ("EDIT_APPROVE".equalsIgnoreCase(action.getActionType())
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
        if (redisTemplate == null) {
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
            redisTemplate.opsForStream().add(RunStreamProtocol.streamKey(ticket.getRunId()), fields);
            redisTemplate.convertAndSend(RunStreamProtocol.NOTIFY_CHANNEL, ticket.getRunId());
        } catch (Exception e) {
            log.debug("interrupt_resolved_emit_failed ticket_id={} err={}", ticket.getId(), e.getMessage());
        }
    }

    private void insertAction(
            String ticketId,
            String actorId,
            String actionType,
            Map<String, Object> editedPayload,
            String targetActorId,
            String comment,
            Instant now) {
        InterruptTicketActionEntity action = new InterruptTicketActionEntity();
        action.setId(Ids.newId("ita"));
        action.setTicketId(ticketId);
        action.setActorId(actorId);
        action.setActionType(actionType);
        action.setEditedPayload(editedPayload);
        action.setTargetActorId(targetActorId);
        action.setComment(comment);
        action.setCreatedAt(now);
        actionMapper.insert(action);
    }

    private ApprovalTicketSummary toSummary(
            InterruptTicketEntity ticket, String actorId, String normalizedRole) {
        boolean actionable = ticket.getStatus() == InterruptTicketStatus.PENDING
                && isActorAuthorized(ticket, actorId, normalizedRole);
        String toolName = null;
        if (ticket.getPayload() != null && ticket.getPayload().get("function_name") instanceof String s) {
            toolName = s;
        }
        return new ApprovalTicketSummary(
                ticket.getId(),
                ticket.getThreadId(),
                ticket.getRunId(),
                ticket.getCheckpointNs(),
                ticket.getCheckpointId(),
                ticket.getInitiatorId(),
                ticket.getInterruptType() == null ? null : ticket.getInterruptType().value(),
                ticket.getStatus() == null ? null : ticket.getStatus().value(),
                ticket.getApprovalMode() == null ? "ANY" : ticket.getApprovalMode(),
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

    private static boolean isActorAuthorized(
            InterruptTicketEntity ticket, String actorId, String normalizedRole) {
        if (actorId != null && nullSafeList(ticket.getAssignedActorIds()).contains(actorId)) {
            return true;
        }
        if (normalizedRole != null && !normalizedRole.isBlank()) {
            for (String role : nullSafeList(ticket.getAssignedRoleIds())) {
                if (normalizedRole.equalsIgnoreCase(role)) {
                    return true;
                }
            }
        }
        return false;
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

    private static String normalizeTab(String tab) {
        if (tab == null || tab.isBlank()) {
            return "pending";
        }
        String lower = tab.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "initiated", "resolved" -> lower;
            default -> "pending";
        };
    }

    private static String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return "";
        }
        return role.trim().toUpperCase(Locale.ROOT);
    }

    private static List<String> nullSafeList(List<String> list) {
        return list == null ? List.of() : list;
    }

    private static Map<String, Object> nullSafeMap(Map<String, Object> map) {
        return map == null ? Map.of() : map;
    }
}
