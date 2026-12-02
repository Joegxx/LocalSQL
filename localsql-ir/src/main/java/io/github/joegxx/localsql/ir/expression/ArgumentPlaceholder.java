package io.github.joegxx.localsql.ir.expression;

/**
 * Positional argument slot inside a compiled custom function template.
 * Placeholders exist only between template compilation and rewrite; the
 * Rewrite pass substitutes them with the caller's bound arguments, so no
 * backend ever serializes this node.
 */
public final class ArgumentPlaceholder extends Expression {

    private final int index;

    public ArgumentPlaceholder(int index) {
        if (index < 0) throw new IllegalArgumentException("argument placeholder index must be >= 0");
        this.index = index;
    }

    public int index() { return index; }

    @Override
    public String toString() {
        return "{" + index + "}";
    }
}
