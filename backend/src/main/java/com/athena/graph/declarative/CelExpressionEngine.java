package com.athena.graph.declarative;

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
public class CelExpressionEngine {

    private static final int MAX_AST_NODE_COUNT = 256;
    private static final int MAX_PARSE_RECURSION_DEPTH = 32;
    private static final long MAX_RUNTIME_ITERATION_BUDGET = 10_000L;

    private final CelCompiler compiler;
    private final CelRuntime runtime;
    private final ConcurrentHashMap<String, CelRuntime.Program> programCache = new ConcurrentHashMap<>();

    public CelExpressionEngine() {
        MapType dynMap = MapType.create(SimpleType.STRING, SimpleType.DYN);
        CelOptions options = CelOptions.current()
                .enableUnsignedLongs(false)
                .maxParseRecursionDepth(MAX_PARSE_RECURSION_DEPTH)
                .build();
        this.compiler = CelCompilerFactory.standardCelCompilerBuilder()
                .setOptions(options)
                .addVar("state", dynMap)
                .addVar("input", dynMap)
                .addVar("meta", dynMap)
                .build();
        this.runtime = CelRuntimeFactory.standardCelRuntimeBuilder()
                .setOptions(options)
                .build();
    }

    public CelValidationResult validateBoolean(String expr) {
        return validateWithType(expr, SimpleType.BOOL, "bool");
    }

    public CelValidationResult validateList(String expr) {
        return validateWithType(expr, ListType.create(SimpleType.DYN), "list");
    }

    public CelValidationResult validateAny(String expr) {
        if (expr == null || expr.isBlank()) {
            return CelValidationResult.error("表达式不能为空");
        }
        try {
            compiler.compile(expr).getAst();
            return CelValidationResult.ok();
        } catch (CelValidationException e) {
            return CelValidationResult.error(e.getMessage());
        }
    }

    public boolean evalBoolean(
            String expr, Map<String, Object> state, Map<String, Object> input, Map<String, Object> meta) {
        Object result = evalAny(expr, state, input, meta);
        if (result instanceof Boolean bool) {
            return bool;
        }
        if (result instanceof dev.cel.runtime.CelUnknownSet) {
            return false;
        }
        throw new IllegalStateException(
                "CEL expression did not return boolean: " + expr + " (got "
                        + (result == null ? "null" : result.getClass().getName() + "=" + result) + ")");
    }

    @SuppressWarnings("unchecked")
    public List<Object> evalList(
            String expr, Map<String, Object> state, Map<String, Object> input, Map<String, Object> meta) {
        Object result = evalAny(expr, state, input, meta);
        if (result instanceof List<?> list) {
            return (List<Object>) list;
        }
        if (result instanceof dev.cel.runtime.CelUnknownSet) {
            return List.of();
        }
        throw new IllegalStateException("CEL expression did not return list: " + expr);
    }

    public Object evalAny(
            String expr, Map<String, Object> state, Map<String, Object> input, Map<String, Object> meta) {
        if (expr == null || expr.isBlank()) {
            return null;
        }
        CelRuntime.Program program = programCache.computeIfAbsent(expr, this::compileProgram);
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("state", state == null ? Map.of() : state);
        bindings.put("input", input == null ? Map.of() : input);
        bindings.put("meta", meta == null ? Map.of() : meta);
        try {
            return program.eval(bindings);
        } catch (CelEvaluationException e) {
            throw new IllegalStateException("CEL evaluation failed for '" + expr + "': " + e.getMessage(), e);
        }
    }

    public long maxRuntimeBudget() {
        return MAX_RUNTIME_ITERATION_BUDGET;
    }

    private CelValidationResult validateWithType(String expr, dev.cel.common.types.CelType expected, String typeName) {
        if (expr == null || expr.isBlank()) {
            return CelValidationResult.error("表达式不能为空");
        }
        try {
            CelAbstractSyntaxTree ast = compiler.compile(expr).getAst();
            var actual = ast.getResultType();
            if (!expected.equals(actual) && !SimpleType.DYN.equals(actual) && !isCompatibleList(expected, actual)) {
                return CelValidationResult.error(
                        "表达式返回类型应为 " + typeName + "，实际为 " + actual.name());
            }
            return CelValidationResult.ok();
        } catch (CelValidationException e) {
            return CelValidationResult.error(e.getMessage());
        }
    }

    private boolean isCompatibleList(dev.cel.common.types.CelType expected, dev.cel.common.types.CelType actual) {
        return expected.kind() == dev.cel.common.types.CelKind.LIST
                && actual.kind() == dev.cel.common.types.CelKind.LIST;
    }

    private CelRuntime.Program compileProgram(String expr) {
        try {
            CelAbstractSyntaxTree ast = compiler.compile(expr).getAst();
            return runtime.createProgram(ast);
        } catch (CelValidationException | CelEvaluationException e) {
            throw new IllegalArgumentException("Invalid CEL expression '" + expr + "': " + e.getMessage(), e);
        }
    }

    public record CelValidationResult(boolean valid, String errorMessage) {
        public static CelValidationResult ok() {
            return new CelValidationResult(true, null);
        }

        public static CelValidationResult error(String message) {
            return new CelValidationResult(false, message);
        }
    }
}
