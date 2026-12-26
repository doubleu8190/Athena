package com.athena.eval.model;

import com.athena.eval.enums.EvalGraderType;
import com.athena.eval.grader.EvalCelAssertionEngine;
import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.athena.config.JacksonConfig;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.web.DomainException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.http.HttpStatus;

/**
 * 评测用例配置领域校验器：在草稿创建/更新与批量导入入口统一拦截非法结构与规则参数。
 */
public final class EvalCaseValidator {

    public static final int MAX_CASE_KEY_LENGTH = 128;
    public static final int MAX_TITLE_LENGTH = 255;
    public static final int MAX_CATEGORY_LENGTH = 64;

    private static final EvalCelAssertionEngine CEL_ENGINE = new EvalCelAssertionEngine();
    private static final JsonSchemaFactory SCHEMA_FACTORY =
            JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    private static final ObjectMapper JSON = JacksonConfig.sharedJsonMapper();

    private EvalCaseValidator() {
    }

    public static void validateMetadata(
            String caseKey, String title, String category, String memberPath) {
        validateCaseKey(caseKey, memberPath);
        validateTitle(title, memberPath);
        validateCategory(category, memberPath);
    }

    public static void validateCaseKey(String caseKey, String memberPath) {
        if (caseKey == null || caseKey.isBlank()) {
            throw invalid("eval_case_key_invalid", "case_key", memberPath);
        }
        if (codePointLength(caseKey) > MAX_CASE_KEY_LENGTH) {
            throw invalid("eval_case_key_too_long", "case_key", memberPath);
        }
    }

    public static void validateTitle(String title, String memberPath) {
        if (title == null || title.isBlank()) {
            throw invalid("eval_case_title_invalid", "title", memberPath);
        }
        if (codePointLength(title) > MAX_TITLE_LENGTH) {
            throw invalid("eval_case_title_too_long", "title", memberPath);
        }
    }

    public static void validateCategory(String category, String memberPath) {
        if (category != null && codePointLength(category) > MAX_CATEGORY_LENGTH) {
            throw invalid("eval_case_category_too_long", "category", memberPath);
        }
    }

    private static int codePointLength(String value) {
        String trimmed = value.trim();
        return trimmed.codePointCount(0, trimmed.length());
    }

    public static void validateContextSetup(ContextSetup contextSetup) {
        if (contextSetup == null) {
            return;
        }
        for (AttachmentRef attachment : contextSetup.attachments()) {
            if (attachment == null || attachment.fileId() == null) {
                throw invalid("eval_case_context_setup_invalid");
            }
        }
        for (InitialMemory memory : contextSetup.initialMemories()) {
            if (memory == null || memory.content() == null || memory.scope() == null) {
                throw invalid("eval_case_context_setup_invalid");
            }
        }
    }

    public static void validateTurns(List<EvalTurn> turns) {
        if (turns == null) {
            return;
        }
        for (EvalTurn turn : turns) {
            if (turn == null
                    || turn.content() == null
                    || !"user".equals(turn.role())
                    || (turn.trigger() != null && !"on_waiting_for_input".equals(turn.trigger()))) {
                throw invalid("eval_case_turns_invalid");
            }
        }
    }

    public static void validateToolMocks(List<ToolMockRule> toolMocks) {
        if (toolMocks == null) {
            return;
        }
        for (ToolMockRule mock : toolMocks) {
            validateToolMockRule(mock);
        }
    }

    private static void validateToolMockRule(ToolMockRule mock) {
        if (mock == null
                || mock.toolName() == null
                || mock.response() == null
                || mock.response().status() == null) {
            throw invalid("eval_case_tool_mocks_invalid");
        }
        if (mock.match() == null || mock.match().argsRegex() == null) {
            return;
        }
        for (Map.Entry<String, String> entry : mock.match().argsRegex().entrySet()) {
            validateArgsRegexEntry(entry);
        }
    }

