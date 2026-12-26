package com.athena.tool.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Set;

final class ApprovalTemplateValidator {

    private static final String DEFAULT_ROOT_VARIABLE = "args";
    private static final String PREPROCESS_DOLLAR_PREFIX = "__${";
    private static final String PREPROCESS_PERCENT_PREFIX = "__%{";
    private static final String INLINE_OUTPUT_OPEN = "[(${";
    private static final String INLINE_OUTPUT_CLOSE = "})]";
    private static final String CONTROL_OPEN = "[#";
    private static final String CONTROL_CLOSE = "[/]";
    private static final String THYMELEAF_PREFIX = "th:";
    private static final String CONTROL_EACH = "each";

    private static final Set<String> RESERVED_LOOP_VARIABLES = Set.of("args", "result", "fmt");
    private static final Set<String> SUPPORTED_CONTROLS = Set.of("if", "unless", CONTROL_EACH);

    private record Block(String loopVariable) {
        private static Block conditional() {
            return new Block(null);
        }

        private boolean hasLoopVariable() {
            return loopVariable != null;
        }
    }

    private record Control(String attribute, String value, int end) {
    }

    private record TokenSlice(String text, int nextPosition) {
    }

    private final String source;
    private final String rootVariable;
    private final Deque<Block> blocks = new ArrayDeque<>();
    private int cursor;

    private ApprovalTemplateValidator(String source, String rootVariable) {
        this.source = source;
        this.rootVariable = rootVariable;
    }

    static void validate(String template) {
        validate(template, DEFAULT_ROOT_VARIABLE);
    }

    static void validate(String template, String rootVariable) {
        if (template == null || template.isBlank()) {
            return;
        }
        if (template.contains(PREPROCESS_DOLLAR_PREFIX) || template.contains(PREPROCESS_PERCENT_PREFIX)) {
            throw new ApprovalTemplateSyntaxException("不支持表达式预处理");
        }
        new ApprovalTemplateValidator(template, rootVariable).scan();
    }

    private void scan() {
        while (cursor < source.length()) {
            int markerIndex = source.indexOf('[', cursor);
            if (markerIndex < 0) {
                break;
            }
            cursor = markerIndex;
            char nextChar = charAt(cursor + 1);
            if (isUnsupportedMarker(nextChar)) {
                throw new ApprovalTemplateSyntaxException("不支持的模板标记（位置 " + cursor + "）");
            }
            if (nextChar == '(') {
                cursor = inlineOutput();
                continue;
            }
            if (nextChar == '#') {
                openControl();
                continue;
            }
            if (source.startsWith(CONTROL_CLOSE, cursor)) {
                closeControl();
                continue;
            }
            throw new ApprovalTemplateSyntaxException("方括号仅用于受支持的模板标记（位置 " + cursor + "）");
        }
        if (!blocks.isEmpty()) {
            throw new ApprovalTemplateSyntaxException("条件或循环块缺少 [/] 结束标记");
        }
    }

    private boolean isUnsupportedMarker(char nextChar) {
        if (nextChar == '[' || nextChar == '!') {
            return true;
        }
        return nextChar == '(' && !source.startsWith(INLINE_OUTPUT_OPEN, cursor);
    }

    private int inlineOutput() {
        int startIndex = cursor + INLINE_OUTPUT_OPEN.length();
        int endIndex = findClosing(source, startIndex, INLINE_OUTPUT_CLOSE);
        ApprovalExpression.Compiled expression = ApprovalExpression.parse(
                source.substring(startIndex, endIndex), allowedVariables(), rootVariable);
        if (!expression.type().isScalar()) {
            throw new ApprovalTemplateSyntaxException("输出表达式必须使用 fmt 或返回标量");
        }
        return endIndex + INLINE_OUTPUT_CLOSE.length();
    }

    private void openControl() {
        Control control = parseControl(cursor);
        if (CONTROL_EACH.equals(control.attribute())) {
            String loopVariable = parseEachVariable(control.value());
            if (RESERVED_LOOP_VARIABLES.contains(loopVariable)) {
                throw new ApprovalTemplateSyntaxException("循环变量不能使用保留名称 " + loopVariable);
            }
            if (allowedVariables().contains(loopVariable)) {
                throw new ApprovalTemplateSyntaxException("循环变量不能重复声明 " + loopVariable);
            }
            blocks.push(new Block(loopVariable));
        } else {
            ApprovalExpression.Compiled expression = ApprovalExpression.parseVariable(
                    control.value(), allowedVariables(), rootVariable);
            if (expression.type() != ApprovalExpression.ValueType.BOOLEAN) {
                throw new ApprovalTemplateSyntaxException(
                        THYMELEAF_PREFIX + control.attribute() + " 条件必须返回布尔值");
            }
            blocks.push(Block.conditional());
        }
        cursor = control.end();
    }

