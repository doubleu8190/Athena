package com.athena.eval.worker;

import com.athena.eval.model.EvalCaseModels.ToolMockMatch;
import com.athena.eval.model.EvalCaseModels.ToolMockResponse;
import com.athena.eval.model.EvalCaseModels.ToolMockRule;
import com.athena.run.worker.ToolExecutionBridge.ToolExecutionResult;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptTarget;
import com.athena.run.worker.ToolExecutionBridge.ToolInterceptor;
import com.athena.tool.model.ToolModels;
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

final class EvalToolMockDecorator implements ToolInterceptor {

    static final String MODE_MOCK_EXTERNAL = "MOCK_EXTERNAL";
    static final String MODE_READ_ONLY_LIVE = "READ_ONLY_LIVE";
    static final String MODE_LIVE_WITH_MOCK = "LIVE_WITH_MOCK";

    private final List<CompiledRule> rules;
    private final String toolExecutionMode;

    EvalToolMockDecorator(List<ToolMockRule> mocks) {
        this(mocks, MODE_LIVE_WITH_MOCK);
    }

    EvalToolMockDecorator(List<ToolMockRule> mocks, String toolExecutionMode) {
        this.toolExecutionMode = normalizeMode(toolExecutionMode);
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

    @Override
    public ToolExecutionResult intercept(String name, Map<String, Object> arguments) {
        return intercept(name, arguments, ToolInterceptTarget.BUILTIN);
    }

    @Override
    public ToolExecutionResult intercept(
            String name, Map<String, Object> arguments, ToolInterceptTarget target) {
        ToolExecutionResult mocked = match(name, arguments);
        if (mocked != null) {
            return mocked;
        }
        if (target == null || !target.externalMcp()) {
            return null;
        }
        if (MODE_LIVE_WITH_MOCK.equals(toolExecutionMode)) {
            return null;
        }
        String effectiveLevel = ToolModels.normalizeSideEffectLevel(target.sideEffectLevel());
        if (MODE_READ_ONLY_LIVE.equals(toolExecutionMode)
                && ToolModels.SIDE_EFFECT_READ_ONLY.equals(effectiveLevel)) {
            return null;
        }
        return ToolExecutionResult.error(
                "eval_tool_execution_blocked",
                "评测工具执行策略 ("
                        + toolExecutionMode
                        + ") 禁止真实调用未 Mock 的外部 MCP 工具: "
                        + name
                        + " (side_effect_level="
                        + effectiveLevel
                        + ")");
    }

    ToolExecutionResult match(String name, Map<String, Object> arguments) {
        for (CompiledRule rule : rules) {
            if (Objects.equals(name, rule.toolName()) && rule.matches(arguments)) {
                return rule.result();
            }
        }
        return null;
    }

    private static String normalizeMode(String rawMode) {
        if (rawMode == null || rawMode.isBlank()) {
            return MODE_MOCK_EXTERNAL;
        }
        String normalized = rawMode.trim().toUpperCase(java.util.Locale.ROOT);
        if (MODE_MOCK_EXTERNAL.equals(normalized)
                || MODE_READ_ONLY_LIVE.equals(normalized)
                || MODE_LIVE_WITH_MOCK.equals(normalized)) {
            return normalized;
        }
        // Fail-Closed: 非法或未识别策略按最严格的 MOCK_EXTERNAL 处理
        return MODE_MOCK_EXTERNAL;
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
