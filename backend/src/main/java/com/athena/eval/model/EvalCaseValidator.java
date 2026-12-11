package com.athena.eval.model;

import com.athena.eval.model.EvalCaseModels.ApprovalPolicy;
import com.athena.eval.model.EvalCaseModels.ApprovalRule;
import com.athena.eval.model.EvalCaseModels.AttachmentRef;
import com.athena.eval.model.EvalCaseModels.ContextSetup;
import com.athena.eval.model.EvalCaseModels.EvalTurn;
import com.athena.eval.model.EvalCaseModels.GraderSpec;
import com.athena.eval.model.EvalCaseModels.InitialMemory;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.web.DomainException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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

    private static final Set<String> VALID_MEMORY_SCOPES = Set.of("personal", "project");
    private static final Set<String> VALID_MOCK_STATUSES = Set.of("success", "error", "failed");
    private static final Set<String> VALID_APPROVAL_ACTIONS = Set.of("approve", "reject", "fail");
    private static final Set<String> VALID_GRADER_TYPES = Set.of("rule", "llm_judge");
    private static final Set<String> VALID_RULES =
            Set.of(
                    "contains_keywords",
                    "not_contains",
                    "regex_match",
                    "tool_called",
                    "tool_not_called",
                    "max_latency_ms",
                    "max_tokens");

    private EvalCaseValidator() {}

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
            if (memory == null
                    || memory.content() == null
                    || !VALID_MEMORY_SCOPES.contains(memory.scope())) {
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
            if (mock == null
                    || mock.toolName() == null
                    || mock.response() == null
                    || !VALID_MOCK_STATUSES.contains(mock.response().status())) {
                throw invalid("eval_case_tool_mocks_invalid");
            }
            if (mock.match() != null && mock.match().argsRegex() != null) {
                for (Map.Entry<String, String> entry : mock.match().argsRegex().entrySet()) {
                    if (entry.getKey() == null
                            || entry.getKey().isBlank()
                            || entry.getValue() == null) {
                        throw invalid("eval_case_tool_mocks_invalid");
                    }
                    try {
                        Pattern.compile(entry.getValue());
                    } catch (PatternSyntaxException ex) {
                        throw invalid("eval_case_tool_mocks_invalid");
                    }
                }
            }
        }
    }

    public static void validateApprovalPolicy(ApprovalPolicy policy) {
        if (policy == null) {
            return;
        }
        if (policy.defaultAction() != null
                && !VALID_APPROVAL_ACTIONS.contains(policy.defaultAction())) {
            throw invalid("eval_case_approval_policy_invalid");
        }
        for (ApprovalRule rule : policy.rules()) {
            if (rule == null
                    || rule.toolName() == null
                    || rule.action() == null
                    || !VALID_APPROVAL_ACTIONS.contains(rule.action())) {
                throw invalid("eval_case_approval_policy_invalid");
            }
        }
    }

    public static void validateGraders(List<GraderSpec> graders) {
        if (graders == null) {
            return;
        }
        for (GraderSpec grader : graders) {
            if (grader == null || !VALID_GRADER_TYPES.contains(grader.type())) {
                throw invalid("eval_case_graders_invalid");
            }
            if (grader.weight() != null
                    && (!Double.isFinite(grader.weight()) || grader.weight() <= 0.0)) {
                throw invalid("eval_case_graders_invalid");
            }
            if (grader.isLlmJudge()) {
                if (grader.passThreshold() != null
                        && (!Double.isFinite(grader.passThreshold())
                                || grader.passThreshold() < 0.0
                                || grader.passThreshold() > 1.0)) {
                    throw invalid("eval_case_graders_invalid");
                }
            } else {
                validateRuleGrader(grader);
            }
        }
    }

    private static void validateRuleGrader(GraderSpec grader) {
        String rule = grader.rule() != null ? grader.rule().toLowerCase(Locale.ROOT) : "";
        if (!VALID_RULES.contains(rule)) {
            throw invalid("eval_case_graders_invalid");
        }
        Map<String, Object> params = grader.safeParams();
        switch (rule) {
            case "regex_match" -> {
                if (!(params.get("pattern") instanceof String pattern) || pattern.isEmpty()) {
                    throw invalid("eval_case_graders_invalid");
                }
                try {
                    Pattern.compile(pattern, Pattern.DOTALL);
                } catch (PatternSyntaxException ex) {
                    throw invalid("eval_case_graders_invalid");
                }
            }
            case "tool_called", "tool_not_called" -> {
                if (!(params.get("tool_name") instanceof String toolName) || toolName.isBlank()) {
                    throw invalid("eval_case_graders_invalid");
                }
            }
            case "max_latency_ms" -> {
                if (params.containsKey("max_ms")
                        && (!(params.get("max_ms") instanceof Number n) || n.longValue() < 0)) {
                    throw invalid("eval_case_graders_invalid");
                }
            }
            case "max_tokens" -> {
                if (params.containsKey("max_tokens")
                        && (!(params.get("max_tokens") instanceof Number n) || n.intValue() < 0)) {
                    throw invalid("eval_case_graders_invalid");
                }
            }
            default -> {
                // contains_keywords / not_contains 允许空关键词列表，无需额外必填校验
            }
        }
    }

    private static DomainException invalid(String code) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code);
    }

    private static DomainException invalid(String code, String field, String memberPath) {
        return new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, code, field, memberPath);
    }
}
