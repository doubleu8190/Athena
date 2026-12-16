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
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ToolResultStatus;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.enums.RunToolCallStatus;
import com.athena.run.enums.ToolKind;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
    private final SessionMapper sessionMapper;
    private final ConversationMessageMapper messageMapper;
    private final RunToolCallMapper toolCallMapper;
    private final Clock clock;

    @Autowired
    public EvalSessionImportService(
            EvalDatasetService datasetService,
            EvalCaseDraftMapper caseDraftMapper,
            SessionMapper sessionMapper,
            ConversationMessageMapper messageMapper,
            RunToolCallMapper toolCallMapper,
            Clock clock) {
        this.datasetService = datasetService;
        this.caseDraftMapper = caseDraftMapper;
        this.sessionMapper = sessionMapper;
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

    @SuppressWarnings("null")
    private SessionImportPreviewResponse buildPreview(String rawSessionId) {
        SessionEntity session = requireImportableSession(rawSessionId);
        String sessionId = session.getId();
        List<ConversationMessageEntity> msgRows = messageMapper.selectList(
                new LambdaQueryWrapper<ConversationMessageEntity>()
                        .eq(ConversationMessageEntity::getSessionId, sessionId)
                        .orderByAsc(ConversationMessageEntity::getSequence));
        List<RunToolCallEntity> tcRows = toolCallMapper.selectList(
                new LambdaQueryWrapper<RunToolCallEntity>()
                        .eq(RunToolCallEntity::getSessionId, sessionId)
                        .orderByAsc(RunToolCallEntity::getOrdinal));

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
        List<ToolMockRule> suggestedToolMocks = buildSuggestedMcpToolMocks(
                tcRows,
                parsed.callPartsByToolCallId(),
                parsed.resultPartsByToolCallId(),
                collectedHits);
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
        SessionEntity session = sessionMapper.selectById(rawSessionId.trim());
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
            String lastAssistantReply,
            Map<String, ToolCallPart> callPartsByToolCallId,
            Map<String, ToolResultPart> resultPartsByToolCallId) {
    }

    private static ParsedMessages parseSessionMessages(
            List<ConversationMessageEntity> msgRows, List<RedactionHit> collectedHits) {
        List<TrialMessageView> previewMessages = new ArrayList<>();
        List<EvalTurn> turns = new ArrayList<>();
        String lastAssistantReply = null;
        Map<String, ToolCallPart> callParts = new LinkedHashMap<>();
        Map<String, ToolResultPart> resultParts = new LinkedHashMap<>();

        for (ConversationMessageEntity msg : msgRows) {
            indexToolParts(msg.getParts(), callParts, resultParts);
            RedactionResult redacted = EvalPiiRedactor.redact(MessageModels.extractText(msg.getParts()));
            collectedHits.addAll(redacted.hits());
            String redactedText = redacted.redactedText();

            previewMessages.add(
                    new TrialMessageView(
                            msg.getId(),
                            msg.getRole() != null ? msg.getRole().value() : null,
                            redactedText,
                            msg.getSequence(),
                            msg.getCreatedAt()));

            if (msg.getRole() == ConversationMessageRole.USER && !redactedText.isBlank()) {
                turns.add(EvalTurn.user(redactedText));
            } else if (msg.getRole() == ConversationMessageRole.ASSISTANT
                    && !redactedText.isBlank()) {
                lastAssistantReply = redactedText;
            }
        }
        return new ParsedMessages(
                previewMessages, turns, lastAssistantReply, callParts, resultParts);
    }

    private static void indexToolParts(
            List<MessagePart> parts,
            Map<String, ToolCallPart> callParts,
            Map<String, ToolResultPart> resultParts) {
        if (parts == null) {
            return;
        }
        for (MessagePart part : parts) {
            if (part instanceof ToolCallPart tcp && tcp.toolCallId() != null) {
                callParts.put(tcp.toolCallId(), tcp);
            } else if (part instanceof ToolResultPart trp && trp.toolCallId() != null) {
                resultParts.put(trp.toolCallId(), trp);
            }
        }
    }

    private static List<String> collectObservedTools(List<RunToolCallEntity> tcRows) {
        Set<String> observedTools = new LinkedHashSet<>();
        for (RunToolCallEntity tc : tcRows) {
            String toolName = resolveToolName(tc);
            if (toolName != null) {
                observedTools.add(toolName);
            }
        }
        return List.copyOf(observedTools);
    }

    private static String resolveToolName(RunToolCallEntity tc) {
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
            List<RunToolCallEntity> tcRows,
            Map<String, ToolCallPart> callPartsByToolCallId,
            Map<String, ToolResultPart> resultPartsByToolCallId,
            List<RedactionHit> collectedHits) {
        if (tcRows == null || tcRows.isEmpty()) {
            return List.of();
        }
        List<ToolMockRule> mocks = new ArrayList<>();
        Set<String> seenRuleKeys = new LinkedHashSet<>();
        for (RunToolCallEntity tc : tcRows) {
            ToolMockRule rule = buildMcpMockRule(
                    tc,
                    callPartsByToolCallId,
                    resultPartsByToolCallId,
                    seenRuleKeys,
                    collectedHits);
            if (rule != null) {
                mocks.add(rule);
            }
        }
        return mocks;
    }

    private static ToolMockRule buildMcpMockRule(
            RunToolCallEntity tc,
            Map<String, ToolCallPart> callPartsByToolCallId,
            Map<String, ToolResultPart> resultPartsByToolCallId,
            Set<String> seenRuleKeys,
            List<RedactionHit> collectedHits) {
        if (tc.getToolKind() != ToolKind.MCP
                || tc.getFunctionName() == null
                || tc.getFunctionName().isBlank()) {
            return null;
        }
        String toolName = tc.getFunctionName().trim();
        ToolResultPart tr = tc.getProtocolToolCallId() != null
                ? resultPartsByToolCallId.get(tc.getProtocolToolCallId())
                : null;
        boolean hasOutcomeSummary = tc.getOutcome() != null && tc.getOutcome().get("summary") != null;
        if (tr == null && !hasOutcomeSummary && tc.getErrorCode() == null) {
            return null;
        }
        ToolCallPart callPart = tc.getProtocolToolCallId() != null
                ? callPartsByToolCallId.get(tc.getProtocolToolCallId())
                : null;
        Map<String, Object> redactedArgs = redactMap(callPart != null ? callPart.arguments() : null, collectedHits);
        if (!seenRuleKeys.add(toolName + "::" + redactedArgs)) {
            return null;
        }
        boolean isError = resolveMcpErrorFlag(tc, tr);
        String rawOutput = resolveMcpRawOutput(tc, tr, hasOutcomeSummary);
        RedactionResult outRedacted = EvalPiiRedactor.redact(rawOutput);
        collectedHits.addAll(outRedacted.hits());
        ToolMockMatch match = redactedArgs.isEmpty() ? null : new ToolMockMatch(redactedArgs, null);
        return new ToolMockRule(toolName, match, buildMcpMockResponse(isError, tc, outRedacted.redactedText()));
    }

    private static ToolMockResponse buildMcpMockResponse(
            boolean isError, RunToolCallEntity tc, String redactedOutput) {
        String errorCode = isError && tc.getErrorCode() != null && !tc.getErrorCode().isBlank()
                ? tc.getErrorCode()
                : null;
        return new ToolMockResponse(
                isError ? EvalMockStatus.ERROR : EvalMockStatus.SUCCESS,
                redactedOutput,
                errorCode);
    }

    private static boolean resolveMcpErrorFlag(RunToolCallEntity tc, ToolResultPart tr) {
        if (tr != null) {
            return tr.status() == ToolResultStatus.ERROR || tr.status() == ToolResultStatus.FAILED;
        }
        return tc.getStatus() == RunToolCallStatus.FAILED || tc.getErrorCode() != null;
    }

    private static String resolveMcpRawOutput(
            RunToolCallEntity tc, ToolResultPart tr, boolean hasOutcomeSummary) {
        if (tr != null) {
            return tr.output() != null ? tr.output() : "";
        }
        return hasOutcomeSummary ? String.valueOf(tc.getOutcome().get("summary")) : "";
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