    private static void validateArgsRegexEntry(Map.Entry<String, String> entry) {
        if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
            throw invalid("eval_case_tool_mocks_invalid");
        }
        try {
            Pattern.compile(entry.getValue());
        } catch (PatternSyntaxException ex) {
            throw invalid("eval_case_tool_mocks_invalid");
        }
    }

    public static void validateApprovalPolicy(ApprovalPolicy policy) {
        if (policy == null) {
            return;
        }
        for (ApprovalRule rule : policy.rules()) {
            if (rule == null || rule.toolName() == null || rule.action() == null) {
                throw invalid("eval_case_approval_policy_invalid");
            }
        }
    }

    public static void validateGraders(List<GraderSpec> graders) {
        if (graders == null) {
            return;
        }
        for (GraderSpec grader : graders) {
            validateGraderSpec(grader);
        }
    }

    private static void validateGraderSpec(GraderSpec grader) {
        if (grader == null
                || (grader.type() != EvalGraderType.RULE
                        && grader.type() != EvalGraderType.LLM_JUDGE)) {
            throw invalid("eval_case_graders_invalid");
        }
        if (grader.weight() != null
                && (!Double.isFinite(grader.weight()) || grader.weight() <= 0.0)) {
            throw invalid("eval_case_graders_invalid");
        }
        if (grader.isLlmJudge()) {
            validateLlmJudgeThreshold(grader.passThreshold());
        } else {
            validateRuleGrader(grader);
        }
    }

    private static void validateLlmJudgeThreshold(Double passThreshold) {
        if (passThreshold != null
                && (!Double.isFinite(passThreshold)
                        || passThreshold < 0.0
                        || passThreshold > 1.0)) {
            throw invalid("eval_case_graders_invalid");
        }
    }

    private static void validateRuleGrader(GraderSpec grader) {
        if (grader.rule() == null) {
            throw invalid("eval_case_graders_invalid");
        }
        Map<String, Object> params = grader.safeParams();
        switch (grader.rule()) {
            case REGEX_MATCH -> validateRegexParam(params.get("pattern"));
            case TOOL_CALLED, TOOL_NOT_CALLED -> validateToolNameParam(params.get("tool_name"));
            case MAX_LATENCY_MS -> validateNonNegativeLongParam(params, "max_ms");
            case MAX_TOKENS -> validateNonNegativeIntParam(params, "max_tokens");
            case MAX_SUPERSTEPS -> validateNonNegativeIntParam(params, "max_supersteps");
            case CEL_ASSERTION -> validateCelAssertionParam(params.get("expr"));
            case CHANNEL_SCHEMA_VALID -> validateChannelSchemaParam(params);
            case CONTAINS_KEYWORDS,
                 NOT_CONTAINS,
                 NODE_VISITED,
                 NODE_NOT_VISITED,
                 NODE_ORDER,
                 SUBGRAPH_VISITED,
                 MAX_COST_USD,
                 INTERRUPT_ASSERTION -> {
                // 允许空集合或可选参数
            }
        }
    }

    private static void validateCelAssertionParam(Object rawExpr) {
        if (!(rawExpr instanceof String expr) || expr.isBlank()) {
            throw invalid("eval_case_cel_assertion_invalid");
        }
        EvalCelAssertionEngine.ValidationResult res = CEL_ENGINE.validateBoolean(expr);
        if (!res.valid()) {
            throw invalid("eval_case_cel_assertion_invalid", "expr", res.errorMessage());
        }
    }

    private static void validateChannelSchemaParam(Map<String, Object> params) {
        Object channel = params.get("channel");
        Object schema = params.get("json_schema");
        if (!(channel instanceof String s) || s.isBlank() || schema == null) {
            throw invalid("eval_case_channel_schema_invalid");
        }
        try {
            SCHEMA_FACTORY.getSchema(JSON.valueToTree(schema));
        } catch (Exception e) {
            throw invalid("eval_case_channel_schema_invalid", "json_schema", e.getMessage());
        }
    }

    private static void validateRegexParam(Object rawPattern) {
        if (!(rawPattern instanceof String pattern) || pattern.isEmpty()) {
            throw invalid("eval_case_graders_invalid");
        }
        try {
            Pattern.compile(pattern, Pattern.DOTALL);
        } catch (PatternSyntaxException ex) {
            throw invalid("eval_case_graders_invalid");
        }
    }

    private static void validateToolNameParam(Object rawToolName) {
        if (!(rawToolName instanceof String toolName) || toolName.isBlank()) {
            throw invalid("eval_case_graders_invalid");
        }
    }

    private static void validateNonNegativeLongParam(Map<String, Object> params, String key) {
        if (params.containsKey(key)
                && (!(params.get(key) instanceof Number n) || n.longValue() < 0)) {
            throw invalid("eval_case_graders_invalid");
        }
    }

    private static void validateNonNegativeIntParam(Map<String, Object> params, String key) {
        if (params.containsKey(key)
                && (!(params.get(key) instanceof Number n) || n.intValue() < 0)) {
            throw invalid("eval_case_graders_invalid");
        }
    }

    private static DomainException invalid(String code) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
    }

    private static DomainException invalid(String code, String field, String memberPath) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code, field, memberPath);
    }
}
