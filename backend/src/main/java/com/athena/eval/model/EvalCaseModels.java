package com.athena.eval.model;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.athena.eval.entity.EvalCaseDraftEntity;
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

/**
 * 评测用例强类型结构定义（草稿 JSONB、冻结快照 payload_json 与 API 请求/响应共用）。
 */
public final class EvalCaseModels {

    private EvalCaseModels() {
    }

    /**
     * 评测集版本冻结用例的完整快照载荷（映射 eval_version_cases.payload_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EvalCasePayload(
            String caseId,
            String caseKey,
            String title,
            String category,
            String severity,
            @Valid ContextSetup contextSetup,
            List<@Valid EvalTurn> turns,
            List<@Valid ToolMockRule> toolMocks,
            @Valid ApprovalPolicy approvalPolicy,
            List<@Valid GraderSpec> graders) {

        public static final EvalCasePayload EMPTY = new EvalCasePayload(
                null,
                null,
                null,
                null,
                null,
                ContextSetup.EMPTY,
                List.of(),
                List.of(),
                ApprovalPolicy.EMPTY,
                List.of());

        public EvalCasePayload {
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
                    draft.getContextSetup(),
                    draft.getTurns(),
                    draft.getToolMocks(),
                    draft.getApprovalPolicy(),
                    draft.getGraders());
        }
    }

    /**
     * 用例上下文初始化配置（映射 context_setup_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ContextSetup(
            String projectId,
            List<String> defaultSkillIds,
            List<String> knowledgeBaseIds,
            List<@Valid AttachmentRef> attachments,
            List<@Valid InitialMemory> initialMemories) {

        public static final ContextSetup EMPTY = new ContextSetup(null, List.of(), List.of(), List.of(), List.of());

        public ContextSetup {
            projectId = normalizeBlank(projectId);
            defaultSkillIds = copyNonBlankStrings(defaultSkillIds);
            knowledgeBaseIds = copyNonBlankStrings(knowledgeBaseIds);
            attachments = copyList(attachments);
            initialMemories = copyList(initialMemories);
        }
    }

    /**
     * 附件引用，反序列化时兼容纯字符串 file_id 与对象 {"file_id": "..."} 两种写法。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = AttachmentRefDeserializer.class)
    public record AttachmentRef(@NotBlank String fileId) {

        public AttachmentRef {
            fileId = normalizeBlank(fileId);
        }
    }

    /**
     * 评测会话初始化记忆条目。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InitialMemory(
            @NotBlank String content,
            @Pattern(regexp = "^(?i)(personal|project)$", message = "scope must be personal or project") String scope,
            String category,
            Boolean pinned) {

        public InitialMemory {
            content = normalizeBlank(content);
            String normalizedScope = normalizeBlank(scope);
            scope = normalizedScope != null ? normalizedScope.toLowerCase(Locale.ROOT) : "personal";
            String normalizedCategory = normalizeBlank(category);
            category = normalizedCategory != null ? normalizedCategory : "fact";
            pinned = pinned != null ? pinned : Boolean.FALSE;
        }
    }

    /**
     * 用例对话轮次，反序列化时兼容纯字符串简写与对象写法。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonDeserialize(using = EvalTurnDeserializer.class)
    public record EvalTurn(
            @Pattern(regexp = "^user$", message = "role must be user") String role,
            @NotBlank String content,
            @Pattern(regexp = "^on_waiting_for_input$", message = "trigger must be on_waiting_for_input") String trigger) {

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

    /**
     * 工具 Mock 拦截规则。
     */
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

    /**
     * 工具 Mock 参数匹配条件（仅允许 args 与 args_regex）。
     */
    @JsonIgnoreProperties(ignoreUnknown = false)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMockMatch(Map<String, Object> args, Map<String, String> argsRegex) {

        public ToolMockMatch {
            args = args != null ? copyMap(args) : null;
            argsRegex = argsRegex != null ? copyMap(argsRegex) : null;
        }
    }

    /**
     * 工具 Mock 返回体。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolMockResponse(
            @Pattern(regexp = "^(success|error|failed)$", message = "status must be success, error, or failed") String status,
            String output,
            String errorCode) {

        public ToolMockResponse {
            String normalizedStatus = normalizeBlank(status);
            status = normalizedStatus != null ? normalizedStatus : "success";
            output = output != null ? output : "";
            errorCode = normalizeBlank(errorCode);
        }

        public String effectiveErrorCode() {
            return errorCode != null ? errorCode : "eval_mock_error";
        }
    }

    /**
     * 评测中断与审批自动响应策略（映射 approval_policy_json）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalPolicy(
            @Pattern(regexp = "^(approve|reject|fail)$", message = "default_action must be approve, reject, or fail") String defaultAction,
            String defaultInputAnswer,
            List<String> inputAnswers,
            List<@Valid ApprovalRule> rules) {

        public static final ApprovalPolicy EMPTY = new ApprovalPolicy(null, null, List.of(), List.of());

        public ApprovalPolicy {
            defaultAction = normalizeBlank(defaultAction);
            defaultInputAnswer = normalizeBlank(defaultInputAnswer);
            inputAnswers = copyNonBlankStrings(inputAnswers);
            rules = copyList(rules);
        }

        public String effectiveDefaultAction() {
            return defaultAction != null ? defaultAction : "fail";
        }
    }

    /**
     * 针对单个工具的审批策略规则。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApprovalRule(
            @NotBlank String toolName,
            @NotBlank @Pattern(regexp = "^(approve|reject|fail)$", message = "action must be approve, reject, or fail") String action,
            String comment) {

        public ApprovalRule {
            toolName = normalizeBlank(toolName);
            action = normalizeBlank(action);
            comment = comment != null ? comment : "";
        }
    }

    /**
     * 评分器定义（支持确定性 rule 与 llm_judge 两类评分器）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GraderSpec(
            @Pattern(regexp = "^(?i)(rule|llm_judge)$", message = "type must be rule or llm_judge") String type,
            String name,
            @DecimalMin(value = "0.0", inclusive = false, message = "weight must be > 0") Double weight,
            String rule,
            Map<String, Object> params,
            String modelProfileId,
            String rubric,
            String referenceAnswer,
            @DecimalMin("0.0") @DecimalMax("1.0") Double passThreshold) {

        public GraderSpec {
            String normalizedType = normalizeBlank(type);
            type = normalizedType != null ? normalizedType.toLowerCase(Locale.ROOT) : "rule";
            name = normalizeBlank(name);
            rule = normalizeBlank(rule);
            params = params != null ? copyMap(params) : null;
            modelProfileId = normalizeBlank(modelProfileId);
            rubric = normalizeBlank(rubric);
            referenceAnswer = normalizeBlank(referenceAnswer);
        }

        public boolean isLlmJudge() {
            return "llm_judge".equalsIgnoreCase(type);
        }

        public String effectiveName(int index) {
            return name != null ? name : type + "_" + (index + 1);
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

        public static GraderSpec rule(String name, String rule, Map<String, Object> params) {
            return new GraderSpec("rule", name, null, rule, params, null, null, null, null);
        }

        public static GraderSpec llmJudge(String name, String rubric) {
            return new GraderSpec("llm_judge", name, null, null, null, null, rubric, null, null);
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
}
