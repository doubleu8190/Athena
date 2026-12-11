package com.athena.eval.worker;

import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

final class EvalToolMockDecorator {

    private final List<CompiledRule> rules;

    EvalToolMockDecorator(List<ToolMockRule> mocks) {
        if (mocks == null || mocks.isEmpty()) {
            this.rules = List.of();
            return;
        }
        List<CompiledRule> compiled = new ArrayList<>(mocks.size());
        for (ToolMockRule mock : mocks) {
            if (mock == null || mock.toolName() == null) {
                continue;
            }
            ToolMockResponse response = mock.response();
            if (response == null) {
                throw new IllegalArgumentException("eval_tool_mock_response_required");
            }
            ToolExecutionResult mockedResult = buildMockedResult(response);
            ToolMockMatch condition = mock.match();
            Map<String, Object> expectedArgs =
                    condition != null && condition.args() != null && !condition.args().isEmpty()
                            ? condition.args()
                            : null;
            Map<String, Pattern> argPatterns =
                    compilePatterns(condition != null ? condition.argsRegex() : null);
            compiled.add(new CompiledRule(mock.toolName(), expectedArgs, argPatterns, mockedResult));
        }
        this.rules = List.copyOf(compiled);
    }

    ToolExecutionResult match(String name, Map<String, Object> arguments) {
        for (CompiledRule rule : rules) {
            if (Objects.equals(name, rule.toolName()) && rule.matches(arguments)) {
                return rule.result();
            }
        }
        return null;
    }

    private static ToolExecutionResult buildMockedResult(ToolMockResponse response) {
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

    private static Map<String, Pattern> compilePatterns(Map<String, String> regexes) {
        if (regexes == null || regexes.isEmpty()) {
            return null;
        }
        Map<String, Pattern> compiled = new LinkedHashMap<>(regexes.size());
        for (var entry : regexes.entrySet()) {
            String key = entry.getKey();
            String regex = entry.getValue();
            if (key == null || key.isBlank() || regex == null) {
                throw new IllegalArgumentException("eval_tool_mock_match_invalid");
            }
            try {
                compiled.put(key, Pattern.compile(regex));
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException("eval_tool_mock_match_invalid", ex);
            }
        }
        return Collections.unmodifiableMap(compiled);
    }

    private record CompiledRule(
            String toolName,
            Map<String, Object> expectedArgs,
            Map<String, Pattern> argPatterns,
            ToolExecutionResult result) {

        boolean matches(Map<String, Object> arguments) {
            if (expectedArgs != null && (arguments == null || !mapSubsetMatches(expectedArgs, arguments))) {
                return false;
            }
            if (argPatterns != null) {
                for (var entry : argPatterns.entrySet()) {
                    Object actual = arguments != null ? arguments.get(entry.getKey()) : null;
                    if (actual == null || !entry.getValue().matcher(actual.toString()).find()) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    private static boolean mapSubsetMatches(Map<?, ?> expected, Map<?, ?> actual) {
        for (var entry : expected.entrySet()) {
            Object key = entry.getKey();
            if (!actual.containsKey(key) || !valueMatches(entry.getValue(), actual.get(key))) {
                return false;
            }
        }
        return true;
    }

    private static boolean valueMatches(Object expected, Object actual) {
        if (expected == actual) {
            return true;
        }
        if (expected == null || actual == null) {
            return false;
        }
        if (expected instanceof Map<?, ?> expectedMap && actual instanceof Map<?, ?> actualMap) {
            return mapSubsetMatches(expectedMap, actualMap);
        }
        if (expected instanceof List<?> expectedList && actual instanceof List<?> actualList) {
            if (expectedList.size() != actualList.size()) {
                return false;
            }
            for (int i = 0; i < expectedList.size(); i++) {
                if (!valueMatches(expectedList.get(i), actualList.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected instanceof Number expectedNum && actual instanceof Number actualNum) {
            return numbersEqual(expectedNum, actualNum);
        }
        return expected.equals(actual);
    }

    private static boolean numbersEqual(Number a, Number b) {
        BigDecimal bdA = toFiniteBigDecimal(a);
        BigDecimal bdB = toFiniteBigDecimal(b);
        if (bdA != null && bdB != null) {
            return bdA.compareTo(bdB) == 0;
        }
        return Double.compare(a.doubleValue(), b.doubleValue()) == 0;
    }

    private static BigDecimal toFiniteBigDecimal(Number number) {
        if (number instanceof BigDecimal bd) {
            return bd;
        }
        if (number instanceof BigInteger bi) {
            return new BigDecimal(bi);
        }
        if (number instanceof Byte
                || number instanceof Short
                || number instanceof Integer
                || number instanceof Long) {
            return BigDecimal.valueOf(number.longValue());
        }
        double d = number.doubleValue();
        return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
    }
}
