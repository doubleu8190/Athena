package com.athena.run.service;

import static com.athena.run.service.RunInterruptDecisionCodec.KEY_CHECKPOINT_NS;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_INTERRUPT_NAMESPACES;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_KIND;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_MODE;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_PAYLOAD_JSON;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_PROTOCOL_TOOL_CALL_ID;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_REMAINING_PENDING_COUNT;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_RESOLVED_BY;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_RESUME_PAYLOADS;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_RUN_ID;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_STATUS;
import static com.athena.run.service.RunInterruptDecisionCodec.KEY_TICKET_ID;

import com.athena.common.CommonUtils;
import com.athena.config.JacksonConfig;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.InterruptTicketMapper;
import com.athena.graph.core.InterruptType;
import com.athena.graph.core.RunStreamNotifier;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.model.RunModels.RunInteractionsSubmitRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionResponse;
import com.athena.run.model.RunModels.RunInterruptTarget;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.run.model.RunModels.UserInputAnswerItem;
import com.athena.run.service.RunInterruptDecisionCodec.InterruptAction;
import com.athena.run.service.RunInterruptDecisionCodec.ResolvedDecision;
import com.athena.web.DomainException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 封装 Run 中断票据审批决策、批量交互提交、唤醒调度与提交后事件发布。 */
final class RunInterruptSupport {

    private static final Logger log = LoggerFactory.getLogger(RunInterruptSupport.class);

    private static final String EVENT_MODE_UPDATES = "updates";
    private static final String EVENT_KIND_INTERRUPT_RESOLVED = "interrupt_resolved";

    private final GraphRunMapper graphRunMapper;
    private final InterruptTicketMapper interruptTicketMapper;
    private final Clock clock;
    private final RunStreamNotifier runStreamNotifier;

    RunInterruptSupport(
            GraphRunMapper graphRunMapper,
            InterruptTicketMapper interruptTicketMapper,
            Clock clock,
            RunStreamNotifier runStreamNotifier) {
        this.graphRunMapper = graphRunMapper;
        this.interruptTicketMapper = interruptTicketMapper;
        this.clock = clock;
        this.runStreamNotifier = Objects.requireNonNull(runStreamNotifier, "runStreamNotifier");
    }

    RunInterruptDecisionResponse submitDecision(
            GraphRunEntity run, RunInterruptTarget target, RunInterruptDecisionRequest request) {
        InterruptAction action = RunInterruptDecisionCodec.parseAction(request);
        if (run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_interaction");
        }
        // 按 created_at ASC, id ASC 顺序统一锁定同 Run 全部待审批票据，避免并发 AB-BA 死锁
        List<InterruptTicketEntity> pending =
                interruptTicketMapper.selectPendingByRunIdForUpdate(run.getId());
        InterruptTicketEntity ticket = findPendingTicketById(pending, target.ticketId());
        if (ticket == null) {
            throw resolveMissingOrSettledTicket(run.getId(), target.ticketId());
        }

        Instant now = clock.instant();
        ResolvedDecision resolved =
                RunInterruptDecisionCodec.resolveDecision(
                        ticket, target.ownerId(), action, request, now);
        int updated =
                interruptTicketMapper.resolveTicket(
                        ticket.getId(), resolved.status().value(), resolved.payload(), now);
        if (updated == 0) {
            throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
        }

        InteractionBatch batch = new InteractionBatch(target.ownerId(), now);
        batch.recordDecision(ticket, resolved.status(), resolved.payload());
        int remainingCount = Math.max(0, pending.size() - 1);
        if (remainingCount == 0) {
            resumeRunWithAllDecisions(run.getId(), batch, now);
        }
        GraphRunEntity refreshed = graphRunMapper.selectById(run.getId());
        String runStatus = refreshed == null ? null : refreshed.getStatus().value();
        log.info(
                "interrupt_ticket_decided session_id={} owner_id={} run_id={} ticket_id={}"
                        + " action={} status={} remaining_pending_count={}",
                target.sessionId(),
                target.ownerId(),
                run.getId(),
                ticket.getId(),
                action.name(),
                resolved.status().value(),
                remainingCount);
        CommonUtils.runAfterCommit(
                () ->
                        emitInterruptResolvedEvent(
                                ticket, resolved.status(), target.ownerId(), remainingCount));
        return new RunInterruptDecisionResponse(
                ticket.getId(), run.getId(), resolved.status().value(), runStatus, remainingCount);
    }

    RunResponse submitInteractions(
            GraphRunEntity run, String ownerId, RunInteractionsSubmitRequest req) {
        if (run.getStatus() != GraphRunStatus.WAITING_FOR_INTERACTION) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_interaction");
        }
        List<InterruptTicketEntity> pending =
                interruptTicketMapper.selectPendingByRunIdForUpdate(run.getId());
        if (pending.isEmpty()) {
            throw new DomainException(HttpStatus.CONFLICT, "no_pending_interactions");
        }

