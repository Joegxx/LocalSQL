package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.analyzer.BuiltInFunctionCatalog;
import io.github.joegxx.localsql.analyzer.SemanticAnalyzer;
import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.ir.expression.AttributeReference;
import io.github.joegxx.localsql.ir.relation.Relation;
import io.github.joegxx.localsql.ir.statement.QueryStatement;
import io.github.joegxx.localsql.ir.statement.Statement;
import io.github.joegxx.localsql.ir.type.BooleanType;
import io.github.joegxx.localsql.ir.type.DataType;
import io.github.joegxx.localsql.ir.type.DecimalType;
import io.github.joegxx.localsql.ir.type.FractionalType;
import io.github.joegxx.localsql.ir.type.IntegralType;
import io.github.joegxx.localsql.ir.type.StringType;
import io.github.joegxx.localsql.ir.type.UnknownType;
import io.github.joegxx.localsql.parser.SparkSqlParser;
import io.github.joegxx.localsql.spark.SparkAstBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F1 type propagation: the analyzer binds output column types instead of
 * leaving them Unknown/STRING — literals, casts, numeric promotion, decimal
 * precision/scale, comparisons, CASE, and aggregate/window return types.
 * Shapes we cannot type stay Unknown (no silent STRING claim).
 */
class F1TypePropagationTest {

    private CatalogService catalog;
    private SemanticAnalyzer analyzer;

    @BeforeEach
    void setUp() throws Exception {
        catalog = new CatalogService(); // memory-only metadata
        catalog.registerTable("default", "t", "TABLE",
                List.of(new CatalogService.ColumnDef("id", IntegralType.BIGINT, true, null),
                        new CatalogService.ColumnDef("i", IntegralType.INT, true, null),
                        new CatalogService.ColumnDef("d", FractionalType.DOUBLE, true, null),
                        new CatalogService.ColumnDef("s", new StringType(), true, null),
                        new CatalogService.ColumnDef("dec", new DecimalType(10, 2), true, null),
                        new CatalogService.ColumnDef("b", new BooleanType(), true, null)),
                null, "duckdb", null, null, null);
        analyzer = new SemanticAnalyzer(catalog.catalog(), BuiltInFunctionCatalog.instance(), false);
    }

    private List<AttributeReference> output(String sql) {
        Statement stmt = new SparkAstBuilder().buildStatement(sql, s -> new SparkSqlParser().parseStatement(s));
        assertInstanceOf(QueryStatement.class, stmt);
        Relation rel = analyzer.analyze(((QueryStatement) stmt).query(), "default");
        return rel.output();
    }

    @Test
    void columnAliasesCarryTheirBoundTypes() {
        List<AttributeReference> out = output("SELECT id AS x, i AS y, d AS z, s AS n, dec AS q FROM t");
        assertEquals(List.of("x", "y", "z", "n", "q"), out.stream().map(AttributeReference::name).toList());
        assertEquals(IntegralType.BIGINT, out.get(0).dataType());
        assertEquals(IntegralType.INT, out.get(1).dataType());
        assertEquals(FractionalType.DOUBLE, out.get(2).dataType());
        assertEquals(new StringType(), out.get(3).dataType());
        assertEquals(new DecimalType(10, 2), out.get(4).dataType());
    }

    @Test
    void castYieldsTheTargetType() {
        assertEquals(new DecimalType(12, 3),
                output("SELECT cast(id AS DECIMAL(12,3)) AS c FROM t").get(0).dataType());
        assertEquals(IntegralType.INT,
                output("SELECT cast(d AS INT) AS c FROM t").get(0).dataType());
        assertEquals(FractionalType.DOUBLE,
                output("SELECT cast(i AS DOUBLE) AS c FROM t").get(0).dataType());
    }

    @Test
    void numericArithmeticPromotesLikeSpark() {
        assertEquals(IntegralType.BIGINT, output("SELECT id + 1 AS n FROM t").get(0).dataType());
        assertEquals(IntegralType.INT, output("SELECT i + i AS n FROM t").get(0).dataType());
        assertEquals(FractionalType.DOUBLE, output("SELECT id / 2 AS r FROM t").get(0).dataType());
        assertEquals(FractionalType.DOUBLE, output("SELECT d * 2 AS r FROM t").get(0).dataType());
    }

