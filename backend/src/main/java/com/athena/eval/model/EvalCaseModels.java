package com.athena.eval.model;

import com.athena.eval.entity.EvalCaseDraftEntity;
import com.athena.eval.enums.EvalApprovalAction;
import com.athena.eval.enums.EvalCaseKind;
import com.athena.eval.enums.EvalCaseSeverity;
import com.athena.eval.enums.EvalGraderRule;
import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.enums.EvalMockStatus;
import com.athena.preference.enums.MemoryScope;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 评测用例强类型结构定义（草稿 JSONB、冻结快照 payload_json 与 API 请求/响应共用）。 */
public final class EvalCaseModels {

    private EvalCaseModels() {}

    /** 评测集版本冻结用例的完整快照载荷（映射 eval_version_cases.payload_json）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EvalCasePayload(
            String caseId,
            String caseKey,
            String title,
            String category,
            EvalCaseSeverity severity,
            EvalCaseKind caseKind,
            String checkpointSnapshotId,
            @Valid ContextSetup contextSetup,
            List<@Valid EvalTurn> turns,
            List<@Valid ToolMockRule> toolMocks,
            @Valid ApprovalPolicy approvalPolicy,
            List<@Valid GraderSpec> graders) {

        public static final EvalCasePayload EMPTY =
                new EvalCasePayload(
                        null,
                        null,
                        null,
                        null,
                        null,
                        EvalCaseKind.CONVERSATION,
                        null,
                        ContextSetup.EMPTY,
                        List.of(),
                        List.of(),
                        ApprovalPolicy.EMPTY,
                        List.of());

        public EvalCasePayload(
                String caseId,
                String caseKey,
                String title,
                String category,
                EvalCaseSeverity severity,
                ContextSetup contextSetup,
                List<EvalTurn> turns,
                List<ToolMockRule> toolMocks,
                ApprovalPolicy approvalPolicy,
                List<GraderSpec> graders) {
            this(
                    caseId,
                    caseKey,
                    title,
                    category,
                    severity,
                    EvalCaseKind.CONVERSATION,
                    null,
                    contextSetup,
                    turns,
                    toolMocks,
                    approvalPolicy,
                    graders);
        }

        public EvalCasePayload {
            caseKind = caseKind != null ? caseKind : EvalCaseKind.CONVERSATION;
            checkpointSnapshotId = normalizeBlank(checkpointSnapshotId);
            contextSetup = contextSetup != null ? contextSetup : ContextSetup.EMPTY;
            turns = copyList(turns);
            toolMocks = copyList(toolMocks);
            approvalPolicy = approvalPolicy != null ? approvalPolicy : ApprovalPolicy.EMPTY;
            graders = copyList(graders);
        }

        public static EvalCasePayload fromDraft(EvalCaseDraftEntity draft) {
            return new EvalCasePayload(
                    draft.getId(),
                    draft.getCaseKey(),
                    draft.getTitle(),
                    draft.getCategory(),
                    draft.getSeverity(),
                    draft.getCaseKind(),
                    draft.getCheckpointSnapshotId(),
                    draft.getContextSetup(),
                    draft.getTurns(),
                    draft.getToolMocks(),
                    draft.getApprovalPolicy(),
                    draft.getGraders());
        }
    }

    /** 用例上下文初始化配置（映射 context_setup_json）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContextSetup(
            String projectId,
            List<String> defaultSkillIds,
            List<String> knowledgeBaseIds,
            List<@Valid AttachmentRef> attachments,
            List<@Valid InitialMemory> initialMemories,
            String runAsUserId) {

        public static final ContextSetup EMPTY =
                new ContextSetup(null, List.of(), List.of(), List.of(), List.of(), null);

        public ContextSetup(
                String projectId,
                List<String> defaultSkillIds,
                List<String> knowledgeBaseIds,
                List<@Valid AttachmentRef> attachments,
                List<@Valid InitialMemory> initialMemories) {
            this(projectId, defaultSkillIds, knowledgeBaseIds, attachments, initialMemories, null);
        }

        public ContextSetup {
            projectId = normalizeBlank(projectId);
            defaultSkillIds = copyNonBlankStrings(defaultSkillIds);
            knowledgeBaseIds = copyNonBlankStrings(knowledgeBaseIds);
            attachments = copyList(attachments);
            initialMemories = copyList(initialMemories);
            runAsUserId = normalizeBlank(runAsUserId);
        }
    }

    /** 附件引用，反序列化时兼容纯字符串 file_id 与对象 {"file_id": "..."} 两种写法。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = AttachmentRefDeserializer.class)
    public record AttachmentRef(@NotBlank String fileId) {

        public AttachmentRef {
            fileId = normalizeBlank(fileId);
        }
    }

    /** 评测会话初始化记忆条目。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InitialMemory(
            @NotBlank String content, MemoryScope scope, String category, Boolean pinned) {

        public InitialMemory {
            content = normalizeBlank(content);
            scope = scope != null ? scope : MemoryScope.PERSONAL;
            String normalizedCategory = normalizeBlank(category);
            category = normalizedCategory != null ? normalizedCategory : "fact";
            pinned = pinned != null ? pinned : Boolean.FALSE;
        }
    }

    /** 用例对话轮次，反序列化时兼容纯字符串简写与对象写法。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = EvalTurnDeserializer.class)
    public record EvalTurn(
            @Pattern(regexp = "^user$", message = "role must be user") String role,
            @NotBlank String content,
            @Pattern(
                            regexp = "^on_waiting_for_input$",
                            message = "trigger must be on_waiting_for_input")
                    String trigger) {

        public EvalTurn {
            String normalizedRole = normalizeBlank(role);
            role = normalizedRole != null ? normalizedRole : "user";
            content = normalizeBlank(content);
            trigger = normalizeBlank(trigger);
        }

        public boolean isInputAnswer() {
            return "on_waiting_for_input".equals(trigger);
        }

        public static EvalTurn user(String content) {
            return new EvalTurn("user", content, null);
        }

        public static EvalTurn onWaitingForInput(String content) {
            return new EvalTurn("user", content, "on_waiting_for_input");
        }
    }

    /** 工具 Mock 拦截规则。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMockRule(
            @NotBlank String toolName,
            @Valid ToolMockMatch match,
            @NotNull @Valid ToolMockResponse response) {

        public ToolMockRule {
            toolName = normalizeBlank(toolName);
        }
    }

    /** 工具 Mock 参数匹配条件（仅允许 args 与 args_regex）。 */
    @JsonIgnoreProperties(ignoreUnknown = false)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMockMatch(Map<String, Object> args, Map<String, String> argsRegex) {

        public ToolMockMatch {
            args = args != null ? copyMap(args) : null;
            argsRegex = argsRegex != null ? copyMap(argsRegex) : null;
        }
    }