        Instant now = clock.instant();
        InteractionBatch batch = new InteractionBatch(ownerId, now);
        resolveApprovalItems(pending, req.approvals(), batch);
        resolveInputItems(pending, req.inputs(), batch);
        if (batch.resolvedCount() == 0) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "no_interactions_submitted");
        }

        List<InterruptTicketEntity> remaining =
                interruptTicketMapper.selectPendingByRunId(run.getId());
        int remainingCount = remaining.size();
        if (remaining.isEmpty()) {
            resumeRunWithAllDecisions(run.getId(), batch, now);
        }
        log.info(
                "run_interactions_submitted session_id={} owner_id={} run_id={} ticket_ids={}"
                        + " resolved_count={} remaining_pending_count={}",
                run.getSessionId(),
                ownerId,
                run.getId(),
                batch.handledTicketIds(),
                batch.resolvedCount(),
                remainingCount);
        List<ResolvedTicketEvent> events = List.copyOf(batch.resolvedEvents());
        CommonUtils.runAfterCommit(
                () -> {
                    for (ResolvedTicketEvent event : events) {
                        emitInterruptResolvedEvent(
                                event.ticket(), event.status(), ownerId, remainingCount);
                    }
                });
        GraphRunEntity refreshed = graphRunMapper.selectById(run.getId());
        return RunResponse.fromGraphRun(refreshed, remaining);
    }

    private DomainException resolveMissingOrSettledTicket(String runId, String ticketId) {
        InterruptTicketEntity existing = interruptTicketMapper.selectById(ticketId);
        if (existing == null || !Objects.equals(existing.getRunId(), runId)) {
            return new DomainException(HttpStatus.NOT_FOUND, "approval_ticket_not_found");
        }
        return new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
    }

    private void resolveApprovalItems(
            List<InterruptTicketEntity> pending,
            @Nullable List<ToolApprovalDecisionItem> items,
            InteractionBatch batch) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (ToolApprovalDecisionItem item : items) {
            InterruptTicketEntity ticket = findMatchingApprovalTicket(pending, item.callId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            batch.markTicketHandled(ticket.getId());
            RunInterruptDecisionCodec.validateSandboxHashIfRequired(ticket, item);
            boolean approve = item.decision() == ApprovalDecision.APPROVE;
            InterruptTicketStatus status =
                    approve ? InterruptTicketStatus.APPROVED : InterruptTicketStatus.REJECTED;
            Map<String, Object> decisionPayload =
                    approve
                            ? RunInterruptDecisionCodec.buildApproveDecisionPayload(
                                    ticket, batch.ownerId(), null, batch.now())
                            : RunInterruptDecisionCodec.buildRejectDecisionPayload(
                                    ticket, batch.ownerId(), null, batch.now());
            int updated =
                    interruptTicketMapper.resolveTicket(
                            ticket.getId(), status.value(), decisionPayload, batch.now());
            if (updated == 0) {
                throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
            }
            batch.recordDecision(ticket, status, decisionPayload);
        }
    }

    private void resolveInputItems(
            List<InterruptTicketEntity> pending,
            @Nullable List<UserInputAnswerItem> items,
            InteractionBatch batch) {
        if (items == null || items.isEmpty()) {
            return;
        }
        for (UserInputAnswerItem item : items) {
            InterruptTicketEntity ticket = findMatchingInputTicket(pending, item.inputRequestId());
            if (ticket == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "interaction_ticket_not_found");
            }
            batch.markTicketHandled(ticket.getId());
            String text = item.text() == null ? "" : item.text().trim();
            if (text.isEmpty()) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "user_input_answer_empty");
            }
            Map<String, Object> decisionPayload =
                    RunInterruptDecisionCodec.buildUserInputDecisionPayload(
                            ticket, batch.ownerId(), text, batch.now());
            int updated =
                    interruptTicketMapper.resolveTicket(
                            ticket.getId(),
                            InterruptTicketStatus.APPROVED.value(),
                            decisionPayload,
                            batch.now());
            if (updated == 0) {
                throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
            }
            batch.recordDecision(ticket, InterruptTicketStatus.APPROVED, decisionPayload);
        }
    }

    private void emitInterruptResolvedEvent(
            InterruptTicketEntity ticket,
            InterruptTicketStatus finalStatus,
            String resolvedBy,
            int remainingPendingCount) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(KEY_TICKET_ID, ticket.getId());
            payload.put(KEY_STATUS, finalStatus.value());
            payload.put(KEY_RESOLVED_BY, resolvedBy);
            payload.put(KEY_REMAINING_PENDING_COUNT, remainingPendingCount);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(KEY_MODE, EVENT_MODE_UPDATES);
            fields.put(KEY_KIND, EVENT_KIND_INTERRUPT_RESOLVED);
            fields.put(KEY_RUN_ID, ticket.getRunId());
            fields.put(
                    KEY_CHECKPOINT_NS,
                    ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            fields.put(
                    KEY_PAYLOAD_JSON, JacksonConfig.sharedJsonMapper().writeValueAsString(payload));
            runStreamNotifier.publishInterruptEvent(ticket.getRunId(), fields);
        } catch (Exception ex) {
            log.warn(
                    "interrupt_resolved_emit_failed run_id={} ticket_id={} err={}",
                    ticket.getRunId(),
                    ticket.getId(),
                    ex.getMessage(),
                    ex);
        }
    }

    private void resumeRunWithAllDecisions(String runId, InteractionBatch batch, Instant now) {
        Map<String, Object> allResumePayloads = new LinkedHashMap<>();
        Map<String, String> allInterruptNamespaces = new LinkedHashMap<>();
        for (InterruptTicketEntity ticket : interruptTicketMapper.selectByRunId(runId)) {
            if (ticket.getDecision() != null && !ticket.getDecision().isEmpty()) {
                allResumePayloads.put(ticket.getId(), ticket.getDecision());
                allInterruptNamespaces.put(
                        ticket.getId(),
                        ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            }
        }
        allResumePayloads.putAll(batch.resumePayloads());
        allInterruptNamespaces.putAll(batch.interruptNamespaces());
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        triggerPayload.put(KEY_RESUME_PAYLOADS, allResumePayloads);
        triggerPayload.put(KEY_INTERRUPT_NAMESPACES, allInterruptNamespaces);
        int resumed = graphRunMapper.resumeWaitingRun(runId, triggerPayload, now);
        if (resumed == 0) {
            throw new DomainException(HttpStatus.CONFLICT, "run_not_waiting_for_interaction");
        }
        log.info(
                "run_resumed_after_interrupts run_id={} ticket_count={}",
                runId,
                allResumePayloads.size());
    }

    @Nullable
    private static InterruptTicketEntity findPendingTicketById(
            List<InterruptTicketEntity> pending, String ticketId) {
        for (InterruptTicketEntity ticket : pending) {
            if (Objects.equals(ticket.getId(), ticketId)) {
                return ticket;
            }
        }
        return null;
    }

    @Nullable
    private static InterruptTicketEntity findMatchingApprovalTicket(
            List<InterruptTicketEntity> pending, String callId) {
        for (InterruptTicketEntity ticket : pending) {
            if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
                continue;
            }
            if (Objects.equals(ticket.getId(), callId)) {
                return ticket;
            }
            Object protoId =
                    ticket.getPayload() == null
                            ? null
                            : ticket.getPayload().get(KEY_PROTOCOL_TOOL_CALL_ID);
            if (Objects.equals(protoId, callId)) {
                return ticket;
            }
        }
        return null;
    }

    @Nullable
    private static InterruptTicketEntity findMatchingInputTicket(
            List<InterruptTicketEntity> pending, String inputRequestId) {
        for (InterruptTicketEntity ticket : pending) {
            if (ticket.getInterruptType() == InterruptType.USER_INPUT
                    && Objects.equals(ticket.getId(), inputRequestId)) {
                return ticket;
            }
        }
        return null;
    }

    private record ResolvedTicketEvent(
            InterruptTicketEntity ticket, InterruptTicketStatus status) {}

    // 统一维护一次交互提交产生的恢复载荷、命名空间映射与已处理票据去重集合
    private static final class InteractionBatch {
        private final String ownerId;
        private final Instant now;
        private final Set<String> handledTicketIds = new LinkedHashSet<>();
        private final Map<String, Object> resumePayloads = new LinkedHashMap<>();
        private final Map<String, String> interruptNamespaces = new LinkedHashMap<>();
        private final List<ResolvedTicketEvent> resolvedEvents = new ArrayList<>();
        private int resolvedCount;

        InteractionBatch(String ownerId, Instant now) {
            this.ownerId = ownerId;
            this.now = now;
        }

        void markTicketHandled(String ticketId) {
            if (!handledTicketIds.add(ticketId)) {
                throw new DomainException(HttpStatus.CONFLICT, "approval_ticket_already_resolved");
            }
        }

        void recordDecision(
                InterruptTicketEntity ticket,
                InterruptTicketStatus status,
                Map<String, Object> decisionPayload) {
            resumePayloads.put(ticket.getId(), decisionPayload);
            interruptNamespaces.put(
                    ticket.getId(),
                    ticket.getCheckpointNs() == null ? "" : ticket.getCheckpointNs());
            resolvedEvents.add(new ResolvedTicketEvent(ticket, status));
            resolvedCount++;
        }

        String ownerId() {
            return ownerId;
        }

        Instant now() {
            return now;
        }

        Set<String> handledTicketIds() {
            return handledTicketIds;
        }

        int resolvedCount() {
            return resolvedCount;
        }

        Map<String, Object> resumePayloads() {
            return resumePayloads;
        }

        Map<String, String> interruptNamespaces() {
            return interruptNamespaces;
        }

        List<ResolvedTicketEvent> resolvedEvents() {
            return resolvedEvents;
        }
    }
}