    @Test
    void decimalArithmeticCarriesPrecisionAndScale() {
        // (3,2) + (10,0): scale=2, intDigits=max(1,10), precision=10+2+1=13
        DataType sum = output(
                "SELECT cast(1.25 AS DECIMAL(3,2)) + cast(2 AS DECIMAL(10,0)) AS r FROM t").get(0).dataType();
        assertEquals(new DecimalType(13, 2), sum);
        // (10,2) * (10,0): scale=2, precision=10+10+1=21
        DataType product = output("SELECT dec * cast(2 AS DECIMAL(10,0)) AS r FROM t")
                .get(0).dataType();
        assertEquals(new DecimalType(21, 2), product);
    }

    @Test
    void decimalLiteralHasItsOwnPrecisionAndScale() {
        assertEquals(new DecimalType(3, 2), output("SELECT 1.25 AS d FROM t").get(0).dataType());
        assertEquals(new DecimalType(1, 1), output("SELECT 0.5 AS d FROM t").get(0).dataType());
    }

    @Test
    void comparisonsAndLogicAreBoolean() {
        assertEquals(new BooleanType(), output("SELECT id = 1 AS eq FROM t").get(0).dataType());
        assertEquals(new BooleanType(), output("SELECT id > 0 AND b AS c FROM t").get(0).dataType());
        assertEquals(new BooleanType(), output("SELECT id IS NULL AS n FROM t").get(0).dataType());
        assertEquals(new BooleanType(), output("SELECT id IN (1, 2) AS n FROM t").get(0).dataType());
        assertEquals(new BooleanType(), output("SELECT NOT b AS n FROM t").get(0).dataType());
    }

    @Test
    void caseAndNullSafeExpressionsResolveCommonTypes() {
        // BIGINT branch vs INT branch -> BIGINT
        assertEquals(IntegralType.BIGINT, output(
                "SELECT CASE WHEN id > 0 THEN id ELSE 0 END AS c FROM t").get(0).dataType());
        // string || string -> string
        assertEquals(new StringType(), output("SELECT s || 'x' AS c FROM t").get(0).dataType());
        // DECIMAL branch keeps its decimal shape
        assertEquals(new DecimalType(10, 2), output(
                "SELECT CASE WHEN b THEN dec ELSE null END AS c FROM t").get(0).dataType());
    }

    @Test
    void aggregateAndScalarFunctionsCarryReturnTypes() {
        List<AttributeReference> agg = output(
                "SELECT count(*) AS c, sum(id) AS s, avg(id) AS a, min(s) AS m, max(dec) AS mx FROM t");
        assertEquals(IntegralType.BIGINT, agg.get(0).dataType());
        assertEquals(IntegralType.BIGINT, agg.get(1).dataType());  // sum over integral -> BIGINT
        assertEquals(FractionalType.DOUBLE, agg.get(2).dataType());
        assertEquals(new StringType(), agg.get(3).dataType());
        assertEquals(new DecimalType(10, 2), agg.get(4).dataType()); // min/max keep arg type

        List<AttributeReference> scalar = output(
                "SELECT upper(s) AS u, length(s) AS l, abs(i) AS a FROM t");
        assertEquals(new StringType(), scalar.get(0).dataType());
        assertEquals(IntegralType.INT, scalar.get(1).dataType());
        assertEquals(IntegralType.INT, scalar.get(2).dataType());
    }

    @Test
    void groupedOutputKeepsKeyAndAggregateTypes() {
        List<AttributeReference> out = output("SELECT id, count(*) AS c FROM t GROUP BY id");
        assertEquals(List.of("id", "c"), out.stream().map(AttributeReference::name).toList());
        assertEquals(IntegralType.BIGINT, out.get(0).dataType());
        assertEquals(IntegralType.BIGINT, out.get(1).dataType());
    }

    @Test
    void untypableFunctionsStayUnknownInsteadOfString() {
        AttributeReference out = output("SELECT unknown_fn(s) AS u FROM t").get(0);
        assertTrue(out.dataType() instanceof UnknownType,
                "an unknown function must stay Unknown, not be silently typed STRING: "
                        + out.dataType());
    }
}
