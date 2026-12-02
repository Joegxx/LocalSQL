package io.github.joegxx.localsql.rewrite;

import io.github.joegxx.localsql.ir.expression.ArgumentPlaceholder;
import io.github.joegxx.localsql.ir.expression.BinaryExpression;
import io.github.joegxx.localsql.ir.expression.Expression;
import io.github.joegxx.localsql.ir.expression.FunctionCall;
import io.github.joegxx.localsql.ir.expression.Literal;
import io.github.joegxx.localsql.ir.expression.UnaryExpression;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compiles a user --function-map template into restricted IR at config load
 * time. Templates are deliberately not raw SQL: only literals, positional
 * arguments ({N}), function calls, parentheses, unary signs/NOT and the
 * binary arithmetic/comparison/boolean operators below are accepted. Any
 * other syntax is rejected with a migration diagnostic instead of being
 * passed through to DuckDB unchanged.
 */
final class FunctionTemplateCompiler {

    private final String template;
    private final String functionName;
    private int pos;

    private FunctionTemplateCompiler(String template, String functionName) {
        this.template = template == null ? "" : template;
        this.functionName = functionName;
    }

    static Expression compile(String template, String functionName) {
        FunctionTemplateCompiler compiler = new FunctionTemplateCompiler(template, functionName);
        Expression expr = compiler.parseExpression();
        compiler.skipWhitespace();
        if (compiler.pos != compiler.template.length()) {
            throw compiler.error("unexpected trailing text: '" + compiler.template.substring(compiler.pos) + "'");
        }
        return expr;
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("function template '" + functionName + "' cannot be compiled: "
                + message + " (template: " + template + "). Supported: literals, {N} argument placeholders, "
                + "function calls, parentheses, unary +/-/NOT and binary + - * / % || = == <> != < <= > >= AND OR");
    }

    private Expression parseExpression() {
        return parseOr();
    }

    private Expression parseOr() {
        Expression left = parseAnd();
        while (matchKeyword("OR")) {
            left = new BinaryExpression(left, BinaryExpression.Op.OR, parseAnd());
        }
        return left;
    }

    private Expression parseAnd() {
        Expression left = parseComparison();
        while (matchKeyword("AND")) {
            left = new BinaryExpression(left, BinaryExpression.Op.AND, parseComparison());
        }
        return left;
    }

    private Expression parseComparison() {
        Expression left = parseAdditive();
        BinaryExpression.Op op = matchComparisonOperator();
        if (op != null) {
            return new BinaryExpression(left, op, parseAdditive());
        }
        return left;
    }

    private Expression parseAdditive() {
        Expression left = parseMultiplicative();
        while (true) {
            skipWhitespace();
            if (consume("||")) {
                left = new BinaryExpression(left, BinaryExpression.Op.STRING_CONCAT, parseMultiplicative());
            } else if (consume("+")) {
                left = new BinaryExpression(left, BinaryExpression.Op.ADD, parseMultiplicative());
            } else if (consume("-")) {
                left = new BinaryExpression(left, BinaryExpression.Op.SUB, parseMultiplicative());
            } else {
                return left;
            }
        }
    }

    private Expression parseMultiplicative() {
        Expression left = parseUnary();
        while (true) {
            skipWhitespace();
            if (consume("*")) {
                left = new BinaryExpression(left, BinaryExpression.Op.MUL, parseUnary());
            } else if (consume("/")) {
                left = new BinaryExpression(left, BinaryExpression.Op.DIV, parseUnary());
            } else if (consume("%")) {
                left = new BinaryExpression(left, BinaryExpression.Op.MOD, parseUnary());
            } else {
                return left;
            }
        }
    }

    private Expression parseUnary() {
        skipWhitespace();
        if (matchKeyword("NOT")) {
            return new UnaryExpression(UnaryExpression.Op.NOT, parseUnary());
        }
        if (consume("+")) {
            return parseUnary();
        }
        if (consume("-")) {
            Expression operand = parseUnary();
            if (operand instanceof Literal l) {
                if (l.kind() == Literal.Kind.INTEGER) {
                    return Literal.ofInt(-((Number) l.value()).longValue());
                }
                if (l.kind() == Literal.Kind.DECIMAL) {
                    return Literal.ofDecimal("-" + l.value());
                }
                if (l.kind() == Literal.Kind.DOUBLE) {
                    return Literal.ofDouble(-((Number) l.value()).doubleValue());
                }
            }
            return new UnaryExpression(UnaryExpression.Op.NEG, operand);
        }
        return parsePrimary();
    }

