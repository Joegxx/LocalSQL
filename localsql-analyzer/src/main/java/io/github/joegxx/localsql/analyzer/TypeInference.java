package io.github.joegxx.localsql.analyzer;

import io.github.joegxx.localsql.ir.expression.ArrayExpr;
import io.github.joegxx.localsql.ir.expression.BinaryExpression;
import io.github.joegxx.localsql.ir.expression.CaseWhen;
import io.github.joegxx.localsql.ir.expression.Expression;
import io.github.joegxx.localsql.ir.expression.FunctionCall;
import io.github.joegxx.localsql.ir.expression.UnaryExpression;
import io.github.joegxx.localsql.ir.type.ArrayType;
import io.github.joegxx.localsql.ir.type.BooleanType;
import io.github.joegxx.localsql.ir.type.DataType;
import io.github.joegxx.localsql.ir.type.DateType;
import io.github.joegxx.localsql.ir.type.DecimalType;
import io.github.joegxx.localsql.ir.type.FractionalType;
import io.github.joegxx.localsql.ir.type.IntegralType;
import io.github.joegxx.localsql.ir.type.NullType;
import io.github.joegxx.localsql.ir.type.StringType;
import io.github.joegxx.localsql.ir.type.TimestampType;
import io.github.joegxx.localsql.ir.type.UnknownType;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * F1 type propagation: derives the result type of already-resolved
 * expressions (children carry their bound data types). Runs in the analyzer
 * only — the generator serializes IR and never guesses types. Rules follow
 * Spark 3.2 promotion for the shapes this sandbox supports; anything we
 * cannot type stays {@link UnknownType} instead of being silently claimed as
 * STRING, so downstream consumers can tell "unresolved" from "string".
 */
final class TypeInference {

    private TypeInference() {}

    private static final int DECIMAL_MAX_PRECISION = 38;
    private static final int DECIMAL_DIVISION_MIN_SCALE = 6;

    private static final Map<String, DataType> FIXED_RETURNS = new HashMap<>();

    static {
        for (String f : List.of("upper", "lower", "lcase", "ucase", "initcap", "trim", "ltrim",
                "rtrim", "substr", "substring", "replace", "regexp_replace", "lpad", "rpad",
                "repeat", "reverse", "translate", "space", "format_string", "date_format",
                "md5", "sha1", "sha2", "base64", "hex", "bin")) {
            FIXED_RETURNS.put(f, new StringType());
        }
        for (String f : List.of("length", "char_length", "character_length", "octet_length",
                "size", "instr", "strpos", "locate", "ascii", "levenshtein", "datediff",
                "date_diff", "year", "month", "day", "hour", "minute", "second", "quarter",
                "weekofyear", "dayofweek", "dayofyear", "weekday")) {
            FIXED_RETURNS.put(f, IntegralType.INT);
        }
        for (String f : List.of("unix_timestamp", "to_unix_timestamp")) {
            FIXED_RETURNS.put(f, IntegralType.BIGINT);
        }
        for (String f : List.of("to_date", "date", "current_date", "curdate")) {
            FIXED_RETURNS.put(f, new DateType());
        }
        for (String f : List.of("to_timestamp", "current_timestamp", "now")) {
            FIXED_RETURNS.put(f, new TimestampType());
        }
        for (String f : List.of("isnull", "isnotnull", "isnan", "array_contains")) {
            FIXED_RETURNS.put(f, new BooleanType());
        }
    }

    // ------------------------------------------------------------------
    // structural expressions
    // ------------------------------------------------------------------

    static DataType binary(BinaryExpression b) {
        DataType left = typeOf(b.left());
        DataType right = typeOf(b.right());
        return switch (b.op()) {
            case EQ, NEQ, LT, LTE, GT, GTE, EQ_NULL_SAFE, AND, OR -> new BooleanType();
            case STRING_CONCAT -> new StringType();
            case SHIFT_LEFT, SHIFT_RIGHT -> left instanceof IntegralType ? left : IntegralType.BIGINT;
            case DIV -> divide(left, right);
            case INT_DIV, MOD, BIT_AND, BIT_OR, BIT_XOR -> numeric(left, right);
            case ADD, SUB, MUL -> arithmetic(left, right, b.op());
        };
    }

    static DataType unary(UnaryExpression u) {
        return switch (u.op()) {
            case NOT, IS_NULL, IS_NOT_NULL -> new BooleanType();
            case NEG -> typeOf(u.child());
        };
    }

    static DataType caseWhen(CaseWhen c) {
        DataType result = null;
        for (CaseWhen.WhenBranch branch : c.branches()) {
            result = leastCommon(result, typeOf(branch.value()));
        }
        if (c.elseValue() != null) result = leastCommon(result, typeOf(c.elseValue()));
        return result == null ? UnknownType.INSTANCE : result;
    }

