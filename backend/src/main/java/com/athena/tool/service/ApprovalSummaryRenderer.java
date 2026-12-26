package com.athena.tool.service;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import org.thymeleaf.context.IExpressionContext;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.engine.AttributeName;
import org.thymeleaf.exceptions.TemplateProcessingException;
import org.thymeleaf.model.IProcessableElementTag;
import org.thymeleaf.processor.IProcessor;
import org.thymeleaf.processor.element.AbstractAttributeTagProcessor;
import org.thymeleaf.processor.element.IElementTagStructureHandler;
import org.thymeleaf.standard.StandardDialect;
import org.thymeleaf.standard.expression.IStandardVariableExpression;
import org.thymeleaf.standard.expression.IStandardVariableExpressionEvaluator;
import org.thymeleaf.standard.expression.StandardExpressionExecutionContext;
import org.thymeleaf.standard.processor.StandardBlockTagProcessor;
import org.thymeleaf.standard.processor.StandardIfTagProcessor;
import org.thymeleaf.standard.processor.StandardUnlessTagProcessor;
import org.thymeleaf.standard.processor.StandardUtextTagProcessor;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.StringTemplateResolver;

@Component
public class ApprovalSummaryRenderer {

    static final int MAX_SUMMARY_CHARS = 1000;
    private static final Logger LOGGER = LoggerFactory.getLogger(ApprovalSummaryRenderer.class);

    private static final String ROOT_VAR_ARGS = "args";
    private static final String ROOT_VAR_RESULT = "result";
    private static final String ELLIPSIS = "…";
    private static final String EACH_ATTRIBUTE_NAME = "each";
    private static final int MAX_EXCEPTION_CAUSE_DEPTH = 16;
    private static final int EACH_PROCESSOR_PRECEDENCE = 200;
    private static final Set<String> RESERVED_LOOP_VARIABLES = Set.of(ROOT_VAR_ARGS, ROOT_VAR_RESULT, "fmt");

    private final TemplateEngine templateEngine = createEngine();

    public String render(String template, Map<String, Object> arguments) {
        return render(template, arguments, null);
    }

    public String render(String template, Map<String, Object> arguments, String source) {
        return renderWithRoot(ROOT_VAR_ARGS, template, arguments, source);
    }

    public String renderResult(String template, Map<String, Object> result, String source) {
        return renderWithRoot(ROOT_VAR_RESULT, template, result, source);
    }

    public void validateTemplate(String template) {
        validateTemplateWithRoot(template, ROOT_VAR_ARGS);
    }

    public void validateResultTemplate(String template) {
        validateTemplateWithRoot(template, ROOT_VAR_RESULT);
    }

    private String renderWithRoot(
            String rootVariable,
            String template,
            Map<String, Object> payload,
            String source) {
        if (template == null || template.isBlank()) {
            return null;
        }
        String cleanedTemplate = ApprovalSummaryText.sanitize(template).trim();
        if (cleanedTemplate.isEmpty() || !isValidTemplate(cleanedTemplate, rootVariable, source)) {
            return null;
        }
        Optional<Map<String, Object>> normalizedPayload = normalizePayloadSafely(payload, rootVariable, source);
        if (normalizedPayload.isEmpty()) {
            return null;
        }

        ApprovalRenderBudget.open();
        BoundedWriter writer = new BoundedWriter();
        try {
            Context context = new Context(Locale.SIMPLIFIED_CHINESE);
            context.setVariable(rootVariable, normalizedPayload.get());
            templateEngine.process(cleanedTemplate, context, writer);
            return finishOutput(writer.content(), false);
        } catch (RuntimeException exception) {
            if (hasLimitCause(exception)) {
                return finishOutput(writer.content(), true);
            }
            LOGGER.warn(
                    "摘要渲染失败 source={} root={} reason={}",
                    source,
                    rootVariable,
                    exception.getClass().getSimpleName());
            return null;
        } finally {
            ApprovalRenderBudget.close();
        }
    }

    private static boolean isValidTemplate(String cleanedTemplate, String rootVariable, String source) {
        try {
            ApprovalTemplateValidator.validate(cleanedTemplate, rootVariable);
            return true;
        } catch (ApprovalTemplateSyntaxException exception) {
            LOGGER.warn(
                    "摘要模板语法无效 source={} root={} reason={}",
                    source,
                    rootVariable,
                    exception.getMessage());
            return false;
        }
    }

