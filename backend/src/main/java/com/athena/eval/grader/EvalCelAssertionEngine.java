package com.athena.eval.grader;

import dev.cel.common.CelAbstractSyntaxTree;
import dev.cel.common.CelOptions;
import dev.cel.common.CelValidationException;
import dev.cel.common.types.ListType;
import dev.cel.common.types.MapType;
import dev.cel.common.types.SimpleType;
import dev.cel.compiler.CelCompiler;
import dev.cel.compiler.CelCompilerFactory;
import dev.cel.runtime.CelEvaluationException;
import dev.cel.runtime.CelRuntime;
import dev.cel.runtime.CelRuntimeFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class EvalCelAssertionEngine {

    private static final int MAX_PARSE_RECURSION_DEPTH = 32;

    private final CelCompiler compiler;
    private final CelRuntime runtime;
    private final ConcurrentHashMap<String, CelRuntime.Program> programCache = new ConcurrentHashMap<>();

    public record ValidationResult(boolean valid, String errorMessage) {
        public static ValidationResult ok() {
            return new ValidationResult(true, null);
        }

        public static ValidationResult error(String message) {
            return new ValidationResult(false, message);
        }
    }

    public EvalCelAssertionEngine() {
        MapType dynMap = MapType.create(SimpleType.STRING, SimpleType.DYN);
        ListType dynList = ListType.create(SimpleType.DYN);
        CelOptions options = CelOptions.current()
                .enableUnsignedLongs(false)
                .maxParseRecursionDepth(MAX_PARSE_RECURSION_DEPTH)
                .build();
        this.compiler = CelCompilerFactory.standardCelCompilerBuilder()
                .setOptions(options)
                .addVar("state", dynMap)
                .addVar("reply", SimpleType.STRING)
                .addVar("trajectory", dynMap)
                .addVar("tools", dynList)
                .addVar("metrics", dynMap)
                .build();
        this.runtime = CelRuntimeFactory.standardCelRuntimeBuilder()
                .setOptions(options)
                .build();
    }

    public ValidationResult validateBoolean(String expr) {
        if (expr == null || expr.isBlank()) {
            return ValidationResult.error("CEL 表达式不能为空");
        }
        try {
            CelAbstractSyntaxTree ast = compiler.compile(expr).getAst();
            var actual = ast.getResultType();
            if (!SimpleType.BOOL.equals(actual)) {
                return ValidationResult.error("CEL 断言返回类型必须为 bool，实际为 " + actual.name());
            }
            return ValidationResult.ok();
        } catch (CelValidationException e) {
            return ValidationResult.error(e.getMessage());
        }
    }

    public boolean evalBoolean(
            String expr,
            Map<String, Object> state,
            String reply,
            Map<String, Object> trajectory,
            List<Map<String, Object>> tools,
            Map<String, Object> metrics) {
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("CEL 表达式不能为空");
        }
        CelRuntime.Program program = programCache.computeIfAbsent(expr, this::compileProgram);
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("state", normalizeValue(state == null ? Map.of() : state));
        bindings.put("reply", reply == null ? "" : reply);
        bindings.put("trajectory", normalizeValue(trajectory == null ? Map.of() : trajectory));
        bindings.put("tools", normalizeValue(tools == null ? List.of() : tools));
        bindings.put("metrics", normalizeValue(metrics == null ? Map.of() : metrics));
        try {
            Object result = program.eval(bindings);
            if (result instanceof Boolean b) {
                return b;
            }
            throw new IllegalStateException("CEL 断言结果非布尔值: " + result);
        } catch (CelEvaluationException e) {
            throw new IllegalStateException("CEL 断言求值失败: " + e.getMessage(), e);
        }
    }

    private static Object normalizeValue(Object val) {
        if (val instanceof Integer i) {
            return i.longValue();
        }
        if (val instanceof Short s) {
            return s.longValue();
        }
        if (val instanceof Byte b) {
            return b.longValue();
        }
        if (val instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>(map.size());
            map.forEach((k, v) -> out.put(String.valueOf(k), normalizeValue(v)));
            return out;
        }
        if (val instanceof List<?> list) {
            return list.stream().map(EvalCelAssertionEngine::normalizeValue).toList();
        }
        return val;
    }

    private CelRuntime.Program compileProgram(String expr) {
        try {
            CelAbstractSyntaxTree ast = compiler.compile(expr).getAst();
            return runtime.createProgram(ast);
        } catch (CelValidationException | CelEvaluationException e) {
            throw new IllegalArgumentException("Invalid CEL assertion '" + expr + "': " + e.getMessage(), e);
        }
    }
}
