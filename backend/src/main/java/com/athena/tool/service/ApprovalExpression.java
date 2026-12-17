package com.athena.tool.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

final class ApprovalExpression {

    enum ValueType {
        STRING, NUMBER, BOOLEAN, NULL, SCALAR, UNKNOWN;

        boolean isScalar() {
            return this != UNKNOWN;
        }
    }

    private ApprovalExpression() {
    }

    static Compiled parseVariable(String source, Set<String> allowedVariables) {
        return parseVariable(source, allowedVariables, "args");
    }

    static Compiled parseVariable(
            String source, Set<String> allowedVariables, String rootVariable) {
        String trimmed = source == null ? "" : source.trim();
        if (!trimmed.startsWith("${") || !trimmed.endsWith("}")) {
            throw new ApprovalTemplateSyntaxException("变量表达式必须使用 ${...}");
        }
        return parse(trimmed.substring(2, trimmed.length() - 1), allowedVariables, rootVariable);
    }

    static Compiled parse(String source, Set<String> allowedVariables) {
        return parse(source, allowedVariables, "args");
    }

    static Compiled parse(String source, Set<String> allowedVariables, String rootVariable) {
        Parser parser = new Parser(source, allowedVariables, rootVariable);
        Expr expression = parser.parse();
        return new Compiled(expression);
    }

    static final class Compiled {
        private final Expr expression;

        private Compiled(Expr expression) {
            this.expression = expression;
        }

        ValueType type() {
            return expression.type();
        }

        Object evaluate(Function<String, Object> variables, ApprovalRenderBudget budget) {
            budget.consumeExpression();
            return expression.evaluate(new Evaluation(variables, budget));
        }
    }

    private record Evaluation(Function<String, Object> variables, ApprovalRenderBudget budget) {
    }

    private interface Expr {
        ValueType type();

        Object evaluate(Evaluation evaluation);
    }

    private record Literal(Object value, ValueType type) implements Expr {
        @Override
        public Object evaluate(Evaluation evaluation) {
            return value;
        }
    }

