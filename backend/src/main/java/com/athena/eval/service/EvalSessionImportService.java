package com.athena.eval.service;

import com.athena.common.Ids;
import com.athena.config.JacksonConfig;
import com.athena.eval.entity.EvalCaseDraftEntity;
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
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.run.entity.RunToolCallEntity;
import com.athena.run.mapper.RunToolCallMapper;
import com.athena.security.model.AuthContext;
import com.athena.session.entity.SessionEntity;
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
    private static final Set<String> VALID_SEVERITIES = Set.of("critical", "normal", "smoke");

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
        this.clock = clock != null ? clock : Clock.systemUTC();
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

        String caseKey =
                request.caseKey() != null && !request.caseKey().isBlank()
                        ? request.caseKey().trim()
                        : preview.suggestedCaseKey();
        if (caseKey.length() > 128) {
            caseKey = caseKey.substring(0, 128);
        }

        Long dup =
                caseDraftMapper.selectCount(
                        new LambdaQueryWrapper<EvalCaseDraftEntity>()
                                .eq(EvalCaseDraftEntity::getDatasetId, datasetId)
                                .eq(EvalCaseDraftEntity::getCaseKey, caseKey));
        if (dup != null && dup > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "eval_case_key_exists");
        }

        String title =
                request.title() != null && !request.title().isBlank()
                        ? request.title().trim()
                        : preview.suggestedTitle();
        if (applyRedaction && request.title() != null && !request.title().isBlank()) {
            RedactionResult titleRes = EvalPiiRedactor.redact(title);
            title = titleRes.redactedText();
            extraHits.addAll(titleRes.hits());
        }
        if (title.length() > 255) {
            title = title.substring(0, 255);
        }

        List<Object> turns;
        if (request.turns() != null && !request.turns().isEmpty()) {
            if (applyRedaction) {
                turns = redactTurns(request.turns(), extraHits);
            } else {
                turns = request.turns();
            }
        } else {
            turns = preview.turns();
        }

        String severity = normalizeSeverity(request.severity());
        Instant now = clock.instant();

        EvalCaseDraftEntity entity = new EvalCaseDraftEntity();
        entity.setId(Ids.newId("ecase"));
        entity.setDatasetId(datasetId);
        entity.setCaseKey(caseKey);
        entity.setTitle(title);
        entity.setCategory(
                request.category() != null && !request.category().isBlank()
                        ? request.category().trim()
                        : "production_import");
        entity.setSeverity(severity);
        entity.setEnabled(true);
        ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
        Map<String, Object> rawContextSetup =
                request.contextSetup() != null ? request.contextSetup() : preview.contextSetup();
        entity.setContextSetup(
                rawContextSetup != null
                        ? mapper.convertValue(rawContextSetup, ContextSetup.class)
                        : ContextSetup.EMPTY);
        entity.setTurns(
                turns != null
                        ? mapper.convertValue(turns, new TypeReference<List<EvalTurn>>() {})
                        : List.of());
        entity.setToolMocks(
                request.toolMocks() != null
                        ? mapper.convertValue(
                                request.toolMocks(), new TypeReference<List<ToolMockRule>>() {})
                        : List.of());
        entity.setApprovalPolicy(
                request.approvalPolicy() != null
                        ? mapper.convertValue(request.approvalPolicy(), ApprovalPolicy.class)
                        : ApprovalPolicy.EMPTY);
        List<Object> rawGraders =
                request.graders() != null ? request.graders() : preview.suggestedGraders();
        entity.setGraders(
                rawGraders != null
                        ? mapper.convertValue(rawGraders, new TypeReference<List<GraderSpec>>() {})
                        : List.of());
        entity.setSourceSessionId(preview.sessionId());
        entity.setSortOrder(0);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        caseDraftMapper.insert(entity);

        datasetService.markDatasetDirtyById(datasetId, now);

        List<RedactionHit> allHits = EvalPiiRedactor.mergeHits(preview.redactions(), extraHits);
        return new SessionImportResponse(CaseResponse.fromEntity(entity), allHits);
    }

    private SessionImportPreviewResponse buildPreview(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_import_invalid");
        }
        String sessionId = rawSessionId.trim();
        SessionEntity session = sessionMapper.selectById(sessionId);
        if (session == null || session.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        if ("eval".equalsIgnoreCase(session.getOrigin())) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_origin_invalid");
        }

        List<ConversationMessageEntity> msgRows =
                messageMapper.selectList(
                        new LambdaQueryWrapper<ConversationMessageEntity>()
                                .eq(ConversationMessageEntity::getSessionId, sessionId)
                                .orderByAsc(ConversationMessageEntity::getSequence));

        List<RunToolCallEntity> tcRows =
                toolCallMapper.selectList(
                        new LambdaQueryWrapper<RunToolCallEntity>()
                                .eq(RunToolCallEntity::getSessionId, sessionId)
                                .orderByAsc(RunToolCallEntity::getOrdinal));

        List<RedactionHit> collectedHits = new ArrayList<>();
        String rawTitle =
                session.getTitle() != null && !session.getTitle().isBlank()
                        ? session.getTitle().trim()
                        : "线上会话导入 " + sessionId;
        RedactionResult titleRedacted = EvalPiiRedactor.redact(rawTitle);
        collectedHits.addAll(titleRedacted.hits());

        List<TrialMessageView> previewMessages = new ArrayList<>();
        List<Object> turns = new ArrayList<>();
        String lastAssistantReply = null;

        for (ConversationMessageEntity msg : msgRows) {
            String rawText = extractTextFromParts(msg.getParts());
            RedactionResult redacted = EvalPiiRedactor.redact(rawText);
            collectedHits.addAll(redacted.hits());
            String redactedText = redacted.redactedText();

            previewMessages.add(
                    new TrialMessageView(
                            msg.getId(),
                            msg.getRole(),
                            redactedText,
                            msg.getSequence(),
                            msg.getCreatedAt()));

            if ("user".equalsIgnoreCase(msg.getRole()) && !redactedText.isBlank()) {
                Map<String, Object> turn = new LinkedHashMap<>();
                turn.put("role", "user");
                turn.put("content", redactedText);
                turns.add(turn);
            } else if ("assistant".equalsIgnoreCase(msg.getRole()) && !redactedText.isBlank()) {
                lastAssistantReply = redactedText;
            }
        }

        if (turns.isEmpty()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_session_empty");
        }

        Set<String> observedToolsSet = new LinkedHashSet<>();
        for (RunToolCallEntity tc : tcRows) {
            String toolName =
                    tc.getFunctionName() != null && !tc.getFunctionName().isBlank()
                            ? tc.getFunctionName().trim()
                            : (tc.getToolId() != null ? tc.getToolId().trim() : null);
            if (toolName != null && !toolName.isBlank()) {
                observedToolsSet.add(toolName);
            }
        }
        List<String> observedTools = List.copyOf(observedToolsSet);

        List<Object> suggestedGraders = new ArrayList<>();
        int toolGraderCount = 0;
        for (String toolName : observedTools) {
            if (toolGraderCount >= MAX_SUGGESTED_TOOL_GRADERS) {
                break;
            }
            Map<String, Object> ruleGrader = new LinkedHashMap<>();
            ruleGrader.put("type", "rule");
            ruleGrader.put("name", "must_call_" + sanitizeKeyFragment(toolName));
            ruleGrader.put("rule", "tool_called");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("tool_name", toolName);
            params.put("min_calls", 1);
            ruleGrader.put("params", params);
            suggestedGraders.add(ruleGrader);
            toolGraderCount++;
        }

        if (lastAssistantReply != null && !lastAssistantReply.isBlank()) {
            String referenceAnswer =
                    lastAssistantReply.length() > MAX_REFERENCE_ANSWER_LEN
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

        Map<String, Object> contextSetup = new LinkedHashMap<>();
        if (session.getProjectId() != null && !session.getProjectId().isBlank()) {
            contextSetup.put("project_id", session.getProjectId());
        }

        String suggestedCaseKey = buildSuggestedCaseKey(sessionId);
        List<RedactionHit> mergedHits = EvalPiiRedactor.mergeHits(collectedHits);

        return new SessionImportPreviewResponse(
                sessionId,
                suggestedCaseKey,
                titleRedacted.redactedText(),
                contextSetup,
                turns,
                suggestedGraders,
                previewMessages,
                observedTools,
                mergedHits);
    }

    @SuppressWarnings("unchecked")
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
        String replaced = raw.trim().toLowerCase().replaceAll("[^a-z0-9_-]+", "_");
        replaced = replaced.replaceAll("^_+|_+$", "");
        return replaced.isEmpty() ? "case" : replaced;
    }

    private static String normalizeSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return "normal";
        }
        String normalized = raw.trim().toLowerCase();
        if (!VALID_SEVERITIES.contains(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "eval_case_severity_invalid");
        }
        return normalized;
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
