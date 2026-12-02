package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbCatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import org.apache.hive.service.rpc.thrift.TCancelOperationReq;
import org.apache.hive.service.rpc.thrift.TCancelOperationResp;
import org.apache.hive.service.rpc.thrift.TCloseOperationReq;
import org.apache.hive.service.rpc.thrift.TCloseOperationResp;
import org.apache.hive.service.rpc.thrift.TCloseSessionReq;
import org.apache.hive.service.rpc.thrift.TCloseSessionResp;
import org.apache.hive.service.rpc.thrift.TColumn;
import org.apache.hive.service.rpc.thrift.TExecuteStatementReq;
import org.apache.hive.service.rpc.thrift.TExecuteStatementResp;
import org.apache.hive.service.rpc.thrift.TFetchOrientation;
import org.apache.hive.service.rpc.thrift.TFetchResultsReq;
import org.apache.hive.service.rpc.thrift.TFetchResultsResp;
import org.apache.hive.service.rpc.thrift.TGetColumnsReq;
import org.apache.hive.service.rpc.thrift.TGetColumnsResp;
import org.apache.hive.service.rpc.thrift.TGetOperationStatusReq;
import org.apache.hive.service.rpc.thrift.TGetOperationStatusResp;
import org.apache.hive.service.rpc.thrift.TGetQueryIdReq;
import org.apache.hive.service.rpc.thrift.TGetQueryIdResp;
import org.apache.hive.service.rpc.thrift.TGetResultSetMetadataReq;
import org.apache.hive.service.rpc.thrift.TGetResultSetMetadataResp;
import org.apache.hive.service.rpc.thrift.TGetTablesReq;
import org.apache.hive.service.rpc.thrift.TGetTablesResp;
import org.apache.hive.service.rpc.thrift.THandleIdentifier;
import org.apache.hive.service.rpc.thrift.TOpenSessionReq;
import org.apache.hive.service.rpc.thrift.TOpenSessionResp;
import org.apache.hive.service.rpc.thrift.TOperationHandle;
import org.apache.hive.service.rpc.thrift.TOperationState;
import org.apache.hive.service.rpc.thrift.TOperationType;
import org.apache.hive.service.rpc.thrift.TSessionHandle;
import org.apache.hive.service.rpc.thrift.TStatusCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F5 protocol correctness: session/operation handles are validated instead of
 * silently falling back, operations carry real status/error/query id state,
 * CloseSession cascades its cursors, and GetColumns/GetTables report real
 * metadata. All method-level: no port binding required.
 */
class F5ProtocolLifecycleTest {

    private LocalSqlThriftService service;
    private CatalogService catalog;
    private DuckDbExecutor executor;
    private TSessionHandle session;

    @BeforeEach
    void setUp() throws Exception {
        executor = new DuckDbExecutor();
        catalog = new CatalogService(new DuckDbCatalogStore(executor));
        executor.registerTable("typed",
                List.of(new DuckDbExecutor.ColDef("id", "BIGINT"),
                        new DuckDbExecutor.ColDef("amt", "DECIMAL(10,2)"),
                        new DuckDbExecutor.ColDef("name", "VARCHAR")),
                List.of(List.of(7L, 1.25, "seven")));
        catalog.registerTable("default", "typed", "TABLE",
                List.of(new CatalogService.ColumnDef("id", io.github.joegxx.localsql.ir.type.IntegralType.BIGINT, true, null),
                        new CatalogService.ColumnDef("amt", new io.github.joegxx.localsql.ir.type.DecimalType(10, 2), true, null),
                        new CatalogService.ColumnDef("name", new io.github.joegxx.localsql.ir.type.StringType(), true, null)),
                null, "duckdb", null, null, null);
        service = new LocalSqlThriftService(catalog, new SqlPipeline(catalog, executor));
        TOpenSessionResp open = service.OpenSession(new TOpenSessionReq());
        session = open.getSessionHandle();
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.close();
    }

    // ------------------------------------------------------------------
    // session handle validation (no silent default-session fallback)
    // ------------------------------------------------------------------

