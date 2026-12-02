package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.Catalog;
import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.catalog.CatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbCatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F2 completion: a DDL transaction whose COMMIT outcome is UNKNOWN must not
 * leave the in-memory catalog drifting from the physical store. The store
 * (same DuckDB transaction) is the only trustworthy view: the catalog is
 * reloaded from it. When the reload itself fails, all further execution is
 * blocked instead of running on unverifiable metadata.
 *
 * The COMMIT failure is injected through {@link SqlPipeline}'s
 * transaction-control seam: the hook either lets the real COMMIT land and
 * then throws (outcome unknown, actually committed) or aborts the
 * transaction and throws (outcome unknown, actually rolled back) — both
 * shapes leave the pipeline unable to tell which happened.
 */
class F2UnknownCommitRecoveryTest {

    /** Delegating store whose loads can be made to fail on demand. */
    private static final class FailLoadStore implements CatalogStore {
        private final CatalogStore delegate;
        final AtomicBoolean failLoads = new AtomicBoolean(false);

        FailLoadStore(CatalogStore delegate) { this.delegate = delegate; }

        private void maybeFail() throws Exception {
            if (failLoads.get()) throw new IllegalStateException("injected store reload failure");
        }

        @Override public void init() throws Exception { delegate.init(); }
        @Override public long saveTable(Catalog.Table table) throws Exception { return delegate.saveTable(table); }
        @Override public void deleteTable(long tableId) throws Exception { delegate.deleteTable(tableId); }
        @Override public Optional<Catalog.Table> loadTable(long tableId) throws Exception {
            maybeFail();
            return delegate.loadTable(tableId);
        }
        @Override public Optional<Catalog.Table> loadTable(String db, String t) throws Exception {
            maybeFail();
            return delegate.loadTable(db, t);
        }
        @Override public List<Catalog.Table> loadTables(String db) throws Exception {
            maybeFail();
            return delegate.loadTables(db);
        }
        @Override public void saveDatabase(Catalog.Database d) throws Exception { delegate.saveDatabase(d); }
        @Override public void deleteDatabase(String name) throws Exception { delegate.deleteDatabase(name); }
        @Override public List<Catalog.Database> loadDatabases() throws Exception {
            maybeFail();
            return delegate.loadDatabases();
        }
        @Override public void saveRuntimeInfo(long id, String n, String s) throws Exception { delegate.saveRuntimeInfo(id, n, s); }
        @Override public Optional<RuntimeInfo> loadRuntimeInfo(long id) throws Exception { return delegate.loadRuntimeInfo(id); }
        @Override public List<RuntimeInfo> loadAllRuntimeInfo() throws Exception { return delegate.loadAllRuntimeInfo(); }
    }

    @Test
    void unknownCommitThatActuallyLandedKeepsCatalogAlignedWithStore() throws Exception {
        try (DuckDbExecutor exec = new DuckDbExecutor()) {
            CatalogService catalog = new CatalogService(new DuckDbCatalogStore(exec));
            SqlPipeline pipeline = new SqlPipeline(catalog, exec);
            pipeline.execute("CREATE TABLE base (id INT)");

            // real COMMIT lands, then the outcome report is lost
            pipeline.setTransactionControlHook(sql -> {
                if (sql.equals("COMMIT")) {
                    exec.run("COMMIT");
                    throw new SQLException("injected: commit outcome lost");
                }
            });
            SQLException e = assertThrows(SQLException.class,
                    () -> pipeline.execute("CREATE TABLE healed (id INT)"));
            assertTrue(e.getMessage().contains("reloaded"), "must report the store reload: " + e.getMessage());
            // the transaction DID commit physically and in the store: the
            // heal must keep the entry, not restore the stale snapshot
            assertTrue(catalog.getTable("default", "healed").isPresent(),
                    "F2: an unknown-outcome commit that landed must stay visible after the heal");
            // the current process keeps serving queries against it
            pipeline.setTransactionControlHook(null);
            pipeline.execute("INSERT INTO healed VALUES (42)");
            var healed = pipeline.execute("SELECT id FROM healed");
            assertEquals(1, healed.rows().size());
            assertEquals(42, ((Number) healed.rows().get(0).get(0)).intValue());
            // and a fresh service over the same store agrees (no restart drift)
            CatalogService reopened = new CatalogService(new DuckDbCatalogStore(exec));
            assertTrue(reopened.getTable("default", "healed").isPresent(),
                    "F2: reopened store must agree with the healed in-memory catalog");
            assertFalse(reopened.getTable("default", "ghost").isPresent());
        }
    }