    /** 工具 Mock 返回体。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMockResponse(EvalMockStatus status, String output, String errorCode) {

        public ToolMockResponse {
            status = status != null ? status : EvalMockStatus.SUCCESS;
            output = output != null ? output : "";
            errorCode = normalizeBlank(errorCode);
        }

        public String effectiveErrorCode() {
            return errorCode != null ? errorCode : "eval_mock_error";
        }
    }

    /** 评测中断与审批自动响应策略（映射 approval_policy_json）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalPolicy(
            EvalApprovalAction defaultAction,
            String defaultInputAnswer,
            List<String> inputAnswers,
            List<@Valid ApprovalRule> rules) {

        public static final ApprovalPolicy EMPTY =
                new ApprovalPolicy(null, null, List.of(), List.of());

        public ApprovalPolicy {
            defaultInputAnswer = normalizeBlank(defaultInputAnswer);
            inputAnswers = copyNonBlankStrings(inputAnswers);
            rules = copyList(rules);
        }

        public EvalApprovalAction effectiveDefaultAction() {
            return defaultAction != null ? defaultAction : EvalApprovalAction.FAIL;
        }
    }

    /** 针对单个工具的审批策略规则。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalRule(
            @NotBlank String toolName, @NotNull EvalApprovalAction action, String comment) {

        public ApprovalRule {
            toolName = normalizeBlank(toolName);
            comment = comment != null ? comment : "";
        }
    }

    /** 评分器定义（支持确定性 rule 与 llm_judge 两类评分器）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = GraderSpecDeserializer.class)
    public record GraderSpec(
            EvalGraderType type,
            String name,
            @DecimalMin(value = "0.0", inclusive = false, message = "weight must be > 0")
                    Double weight,
            EvalGraderRule rule,
            Map<String, Object> params,
            String modelProfileId,
            String rubric,
            String referenceAnswer,
            @DecimalMin("0.0") @DecimalMax("1.0") Double passThreshold,
            Boolean includeTrajectory) {

        public GraderSpec(
                EvalGraderType type,
                String name,
                Double weight,
                EvalGraderRule rule,
                Map<String, Object> params,
                String modelProfileId,
                String rubric,
                String referenceAnswer,
                Double passThreshold) {
            this(
                    type,
                    name,
                    weight,
                    rule,
                    params,
                    modelProfileId,
                    rubric,
                    referenceAnswer,
                    passThreshold,
                    null);
        }

        public GraderSpec {
            type = type != null ? type : EvalGraderType.RULE;
            name = normalizeBlank(name);
            params = params != null ? copyMap(params) : null;
            modelProfileId = normalizeBlank(modelProfileId);
            rubric = normalizeBlank(rubric);
            referenceAnswer = normalizeBlank(referenceAnswer);
        }

        public boolean isLlmJudge() {
            return type == EvalGraderType.LLM_JUDGE;
        }

        public boolean shouldIncludeTrajectory() {
            return Boolean.TRUE.equals(includeTrajectory);
        }

        public String effectiveName(int index) {
            return name != null
                    ? name
                    : (type != null ? type.value() : EvalGraderType.RULE.value())
                            + "_"
                            + (index + 1);
        }

        public double effectiveWeight() {
            return weight != null ? weight : 1.0;
        }

        public double effectivePassThreshold() {
            return passThreshold != null ? passThreshold : 0.7;
        }

        public Map<String, Object> safeParams() {
            return params != null ? params : Map.of();
        }

        public static GraderSpec rule(
                String name, EvalGraderRule rule, Map<String, Object> params) {
            return new GraderSpec(
                    EvalGraderType.RULE, name, null, rule, params, null, null, null, null, null);
        }
    }

    private static String normalizeBlank(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static <T> List<T> copyList(List<T> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<T> copy = new ArrayList<>(source.size());
        for (T item : source) {
            if (item != null) {
                copy.add(item);
            }
        }
        return Collections.unmodifiableList(copy);
    }

    private static List<String> copyNonBlankStrings(List<String> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(source.size());
        for (String item : source) {
            String normalized = normalizeBlank(item);
            if (normalized != null) {
                out.add(normalized);
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static <K, V> Map<K, V> copyMap(Map<K, V> source) {
        if (source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    static final class EvalTurnDeserializer extends StdDeserializer<EvalTurn> {

        EvalTurnDeserializer() {
            super(EvalTurn.class);
        }

        @Override
        public EvalTurn deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonToken token = p.currentToken();
            if (token == JsonToken.VALUE_STRING) {
                return EvalTurn.user(p.getValueAsString());
            }
            if (token == JsonToken.START_OBJECT) {
                JsonNode node = p.getCodec().readTree(p);
                String role = readOptionalText(node, "role", p);
                String content = readOptionalText(node, "content", p);
                String trigger = readOptionalText(node, "trigger", p);
                return new EvalTurn(role, content, trigger);
            }
            throw MismatchedInputException.from(p, EvalTurn.class, "eval_turn_invalid");
        }
    }

    static final class AttachmentRefDeserializer extends StdDeserializer<AttachmentRef> {

        AttachmentRefDeserializer() {
            super(AttachmentRef.class);
        }

        @Override
        public AttachmentRef deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException {
            JsonToken token = p.currentToken();
            if (token == JsonToken.VALUE_STRING) {
                return new AttachmentRef(p.getValueAsString());
            }
            if (token == JsonToken.START_OBJECT) {
                JsonNode node = p.getCodec().readTree(p);
                String fileId = readOptionalText(node, "file_id", p);
                return new AttachmentRef(fileId);
            }
            throw MismatchedInputException.from(p, AttachmentRef.class, "eval_attachment_invalid");
        }
    }

    static final class GraderSpecDeserializer extends StdDeserializer<GraderSpec> {

        GraderSpecDeserializer() {
            super(GraderSpec.class);
        }

        @Override
        public GraderSpec deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw MismatchedInputException.from(p, GraderSpec.class, "eval_grader_invalid");
            }
            JsonNode node = p.getCodec().readTree(p);
            EvalGraderType type = EvalGraderType.RULE;
            String rawType = readOptionalText(node, "type", p);
            if (rawType != null && !rawType.isBlank()) {
                try {
                    EvalGraderType parsedType = EvalGraderType.fromValue(rawType);
                    if (parsedType != null) {
                        type = parsedType;
                    }
                } catch (IllegalArgumentException ex) {
                    throw ctxt.weirdStringException(rawType, EvalGraderType.class, ex.getMessage());
                }
            }

            String name = readOptionalText(node, "name", p);
            Double weight = readOptionalDouble(node, "weight", ctxt);

            EvalGraderRule rule = null;
            if (type == EvalGraderType.RULE) {
                String rawRule = readOptionalText(node, "rule", p);
                if (rawRule != null && !rawRule.isBlank()) {
                    try {
                        rule = EvalGraderRule.fromValue(rawRule);
                    } catch (IllegalArgumentException ex) {
                        throw ctxt.weirdStringException(
                                rawRule, EvalGraderRule.class, ex.getMessage());
                    }
                }
            }

            Map<String, Object> params = readOptionalMap(node, "params", p, ctxt);
            String modelProfileId = readOptionalText(node, "model_profile_id", p);
            String rubric = readOptionalText(node, "rubric", p);
            String referenceAnswer = readOptionalText(node, "reference_answer", p);
            Double passThreshold = readOptionalDouble(node, "pass_threshold", ctxt);
            Boolean includeTrajectory = readOptionalBoolean(node, "include_trajectory", ctxt);
            return new GraderSpec(
                    type,
                    name,
                    weight,
                    rule,
                    params,
                    modelProfileId,
                    rubric,
                    referenceAnswer,
                    passThreshold,
                    includeTrajectory);
        }
    }

    private static String readOptionalText(JsonNode node, String field, JsonParser p)
            throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw MismatchedInputException.from(
                    p, String.class, "Expected string for field: " + field);
        }
        return value.asText();
    }

    private static Double readOptionalDouble(
            JsonNode node, String field, DeserializationContext ctxt) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return ctxt.readTreeAsValue(value, Double.class);
    }

    private static Boolean readOptionalBoolean(
            JsonNode node, String field, DeserializationContext ctxt) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return ctxt.readTreeAsValue(value, Boolean.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readOptionalMap(
            JsonNode node, String field, JsonParser p, DeserializationContext ctxt)
            throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isObject()) {
            throw MismatchedInputException.from(
                    p, Map.class, "Expected object for field: " + field);
        }
        return ctxt.readTreeAsValue(value, Map.class);
    }
}
