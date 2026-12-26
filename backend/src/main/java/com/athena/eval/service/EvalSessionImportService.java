package com.athena.eval.service;

import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalMockStatus;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.eval.model.EvalModels.CaseCreateRequest;
import com.athena.eval.model.EvalModels.CaseResponse;
import com.athena.eval.model.EvalModels.RedactionHit;
import com.athena.eval.model.EvalModels.SessionImportPreviewResponse;
import com.athena.eval.model.EvalModels.SessionImportRequest;
import com.athena.eval.model.EvalModels.SessionImportResponse;
import com.athena.eval.model.EvalModels.TrialMessageView;
import com.athena.eval.service.EvalPiiRedactor.RedactionResult;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.ToolCallAuditEntity;
import com.athena.graph.projection.ToolCallAuditMapper;
import com.athena.message.model.MessageModels;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.service.SessionAccessService;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 线上会话一键脱敏转评测用例服务。
 */
@Service
public class EvalSessionImportService {

    private static final int MAX_SUGGESTED_TOOL_GRADERS = 5;
    private static final int MAX_REFERENCE_ANSWER_LEN = 1200;

    private final EvalDatasetService datasetService;
    private final EvalCaseDraftMapper caseDraftMapper;
    private final SessionAccessService sessionAccessService;
    private final ConversationMessageViewMapper messageMapper;
    private final ToolCallAuditMapper toolCallMapper;
    private final Clock clock;

    @Autowired
    public EvalSessionImportService(
            EvalDatasetService datasetService,
            EvalCaseDraftMapper caseDraftMapper,
            SessionAccessService sessionAccessService,
            ConversationMessageViewMapper messageMapper,
            ToolCallAuditMapper toolCallMapper,
            Clock clock) {
        this.datasetService = datasetService;
        this.caseDraftMapper = caseDraftMapper;
        this.sessionAccessService = sessionAccessService;
        this.messageMapper = messageMapper;
        this.toolCallMapper = toolCallMapper;
        this.clock = clock;
    }

    public SessionImportPreviewResponse previewSessionImport(AuthContext actor, String sessionId) {
        EvalAuthHelper.requireSuperAdmin(actor);
        return buildPreview(sessionId);
    }

    @Transactional(rollbackFor = Exception.class)
    public SessionImportResponse importSessionAsCase(
            AuthContext actor, String datasetId, SessionImportRequest request) {
        EvalAuthHelper.requireSuperAdmin(actor);
        if (request == null || request.sessionId() == null || request.sessionId().isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_import_invalid");
        }
        datasetService.requireDataset(datasetId);
        SessionImportPreviewResponse preview = buildPreview(request.sessionId());

        boolean applyRedaction = !Boolean.FALSE.equals(request.applyRedaction());
        List<RedactionHit> extraHits = new ArrayList<>();
        String caseKey = resolveImportCaseKey(request, preview);
        datasetService.ensureCaseKeyUnique(datasetId, caseKey);

        String title = resolveImportTitle(request, preview, applyRedaction, extraHits);
        List<EvalTurn> turns = resolveImportTurns(request, preview, applyRedaction, extraHits);
        Instant now = clock.instant();

        CaseCreateRequest draftRequest = new CaseCreateRequest(
                caseKey,
                title,
                request.category() != null && !request.category().isBlank()
                        ? request.category().trim()
                        : "production_import",
                request.severity() != null ? request.severity() : EvalCaseSeverity.NORMAL,
                true,
                request.contextSetup() != null ? request.contextSetup() : preview.contextSetup(),
                turns,
                request.toolMocks() != null ? request.toolMocks() : preview.suggestedToolMocks(),
                request.approvalPolicy() != null ? request.approvalPolicy() : ApprovalPolicy.EMPTY,
                request.graders() != null ? request.graders() : preview.suggestedGraders(),
                0);
        EvalCaseDraftEntity entity = EvalDatasetService.buildDraftEntity(datasetId, caseKey, draftRequest, now);
        entity.setSourceSessionId(preview.sessionId());
        caseDraftMapper.insert(entity);
        datasetService.markDatasetDirtyById(datasetId, now);

        List<RedactionHit> allHits = EvalPiiRedactor.mergeHits(preview.redactions(), extraHits);
        return new SessionImportResponse(CaseResponse.fromEntity(entity), allHits);
    }

    private String resolveImportCaseKey(
            SessionImportRequest request, SessionImportPreviewResponse preview) {
        String caseKey = request.caseKey() != null && !request.caseKey().isBlank()
                ? request.caseKey().trim()
                : preview.suggestedCaseKey();
        return caseKey.length() > 128 ? caseKey.substring(0, 128) : caseKey;
    }

    private static String resolveImportTitle(
            SessionImportRequest request,
            SessionImportPreviewResponse preview,
            boolean applyRedaction,
            List<RedactionHit> extraHits) {
        boolean customTitle = request.title() != null && !request.title().isBlank();
        String title = customTitle ? request.title().trim() : preview.suggestedTitle();
        if (applyRedaction && customTitle) {
            RedactionResult titleRes = EvalPiiRedactor.redact(title);
            title = titleRes.redactedText();
            extraHits.addAll(titleRes.hits());
        }
        return title.length() > 255 ? title.substring(0, 255) : title;
    }