    private String parseEachVariable(String rawExpression) {
        String trimmed = rawExpression.trim();
        int colonIndex = trimmed.indexOf(':');
        if (colonIndex <= 0) {
            throw new ApprovalTemplateSyntaxException("循环必须使用“变量名 : ${列表}”形式");
        }
        String variable = trimmed.substring(0, colonIndex).trim();
        if (!isIdentifier(variable)) {
            throw new ApprovalTemplateSyntaxException("循环变量名不合法");
        }
        String iterable = trimmed.substring(colonIndex + 1).trim();
        ApprovalExpression.parseVariable(iterable, allowedVariables(), rootVariable);
        return variable;
    }

    private void closeControl() {
        if (blocks.isEmpty()) {
            throw new ApprovalTemplateSyntaxException("多余的 [/] 结束标记（位置 " + cursor + "）");
        }
        blocks.pop();
        cursor += CONTROL_CLOSE.length();
    }

    private Control parseControl(int startIndex) {
        int position = skipWhitespace(startIndex + CONTROL_OPEN.length());
        if (!source.startsWith(THYMELEAF_PREFIX, position)) {
            throw new ApprovalTemplateSyntaxException("只支持 th:if、th:unless 和 th:each（位置 " + startIndex + "）");
        }
        TokenSlice nameSlice = readControlName(position + THYMELEAF_PREFIX.length());
        String controlName = nameSlice.text();
        if (!SUPPORTED_CONTROLS.contains(controlName)) {
            throw new ApprovalTemplateSyntaxException("不支持的处理器 " + THYMELEAF_PREFIX + controlName);
        }

        position = skipWhitespace(nameSlice.nextPosition());
        if (charAt(position) != '=') {
            throw new ApprovalTemplateSyntaxException("处理器 " + THYMELEAF_PREFIX + controlName + " 缺少属性值");
        }
        TokenSlice valueSlice = readQuotedAttributeValue(skipWhitespace(position + 1), controlName);
        position = skipWhitespace(valueSlice.nextPosition());
        if (charAt(position) != ']') {
            throw new ApprovalTemplateSyntaxException("处理器 " + THYMELEAF_PREFIX + controlName + " 必须以 ] 结束");
        }
        return new Control(controlName, valueSlice.text(), position + 1);
    }

    private TokenSlice readControlName(int nameStart) {
        int position = nameStart;
        while (position < source.length() && Character.isLetter(source.charAt(position))) {
            position++;
        }
        return new TokenSlice(source.substring(nameStart, position), position);
    }

    private TokenSlice readQuotedAttributeValue(int quoteIndex, String controlName) {
        if (charAt(quoteIndex) != '"') {
            throw new ApprovalTemplateSyntaxException(
                    "处理器 " + THYMELEAF_PREFIX + controlName + " 的属性值必须使用双引号");
        }
        int valueStart = quoteIndex + 1;
        int valueEnd = source.indexOf('"', valueStart);
        if (valueEnd < 0) {
            throw new ApprovalTemplateSyntaxException(
                    "处理器 " + THYMELEAF_PREFIX + controlName + " 的属性值缺少结束双引号");
        }
        return new TokenSlice(source.substring(valueStart, valueEnd), valueEnd + 1);
    }

    private int skipWhitespace(int position) {
        int current = position;
        while (current < source.length() && Character.isWhitespace(source.charAt(current))) {
            current++;
        }
        return current;
    }

    private Set<String> allowedVariables() {
        Set<String> names = new LinkedHashSet<>();
        for (Block block : blocks) {
            if (block.hasLoopVariable()) {
                names.add(block.loopVariable());
            }
        }
        return names;
    }

    private char charAt(int position) {
        return position < source.length() ? source.charAt(position) : '\0';
    }

    private static boolean isIdentifier(String identifier) {
        if (identifier.isEmpty() || !Character.isJavaIdentifierStart(identifier.charAt(0))) {
            return false;
        }
        for (int index = 1; index < identifier.length(); index++) {
            if (!Character.isJavaIdentifierPart(identifier.charAt(index))) {
                return false;
            }
        }
        return true;
    }

    private static int findClosing(String source, int startIndex, String closingToken) {
        char activeQuote = '\0';
        boolean escaped = false;
        for (int index = startIndex; index < source.length(); index++) {
            char currentChar = source.charAt(index);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (currentChar == '\\') {
                escaped = true;
                continue;
            }
            if (activeQuote != '\0') {
                if (currentChar == activeQuote) {
                    activeQuote = '\0';
                }
                continue;
            }
            if (currentChar == '\'' || currentChar == '"') {
                activeQuote = currentChar;
                continue;
            }
            if (source.startsWith(closingToken, index)) {
                return index;
            }
        }
        throw new ApprovalTemplateSyntaxException("内联输出表达式缺少结束标记");
    }
}