    static DataType arrayLiteral(ArrayExpr a) {
        DataType element = null;
        for (Expression e : a.elements()) element = leastCommon(element, typeOf(e));
        return element == null ? UnknownType.INSTANCE : new ArrayType(element, true);
    }

    // ------------------------------------------------------------------
    // functions (aggregate / window / scalar)
    // ------------------------------------------------------------------

    /**
     * @param info the function catalog entry, or null when the call is an
     *             internal operator encoding or was looked up in lenient mode;
     *             the canonical name comes from it so aliases like mean->avg
     *             resolve to one rule.
     */
    static DataType function(FunctionCall f, FunctionInfo info) {
        String name = (info != null ? info.name() : f.name()).toLowerCase(Locale.ROOT);
        DataType arg0 = f.arguments().isEmpty() ? UnknownType.INSTANCE
                : typeOf(f.arguments().get(0));
        DataType fixed = FIXED_RETURNS.get(name);
        if (fixed != null) return fixed;
        return switch (name) {
            case "count", "count_if", "approx_count_distinct" -> IntegralType.BIGINT;
            case "row_number", "rank", "dense_rank", "ntile" -> IntegralType.INT;
            case "percent_rank", "cume_dist", "avg", "median", "stddev", "stddev_pop",
                 "stddev_samp", "variance", "var_pop", "var_samp", "corr", "covar_pop",
                 "covar_samp", "kurtosis", "skewness" -> FractionalType.DOUBLE;
            case "sum" -> sumType(arg0);
            case "min", "max", "first", "last", "first_value", "last_value", "any", "some",
                 "mode", "lag", "lead", "nvl", "nullif", "abs", "ceil", "ceiling", "floor",
                 "round", "bround", "sign", "signum" -> arg0;
            case "bool_and", "bool_or", "every" -> new BooleanType();
            case "collect_list", "collect_set" -> known(arg0)
                    ? new ArrayType(arg0, true) : UnknownType.INSTANCE;
            case "split" -> new ArrayType(new StringType(), true);
            case "concat" -> concatType(f);
            case "coalesce", "greatest", "least" -> commonOf(f.arguments());
            case "if" -> f.arguments().size() >= 3
                    ? leastCommon(typeOf(f.arguments().get(1)), typeOf(f.arguments().get(2)))
                    : UnknownType.INSTANCE;
            case "nvl2" -> f.arguments().size() >= 2
                    ? typeOf(f.arguments().get(1)) : UnknownType.INSTANCE;
            default -> UnknownType.INSTANCE;
        };
    }

    private static DataType concatType(FunctionCall f) {
        DataType first = f.arguments().isEmpty() ? UnknownType.INSTANCE
                : typeOf(f.arguments().get(0));
        // concat over arrays concatenates arrays; everything else builds a string
        return first instanceof ArrayType ? first : new StringType();
    }

    private static DataType commonOf(List<Expression> args) {
        DataType result = null;
        for (Expression a : args) result = leastCommon(result, typeOf(a));
        return result == null ? UnknownType.INSTANCE : result;
    }

    private static DataType sumType(DataType arg) {
        if (arg instanceof DecimalType d) return cappedDecimal(d.precision() + 10, d.scale());
        if (arg instanceof FractionalType f) return f;
        if (arg instanceof IntegralType) return IntegralType.BIGINT;
        return UnknownType.INSTANCE;
    }

    // ------------------------------------------------------------------
    // numeric promotion
    // ------------------------------------------------------------------

    private static DataType arithmetic(DataType left, DataType right, BinaryExpression.Op op) {
        if (left instanceof NullType) return right;
        if (right instanceof NullType) return left;
        if (!known(left) || !known(right)) return UnknownType.INSTANCE;
        if (left instanceof DecimalType || right instanceof DecimalType) {
            return decimalArithmetic(left, right, op);
        }
        if (left instanceof FractionalType || right instanceof FractionalType) {
            return FractionalType.DOUBLE;
        }
        if (left instanceof StringType || right instanceof StringType) {
            // Spark casts a string operand to double for arithmetic
            return FractionalType.DOUBLE;
        }
        if (left instanceof IntegralType li && right instanceof IntegralType ri) {
            return li.bits() >= ri.bits() ? li : ri;
        }
        return UnknownType.INSTANCE;
    }

    private static DataType divide(DataType left, DataType right) {
        if (left instanceof NullType) return right;
        if (right instanceof NullType) return left;
        if (!known(left) || !known(right)) return UnknownType.INSTANCE;
        if (left instanceof DecimalType || right instanceof DecimalType) {
            DecimalType a = asDecimal(left);
            DecimalType b = asDecimal(right);
            if (a == null || b == null) return FractionalType.DOUBLE;
            int scale = Math.max(DECIMAL_DIVISION_MIN_SCALE, a.scale() + b.precision() + 1);
            int precision = a.precision() - a.scale() + b.scale() + scale;
            return cappedDecimal(precision, scale);
        }
        if (left instanceof StringType || right instanceof StringType
                || left instanceof FractionalType || right instanceof FractionalType
                || (left instanceof IntegralType && right instanceof IntegralType)) {
            // Spark numeric division always yields double
            return FractionalType.DOUBLE;
        }
        return UnknownType.INSTANCE;
    }