    private static Optional<Map<String, Object>> normalizePayloadSafely(
            Map<String, Object> payload, String rootVariable, String source) {
        int maxNodes = ROOT_VAR_RESULT.equals(rootVariable)
                ? ApprovalRenderBudget.MAX_RESULT_NODES
                : ApprovalRenderBudget.MAX_ARGUMENT_NODES;
        try {
            return Optional.of(normalizeArguments(payload, maxNodes));
        } catch (ApprovalRenderLimitException exception) {
            LOGGER.warn(
                    "摘要数据归一化超限 source={} root={} reason={}",
                    source,
                    rootVariable,
                    exception.getMessage());
            return Optional.empty();
        }
    }

    private static void validateTemplateWithRoot(String template, String rootVariable) {
        if (template == null || template.isBlank()) {
            return;
        }
        ApprovalTemplateValidator.validate(ApprovalSummaryText.sanitize(template).trim(), rootVariable);
    }

    private static TemplateEngine createEngine() {
        StringTemplateResolver resolver = new StringTemplateResolver();
        resolver.setTemplateMode(TemplateMode.TEXT);
        resolver.setCacheable(false);
        TemplateEngine engine = new TemplateEngine();
        engine.setTemplateResolver(resolver);
        engine.setDialect(new RestrictedStandardDialect());
        return engine;
    }

    private static String finishOutput(String rendered, boolean limitReached) {
        String cleaned = ApprovalSummaryText.sanitize(rendered);
        if (limitReached) {
            return forceEllipsis(cleaned);
        }
        if (cleaned == null || cleaned.isBlank()) {
            return null;
        }
        return ApprovalSummaryText.truncate(cleaned, MAX_SUMMARY_CHARS);
    }

    private static String forceEllipsis(String rendered) {
        String safe = rendered == null ? "" : rendered;
        if (safe.length() >= MAX_SUMMARY_CHARS) {
            return safe.substring(0, MAX_SUMMARY_CHARS - 1) + ELLIPSIS;
        }
        return safe + ELLIPSIS;
    }

    private static boolean hasLimitCause(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_EXCEPTION_CAUSE_DEPTH; depth++) {
            if (current instanceof ApprovalRenderLimitException
                    || current instanceof BoundedWriter.OutputLimitException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static Map<String, Object> normalizeArguments(Map<String, Object> arguments, int maxNodes) {
        Map<String, Object> source = arguments == null ? Map.of() : arguments;
        NodeCounter counter = new NodeCounter(maxNodes);
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getKey() != null) {
                normalized.put(entry.getKey(), normalize(entry.getValue(), 0, counter));
            }
        }
        return Collections.unmodifiableMap(normalized);
    }

    private static Object normalize(Object value, int depth, NodeCounter counter) {
        counter.increment();
        if (depth > ApprovalRenderBudget.MAX_ARGUMENT_DEPTH) {
            throw new ApprovalRenderLimitException("审批摘要参数嵌套过深");
        }
        return switch (value) {
            case null -> null;
            case Boolean boolValue -> boolValue;
            case Number numberValue -> numberValue;
            case String text -> ApprovalSummaryText.truncate(
                    ApprovalSummaryText.sanitize(text), ApprovalSummaryText.MAX_VALUE_CHARS);
            case List<?> list -> normalizeList(list, depth, counter);
            case Map<?, ?> map -> normalizeMap(map, depth, counter);
            default -> ApprovalSummaryText.format(value);
        };
    }

    private static List<Object> normalizeList(List<?> list, int depth, NodeCounter counter) {
        List<Object> copy = new ArrayList<>(list.size());
        for (Object item : list) {
            copy.add(normalize(item, depth + 1, counter));
        }
        return Collections.unmodifiableList(copy);
    }