    private static List<EvalTurn> resolveImportTurns(
            SessionImportRequest request,
            SessionImportPreviewResponse preview,
            boolean applyRedaction,
            List<RedactionHit> extraHits) {
        if (request.turns() == null || request.turns().isEmpty()) {
            return preview.turns();
        }
        if (!applyRedaction) {
            return request.turns();
        }
        List<EvalTurn> out = new ArrayList<>(request.turns().size());
        for (EvalTurn turn : request.turns()) {
            if (turn != null && turn.content() != null) {
                RedactionResult res = EvalPiiRedactor.redact(turn.content());
                extraHits.addAll(res.hits());
                out.add(new EvalTurn(turn.role(), res.redactedText(), turn.trigger()));
            } else if (turn != null) {
                out.add(turn);
            }
        }
        return out;
    }

    private SessionImportPreviewResponse buildPreview(String rawSessionId) {
        SessionEntity session = requireImportableSession(rawSessionId);
        String sessionId = session.getId();
        List<ConversationMessageViewEntity> msgRows = messageMapper.listBySessionOrdered(sessionId);
        List<ToolCallAuditEntity> tcRows = toolCallMapper.listBySessionOrdered(sessionId);

        List<RedactionHit> collectedHits = new ArrayList<>();
        String rawTitle = session.getTitle() != null && !session.getTitle().isBlank()
                ? session.getTitle().trim()
                : "线上会话导入 " + sessionId;
        RedactionResult titleRedacted = EvalPiiRedactor.redact(rawTitle);
        collectedHits.addAll(titleRedacted.hits());

        ParsedMessages parsed = parseSessionMessages(msgRows, collectedHits);
        if (parsed.turns().isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_empty");
        }

        List<String> observedTools = collectObservedTools(tcRows);
        List<ToolMockRule> suggestedToolMocks = buildSuggestedMcpToolMocks(tcRows, collectedHits);
        List<GraderSpec> suggestedGraders = buildSuggestedGraders(observedTools, parsed.lastAssistantReply());

        ContextSetup contextSetup = session.getProjectId() != null && !session.getProjectId().isBlank()
                ? new ContextSetup(session.getProjectId(), List.of(), List.of(), List.of(), List.of())
                : ContextSetup.EMPTY;

        return new SessionImportPreviewResponse(
                sessionId,
                buildSuggestedCaseKey(sessionId),
                titleRedacted.redactedText(),
                contextSetup,
                parsed.turns(),
                suggestedToolMocks,
                suggestedGraders,
                parsed.previewMessages(),
                observedTools,
                EvalPiiRedactor.mergeHits(collectedHits));
    }

