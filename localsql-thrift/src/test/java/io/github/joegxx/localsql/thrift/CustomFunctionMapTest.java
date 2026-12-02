package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.catalog.CatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbCatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import io.github.joegxx.localsql.rewrite.CustomFunctionRules;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * End-to-end for --function-map: user-configured renames and templates
 * override built-in function emission.
 */
class CustomFunctionMapTest {

    private ThriftServer server;

    @BeforeEach
    void setUp() throws Exception {
        DuckDbExecutor executor = new DuckDbExecutor();
        CatalogStore store = new DuckDbCatalogStore(executor);
        CatalogService catalog = new CatalogService(store);
        CustomFunctionRules rules = CustomFunctionRules.compile(
                Map.of("my_upper", "upper"),
                Map.of("next_friday", "date_add({0}, 7)"));
        server = new ThriftServer(catalog, executor, "default", null, rules);
    }

    @AfterEach
    void tearDown() {
        server.stop();
    }

    @Test
    void customRenameOverridesFunctionName() throws Exception {
        var r = server.executeSparkSql("SELECT my_upper('ab')");
        assertEquals("AB", r.rows().get(0).get(0));
    }

    @Test
    void customTemplateRewritesArguments() throws Exception {
        var r = server.executeSparkSql("SELECT next_friday(date '2020-03-05')");
        Object v = r.rows().get(0).get(0);
        String s = String.valueOf(v);
        if (s.length() > 10) s = s.substring(0, 10);
        assertEquals("2020-03-12", s);
    }

    @Test
    void builtinsStillWorkAlongsideCustomMap() throws Exception {
        var r = server.executeSparkSql("SELECT nvl(null, 'x'), upper('ab')");
        assertEquals("x", r.rows().get(0).get(0));
        assertEquals("AB", r.rows().get(0).get(1));
    }

    @Test
    void customRulesApplyToInsertCtasAndViews() throws Exception {
        server.executeSparkSql("CREATE TABLE cm_src (id INT, name VARCHAR)");
        server.executeSparkSql("INSERT INTO cm_src VALUES (1, 'ab')");
        server.executeSparkSql("CREATE TABLE cm_ctas AS SELECT id, my_upper(name) AS u FROM cm_src");
        var ctas = server.executeSparkSql("SELECT id, u FROM cm_ctas");
        assertEquals("AB", ctas.rows().get(0).get(1));

        server.executeSparkSql("CREATE TABLE cm_dst (id INT, u VARCHAR)");
        server.executeSparkSql("INSERT INTO cm_dst SELECT id, my_upper(name) FROM cm_src");
        var inserted = server.executeSparkSql("SELECT u FROM cm_dst");
        assertEquals("AB", inserted.rows().get(0).get(0));

        server.executeSparkSql("CREATE VIEW cm_v AS SELECT next_friday(DATE '2020-03-05') AS d");
        var viewed = server.executeSparkSql("SELECT cast(d AS VARCHAR) FROM cm_v");
        String day = String.valueOf(viewed.rows().get(0).get(0));
        assertEquals("2020-03-12", day.substring(0, 10));
    }

    @Test
    void customRuleOverridesBuiltinRule() throws Exception {
        DuckDbExecutor executor = new DuckDbExecutor();
        CatalogService catalog = new CatalogService(new DuckDbCatalogStore(executor));
        CustomFunctionRules rules = CustomFunctionRules.compile(Map.of("upper", "lower"), Map.of());
        ThriftServer overriding = new ThriftServer(catalog, executor, "default", null, rules);
        try {
            var r = overriding.executeSparkSql("SELECT upper('AB')");
            assertEquals("ab", r.rows().get(0).get(0));
        } finally {
            overriding.stop();
        }
    }
}