    private record Variable(String name) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.UNKNOWN;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            return evaluation.variables().apply(name);
        }
    }

    private record FormatCall(Expr argument) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.STRING;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            return ApprovalSummaryText.format(argument.evaluate(evaluation));
        }
    }

    private record Index(Expr base, Expr key) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.UNKNOWN;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            Object container = base.evaluate(evaluation);
            if (container == null) {
                return null;
            }
            Object selector = key.evaluate(evaluation);
            if (container instanceof Map<?, ?> map) {
                return selector instanceof String text ? map.get(text) : null;
            }
            if (container instanceof List<?> list) {
                return listItem(list, selector);
            }
            throw new ApprovalTemplateEvaluationException("只能通过下标访问列表或映射");
        }

        private static Object listItem(List<?> list, Object selector) {
            if (!(selector instanceof Number number)) {
                return null;
            }
            BigDecimal decimal = new BigDecimal(number.toString()).stripTrailingZeros();
            try {
                int index = decimal.intValueExact();
                return index >= 0 && index < list.size() ? list.get(index) : null;
            } catch (ArithmeticException ignored) {
                return null;
            }
        }
    }

    private record Not(Expr value) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.BOOLEAN;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            return !asBoolean(value.evaluate(evaluation));
        }
    }

    private record Negate(Expr value) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.NUMBER;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            Object evaluated = value.evaluate(evaluation);
            if (!(evaluated instanceof Number number)) {
                throw new ApprovalTemplateEvaluationException("负号只能用于数字");
            }
            return new BigDecimal(number.toString()).negate();
        }
    }

    private record Logical(boolean and, Expr left, Expr right) implements Expr {
        @Override
        public ValueType type() {
            return ValueType.BOOLEAN;
        }

        @Override
        public Object evaluate(Evaluation evaluation) {
            boolean leftValue = asBoolean(left.evaluate(evaluation));
            if (and == leftValue) {
                return leftValue;
            }
            return asBoolean(right.evaluate(evaluation));
        }
    }

    private record Compare(String operator, Expr left, Expr right, ValueType type) implements Expr {
        @Override
        public Object evaluate(Evaluation evaluation) {
            Object leftValue = left.evaluate(evaluation);
            Object rightValue = right.evaluate(evaluation);
            if ("==".equals(operator) || "!=".equals(operator)) {
                boolean equal = valuesEqual(leftValue, rightValue);
                return "==".equals(operator) ? equal : !equal;
            }
            return compareValues(operator, leftValue, rightValue);
        }

        private static boolean valuesEqual(Object left, Object right) {
            if (left == null || right == null) {
                return left == right;
            }
            if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
                return numbers(leftNumber).compareTo(numbers(rightNumber)) == 0;
            }
            if (left instanceof String || left instanceof Boolean) {
                return left.equals(right);
            }
            return Objects.equals(left, right);
        }

        private static boolean compareValues(String operator, Object left, Object right) {
            if (left == null || right == null) {
                return false;
            }
            int compared;
            if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
                compared = numbers(leftNumber).compareTo(numbers(rightNumber));
            } else if (left instanceof String leftText && right instanceof String rightText) {
                compared = leftText.compareTo(rightText);
            } else {
                throw new ApprovalTemplateEvaluationException("比较运算的操作数类型不一致");
            }
            return switch (operator) {
                case "<" -> compared < 0;
                case "<=" -> compared <= 0;
                case ">" -> compared > 0;
                case ">=" -> compared >= 0;
                default -> false;
            };
        }

        private static BigDecimal numbers(Number number) {
            return new BigDecimal(number.toString());
        }
    }

    private record Ternary(Expr condition, Expr whenTrue, Expr whenFalse, ValueType type) implements Expr {
        @Override
        public Object evaluate(Evaluation evaluation) {
            return asBoolean(condition.evaluate(evaluation))
                    ? whenTrue.evaluate(evaluation)
                    : whenFalse.evaluate(evaluation);
        }
    }

    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        throw new ApprovalTemplateEvaluationException("条件表达式必须返回布尔值");
    }

    private static final class Parser {
        private final List<Token> tokens;
        private int cursor;

        private Parser(String source, Set<String> allowedVariables, String rootVariable) {
            this.tokens = new Lexer(source).lex();
            validateVariables(tokens, allowedVariables, rootVariable);
        }

        private static void validateVariables(
                List<Token> tokens, Set<String> allowedVariables, String rootVariable) {
            if (allowedVariables == null) {
                return;
            }
            for (int index = 0; index < tokens.size(); index++) {
                Token token = tokens.get(index);
                if (token.kind != TokenKind.IDENTIFIER || "fmt".equals(token.text)) {
                    continue;
                }
                Token next = tokens.get(index + 1);
                if (next.kind == TokenKind.LEFT_PAREN) {
                    throw syntaxError(token, "只允许调用 fmt 函数");
                }
                if (!rootVariable.equals(token.text) && !allowedVariables.contains(token.text)) {
                    throw syntaxError(token, "未声明的变量: " + token.text);
                }
            }
        }

        private Expr parse() {
            Expr result = parseTernary();
            expect(TokenKind.EOF, "表达式包含不支持的语法");
            return result;
        }

        private Expr parseTernary() {
            Expr condition = parseOr();
            if (!match(TokenKind.QUESTION)) {
                return condition;
            }
            Expr whenTrue = parseTernary();
            expect(TokenKind.COLON, "三元表达式缺少冒号");
            Expr whenFalse = parseTernary();
            return new Ternary(condition, whenTrue, whenFalse, mergeType(whenTrue.type(), whenFalse.type()));
        }

        private Expr parseOr() {
            Expr result = parseAnd();
            while (match(TokenKind.OR)) {
                result = new Logical(false, result, parseAnd());
            }
            return result;
        }

        private Expr parseAnd() {
            Expr result = parseEquality();
            while (match(TokenKind.AND)) {
                result = new Logical(true, result, parseEquality());
            }
            return result;
        }

        private Expr parseEquality() {
            Expr result = parseRelational();
            while (peek().kind == TokenKind.EQUAL || peek().kind == TokenKind.NOT_EQUAL) {
                String operator = next().text;
                result = new Compare(operator, result, parseRelational(), ValueType.BOOLEAN);
            }
            return result;
        }

        private Expr parseRelational() {
            Expr result = parseUnary();
            while (isRelational(peek().kind)) {
                String operator = next().text;
                result = new Compare(operator, result, parseUnary(), ValueType.BOOLEAN);
            }
            return result;
        }

        private Expr parseUnary() {
            if (match(TokenKind.NOT)) {
                return new Not(parseUnary());
            }
            if (match(TokenKind.MINUS)) {
                return new Negate(parseUnary());
            }
            return parsePostfix();
        }

        private Expr parsePostfix() {
            Expr result = parsePrimary();
            while (match(TokenKind.LEFT_BRACKET)) {
                Expr key = parseTernary();
                expect(TokenKind.RIGHT_BRACKET, "下标访问缺少右方括号");
                result = new Index(result, key);
            }
            return result;
        }

        private Expr parsePrimary() {
            Token token = next();
            return switch (token.kind) {
                case STRING -> new Literal(token.text, ValueType.STRING);
                case NUMBER -> new Literal(new BigDecimal(token.text), ValueType.NUMBER);
                case TRUE -> new Literal(Boolean.TRUE, ValueType.BOOLEAN);
                case FALSE -> new Literal(Boolean.FALSE, ValueType.BOOLEAN);
                case NULL -> new Literal(null, ValueType.NULL);
                case IDENTIFIER -> parseIdentifier(token);
                case LEFT_PAREN -> {
                    Expr nested = parseTernary();
                    expect(TokenKind.RIGHT_PAREN, "表达式缺少右圆括号");
                    yield nested;
                }
                default -> throw syntaxError(token, "不支持的表达式");
            };
        }

        private Expr parseIdentifier(Token token) {
            if (!"fmt".equals(token.text)) {
                return new Variable(token.text);
            }
            expect(TokenKind.LEFT_PAREN, "fmt 必须作为函数调用");
            Expr argument = parseTernary();
            expect(TokenKind.RIGHT_PAREN, "fmt 调用缺少右圆括号");
            return new FormatCall(argument);
        }

        private ValueType mergeType(ValueType left, ValueType right) {
            if (left == right) {
                return left;
            }
            return left.isScalar() && right.isScalar() ? ValueType.SCALAR : ValueType.UNKNOWN;
        }

        private boolean isRelational(TokenKind kind) {
            return kind == TokenKind.LESS
                    || kind == TokenKind.LESS_EQUAL
                    || kind == TokenKind.GREATER
                    || kind == TokenKind.GREATER_EQUAL;
        }

        private boolean match(TokenKind kind) {
            if (peek().kind != kind) {
                return false;
            }
            cursor++;
            return true;
        }

        private Token next() {
            Token result = peek();
            if (result.kind != TokenKind.EOF) {
                cursor++;
            }
            return result;
        }

        private Token peek() {
            return tokens.get(cursor);
        }

        private void expect(TokenKind kind, String message) {
            if (!match(kind)) {
                throw syntaxError(peek(), message);
            }
        }

        private static ApprovalTemplateSyntaxException syntaxError(Token token, String message) {
            return new ApprovalTemplateSyntaxException(message + "（位置 " + token.position + "）");
        }
    }

    private enum TokenKind {
        IDENTIFIER,
        STRING,
        NUMBER,
        TRUE,
        FALSE,
        NULL,
        EQUAL,
        NOT_EQUAL,
        LESS,
        LESS_EQUAL,
        GREATER,
        GREATER_EQUAL,
        AND,
        OR,
        NOT,
        MINUS,
        QUESTION,
        COLON,
        LEFT_PAREN,
        RIGHT_PAREN,
        LEFT_BRACKET,
        RIGHT_BRACKET,
        EOF
    }

    private record Token(TokenKind kind, String text, int position) {
    }

    private static final class Lexer {
        private static final Map<Character, TokenKind> SINGLE_CHAR_TOKENS = Map.of(
                '(', TokenKind.LEFT_PAREN,
                ')', TokenKind.RIGHT_PAREN,
                '[', TokenKind.LEFT_BRACKET,
                ']', TokenKind.RIGHT_BRACKET,
                '?', TokenKind.QUESTION,
                ':', TokenKind.COLON,
                '-', TokenKind.MINUS);
        private static final Map<Character, TokenKind> TWO_CHAR_TOKENS = Map.of(
                '=', TokenKind.EQUAL,
                '&', TokenKind.AND,
                '|', TokenKind.OR);

        private final String source;
        private final List<Token> tokens = new ArrayList<>();
        private int cursor;

        private Lexer(String source) {
            this.source = source;
        }

        private List<Token> lex() {
            while (cursor < source.length()) {
                char ch = source.charAt(cursor);
                if (Character.isWhitespace(ch)) {
                    cursor++;
                } else if (ch == '\'' || ch == '"') {
                    tokens.add(readString());
                } else if (Character.isDigit(ch)) {
                    tokens.add(readNumber());
                } else if (Character.isJavaIdentifierStart(ch)) {
                    tokens.add(readIdentifier());
                } else {
                    tokens.add(readOperator());
                }
            }
            tokens.add(new Token(TokenKind.EOF, "", source.length()));
            return List.copyOf(tokens);
        }

        private Token readString() {
            int start = cursor;
            char quote = source.charAt(cursor++);
            StringBuilder value = new StringBuilder();
            while (cursor < source.length()) {
                char ch = source.charAt(cursor++);
                if (ch == quote) {
                    return new Token(TokenKind.STRING, value.toString(), start);
                }
                if (ch == '\\' && cursor < source.length()) {
                    value.append(readEscape());
                } else if (ch == '\n' || ch == '\r') {
                    throw new ApprovalTemplateSyntaxException("字符串字面量不能换行（位置 " + start + "）");
                } else {
                    value.append(ch);
                }
            }
            throw new ApprovalTemplateSyntaxException("字符串字面量缺少结束引号（位置 " + start + "）");
        }

        private char readEscape() {
            char escaped = source.charAt(cursor++);
            return switch (escaped) {
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'u' -> readUnicodeEscape();
                default -> escaped;
            };
        }

        private char readUnicodeEscape() {
            if (cursor + 4 > source.length()) {
                throw new ApprovalTemplateSyntaxException("Unicode 转义不完整（位置 " + cursor + "）");
            }
            try {
                char value = (char) Integer.parseInt(source.substring(cursor, cursor + 4), 16);
                cursor += 4;
                return value;
            } catch (NumberFormatException exception) {
                throw new ApprovalTemplateSyntaxException("Unicode 转义无效（位置 " + cursor + "）");
            }
        }

        private Token readNumber() {
            int start = cursor;
            while (cursor < source.length() && Character.isDigit(source.charAt(cursor))) {
                cursor++;
            }
            if (cursor + 1 < source.length()
                    && source.charAt(cursor) == '.'
                    && Character.isDigit(source.charAt(cursor + 1))) {
                cursor++;
                while (cursor < source.length() && Character.isDigit(source.charAt(cursor))) {
                    cursor++;
                }
            }
            return new Token(TokenKind.NUMBER, source.substring(start, cursor), start);
        }

        private Token readIdentifier() {
            int start = cursor;
            while (cursor < source.length() && Character.isJavaIdentifierPart(source.charAt(cursor))) {
                cursor++;
            }
            String text = source.substring(start, cursor);
            TokenKind kind = switch (text) {
                case "true" -> TokenKind.TRUE;
                case "false" -> TokenKind.FALSE;
                case "null" -> TokenKind.NULL;
                case "and" -> TokenKind.AND;
                case "or" -> TokenKind.OR;
                case "not" -> TokenKind.NOT;
                default -> TokenKind.IDENTIFIER;
            };
            return new Token(kind, text, start);
        }

        private Token readOperator() {
            int start = cursor;
            char ch = source.charAt(cursor++);
            TokenKind kind = SINGLE_CHAR_TOKENS.get(ch);
            if (kind == null) {
                kind = compoundOperator(ch, start);
            }
            return new Token(kind, source.substring(start, cursor), start);
        }

        private TokenKind compoundOperator(char ch, int start) {
            char next = cursor < source.length() ? source.charAt(cursor) : '\0';
            if (ch == '!') {
                return next == '=' ? advance(TokenKind.NOT_EQUAL) : TokenKind.NOT;
            }
            if (ch == '<') {
                return next == '=' ? advance(TokenKind.LESS_EQUAL) : TokenKind.LESS;
            }
            if (ch == '>') {
                return next == '=' ? advance(TokenKind.GREATER_EQUAL) : TokenKind.GREATER;
            }
            TokenKind token = TWO_CHAR_TOKENS.get(ch);
            if (token == null) {
                throw new ApprovalTemplateSyntaxException("不支持的表达式字符（位置 " + start + "）");
            }
            return require(ch, start, token);
        }

        private TokenKind require(char expected, int start, TokenKind kind) {
            if (cursor >= source.length() || source.charAt(cursor) != expected) {
                throw new ApprovalTemplateSyntaxException("运算符不完整（位置 " + start + "）");
            }
            cursor++;
            return kind;
        }

        private TokenKind advance(TokenKind kind) {
            cursor++;
            return kind;
        }
    }
}