    /** Promotion for same-kind binary operators (bit/mod/int-div). */
    private static DataType numeric(DataType left, DataType right) {
        if (left instanceof NullType) return right;
        if (right instanceof NullType) return left;
        if (!known(left) || !known(right)) return UnknownType.INSTANCE;
        if (left instanceof DecimalType || right instanceof DecimalType) {
            return leastCommon(left, right);
        }
        if (left instanceof IntegralType li && right instanceof IntegralType ri) {
            return li.bits() >= ri.bits() ? li : ri;
        }
        if (left instanceof FractionalType || right instanceof FractionalType) {
            return FractionalType.DOUBLE;
        }
        return UnknownType.INSTANCE;
    }

    private static DataType decimalArithmetic(DataType left, DataType right, BinaryExpression.Op op) {
        DecimalType a = asDecimal(left);
        DecimalType b = asDecimal(right);
        if (a == null || b == null) return FractionalType.DOUBLE; // decimal vs float/double
        int precision;
        int scale;
        switch (op) {
            case ADD, SUB -> {
                scale = Math.max(a.scale(), b.scale());
                precision = Math.max(a.precision() - a.scale(), b.precision() - b.scale())
                        + scale + 1;
            }
            case MUL -> {
                precision = a.precision() + b.precision() + 1;
                scale = a.scale() + b.scale();
            }
            case MOD -> {
                scale = Math.max(a.scale(), b.scale());
                precision = Math.min(a.precision() - a.scale(), b.precision() - b.scale()) + scale;
            }
            default -> {
                return FractionalType.DOUBLE;
            }
        }
        return cappedDecimal(precision, scale);
    }

    private static DecimalType asDecimal(DataType type) {
        if (type instanceof DecimalType d) return d;
        if (type instanceof IntegralType i) return new DecimalType(integralPrecision(i.bits()), 0);
        return null;
    }

    private static int integralPrecision(int bits) {
        return switch (bits) {
            case 8 -> 3;
            case 16 -> 5;
            case 32 -> 10;
            case 64 -> 19;
            default -> DECIMAL_MAX_PRECISION;
        };
    }

    private static DecimalType cappedDecimal(int precision, int scale) {
        int s = Math.max(scale, 0);
        int p = Math.max(precision, 1);
        if (p > DECIMAL_MAX_PRECISION) {
            p = DECIMAL_MAX_PRECISION;
            s = Math.min(s, DECIMAL_MAX_PRECISION);
        }
        return new DecimalType(p, Math.min(s, p));
    }

    /** Least common type between two operand/branch types (CASE, coalesce, ...). */
    private static DataType leastCommon(DataType a, DataType b) {
        if (a == null) return b;
        if (b == null) return a;
        if (a instanceof NullType) return b;
        if (b instanceof NullType) return a;
        if (!known(a) || !known(b)) return UnknownType.INSTANCE;
        if (a.typeName().equals(b.typeName())) return a;
        if (a instanceof DecimalType da && b instanceof DecimalType db) {
            int scale = Math.max(da.scale(), db.scale());
            int precision = Math.max(da.precision() - da.scale(), db.precision() - db.scale()) + scale;
            return cappedDecimal(precision, scale);
        }
        if (isNumeric(a) && isNumeric(b)) {
            if (a instanceof DecimalType || b instanceof DecimalType) {
                DecimalType da = asDecimal(a);
                DecimalType db = asDecimal(b);
                return cappedDecimal(Math.max(da.precision(), db.precision()),
                        Math.max(da.scale(), db.scale()));
            }
            if (a instanceof FractionalType || b instanceof FractionalType) {
                return FractionalType.DOUBLE;
            }
            IntegralType ia = (IntegralType) a;
            IntegralType ib = (IntegralType) b;
            return ia.bits() >= ib.bits() ? ia : ib;
        }
        if (a instanceof StringType && b instanceof StringType) return new StringType();
        // Spark promotes a string/number mix to double
        boolean stringNumberMix = (a instanceof StringType && isNumeric(b))
                || (b instanceof StringType && isNumeric(a));
        if (stringNumberMix) return FractionalType.DOUBLE;
        return UnknownType.INSTANCE;
    }

    private static boolean isNumeric(DataType t) {
        return t instanceof IntegralType || t instanceof FractionalType || t instanceof DecimalType;
    }

    private static boolean known(DataType t) {
        return t != null && !(t instanceof UnknownType) && !(t instanceof NullType);
    }

    private static DataType typeOf(Expression e) {
        return e == null ? UnknownType.INSTANCE : e.dataType();
    }
}
