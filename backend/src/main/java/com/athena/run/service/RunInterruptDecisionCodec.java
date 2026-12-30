package com.athena.run.service;

import com.athena.graph.checkpoint.entity.InterruptTicketEntity;
import com.athena.graph.checkpoint.enums.InterruptTicketStatus;
import com.athena.graph.core.InterruptType;
import com.athena.run.enums.ApprovalDecision;
import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.ToolApprovalDecisionItem;
import com.athena.web.DomainException;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 封装中断票据审批动作解析、可编辑字段白名单校验、沙盒哈希校验与决策载荷构造。 */
final class RunInterruptDecisionCodec {

    static final String KEY_PROTOCOL_TOOL_CALL_ID = "protocol_tool_call_id";
    static final String KEY_TICKET_ID = "ticket_id";
    static final String KEY_STATUS = "status";
    static final String KEY_RESOLVED_BY = "resolved_by";
    static final String KEY_REMAINING_PENDING_COUNT = "remaining_pending_count";
    static final String KEY_MODE = "mode";
    static final String KEY_KIND = "kind";
    static final String KEY_RUN_ID = "run_id";
    static final String KEY_CHECKPOINT_NS = "checkpoint_ns";
    static final String KEY_PAYLOAD_JSON = "payload_json";
    static final String KEY_RESUME_PAYLOADS = "resume_payloads";
    static final String KEY_INTERRUPT_NAMESPACES = "interrupt_namespaces";

    private static final String KEY_DECISION = "decision";
    private static final String KEY_ACTION = "action";
    private static final String KEY_APPROVED_BY = "approved_by";
    private static final String KEY_RESOLVED_AT = "resolved_at";
    private static final String KEY_COMMENT = "comment";
    private static final String KEY_ANSWER = "answer";
    private static final String KEY_TEXT = "text";
    private static final String KEY_EDITED_ARGUMENTS = "edited_arguments";
    private static final String KEY_PLAN = "plan";
    private static final String KEY_PROPERTIES = "properties";
    private static final String KEY_EFFECTIVE_ARGUMENTS = "effective_arguments";
    private static final String KEY_PROPOSED_ARGUMENTS = "proposed_arguments";
    private static final String KEY_SCRIPT_SHA256 = "script_sha256";

    private static final String DECISION_APPROVED = "approved";
    private static final String DECISION_EDITED_APPROVED = "edited_approved";
    private static final String DECISION_REJECTED = "rejected";

    private RunInterruptDecisionCodec() {}

