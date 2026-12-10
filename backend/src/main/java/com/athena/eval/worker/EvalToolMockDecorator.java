package com.athena.eval.worker;

import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

final class EvalToolMockDecorator {

    private final List<ToolMockRule> mocks;

    EvalToolMockDecorator(List<ToolMockRule> mocks) {
        this.mocks = mocks != null ? List.copyOf(mocks) : List.of();
    }

    ToolExecutionResult match(String name, Map<String, Object> arguments) {
        for (ToolMockRule mock : mocks) {
            if (mock == null || !Objects.equals(name, mock.toolName())) {
                continue;
            }
            if (mock.match() != null && !matches(mock.match(), arguments)) {
                continue;
            }
            ToolMockResponse response = mock.response();
            if (response == null) {
                throw new IllegalArgumentException("eval_tool_mock_response_required");
            }
            String output = response.output();
            ToolExecutionResult result = switch (response.status()) {
                case "success" -> ToolExecutionResult.ok(
                        output, Map.of("status", "success", "summary", output, "truncated", false));
                case "error", "failed" -> ToolExecutionResult.error(
                        response.effectiveErrorCode(), output);
                default -> throw new IllegalArgumentException("eval_tool_mock_status_invalid");
            };
            return new ToolExecutionResult(
                    result.success(),
                    result.outputText(),
                    result.errorCode(),
                    result.outcome(),
                    true);
        }
        return null;
    }

    private static boolean matches(ToolMockMatch condition, Map<String, Object> arguments) {
        Map<String, Object> expected = condition.args();
        if (expected != null && !expected.equals(arguments)) {
            return false;
        }
        Map<String, String> regexes = condition.argsRegex();
        if (regexes != null) {
            for (var entry : regexes.entrySet()) {
                String regex = entry.getValue();
                if (regex == null) {
                    throw new IllegalArgumentException("eval_tool_mock_match_invalid");
                }
                Object actual = arguments != null ? arguments.get(entry.getKey()) : null;
                try {
                    if (actual == null || !Pattern.matches(regex, actual.toString())) {
                        return false;
                    }
                } catch (PatternSyntaxException ex) {
                    throw new IllegalArgumentException("eval_tool_mock_match_invalid", ex);
                }
            }
        }
        return true;
    }
}
