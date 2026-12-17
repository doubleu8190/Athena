package com.athena.tool.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Set;

final class ApprovalTemplateValidator {

    private record Block(String loopVariable) {
    }

    private record Control(String attribute, String value, int end) {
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
        validate(template, "args");
    }

    static void validate(String template, String rootVariable) {
        if (template == null || template.isBlank()) {
            return;
        }
        if (template.contains("__${") || template.contains("__%{")) {
            throw new ApprovalTemplateSyntaxException("不支持表达式预处理");
        }
        new ApprovalTemplateValidator(template, rootVariable).scan();
    }

    private void scan() {
        while (cursor < source.length()) {
            int marker = source.indexOf('[', cursor);
            if (marker < 0) {
                break;
            }
            cursor = marker;
            char next = charAt(cursor + 1);
            if (next == '[' || next == '!' || (next == '(' && !source.startsWith("[(${", cursor))) {
                throw new ApprovalTemplateSyntaxException("不支持的模板标记（位置 " + cursor + "）");
            }
            if (next == '(') {
                cursor = inlineOutput();
            } else if (next == '#') {
                openControl();
            } else if (next == '/' && charAt(cursor + 2) == ']') {
                closeControl();
            } else {
                throw new ApprovalTemplateSyntaxException(
                        "方括号仅用于受支持的模板标记（位置 " + cursor + "）");
            }
        }
        if (!blocks.isEmpty()) {
            throw new ApprovalTemplateSyntaxException("条件或循环块缺少 [/] 结束标记");
        }
    }

    private int inlineOutput() {
        int start = cursor + 4;
        int end = findClosing(source, start, "})]");
        ApprovalExpression.Compiled expression = ApprovalExpression.parse(source.substring(start, end),
                allowedVariables(), rootVariable);
        if (!expression.type().isScalar()) {
            throw new ApprovalTemplateSyntaxException("输出表达式必须使用 fmt 或返回标量");
        }
        return end + 3;
    }

    private void openControl() {
        Control control = parseControl(cursor);
        if ("each".equals(control.attribute())) {
            String variable = parseEachVariable(control.value());
            if ("args".equals(variable) || "result".equals(variable) || "fmt".equals(variable)) {
                throw new ApprovalTemplateSyntaxException("循环变量不能使用保留名称 " + variable);
            }
            if (allowedVariables().contains(variable)) {
                throw new ApprovalTemplateSyntaxException("循环变量不能重复声明 " + variable);
            }
            blocks.push(new Block(variable));
        } else {
            ApprovalExpression.Compiled expression = ApprovalExpression.parseVariable(control.value(),
                    allowedVariables(), rootVariable);
            if (expression.type() != ApprovalExpression.ValueType.BOOLEAN) {
                throw new ApprovalTemplateSyntaxException(
                        "th:" + control.attribute() + " 条件必须返回布尔值");
            }
            blocks.push(new Block(null));
        }
        cursor = control.end();
    }

    private String parseEachVariable(String value) {
        String trimmed = value.trim();
        int colon = trimmed.indexOf(':');
        if (colon <= 0) {
            throw new ApprovalTemplateSyntaxException("循环必须使用“变量名 : ${列表}”形式");
        }
        String variable = trimmed.substring(0, colon).trim();
        if (!isIdentifier(variable)) {
            throw new ApprovalTemplateSyntaxException("循环变量名不合法");
        }
        String iterable = trimmed.substring(colon + 1).trim();
        ApprovalExpression.parseVariable(iterable, allowedVariables(), rootVariable);
        return variable;
    }

    private void closeControl() {
        if (blocks.isEmpty()) {
            throw new ApprovalTemplateSyntaxException("多余的 [/] 结束标记（位置 " + cursor + "）");
        }
        blocks.pop();
        cursor += 3;
    }

    private Control parseControl(int start) {
        int position = start + 2;
        position = skipWhitespace(position);
        if (!source.startsWith("th:", position)) {
            throw new ApprovalTemplateSyntaxException("只支持 th:if、th:unless 和 th:each（位置 " + start + "）");
        }
        int nameStart = position + 3;
        position = nameStart;
        while (position < source.length() && Character.isLetter(source.charAt(position))) {
            position++;
        }
        String name = source.substring(nameStart, position);
        if (!"if".equals(name) && !"unless".equals(name) && !"each".equals(name)) {
            throw new ApprovalTemplateSyntaxException("不支持的处理器 th:" + name);
        }
        position = skipWhitespace(position);
        if (charAt(position) != '=') {
            throw new ApprovalTemplateSyntaxException("处理器 th:" + name + " 缺少属性值");
        }
        position = skipWhitespace(position + 1);
        if (charAt(position) != '"') {
            throw new ApprovalTemplateSyntaxException("处理器 th:" + name + " 的属性值必须使用双引号");
        }
        int valueStart = position + 1;
        int valueEnd = source.indexOf('"', valueStart);
        if (valueEnd < 0) {
            throw new ApprovalTemplateSyntaxException("处理器 th:" + name + " 的属性值缺少结束双引号");
        }
        position = skipWhitespace(valueEnd + 1);
        if (charAt(position) != ']') {
            throw new ApprovalTemplateSyntaxException("处理器 th:" + name + " 必须以 ] 结束");
        }
        return new Control(name, source.substring(valueStart, valueEnd), position + 1);
    }

    private int skipWhitespace(int position) {
        while (position < source.length() && Character.isWhitespace(source.charAt(position))) {
            position++;
        }
        return position;
    }

    private Set<String> allowedVariables() {
        Set<String> names = new LinkedHashSet<>();
        for (Block block : blocks) {
            if (block.loopVariable() != null) {
                names.add(block.loopVariable());
            }
        }
        return names;
    }

    private char charAt(int position) {
        return position < source.length() ? source.charAt(position) : '\0';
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

    private static int findClosing(String source, int start, String closing) {
        char quote = '\0';
        boolean escaped = false;
        for (int index = start; index < source.length(); index++) {
            char ch = source.charAt(index);
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (quote != '\0') {
                if (ch == quote) {
                    quote = '\0';
                }
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (source.startsWith(closing, index)) {
                return index;
            }
        }
        throw new ApprovalTemplateSyntaxException("内联输出表达式缺少结束标记");
    }
}