    @Test
    void unknownCommitThatActuallyAbortedLeavesNoGhost() throws Exception {
        try (DuckDbExecutor exec = new DuckDbExecutor()) {
            CatalogService catalog = new CatalogService(new DuckDbCatalogStore(exec));
            SqlPipeline pipeline = new SqlPipeline(catalog, exec);
            pipeline.execute("CREATE TABLE base (id INT)");

            // DuckDB auto-aborted the transaction on the failed commit
            pipeline.setTransactionControlHook(sql -> {
                if (sql.equals("COMMIT")) {
                    exec.run("ROLLBACK");
                    throw new SQLException("injected: commit rejected");
                }
            });
            SQLException e = assertThrows(SQLException.class,
                    () -> pipeline.execute("CREATE TABLE ghost (id INT)"));
            assertTrue(e.getMessage().contains("reloaded"), "must report the store reload: " + e.getMessage());
            // physical table is gone and so is the catalog entry
            assertFalse(catalog.getTable("default", "ghost").isPresent(),
                    "F2: an unknown-outcome commit that aborted must not leave a ghost entry");
            int physicalGhost = ((Number) exec.execute(
                    "SELECT COUNT(*) FROM duckdb_tables() WHERE table_name = 'ghost'")
                    .rows().get(0).get(0)).intValue();
            assertEquals(0, physicalGhost, "physical ghost table must be rolled back");
            // subsequent DDL still works
            pipeline.setTransactionControlHook(null);
            pipeline.execute("CREATE TABLE after (id INT)");
            assertTrue(catalog.getTable("default", "after").isPresent());
        }
    }

    @Test
    void reloadFailureBlocksAllFurtherExecution() throws Exception {
        try (DuckDbExecutor exec = new DuckDbExecutor()) {
            FailLoadStore store = new FailLoadStore(new DuckDbCatalogStore(exec));
            CatalogService catalog = new CatalogService(store);
            SqlPipeline pipeline = new SqlPipeline(catalog, exec);
            pipeline.execute("CREATE TABLE base (id INT)");

            store.failLoads.set(true);
            pipeline.setTransactionControlHook(sql -> {
                if (sql.equals("COMMIT")) {
                    exec.run("ROLLBACK");
                    throw new SQLException("injected: commit rejected");
                }
            });
            SQLException e = assertThrows(SQLException.class,
                    () -> pipeline.execute("CREATE TABLE doomed (id INT)"));
            assertTrue(e.getMessage().contains("blocked"),
                    "must report the blocked execution: " + e.getMessage());

            // every further statement is refused, even plain SELECT
            SQLException blocked = assertThrows(SQLException.class, () -> pipeline.execute("SELECT 1"));
            assertTrue(blocked.getMessage().contains("blocked"),
                    "a latched recovery failure must refuse further execution: " + blocked.getMessage());
        }
    }

    @Test
    void memoryOnlyModeFallsBackToSnapshotAndKeepsServing() throws Exception {
        try (DuckDbExecutor exec = new DuckDbExecutor()) {
            CatalogService catalog = new CatalogService(); // no store: memory only
            SqlPipeline pipeline = new SqlPipeline(catalog, exec);

            pipeline.setTransactionControlHook(sql -> {
                if (sql.equals("COMMIT")) {
                    exec.run("ROLLBACK");
                    throw new SQLException("injected: commit rejected");
                }
            });
            SQLException e = assertThrows(SQLException.class,
                    () -> pipeline.execute("CREATE TABLE mg (id INT)"));
            assertTrue(e.getMessage().contains("unknown"), "must report the unknown outcome: " + e.getMessage());
            // no store to reload from: the pre-statement snapshot is the best
            // committed state, restored by inCatalogTransaction
            assertFalse(catalog.getTable("default", "mg").isPresent(),
                    "F2: memory-only mode must fall back to the snapshot");
            // and execution continues instead of blocking
            pipeline.setTransactionControlHook(null);
            assertEquals(1, pipeline.execute("SELECT 1").rows().size());
        }
    }
}
