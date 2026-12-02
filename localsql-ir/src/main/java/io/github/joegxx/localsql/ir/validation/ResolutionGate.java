package io.github.joegxx.localsql.ir.validation;

import io.github.joegxx.localsql.ir.expression.Identifier;
import io.github.joegxx.localsql.ir.relation.Relation;
import io.github.joegxx.localsql.ir.visitor.IrVisitor;

/**
 * Post-analysis gate: refuses IR that still carries user identifiers.
 *
 * <p>The analyzer resolves every identifier to a bound {@code
 * AttributeReference}; a surviving {@code Identifier} means resolution was
 * skipped for some node shape. The generator must never guess names, so the
 * orchestration layer checks this at the generator entry (after rewrite, where
 * new IR is produced) instead of letting the generator fall back silently.
 */
public final class ResolutionGate {

    private ResolutionGate() {}

    public static void requireResolved(Relation relation) {
        if (relation == null) return;
        Identifier unresolved = new IdentifierFinder().visitRelation(relation, null);
        if (unresolved != null) {
            throw new IllegalArgumentException(
                    "Unresolved identifier reached the generator: " + unresolved);
        }
    }

    private static final class IdentifierFinder extends IrVisitor<Identifier, Void> {
        @Override
        public Identifier visitIdentifier(Identifier e, Void ctx) {
            return e;
        }

        @Override
        protected Identifier aggregateResult(Identifier aggregate, Identifier next) {
            return next != null ? next : aggregate;
        }
    }
}