    @Test
    void executeRejectsMissingAndUnknownSessionHandles() throws Exception {
        TExecuteStatementReq noHandle = new TExecuteStatementReq();
        noHandle.setStatement("SELECT 1");
        assertError(service.ExecuteStatement(noHandle), "Invalid session handle");

        // a real session that was closed is no longer usable
        service.CloseSession(new TCloseSessionReq(session));
        TExecuteStatementResp closed = service.ExecuteStatement(
                new TExecuteStatementReq(session, "CREATE TABLE should_not_exist (id INT)"));
        assertError(closed, "Invalid session handle");
        assertTrue(catalog.getTable("default", "should_not_exist").isEmpty(),
                "a rejected statement must not touch the catalog");

        // a fabricated handle never authenticated by this service is rejected too
        TExecuteStatementResp fabricated = service.ExecuteStatement(
                new TExecuteStatementReq(randomSessionHandle(), "SELECT 1"));
        assertError(fabricated, "Invalid session handle");
    }

    @Test
    void closeSessionCascadesItsOperations() throws Exception {
        TOperationHandle op = exec("SELECT id FROM typed");
        service.CloseSession(new TCloseSessionReq(session));

        assertError(service.FetchResults(new TFetchResultsReq(op, TFetchOrientation.FETCH_FIRST, 100)),
                "Invalid operation handle");
        TGetResultSetMetadataResp meta = service.GetResultSetMetadata(new TGetResultSetMetadataReq(op));
        assertError(meta, "Invalid operation handle");
        assertNull(meta.getSchema());

        // closing an already-closed session is rejected, not silently ok
        assertError(service.CloseSession(new TCloseSessionReq(session)), "Invalid session handle");
    }

    // ------------------------------------------------------------------
    // operation status / lifecycle
    // ------------------------------------------------------------------

    @Test
    void operationStatusReflectsRealOutcome() throws Exception {
        TOperationHandle ok = exec("SELECT 1");
        TGetOperationStatusResp finished = service.GetOperationStatus(new TGetOperationStatusReq(ok));
        assertEquals(TStatusCode.SUCCESS_STATUS, finished.getStatus().getStatusCode());
        assertEquals(TOperationState.FINISHED_STATE, finished.getOperationState());
        assertFalse(finished.isSetErrorMessage());

        // a failed statement returns an error at execute time AND reports
        // ERROR_STATE (with the message) instead of a blanket FINISHED
        TExecuteStatementResp failed = service.ExecuteStatement(
                new TExecuteStatementReq(session, "SELECT bogus_fn(1)"));
        assertError(failed, "bogus_fn");
        TOperationHandle failedOp = failed.getOperationHandle();
        assertNotNull(failedOp);
        TGetOperationStatusResp status = service.GetOperationStatus(new TGetOperationStatusReq(failedOp));
        assertEquals(TStatusCode.SUCCESS_STATUS, status.getStatus().getStatusCode(),
                "the status call itself succeeds; the operation state carries the failure");
        assertEquals(TOperationState.ERROR_STATE, status.getOperationState());
        assertTrue(status.getErrorMessage().contains("bogus_fn"), status.getErrorMessage());
    }

    @Test
    void unknownOperationHandlesAreRejected() throws Exception {
        TOperationHandle ghost = new TOperationHandle(
                new THandleIdentifier(ByteBuffer.wrap(new byte[16]), ByteBuffer.wrap(new byte[16])),
                TOperationType.EXECUTE_STATEMENT, true);

        assertError(service.GetOperationStatus(new TGetOperationStatusReq(ghost)), "Invalid operation handle");
        assertError(service.GetResultSetMetadata(new TGetResultSetMetadataReq(ghost)), "Invalid operation handle");
        assertError(service.CloseOperation(new TCloseOperationReq(ghost)), "Invalid operation handle");
        assertError(service.CancelOperation(new TCancelOperationReq(ghost)), "Invalid operation handle");
    }

    @Test
    void closeOperationIsSingleUse() throws Exception {
        TOperationHandle op = exec("SELECT id FROM typed");
        TCloseOperationResp first = service.CloseOperation(new TCloseOperationReq(op));
        assertEquals(TStatusCode.SUCCESS_STATUS, first.getStatus().getStatusCode());

        assertError(service.CloseOperation(new TCloseOperationReq(op)), "Invalid operation handle");
        assertError(service.FetchResults(new TFetchResultsReq(op, TFetchOrientation.FETCH_FIRST, 100)),
                "Invalid operation handle");
    }

