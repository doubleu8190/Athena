package com.athena.eval.service;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.mapper.EvalCaseDraftMapper;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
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
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.TextPart;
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
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
        ensureCaseKeyAvailable(datasetId, caseKey);

        String title = resolveImportTitle(request, preview, applyRedaction, extraHits);
        List<Object> turns = resolveImportTurns(request, preview, applyRedaction, extraHits);
        Instant now = clock.instant();

        EvalCaseDraftEntity entity = buildImportedDraft(datasetId, caseKey, title, turns, request, preview, now);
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

    @SuppressWarnings("null")
    private void ensureCaseKeyAvailable(String datasetId, String caseKey) {
        Long dup = caseDraftMapper.selectCount(
                new LambdaQueryWrapper<EvalCaseDraftEntity>()
                        .eq(EvalCaseDraftEntity::getDatasetId, datasetId)
                        .eq(EvalCaseDraftEntity::getCaseKey, caseKey));
        if (dup != null && dup > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "eval_case_key_exists");
        }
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

    private static List<Object> resolveImportTurns(
            SessionImportRequest request,
            SessionImportPreviewResponse preview,
            boolean applyRedaction,
            List<RedactionHit> extraHits) {
        if (request.turns() == null || request.turns().isEmpty()) {
            return preview.turns();
        }
        return applyRedaction ? redactTurns(request.turns(), extraHits) : request.turns();
    }

    private static EvalCaseDraftEntity buildImportedDraft(
            String datasetId,
            String caseKey,
            String title,
            List<Object> turns,
            SessionImportRequest request,
            SessionImportPreviewResponse preview,
            Instant now) {
        ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
        EvalCaseDraftEntity entity = new EvalCaseDraftEntity();
        entity.setId(Ids.newId("ecase"));
        entity.setDatasetId(datasetId);
        entity.setCaseKey(caseKey);
        entity.setTitle(title);
        entity.setCategory(
                request.category() != null && !request.category().isBlank()
                        ? request.category().trim()
                        : "production_import");
        entity.setSeverity(
                request.severity() != null ? request.severity() : EvalCaseSeverity.NORMAL);
        entity.setEnabled(true);
        Map<String, Object> rawContextSetup = request.contextSetup() != null ? request.contextSetup()
                : preview.contextSetup();
        entity.setContextSetup(
                rawContextSetup != null
                        ? mapper.convertValue(rawContextSetup, ContextSetup.class)
                        : ContextSetup.EMPTY);
        entity.setTurns(
                turns != null
                        ? mapper.convertValue(turns, new TypeReference<List<EvalTurn>>() {
                        })
                        : List.of());
        List<Object> rawToolMocks = request.toolMocks() != null ? request.toolMocks() : preview.suggestedToolMocks();
        entity.setToolMocks(
                rawToolMocks != null
                        ? mapper.convertValue(
                                rawToolMocks, new TypeReference<List<ToolMockRule>>() {
                                })
                        : List.of());
        entity.setApprovalPolicy(
                request.approvalPolicy() != null
                        ? mapper.convertValue(request.approvalPolicy(), ApprovalPolicy.class)
                        : ApprovalPolicy.EMPTY);
        List<Object> rawGraders = request.graders() != null ? request.graders() : preview.suggestedGraders();
        entity.setGraders(
                rawGraders != null
                        ? mapper.convertValue(rawGraders, new TypeReference<List<GraderSpec>>() {
                        })
                        : List.of());
        entity.setSourceSessionId(preview.sessionId());
        entity.setSortOrder(0);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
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
        List<Object> suggestedToolMocks = buildSuggestedMcpToolMocks(
                tcRows,
                parsed.callPartsByToolCallId(),
                parsed.resultPartsByToolCallId(),
                collectedHits);
        List<Object> suggestedGraders = buildSuggestedGraders(observedTools, parsed.lastAssistantReply());

        Map<String, Object> contextSetup = new LinkedHashMap<>();
        if (session.getProjectId() != null && !session.getProjectId().isBlank()) {
            contextSetup.put("project_id", session.getProjectId());
        }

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
            List<Object> turns,
            String lastAssistantReply,
            Map<String, ToolCallPart> callPartsByToolCallId,
            Map<String, ToolResultPart> resultPartsByToolCallId) {
    }

    private static ParsedMessages parseSessionMessages(
            List<ConversationMessageEntity> msgRows, List<RedactionHit> collectedHits) {
        List<TrialMessageView> previewMessages = new ArrayList<>();
        List<Object> turns = new ArrayList<>();
        String lastAssistantReply = null;
        Map<String, ToolCallPart> callParts = new LinkedHashMap<>();
        Map<String, ToolResultPart> resultParts = new LinkedHashMap<>();

        for (ConversationMessageEntity msg : msgRows) {
            indexToolParts(msg.getParts(), callParts, resultParts);
            RedactionResult redacted = EvalPiiRedactor.redact(extractTextFromParts(msg.getParts()));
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
                Map<String, Object> turn = new LinkedHashMap<>();
                turn.put("role", "user");
                turn.put("content", redactedText);
                turns.add(turn);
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

    private static List<Object> buildSuggestedGraders(
            List<String> observedTools, String lastAssistantReply) {
        List<Object> suggestedGraders = new ArrayList<>();
        int count = Math.min(observedTools.size(), MAX_SUGGESTED_TOOL_GRADERS);
        for (int i = 0; i < count; i++) {
            String toolName = observedTools.get(i);
            Map<String, Object> ruleGrader = new LinkedHashMap<>();
            ruleGrader.put("type", "rule");
            ruleGrader.put("name", "must_call_" + sanitizeKeyFragment(toolName));
            ruleGrader.put("rule", "tool_called");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("tool_name", toolName);
            params.put("min_calls", 1);
            ruleGrader.put("params", params);
            suggestedGraders.add(ruleGrader);
        }
        if (lastAssistantReply != null && !lastAssistantReply.isBlank()) {
            String referenceAnswer = lastAssistantReply.length() > MAX_REFERENCE_ANSWER_LEN
                    ? lastAssistantReply.substring(0, MAX_REFERENCE_ANSWER_LEN) + "..."
                    : lastAssistantReply;
            Map<String, Object> judgeGrader = new LinkedHashMap<>();
            judgeGrader.put("type", "llm_judge");
            judgeGrader.put("name", "session_reference_correctness");
            judgeGrader.put("pass_threshold", 0.7);
            judgeGrader.put("rubric", "回答应准确覆盖参考回复的核心要点且无幻觉。");
            judgeGrader.put("reference_answer", referenceAnswer);
            suggestedGraders.add(judgeGrader);
        }
        return suggestedGraders;
    }

    private static List<Object> buildSuggestedMcpToolMocks(
            List<RunToolCallEntity> tcRows,
            Map<String, ToolCallPart> callPartsByToolCallId,
            Map<String, ToolResultPart> resultPartsByToolCallId,
            List<RedactionHit> collectedHits) {
        if (tcRows == null || tcRows.isEmpty()) {
            return List.of();
        }
        List<Object> mocks = new ArrayList<>();
        Set<String> seenRuleKeys = new LinkedHashSet<>();
        for (RunToolCallEntity tc : tcRows) {
            Map<String, Object> rule = buildMcpMockRule(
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

    private static Map<String, Object> buildMcpMockRule(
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
        return assembleMockRuleMap(toolName, redactedArgs, tc, tr, hasOutcomeSummary, collectedHits);
    }

    private static Map<String, Object> assembleMockRuleMap(
            String toolName,
            Map<String, Object> redactedArgs,
            RunToolCallEntity tc,
            ToolResultPart tr,
            boolean hasOutcomeSummary,
            List<RedactionHit> collectedHits) {
        boolean isError = resolveMcpErrorFlag(tc, tr);
        String rawOutput = resolveMcpRawOutput(tc, tr, hasOutcomeSummary);
        RedactionResult outRedacted = EvalPiiRedactor.redact(rawOutput);
        collectedHits.addAll(outRedacted.hits());

        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("tool_name", toolName);
        if (!redactedArgs.isEmpty()) {
            rule.put("match", Map.of("args", redactedArgs));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", isError ? "error" : "success");
        response.put("output", outRedacted.redactedText());
        if (isError && tc.getErrorCode() != null && !tc.getErrorCode().isBlank()) {
            response.put("error_code", tc.getErrorCode());
        }
        rule.put("response", response);
        return rule;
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

    private static List<Object> redactTurns(
            List<Object> rawTurns, List<RedactionHit> extraHits) {
        List<Object> out = new ArrayList<>(rawTurns.size());
        for (Object item : rawTurns) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (entry.getKey() != null) {
                        copy.put(entry.getKey().toString(), entry.getValue());
                    }
                }
                if (copy.get("content") instanceof String content) {
                    RedactionResult res = EvalPiiRedactor.redact(content);
                    copy.put("content", res.redactedText());
                    extraHits.addAll(res.hits());
                }
                out.add(copy);
            } else {
                out.add(item);
            }
        }
        return out;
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

    private static String extractTextFromParts(List<MessagePart> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (MessagePart part : parts) {
            if (part instanceof TextPart textPart && textPart.text() != null) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(textPart.text());
            }
        }
        return sb.toString();
    }
}
