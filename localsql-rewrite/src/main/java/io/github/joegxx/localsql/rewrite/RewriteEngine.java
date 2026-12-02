package io.github.joegxx.localsql.rewrite;

import io.github.joegxx.localsql.ir.relation.Relation;

import java.util.Set;

public final class RewriteEngine {

    private final FunctionNameRewriter functionNames;
    private final ExpressionLowering expressionLowering;

    public RewriteEngine() { this(Set.of(), Set.of()); }

    /**
     * @param reservedFunctionNames source names that must not be renamed by
     *                              the rewrite pass: custom UDF mappings and
     *                              custom function-map templates keep their
     *                              generator-owned conversion (A1.3: only
     *                              one conversion per function applies).
     */
    public RewriteEngine(Set<String> reservedFunctionNames) {
        this(reservedFunctionNames, Set.of());
    }

    /**
     * @param udtfNames registered UDTF source names; LATERAL VIEW generators
     *                  matching one pass through lowering untouched for
     *                  UdtfGenerateSplitter (which runs after this rewrite).
     *                  Anything else unknown fails loudly at lowering.
     */
    public RewriteEngine(Set<String> reservedFunctionNames, Set<String> udtfNames) {
        this(reservedFunctionNames, udtfNames, CustomFunctionRules.empty());
    }

    /**
     * @param customRules compiled --function-map rules. Their source names
     *                    are also reserved from built-in renaming so the
     *                    user rule is the single conversion owner.
     */
    public RewriteEngine(Set<String> reservedFunctionNames, Set<String> udtfNames,
                         CustomFunctionRules customRules) {
        this(reservedFunctionNames, udtfNames, false, customRules);
    }

    /**
     * @param starRocksScope enables the StarRocks-only function tables.
     *                       Spark sessions must use the two-arg constructor;
     *                       the bundles are built per dialect so the scope
     *                       is frozen at construction time.
     */
    public RewriteEngine(Set<String> reservedFunctionNames, Set<String> udtfNames, boolean starRocksScope) {
        this(reservedFunctionNames, udtfNames, starRocksScope, CustomFunctionRules.empty());
    }

    public RewriteEngine(Set<String> reservedFunctionNames, Set<String> udtfNames, boolean starRocksScope,
                         CustomFunctionRules customRules) {
        Set<String> reserved = new java.util.HashSet<>(reservedFunctionNames == null ? Set.of() : reservedFunctionNames);
        if (customRules != null) reserved.addAll(customRules.names());
        this.functionNames = new FunctionNameRewriter(reserved, starRocksScope);
        this.expressionLowering = new ExpressionLowering(udtfNames, starRocksScope, customRules);
    }

    /** Returns the rewritten tree; callers must use the return value. */
    public Relation rewrite(Relation rel) {
        functionNames.rewrite(rel);
        return expressionLowering.rewrite(rel);
    }
}