    private static Map<String, Object> normalizeMap(Map<?, ?> map, int depth, NodeCounter counter) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey().toString(), normalize(entry.getValue(), depth + 1, counter));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    private static final class NodeCounter {
        private final int maxNodes;
        private int nodes;

        private NodeCounter(int maxNodes) {
            this.maxNodes = maxNodes;
        }

        private void increment() {
            if (++nodes > maxNodes) {
                throw new ApprovalRenderLimitException("审批摘要参数节点数量超过限制");
            }
        }
    }

    private static final class RestrictedStandardDialect extends StandardDialect {

        private RestrictedStandardDialect() {
            setVariableExpressionEvaluator(new RestrictedExpressionEvaluator());
        }

        @Override
        public Set<IProcessor> getProcessors(String dialectPrefix) {
            Set<IProcessor> processors = super.getProcessors(dialectPrefix);
            processors.removeIf(processor -> !isAllowedProcessor(processor));
            processors.add(new RestrictedEachTagProcessor(TemplateMode.TEXT, dialectPrefix));
            return processors;
        }

        private static boolean isAllowedProcessor(IProcessor processor) {
            return processor instanceof StandardIfTagProcessor
                    || processor instanceof StandardUnlessTagProcessor
                    || processor instanceof StandardBlockTagProcessor
                    || processor instanceof StandardUtextTagProcessor;
        }
    }

    private static final class RestrictedExpressionEvaluator
            implements IStandardVariableExpressionEvaluator {

        @Override
        public Object evaluate(
                IExpressionContext context,
                IStandardVariableExpression expression,
                StandardExpressionExecutionContext executionContext) {
            String source = expression.getExpression();
            if (source == null || source.isBlank()) {
                throw new ApprovalTemplateEvaluationException("表达式不能为空");
            }
            String wrapped = source.trim();
            if (!wrapped.startsWith("${")) {
                wrapped = "${" + wrapped + "}";
            }
            ApprovalExpression.Compiled compiled = ApprovalExpression.parseVariable(wrapped, null);
            return compiled.evaluate(context::getVariable, ApprovalRenderBudget.current());
        }
    }

    private static final class RestrictedEachTagProcessor extends AbstractAttributeTagProcessor {

        private RestrictedEachTagProcessor(TemplateMode templateMode, String prefix) {
            super(templateMode, prefix, null, false, EACH_ATTRIBUTE_NAME, true, EACH_PROCESSOR_PRECEDENCE, true);
        }

        @Override
        protected void doProcess(
                ITemplateContext context,
                IProcessableElementTag tag,
                AttributeName attributeName,
                String attributeValue,
                IElementTagStructureHandler structureHandler) {
            String definition = attributeValue.trim();
            int colonIndex = definition.indexOf(':');
            if (colonIndex <= 0) {
                throw new TemplateProcessingException("循环表达式格式无效");
            }
            String variable = definition.substring(0, colonIndex).trim();
            if (!isValidLoopVariable(variable)) {
                throw new TemplateProcessingException("循环变量名无效");
            }
            String wrapped = definition.substring(colonIndex + 1).trim();
            ApprovalExpression.Compiled compiled = ApprovalExpression.parseVariable(wrapped, null);
            Object iterable = compiled.evaluate(context::getVariable, ApprovalRenderBudget.current());
            List<?> items = toList(iterable);
            ApprovalRenderBudget.current().consumeIterations(items.size());
            structureHandler.iterateElement(variable, null, items);
        }

        private static boolean isValidLoopVariable(String variable) {
            return isIdentifier(variable) && !RESERVED_LOOP_VARIABLES.contains(variable);
        }

        private static List<?> toList(Object iterable) {
            if (iterable == null) {
                return List.of();
            }
            if (iterable instanceof List<?> list) {
                return list;
            }
            throw new TemplateProcessingException("th:each 只支持循环列表");
        }

        private static boolean isIdentifier(String value) {
            if (value.isEmpty() || !Character.isJavaIdentifierStart(value.charAt(0))) {
                return false;
            }
            for (int index = 1; index < value.length(); index++) {
                if (!Character.isJavaIdentifierPart(value.charAt(index))) {
                    return false;
                }
            }
            return true;
        }
    }

    private static final class BoundedWriter extends Writer {
        private final StringBuilder buffer = new StringBuilder();

        private static final class OutputLimitException extends RuntimeException {
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            int remaining = ApprovalRenderBudget.MAX_OUTPUT_CHARS - buffer.length();
            if (length > remaining) {
                buffer.append(chars, offset, Math.max(remaining, 0));
                throw new OutputLimitException();
            }
            buffer.append(chars, offset, length);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }

        private String content() {
            return buffer.toString();
        }
    }
}
