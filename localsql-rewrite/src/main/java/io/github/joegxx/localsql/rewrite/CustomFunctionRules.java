package io.github.joegxx.localsql.rewrite;

import io.github.joegxx.localsql.ir.expression.ArgumentPlaceholder;
import io.github.joegxx.localsql.ir.expression.BinaryExpression;
import io.github.joegxx.localsql.ir.expression.Expression;
import io.github.joegxx.localsql.ir.expression.FunctionCall;
import io.github.joegxx.localsql.ir.expression.UnaryExpression;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compiled custom function-map rules. Templates are restricted IR produced at
 * load time ({@link FunctionTemplateCompiler}); rewrite substitutes the
 * caller's already-bound arguments and never re-applies built-in rules to the
 * generated expression. This class is the sole conversion owner for these
 * source names (A1.3/A3): the generator only serializes the result.
 */
public final class CustomFunctionRules {

    public record Rule(String sourceName, String renameTarget, Expression template) {}

    private static final CustomFunctionRules EMPTY = new CustomFunctionRules(Map.of());

    private final Map<String, Rule> rules;
    private final Set<String> names;

    private CustomFunctionRules(Map<String, Rule> rules) {
        this.rules = Map.copyOf(rules);
        this.names = Set.copyOf(rules.keySet());
    }

    public static CustomFunctionRules empty() {
        return EMPTY;
    }

    public static CustomFunctionRules compile(Map<String, String> renames, Map<String, String> templates) {
        Map<String, Rule> compiled = new LinkedHashMap<>();
        if (renames != null) {
            for (Map.Entry<String, String> e : renames.entrySet()) {
                String source = normalise(e.getKey());
                String target = e.getValue() == null ? "" : e.getValue().trim();
                if (source.isEmpty() || target.isEmpty()) {
                    throw new IllegalArgumentException("custom function rename requires a source and target name");
                }
                compiled.put(source, new Rule(source, target, null));
            }
        }
        if (templates != null) {
            for (Map.Entry<String, String> e : templates.entrySet()) {
                String source = normalise(e.getKey());
                String template = e.getValue() == null ? "" : e.getValue().trim();
                if (source.isEmpty() || template.isEmpty()) {
                    throw new IllegalArgumentException("custom function template requires a source name and body");
                }
                Expression expr = FunctionTemplateCompiler.compile(template, source);
                compiled.put(source, new Rule(source, null, expr));
            }
        }
        return compiled.isEmpty() ? EMPTY : new CustomFunctionRules(compiled);
    }

    private static String normalise(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    public boolean contains(String sourceName) {
        return rules.containsKey(normalise(sourceName));
    }

    public Set<String> names() {
        return names;
    }

    /**
     * @param call original bound call; only the source name is consulted
     * @param args caller arguments already lowered by the rewrite pass
     */
    public Expression apply(FunctionCall call, List<Expression> args) {
        Rule rule = rules.get(normalise(call.name()));
        if (rule == null) return null;
        if (rule.renameTarget() != null) {
            FunctionCall renamed = new FunctionCall(rule.renameTarget(), args, call.distinct());
            renamed.setWindowSpec(call.windowSpec());
            renamed.setIgnoreNulls(call.ignoreNulls());
            return renamed;
        }
        if (call.windowSpec() != null) {
            throw new IllegalArgumentException("custom function template '" + call.name()
                    + "' cannot be used with an OVER window clause");
        }
        if (call.distinct()) {
            throw new IllegalArgumentException("custom function template '" + call.name()
                    + "' cannot be used with DISTINCT arguments");
        }
        return substitute(rule.template(), args, call.name());
    }

    private static Expression substitute(Expression template, List<Expression> args, String sourceName) {
        if (template instanceof ArgumentPlaceholder p) {
            if (p.index() >= args.size()) {
                throw new IllegalArgumentException("function template '" + sourceName + "' references argument {"
                        + p.index() + "} but was called with " + args.size() + " arguments");
            }
            return args.get(p.index());
        }
        if (template instanceof FunctionCall f) {
            return new FunctionCall(f.name(), substituteAll(f.arguments(), args, sourceName), f.distinct());
        }
        if (template instanceof BinaryExpression b) {
            return new BinaryExpression(substitute(b.left(), args, sourceName), b.op(),
                    substitute(b.right(), args, sourceName));
        }
        if (template instanceof UnaryExpression u) {
            return new UnaryExpression(u.op(), substitute(u.child(), args, sourceName));
        }
        return template;
    }

    private static List<Expression> substituteAll(List<Expression> list, List<Expression> args, String sourceName) {
        List<Expression> out = new java.util.ArrayList<>(list.size());
        for (Expression e : list) out.add(substitute(e, args, sourceName));
        return out;
    }
}