    @Test
    void cancelReportsUnsupportedInsteadOfFalseSuccess() throws Exception {
        TOperationHandle op = exec("SELECT id FROM typed");
        TCancelOperationResp cancel = service.CancelOperation(new TCancelOperationReq(op));
        assertEquals(TStatusCode.ERROR_STATUS, cancel.getStatus().getStatusCode(),
                "cancelling a synchronous statement must not claim success");
        assertTrue(cancel.getStatus().getErrorMessage().contains("not supported"),
                cancel.getStatus().getErrorMessage());
        // a rejected cancel leaves the finished result fetchable
        assertEquals(1, fetchCells(op).size());
    }

    @Test
    void queryIdIsStableForTheSameOperation() throws Exception {
        TOperationHandle op = exec("SELECT 1");
        TGetQueryIdResp first = service.GetQueryId(new TGetQueryIdReq(op));
        TGetQueryIdResp second = service.GetQueryId(new TGetQueryIdReq(op));
        assertFalse(first.getQueryId().isEmpty(), "a live operation must have a query id");
        assertEquals(first.getQueryId(), second.getQueryId(),
                "GetQueryId must be stable per operation, not a fresh UUID per call");
    }

    @Test
    void unsupportedFetchOrientationIsRejected() throws Exception {
        TOperationHandle op = exec("SELECT id FROM typed");
        TFetchResultsReq req = new TFetchResultsReq(op, TFetchOrientation.FETCH_ABSOLUTE, 100);
        assertError(service.FetchResults(req), "Unsupported fetch orientation");
        // the cursor is untouched: a normal FETCH_FIRST still returns the rows
        assertEquals(1, fetchCells(op).size());
    }

    @Test
    void bindFailureThrowsInsteadOfExitingTheHostJvm() throws Exception {
        ThriftServer server = new ThriftServer(catalog, executor);
        try (java.net.ServerSocket occupied = new java.net.ServerSocket(0)) {
            int port = occupied.getLocalPort();
            assertThrows(org.apache.thrift.transport.TTransportException.class,
                    () -> server.start(port),
                    "a port conflict must reach the caller, not System.exit the JVM");
        }
        // the JVM is still usable afterwards
        assertEquals(1, fetchCells(exec("SELECT id FROM typed")).size());
    }

    // ------------------------------------------------------------------
    // metadata readers: real types and filters
    // ------------------------------------------------------------------

