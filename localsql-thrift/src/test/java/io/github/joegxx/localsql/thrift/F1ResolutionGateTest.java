package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.analyzer.BuiltInFunctionCatalog;
import io.github.joegxx.localsql.analyzer.SemanticAnalyzer;
import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.ir.expression.Identifier;
import io.github.joegxx.localsql.ir.relation.Filter;
import io.github.joegxx.localsql.ir.relation.Limit;
import io.github.joegxx.localsql.ir.relation.Project;
import io.github.joegxx.localsql.ir.relation.Relation;
import io.github.joegxx.localsql.ir.relation.TableScan;
import io.github.joegxx.localsql.ir.statement.QueryStatement;
import io.github.joegxx.localsql.ir.statement.Statement;
import io.github.joegxx.localsql.ir.type.IntegralType;
import io.github.joegxx.localsql.ir.validation.ResolutionGate;
import io.github.joegxx.localsql.parser.SparkSqlParser;
import io.github.joegxx.localsql.rewrite.RewriteEngine;
import io.github.joegxx.localsql.spark.SparkAstBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F1 gate: IR leaving analysis (and rewrite) must contain no unresolved user
 * identifiers — the generator serializes bound references and never guesses
 * names. The gate is called at the generator entry for DQL, INSERT SELECT,
 * CTAS and CREATE VIEW.
 */
class F1ResolutionGateTest {

    private CatalogService catalog;
    private SemanticAnalyzer analyzer;
    private RewriteEngine rewriter;

    @BeforeEach
    void setUp() throws Exception {
        catalog = new CatalogService(); // memory-only metadata
        catalog.registerTable("default", "t", "TABLE",
                List.of(new CatalogService.ColumnDef("id", IntegralType.BIGINT, true, null),
                        new CatalogService.ColumnDef("name", new io.github.joegxx.localsql.ir.type.StringType(), true, null)),
                null, "duckdb", null, null, null);
        analyzer = new SemanticAnalyzer(catalog.catalog(), BuiltInFunctionCatalog.instance(), false);
        rewriter = new RewriteEngine();
    }

    private Relation analyzeRewrite(String sql) {
        Statement stmt = new SparkAstBuilder().buildStatement(sql, s -> new SparkSqlParser().parseStatement(s));
        QueryStatement q = (QueryStatement) stmt;
        Relation rel = analyzer.analyze(q.query(), "default");
        return rewriter.rewrite(rel);
    }

    @Test
    void analyzedAndRewrittenQueriesPassTheGate() {
        for (String sql : List.of(
                "SELECT id AS x FROM t",
                "WITH c AS (SELECT id FROM t) SELECT c.id, count(*) AS n FROM c GROUP BY c.id",
                "SELECT * FROM t WHERE id IN (SELECT id FROM t) ORDER BY id LIMIT 5",
                "SELECT a.id FROM t a JOIN t b ON a.id = b.id",
                "SELECT upper(name) AS u FROM t",
                "SELECT id FROM t LATERAL VIEW explode(array(1, 2)) v AS n",
                "SELECT rank() OVER (PARTITION BY name ORDER BY id DESC) AS r FROM t",
                "SELECT sum(id) OVER (ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS s FROM t")) {
            Relation rel = analyzeRewrite(sql);
            assertDoesNotThrow(() -> ResolutionGate.requireResolved(rel),
                    () -> "a fully analyzed query must pass the gate: " + sql);
        }
    }

    @Test
    void bareIdentifierInTheTreeIsRejected() {
        TableScan scan = new TableScan(List.of("t"), List.of());
        Project project = new Project(scan, List.of(new Identifier("mystery_col", false)), false);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ResolutionGate.requireResolved(project));
        assertTrue(e.getMessage().contains("mystery_col"), e.getMessage());
    }

    @Test
    void gateReachesNestedNodesUnderPassThroughRelations() {
        TableScan scan = new TableScan(List.of("t"), List.of());
        Filter filter = new Filter(scan, new Identifier("bad_pred", false));
        Limit limit = new Limit(filter, 10, 0);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ResolutionGate.requireResolved(limit));
        assertTrue(e.getMessage().contains("bad_pred"), e.getMessage());
    }
}