    static InterruptAction parseAction(@Nullable RunInterruptDecisionRequest request) {
        if (request == null || request.action() == null || request.action().isBlank()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "approval_action_required");
        }
        String normalized = request.action().trim().toUpperCase(Locale.ROOT);
        try {
            return InterruptAction.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_approval_action");
        }
    }

    static ResolvedDecision resolveDecision(
            InterruptTicketEntity ticket,
            String ownerId,
            InterruptAction action,
            RunInterruptDecisionRequest request,
            Instant resolvedAt) {
        return switch (action) {
            case APPROVE -> {
                validateSandboxHash(ticket, request.expectedScriptSha256());
                yield new ResolvedDecision(
                        InterruptTicketStatus.APPROVED,
                        buildApproveDecisionPayload(ticket, ownerId, request, resolvedAt));
            }
            case EDIT_APPROVE -> {
                if (request.editedPayload() == null || request.editedPayload().isEmpty()) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "edited_payload_required");
                }
                validateSandboxHash(ticket, request.expectedScriptSha256());
                Map<String, Object> mergedArgs =
                        validateAndMergeEditedPayload(ticket, request.editedPayload());
                EditApproveContext editCtx =
                        new EditApproveContext(ticket, ownerId, request, mergedArgs);
                yield new ResolvedDecision(
                        InterruptTicketStatus.EDITED_APPROVED,
                        buildEditApproveDecisionPayload(editCtx, resolvedAt));
            }
            case REJECT -> {
                if (ticket.getInterruptType() == InterruptType.USER_INPUT) {
                    throw new DomainException(
                            HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_approval_action");
                }
                yield new ResolvedDecision(
                        InterruptTicketStatus.REJECTED,
                        buildRejectDecisionPayload(
                                ticket, ownerId, request.comment(), resolvedAt));
            }
        };
    }

    static Map<String, Object> buildApproveDecisionPayload(
            InterruptTicketEntity ticket,
            String actorId,
            @Nullable RunInterruptDecisionRequest request,
            Instant resolvedAt) {
        Map<String, Object> decision =
                baseDecisionPayload(DECISION_APPROVED, ticket, actorId, resolvedAt);
        if (request != null && request.comment() != null && !request.comment().isBlank()) {
            decision.put(KEY_COMMENT, request.comment().trim());
        }
        if (ticket.getInterruptType() == InterruptType.USER_INPUT && request != null) {
            String answer = requireUserInputAnswer(request);
            decision.put(KEY_ANSWER, answer);
            decision.put(KEY_TEXT, answer);
        }
        return decision;
    }

    static Map<String, Object> buildEditApproveDecisionPayload(
            EditApproveContext ctx, Instant resolvedAt) {
        Map<String, Object> decision =
                baseDecisionPayload(DECISION_EDITED_APPROVED, ctx.ticket(), ctx.actorId(), resolvedAt);
        if (ctx.request().comment() != null && !ctx.request().comment().isBlank()) {
            decision.put(KEY_COMMENT, ctx.request().comment().trim());
        }
        if (ctx.ticket().getInterruptType() == InterruptType.USER_INPUT) {
            String answer = requireUserInputAnswer(ctx.request());
            decision.put(KEY_ANSWER, answer);
            decision.put(KEY_TEXT, answer);
        }
        decision.put(KEY_EDITED_ARGUMENTS, ctx.validatedEditedArgs());
        if (ctx.ticket().getInterruptType() == InterruptType.PLAN_REVIEW
                && ctx.validatedEditedArgs().get(KEY_PLAN) != null) {
            decision.put(KEY_PLAN, ctx.validatedEditedArgs().get(KEY_PLAN));
        }
        return decision;
    }

    static Map<String, Object> buildRejectDecisionPayload(
            InterruptTicketEntity ticket,
            String actorId,
            @Nullable String comment,
            Instant resolvedAt) {
        Map<String, Object> decision =
                baseDecisionPayload(DECISION_REJECTED, ticket, actorId, resolvedAt);
        decision.put(KEY_ACTION, InterruptAction.REJECT.name());
        if (comment != null && !comment.isBlank()) {
            decision.put(KEY_COMMENT, comment.trim());
        }
        return decision;
    }

    static Map<String, Object> buildUserInputDecisionPayload(
            InterruptTicketEntity ticket, String actorId, String text, Instant resolvedAt) {
        Map<String, Object> decision =
                baseDecisionPayload(DECISION_APPROVED, ticket, actorId, resolvedAt);
        decision.put(KEY_ANSWER, text);
        decision.put(KEY_TEXT, text);
        return decision;
    }

    static void validateSandboxHashIfRequired(
            InterruptTicketEntity ticket, ToolApprovalDecisionItem item) {
        if (item.decision() != ApprovalDecision.APPROVE) {
            return;
        }
        validateSandboxHash(ticket, item.expectedScriptSha256());
    }

    static void validateSandboxHash(
            InterruptTicketEntity ticket, @Nullable String expectedScriptSha256) {
        if (ticket.getPayload() == null) {
            return;
        }
        Object expected = ticket.getPayload().get(KEY_SCRIPT_SHA256);
        if (!(expected instanceof String sha) || sha.isBlank()) {
            return;
        }
        if (expectedScriptSha256 == null || !sha.equalsIgnoreCase(expectedScriptSha256.trim())) {
            throw new DomainException(HttpStatus.CONFLICT, "sandbox_script_hash_mismatch");
        }
    }

    private static Map<String, Object> baseDecisionPayload(
            String decisionValue,
            InterruptTicketEntity ticket,
            String actorId,
            Instant resolvedAt) {
        Map<String, Object> decision = new LinkedHashMap<>();
        decision.put(KEY_DECISION, decisionValue);
        decision.put(KEY_APPROVED_BY, actorId);
        decision.put(KEY_TICKET_ID, ticket.getId());
        decision.put(KEY_RESOLVED_AT, resolvedAt.toString());
        return decision;
    }

    private static String requireUserInputAnswer(RunInterruptDecisionRequest request) {
        String answer = extractUserInputAnswer(request).trim();
        if (answer.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_input_answer_empty");
        }
        return answer;
    }

    private static String extractUserInputAnswer(RunInterruptDecisionRequest request) {
        String answer = request.answer();
        if ((answer == null || answer.isBlank()) && request.editedPayload() != null) {
            Object raw = request.editedPayload().get(KEY_ANSWER);
            answer = raw == null ? null : String.valueOf(raw);
        }
        return answer == null ? "" : answer;
    }

    private static Map<String, Object> validateAndMergeEditedPayload(
            InterruptTicketEntity ticket, Map<String, Object> editedPayload) {
        Map<String, Object> editableSchema =
                ticket.getEditableSchema() == null ? Map.of() : ticket.getEditableSchema();
        Set<String> allowedKeys = new LinkedHashSet<>();
        if (editableSchema.get(KEY_PROPERTIES) instanceof Map<?, ?> propsMap
                && !propsMap.isEmpty()) {
            for (Object key : propsMap.keySet()) {
                allowedKeys.add(String.valueOf(key));
            }
        }
        if (allowedKeys.isEmpty() && ticket.getInterruptType() == InterruptType.PLAN_REVIEW) {
            allowedKeys.add(KEY_PLAN);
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
        Map<String, Object> payload = ticket.getPayload() == null ? Map.of() : ticket.getPayload();
        if (payload.get(KEY_EFFECTIVE_ARGUMENTS) instanceof Map<?, ?> effectiveMap) {
            effectiveMap.forEach((key, value) -> baseArgs.put(String.valueOf(key), value));
        } else if (payload.get(KEY_PROPOSED_ARGUMENTS) instanceof Map<?, ?> proposedMap) {
            proposedMap.forEach((key, value) -> baseArgs.put(String.valueOf(key), value));
        }
        baseArgs.putAll(editedPayload);
        return baseArgs;
    }

    enum InterruptAction {
        APPROVE,
        EDIT_APPROVE,
        REJECT
    }

    record ResolvedDecision(InterruptTicketStatus status, Map<String, Object> payload) {}

    record EditApproveContext(
            InterruptTicketEntity ticket,
            String actorId,
            RunInterruptDecisionRequest request,
            Map<String, Object> validatedEditedArgs) {}
}