    @Test
    void getColumnsReportsRealTypesAndPrecision() throws Exception {
        TGetColumnsReq req = new TGetColumnsReq(session);
        req.setTableName("typed");
        TGetColumnsResp resp = service.GetColumns(req);
        assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode());
        List<List<String>> rows = fetchStrings(resp.getOperationHandle());
        assertEquals(3, rows.size());
        // columns: 0 TABLE_CAT, 3 COLUMN_NAME, 4 DATA_TYPE, 6 COLUMN_SIZE,
        // 8 DECIMAL_DIGITS, 16 ORDINAL_POSITION
        assertEquals(java.util.Arrays.asList("id", String.valueOf(Types.BIGINT), "19", null, "1"),
                select(rows.get(0)));
        assertEquals(java.util.Arrays.asList("amt", String.valueOf(Types.DECIMAL), "10", "2", "2"),
                select(rows.get(1)));
        assertEquals(java.util.Arrays.asList("name", String.valueOf(Types.VARCHAR),
                String.valueOf(Integer.MAX_VALUE), null, "3"), select(rows.get(2)));
    }

    @Test
    void getTablesHonorsTableTypeFilter() throws Exception {
        catalog.registerTable("default", "typed_view", "VIEW",
                List.of(new CatalogService.ColumnDef("id", io.github.joegxx.localsql.ir.type.IntegralType.BIGINT, true, null)),
                null, "duckdb", null, null, null);

        TGetTablesReq onlyTables = new TGetTablesReq(session);
        onlyTables.setTableTypes(List.of("TABLE"));
        List<String> tableRows = tableNames(service.GetTables(onlyTables));
        assertTrue(tableRows.contains("typed"), "TABLE filter must include typed: " + tableRows);
        assertFalse(tableRows.contains("typed_view"), "TABLE filter must exclude views: " + tableRows);

        TGetTablesReq onlyViews = new TGetTablesReq(session);
        onlyViews.setTableTypes(List.of("VIEW"));
        List<String> viewRows = tableNames(service.GetTables(onlyViews));
        assertEquals(List.of("typed_view"), viewRows);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static List<String> select(List<String> row) {
        // Arrays.asList tolerates the null DECIMAL_DIGITS cell on non-decimal types
        return java.util.Arrays.asList(row.get(3), row.get(4), row.get(6), row.get(8), row.get(16));
    }

    private TOperationHandle exec(String sql) {
        TExecuteStatementResp resp = service.ExecuteStatement(new TExecuteStatementReq(session, sql));
        assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode(),
                () -> "execute failed: " + resp.getStatus().getErrorMessage());
        return resp.getOperationHandle();
    }

    private static void assertError(Object resp, String messageFragment) {
        TStatusCode code;
        String message;
        if (resp instanceof TExecuteStatementResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TFetchResultsResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TGetOperationStatusResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TGetResultSetMetadataResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TCloseOperationResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TCancelOperationResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TCloseSessionResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TGetColumnsResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else if (resp instanceof TGetTablesResp r) { code = r.getStatus().getStatusCode(); message = r.getStatus().getErrorMessage(); }
        else throw new AssertionError("unexpected response type: " + resp.getClass());
        assertEquals(TStatusCode.ERROR_STATUS, code,
                () -> "expected an error status, got " + code + " / " + message);
        assertTrue(String.valueOf(message).contains(messageFragment),
                () -> "error message must contain '" + messageFragment + "', got: " + message);
    }

    private List<List<String>> fetchStrings(TOperationHandle op) {
        TFetchResultsResp res = service.FetchResults(new TFetchResultsReq(op, TFetchOrientation.FETCH_FIRST, 10_000));
        assertEquals(TStatusCode.SUCCESS_STATUS, res.getStatus().getStatusCode(),
                () -> "fetch failed: " + res.getStatus().getErrorMessage());
        List<TColumn> cols = res.getResults().getColumns();
        List<List<String>> rows = new ArrayList<>();
        if (cols == null || cols.isEmpty()) return rows;
        List<List<String>> cells = new ArrayList<>();
        for (TColumn c : cols) cells.add(stringCells(c));
        int n = cells.get(0).size();
        for (int r = 0; r < n; r++) {
            List<String> row = new ArrayList<>(cells.size());
            for (List<String> col : cells) row.add(col.get(r));
            rows.add(row);
        }
        return rows;
    }

    private List<String> fetchCells(TOperationHandle op) {
        TFetchResultsResp res = service.FetchResults(new TFetchResultsReq(op, TFetchOrientation.FETCH_FIRST, 10_000));
        assertEquals(TStatusCode.SUCCESS_STATUS, res.getStatus().getStatusCode(),
                () -> "fetch failed: " + res.getStatus().getErrorMessage());
        return stringCells(res.getResults().getColumns().get(0));
    }

    /** Any channel rendered as text, with the null bitmap applied. */
    private static List<String> stringCells(TColumn c) {
        List<String> out = new ArrayList<>();
        if (c.isSetStringVal()) {
            var v = c.getStringVal();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : v.getValues().get(r));
            }
        } else if (c.isSetI64Val()) {
            var v = c.getI64Val();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        } else if (c.isSetI32Val()) {
            var v = c.getI32Val();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        } else if (c.isSetI16Val()) {
            var v = c.getI16Val();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        } else if (c.isSetByteVal()) {
            var v = c.getByteVal();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        } else if (c.isSetBoolVal()) {
            var v = c.getBoolVal();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        } else if (c.isSetDoubleVal()) {
            var v = c.getDoubleVal();
            for (int r = 0; r < v.getValuesSize(); r++) {
                out.add(nullBit(v.getNulls(), r) ? null : String.valueOf(v.getValues().get(r)));
            }
        }
        return out;
    }

    private static boolean nullBit(byte[] nulls, int r) {
        return nulls != null && nulls.length > r / 8 && (nulls[r / 8] & (1 << (r % 8))) != 0;
    }

    private List<String> tableNames(TGetTablesResp resp) {
        assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode());
        List<List<String>> rows = fetchStrings(resp.getOperationHandle());
        List<String> names = new ArrayList<>(rows.size());
        for (List<String> row : rows) names.add(row.get(2)); // TABLE_NAME
        return names;
    }

    private TSessionHandle randomSessionHandle() {
        return new TSessionHandle(
                new THandleIdentifier(ByteBuffer.wrap(new byte[16]), ByteBuffer.wrap(new byte[16])));
    }
}