    private Expression parsePrimary() {
        skipWhitespace();
        if (pos >= template.length()) throw error("unexpected end of template");
        char c = template.charAt(pos);
        if (c == '(') {
            pos++;
            Expression inner = parseExpression();
            skipWhitespace();
            if (!consume(")")) throw error("missing ')'");
            return inner;
        }
        if (c == '{') return parsePlaceholder();
        if (c == '\'' || c == '"') return parseString(c);
        if (c >= '0' && c <= '9') return parseNumber();
        if (Character.isLetter(c) || c == '_') {
            if (matchKeyword("NULL")) return Literal.ofNull();
            if (matchKeyword("TRUE")) return Literal.ofBool(true);
            if (matchKeyword("FALSE")) return Literal.ofBool(false);
            return parseIdentifierOrCall();
        }
        throw error("unexpected character '" + c + "'");
    }

    private Expression parsePlaceholder() {
        pos++;
        int start = pos;
        while (pos < template.length() && Character.isDigit(template.charAt(pos))) pos++;
        if (start == pos) throw error("empty argument placeholder");
        int index;
        try {
            index = Integer.parseInt(template.substring(start, pos));
        } catch (NumberFormatException e) {
            throw error("argument placeholder index is too large");
        }
        skipWhitespace();
        if (!consume("}")) throw error("missing '}' after argument placeholder");
        return new ArgumentPlaceholder(index);
    }

    private Expression parseString(char quote) {
        pos++;
        StringBuilder out = new StringBuilder();
        while (pos < template.length()) {
            char c = template.charAt(pos++);
            if (c == quote) {
                if (pos < template.length() && template.charAt(pos) == quote) {
                    out.append(quote);
                    pos++;
                    continue;
                }
                return Literal.ofString(out.toString());
            }
            if (c == '\\' && pos < template.length()) {
                char esc = template.charAt(pos++);
                switch (esc) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case '\\' -> out.append('\\');
                    case '\'' -> out.append('\'');
                    case '"' -> out.append('"');
                    default -> throw error("unsupported escape '\\" + esc + "'");
                }
                continue;
            }
            out.append(c);
        }
        throw error("unterminated string literal");
    }

    private Expression parseNumber() {
        int start = pos;
        while (pos < template.length() && Character.isDigit(template.charAt(pos))) pos++;
        boolean decimal = false;
        if (pos < template.length() && template.charAt(pos) == '.') {
            decimal = true;
            pos++;
            int fractionStart = pos;
            while (pos < template.length() && Character.isDigit(template.charAt(pos))) pos++;
            if (fractionStart == pos) throw error("missing digits after decimal point");
        }
        String text = template.substring(start, pos);
        return decimal ? Literal.ofDecimal(text) : Literal.ofInt(Long.parseLong(text));
    }

    private Expression parseIdentifierOrCall() {
        int start = pos;
        while (pos < template.length()) {
            char c = template.charAt(pos);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '.') pos++;
            else break;
        }
        String name = template.substring(start, pos);
        skipWhitespace();
        if (!consume("(")) {
            throw error("bare identifier '" + name + "' is not allowed; only function calls may use identifiers");
        }
        List<Expression> args = new ArrayList<>();
        skipWhitespace();
        if (!consume(")")) {
            while (true) {
                args.add(parseExpression());
                skipWhitespace();
                if (consume(")")) break;
                if (!consume(",")) throw error("expected ',' or ')' in argument list");
                skipWhitespace();
            }
        }
        return new FunctionCall(name.toLowerCase(Locale.ROOT), args);
    }

    private BinaryExpression.Op matchComparisonOperator() {
        skipWhitespace();
        if (consume("<=>")) return BinaryExpression.Op.EQ_NULL_SAFE;
        if (consume("<>") || consume("!=")) return BinaryExpression.Op.NEQ;
        if (consume("==") || consume("=")) return BinaryExpression.Op.EQ;
        if (consume("<=")) return BinaryExpression.Op.LTE;
        if (consume(">=")) return BinaryExpression.Op.GTE;
        if (consume("<")) return BinaryExpression.Op.LT;
        if (consume(">")) return BinaryExpression.Op.GT;
        return null;
    }

    private boolean matchKeyword(String keyword) {
        skipWhitespace();
        int end = pos + keyword.length();
        if (end > template.length()) return false;
        if (!template.regionMatches(true, pos, keyword, 0, keyword.length())) return false;
        if (end < template.length() && (Character.isLetterOrDigit(template.charAt(end))
                || template.charAt(end) == '_')) {
            return false;
        }
        pos = end;
        return true;
    }

    private boolean consume(String token) {
        if (template.startsWith(token, pos)) {
            pos += token.length();
            return true;
        }
        return false;
    }

    private void skipWhitespace() {
        while (pos < template.length() && Character.isWhitespace(template.charAt(pos))) pos++;
    }
}
