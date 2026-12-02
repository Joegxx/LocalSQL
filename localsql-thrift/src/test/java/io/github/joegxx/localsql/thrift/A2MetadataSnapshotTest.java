package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import org.apache.hive.service.rpc.thrift.TColumn;
import org.apache.hive.service.rpc.thrift.TFetchOrientation;
import org.apache.hive.service.rpc.thrift.TFetchResultsReq;
import org.apache.hive.service.rpc.thrift.TFetchResultsResp;
import org.apache.hive.service.rpc.thrift.TGetTablesReq;
import org.apache.hive.service.rpc.thrift.TGetTablesResp;
import org.apache.hive.service.rpc.thrift.TOpenSessionReq;
import org.apache.hive.service.rpc.thrift.TSessionHandle;
import org.apache.hive.service.rpc.thrift.TStatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2 residual: metadata readers (GetTables/GetColumns/GetSchemas) must not
 * observe a DDL's uncommitted in-memory catalog state. They share the
 * pipeline monitor with statement execution, so a reader arriving during a
 * DDL transaction blocks until it commits/rolls back instead of returning a
 * half-applied catalog.
 *
 * The DDL's COMMIT is held open by the pipeline's transaction seam while a
 * reader thread is started; a non-synchronized reader would return early
 * (observing the just-registered table), while the synchronized reader must
 * still be blocked.
 */
class A2MetadataSnapshotTest {

    private DuckDbExecutor executor;
    private CatalogService catalog;
    private SqlPipeline pipeline;
    private LocalSqlThriftService service;
    private TSessionHandle session;

    @BeforeEach
    void setUp() throws Exception {
        executor = new DuckDbExecutor();
        catalog = new CatalogService(); // memory-only: no store involved
        pipeline = new SqlPipeline(catalog, executor);
        service = new LocalSqlThriftService(catalog, pipeline);
        session = service.OpenSession(new TOpenSessionReq()).getSessionHandle();
    }

    @AfterEach
    void tearDown() throws Exception {
        pipeline.setTransactionControlHook(null);
        executor.close();
    }

    @Test
    void metadataReaderBlocksUntilDdlCommits() throws Exception {
        CountDownLatch inCommit = new CountDownLatch(1);
        CountDownLatch releaseCommit = new CountDownLatch(1);
        pipeline.setTransactionControlHook(sql -> {
            if ("COMMIT".equals(sql)) {
                inCommit.countDown();
                try {
                    releaseCommit.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        AtomicReference<List<String>> readerTables = new AtomicReference<>();

        ConcurrentRun ddl = ConcurrentRun.start(() -> pipeline.execute("CREATE TABLE mid_txn (id INT)"));
        ConcurrentRun reader = null;
        try {
            assertTrue(inCommit.await(10, TimeUnit.SECONDS), "the DDL must reach COMMIT");

            // now the DDL is parked between work and COMMIT: start the reader
            // and give it ample time to reach GetTables (it is fast when not
            // blocked), then assert it has NOT completed — completing would
            // mean it observed the just-registered, uncommitted table.
            reader = ConcurrentRun.start(() -> {
                TGetTablesResp tables = service.GetTables(new TGetTablesReq(session));
                assertEquals(TStatusCode.SUCCESS_STATUS, tables.getStatus().getStatusCode(),
                        () -> "GetTables failed: " + tables.getStatus().getErrorMessage());
                TFetchResultsResp fetched = service.FetchResults(
                        new TFetchResultsReq(tables.getOperationHandle(), TFetchOrientation.FETCH_FIRST, 1000));
                readerTables.set(tableNames(fetched));
            });
            reader.awaitStart(10, TimeUnit.SECONDS);
            Thread.sleep(1000);
            assertNull(readerTables.get(),
                    "a metadata reader must not observe uncommitted catalog state");
            assertTrue(reader.isActive(),
                    "the metadata reader must block on the pipeline monitor until the DDL settles");
        } finally {
            releaseCommit.countDown();
            ddl.joinAndPropagate(15, TimeUnit.SECONDS);
            if (reader != null) reader.joinAndPropagate(15, TimeUnit.SECONDS);
        }

        // after the commit the reader sees the committed table
        assertTrue(readerTables.get().contains("mid_txn"),
                () -> "the committed table must be visible afterwards: " + readerTables.get());
    }

    @Test
    void failedDdlLeavesNothingForMetadataReaders() throws Exception {
        // CTAS that fails mid-transaction: the reader must never see the ghost
        try {
            pipeline.execute("CREATE TABLE ghost (id INT) AS SELECT 'not_int'");
        } catch (Exception expected) {
            // the statement fails; A2 only cares what the reader sees afterwards
        }
        TFetchResultsResp fetched = service.FetchResults(new TFetchResultsReq(
                service.GetTables(new TGetTablesReq(session)).getOperationHandle(),
                TFetchOrientation.FETCH_FIRST, 1000));
        assertFalse(tableNames(fetched).contains("ghost"),
                "a rolled-back DDL must not be visible to metadata readers");
    }

    private static List<String> tableNames(TFetchResultsResp fetched) {
        List<TColumn> cols = fetched.getResults().getColumns();
        List<String> names = new ArrayList<>();
        if (cols.isEmpty()) return names;
        TColumn nameCol = cols.get(2); // TABLE_NAME
        for (int r = 0; r < nameCol.getStringVal().getValuesSize(); r++) {
            byte[] nulls = nameCol.getStringVal().getNulls();
            if (nulls == null || nulls.length <= r / 8 || (nulls[r / 8] & (1 << (r % 8))) == 0) {
                names.add(nameCol.getStringVal().getValues().get(r));
            }
        }
        return names;
    }

    /** Small thread wrapper: records the thrown failure instead of losing it. */
    private static final class ConcurrentRun {
        private final Thread thread;
        private final CountDownLatch started = new CountDownLatch(1);
        private volatile Throwable failure;

        private ConcurrentRun(Runnable body) {
            this.thread = new Thread(() -> {
                started.countDown();
                try {
                    body.run();
                } catch (Throwable t) {
                    failure = t;
                }
            }, "a2-reader");
            thread.setDaemon(true);
            thread.start();
        }

        static ConcurrentRun start(ThrowingRunnable body) {
            return new ConcurrentRun(() -> {
                try {
                    body.run();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        void awaitStart(long timeout, TimeUnit unit) throws InterruptedException {
            assertTrue(started.await(timeout, unit), "the helper thread must start");
        }

        boolean isActive() { return thread.isAlive(); }

        void joinAndPropagate(long timeout, TimeUnit unit) throws Exception {
            thread.join(unit.toMillis(timeout));
            assertFalse(thread.isAlive(), "the helper thread must finish within the timeout");
            if (failure != null) throw new AssertionError("helper thread failed", failure);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