    private SessionEntity requireImportableSession(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_import_invalid");
        }
        SessionEntity session = sessionAccessService.findById(rawSessionId.trim());
        if (session == null || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        if (session.getOrigin() == SessionOrigin.EVAL) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_origin_invalid");
        }
        return session;
    }

    private record ParsedMessages(
            List<TrialMessageView> previewMessages,
            List<EvalTurn> turns,
            String lastAssistantReply) {
    }

    private static ParsedMessages parseSessionMessages(
            List<ConversationMessageViewEntity> msgRows, List<RedactionHit> collectedHits) {
        List<TrialMessageView> previewMessages = new ArrayList<>();
        List<EvalTurn> turns = new ArrayList<>();
        String lastAssistantReply = null;

        for (ConversationMessageViewEntity msg : msgRows) {
            RedactionResult redacted = EvalPiiRedactor.redact(MessageModels.extractViewText(msg.getParts()));
            collectedHits.addAll(redacted.hits());
            String redactedText = redacted.redactedText();
            String role = msg.getRole() != null ? msg.getRole().toLowerCase() : null;

            previewMessages.add(
                    new TrialMessageView(
                            msg.getId(),
                            role,
                            redactedText,
                            msg.getSequence(),
                            msg.getCreatedAt()));

            if ("user".equals(role) && !redactedText.isBlank()) {
                turns.add(EvalTurn.user(redactedText));
            } else if ("assistant".equals(role) && !redactedText.isBlank()) {
                lastAssistantReply = redactedText;
            }
        }
        return new ParsedMessages(previewMessages, turns, lastAssistantReply);
    }

    private static List<String> collectObservedTools(List<ToolCallAuditEntity> tcRows) {
        Set<String> observedTools = new LinkedHashSet<>();
        for (ToolCallAuditEntity tc : tcRows) {
            String toolName = resolveToolName(tc);
            if (toolName != null) {
                observedTools.add(toolName);
            }
        }
        return List.copyOf(observedTools);
    }

    private static String resolveToolName(ToolCallAuditEntity tc) {
        if (tc.getFunctionName() != null && !tc.getFunctionName().isBlank()) {
            return tc.getFunctionName().trim();
        }
        if (tc.getToolId() != null && !tc.getToolId().isBlank()) {
            return tc.getToolId().trim();
        }
        return null;
    }

    private static List<GraderSpec> buildSuggestedGraders(
            List<String> observedTools, String lastAssistantReply) {
        List<GraderSpec> suggestedGraders = new ArrayList<>();
        int count = Math.min(observedTools.size(), MAX_SUGGESTED_TOOL_GRADERS);
        for (int i = 0; i < count; i++) {
            String toolName = observedTools.get(i);
            suggestedGraders.add(new GraderSpec(
                    EvalGraderType.RULE,
                    "must_call_" + sanitizeKeyFragment(toolName),
                    null,
                    EvalGraderRule.TOOL_CALLED,
                    Map.of("tool_name", toolName, "min_calls", 1),
                    null,
                    null,
                    null,
                    null));
        }
        if (lastAssistantReply != null && !lastAssistantReply.isBlank()) {
            String referenceAnswer = lastAssistantReply.length() > MAX_REFERENCE_ANSWER_LEN
                    ? lastAssistantReply.substring(0, MAX_REFERENCE_ANSWER_LEN) + "..."
                    : lastAssistantReply;
            suggestedGraders.add(new GraderSpec(
                    EvalGraderType.LLM_JUDGE,
                    "session_reference_correctness",
                    null,
                    null,
                    null,
                    null,
                    "回答应准确覆盖参考回复的核心要点且无幻觉。",
                    referenceAnswer,
                    0.7));
        }
        return suggestedGraders;
    }

    private static List<ToolMockRule> buildSuggestedMcpToolMocks(
            List<ToolCallAuditEntity> tcRows, List<RedactionHit> collectedHits) {
        if (tcRows == null || tcRows.isEmpty()) {
            return List.of();
        }
        List<ToolMockRule> mocks = new ArrayList<>();
        Set<String> seenRuleKeys = new LinkedHashSet<>();
        for (ToolCallAuditEntity tc : tcRows) {
            ToolMockRule rule = buildMcpMockRule(tc, seenRuleKeys, collectedHits);
            if (rule != null) {
                mocks.add(rule);
            }
        }
        return mocks;
    }

    private static ToolMockRule buildMcpMockRule(
            ToolCallAuditEntity tc,
            Set<String> seenRuleKeys,
            List<RedactionHit> collectedHits) {
        if (!"mcp".equalsIgnoreCase(tc.getToolKind())
                || tc.getFunctionName() == null
                || tc.getFunctionName().isBlank()) {
            return null;
        }
        String toolName = tc.getFunctionName().trim();
        String rawOutput = resolveMcpRawOutput(tc);
        if (rawOutput.isEmpty() && tc.getErrorCode() == null) {
            return null;
        }
        Map<String, Object> args = tc.getApprovedArguments() != null
                ? tc.getApprovedArguments()
                : tc.getProposedArguments();
        Map<String, Object> redactedArgs = redactMap(args, collectedHits);
        if (!seenRuleKeys.add(toolName + "::" + redactedArgs)) {
            return null;
        }
        boolean isError = "FAILED".equalsIgnoreCase(tc.getStatus()) || tc.getErrorCode() != null;
        RedactionResult outRedacted = EvalPiiRedactor.redact(rawOutput);
        collectedHits.addAll(outRedacted.hits());
        ToolMockMatch match = redactedArgs.isEmpty() ? null : new ToolMockMatch(redactedArgs, null);
        String errorCode = isError && tc.getErrorCode() != null && !tc.getErrorCode().isBlank()
                ? tc.getErrorCode()
                : null;
        return new ToolMockRule(
                toolName,
                match,
                new ToolMockResponse(
                        isError ? EvalMockStatus.ERROR : EvalMockStatus.SUCCESS,
                        outRedacted.redactedText(),
                        errorCode));
    }

    private static String resolveMcpRawOutput(ToolCallAuditEntity tc) {
        if (tc.getOutputText() != null) {
            return tc.getOutputText();
        }
        return tc.getSummaryText() != null ? tc.getSummaryText() : "";
    }

    private static Map<String, Object> redactMap(
            Map<String, Object> source, List<RedactionHit> collectedHits) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                out.put(entry.getKey(), redactValue(entry.getValue(), collectedHits));
            }
        }
        return out;
    }

    private static Object redactValue(Object value, List<RedactionHit> collectedHits) {
        if (value instanceof String str) {
            RedactionResult res = EvalPiiRedactor.redact(str);
            collectedHits.addAll(res.hits());
            return res.redactedText();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>(map.size());
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    out.put(entry.getKey().toString(), redactValue(entry.getValue(), collectedHits));
                }
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(redactValue(item, collectedHits));
            }
            return out;
        }
        return value;
    }

    private static String buildSuggestedCaseKey(String sessionId) {
        String sanitized = sanitizeKeyFragment(sessionId);
        if (!sanitized.startsWith("sess_")) {
            sanitized = "sess_" + sanitized;
        }
        return sanitized.length() > 128 ? sanitized.substring(0, 128) : sanitized;
    }

    private static String sanitizeKeyFragment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "case";
        }
        String replaced = raw.trim().toLowerCase().replaceAll("[^a-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
        return replaced.isEmpty() ? "case" : replaced;
    }
}
