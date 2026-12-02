package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.analyzer.BuiltInFunctionCatalog;
import io.github.joegxx.localsql.analyzer.SemanticAnalyzer;
import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import io.github.joegxx.localsql.ir.relation.Relation;
import io.github.joegxx.localsql.ir.statement.QueryStatement;
import io.github.joegxx.localsql.ir.statement.Statement;
import io.github.joegxx.localsql.ir.type.IntegralType;
import io.github.joegxx.localsql.ir.type.StringType;
import io.github.joegxx.localsql.parser.SparkSqlParser;
import io.github.joegxx.localsql.spark.SparkAstBuilder;
import io.github.joegxx.localsql.udf.api.UdfDefinition;
import io.github.joegxx.localsql.udf.api.UdfKind;
import io.github.joegxx.localsql.udf.api.UdfRegistry;
import io.github.joegxx.localsql.udf.runtime.HiveUdfGateway;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A3 conflict policy: a UDF whose source name also binds a built-in function
 * is an explicit ambiguity — the analyzer rejects it instead of letting
 * registration order or rewrite timing decide the winner. Aliased built-ins
 * (substr -> substring) conflict too.
 */
class A3UdfConflictPolicyTest {

    private static UdfDefinition udf(String name) {
        return new UdfDefinition(name + "/1", name, "com.example." + name,
                UdfKind.SCALAR, List.of(new StringType()), new StringType(), "/tmp/" + name + ".jar",
                "3.1", 0);
    }

    private static SemanticAnalyzer analyzer(CatalogService catalog, Set<String> udfNames) throws Exception {
        catalog.registerTable("default", "t", "TABLE",
                List.of(new CatalogService.ColumnDef("name", new StringType(), true, null),
                        new CatalogService.ColumnDef("id", IntegralType.BIGINT, true, null)),
                null, "duckdb", null, null, null);
        return new SemanticAnalyzer(catalog.catalog(), BuiltInFunctionCatalog.instance(), false, udfNames);
    }

    private static Relation analyze(SemanticAnalyzer analyzer, String sql) {
        Statement stmt = new SparkAstBuilder().buildStatement(sql, s -> new SparkSqlParser().parseStatement(s));
        QueryStatement q = (QueryStatement) stmt;
        return analyzer.analyze(q.query(), "default");
    }

    @Test
    void udfShadowingABuiltinIsRejectedAsAmbiguous() throws Exception {
        SemanticAnalyzer a = analyzer(new CatalogService(), Set.of("upper"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> analyze(a, "SELECT upper(name) FROM t"));
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
        assertTrue(e.getMessage().contains("upper"), e.getMessage());
    }

    @Test
    void udfShadowingABuiltinAliasIsRejectedToo() throws Exception {
        // 'substr' is a built-in alias of substring, so it is still a clash
        SemanticAnalyzer a = analyzer(new CatalogService(), Set.of("substr"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> analyze(a, "SELECT substr(name, 1, 2) FROM t"));
        assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
    }

    @Test
    void aUdfWithoutABuiltinNameStillBinds() throws Exception {
        SemanticAnalyzer a = analyzer(new CatalogService(), Set.of("mask_phone"));
        assertDoesNotThrow(() -> analyze(a, "SELECT mask_phone(name) AS m FROM t"),
                "a UDF name with no built-in counterpart must not be rejected");
    }

    @Test
    void pipelineRejectsTheAmbiguityEndToEnd() throws Exception {
        UdfRegistry registry = new UdfRegistry();
        registry.register(udf("upper"));
        try (DuckDbExecutor executor = new DuckDbExecutor()) {
            CatalogService catalog = new CatalogService();
            catalog.registerTable("default", "t", "TABLE",
                    List.of(new CatalogService.ColumnDef("name", new StringType(), true, null)),
                    null, "duckdb", null, null, null);
            UdfSupport support = new UdfSupport(registry, new HiveUdfGateway(), 30_000);
            SqlPipeline pipeline = new SqlPipeline(catalog, executor, support);
            try {
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> pipeline.execute("SELECT upper(name) FROM t"));
                assertTrue(e.getMessage().contains("ambiguous"), e.getMessage());
            } finally {
                support.close();
            }
        }
    }
}
