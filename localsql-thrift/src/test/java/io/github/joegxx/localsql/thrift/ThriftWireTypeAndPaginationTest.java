package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbCatalogStore;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import io.github.joegxx.localsql.ir.type.BooleanType;
import io.github.joegxx.localsql.ir.type.DateType;
import io.github.joegxx.localsql.ir.type.DecimalType;
import io.github.joegxx.localsql.ir.type.FractionalType;
import io.github.joegxx.localsql.ir.type.IntegralType;
import io.github.joegxx.localsql.ir.type.StringType;
import io.github.joegxx.localsql.ir.type.TimestampType;
import org.apache.hive.service.rpc.thrift.TCLIService;
import org.apache.hive.service.rpc.thrift.TCloseOperationReq;
import org.apache.hive.service.rpc.thrift.TCloseSessionReq;
import org.apache.hive.service.rpc.thrift.TColumn;
import org.apache.hive.service.rpc.thrift.TColumnDesc;
import org.apache.hive.service.rpc.thrift.TExecuteStatementReq;
import org.apache.hive.service.rpc.thrift.TExecuteStatementResp;
import org.apache.hive.service.rpc.thrift.TFetchOrientation;
import org.apache.hive.service.rpc.thrift.TFetchResultsReq;
import org.apache.hive.service.rpc.thrift.TFetchResultsResp;
import org.apache.hive.service.rpc.thrift.TGetResultSetMetadataReq;
import org.apache.hive.service.rpc.thrift.TGetResultSetMetadataResp;
import org.apache.hive.service.rpc.thrift.TOpenSessionReq;
import org.apache.hive.service.rpc.thrift.TOpenSessionResp;
import org.apache.hive.service.rpc.thrift.TOperationHandle;
import org.apache.hive.service.rpc.thrift.TProtocolVersion;
import org.apache.hive.service.rpc.thrift.TSessionHandle;
import org.apache.hive.service.rpc.thrift.TStatusCode;
import org.apache.hive.service.rpc.thrift.TTypeId;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F5 acceptance: real Thrift wire (free TCP port, real TCLIService client) for
 * the full scalar type matrix — metadata type ids, serialization channel,
 * precision/scale and the NULL bitmap — plus cursor pagination without
 * duplicated or dropped rows.
 */
class ThriftWireTypeAndPaginationTest {

    private ThriftServer server;
    private DuckDbExecutor executor;
    private CatalogService catalog;
    private WireClient client;

    @BeforeEach
    void setUp() throws Exception {
        executor = new DuckDbExecutor();
        catalog = new CatalogService(new DuckDbCatalogStore(executor));
        registerTypesTable();
        registerBigTable();

        int port = findFreePort();
        server = new ThriftServer(catalog, executor);
        server.start(port);
        client = WireClient.open(port);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) client.close();
        server.stop();
        executor.close();
    }

    private void registerTypesTable() throws Exception {
        executor.registerTable("types_t",
                List.of(new DuckDbExecutor.ColDef("b", "BOOLEAN"),
                        new DuckDbExecutor.ColDef("ti", "TINYINT"),
                        new DuckDbExecutor.ColDef("si", "SMALLINT"),
                        new DuckDbExecutor.ColDef("i", "INT"),
                        new DuckDbExecutor.ColDef("bi", "BIGINT"),
                        new DuckDbExecutor.ColDef("f", "FLOAT"),
                        new DuckDbExecutor.ColDef("d", "DOUBLE"),
                        new DuckDbExecutor.ColDef("dec", "DECIMAL(10,2)"),
                        new DuckDbExecutor.ColDef("dt", "DATE"),
                        new DuckDbExecutor.ColDef("ts", "TIMESTAMP"),
                        new DuckDbExecutor.ColDef("s", "VARCHAR")),
                List.of(
                        List.of(true, 1, 2, 3, 4, 5.5, 6.25, 12.34,
                                "2024-01-02", "2024-01-02 03:04:05", "hello"),
                        java.util.Arrays.asList(null, null, null, null, null, null, null, null, null, null, null)));
        catalog.registerTable("default", "types_t", "TABLE",
                List.of(new CatalogService.ColumnDef("b", new BooleanType(), true, null),
                        new CatalogService.ColumnDef("ti", IntegralType.TINYINT, true, null),
                        new CatalogService.ColumnDef("si", IntegralType.SMALLINT, true, null),
                        new CatalogService.ColumnDef("i", IntegralType.INT, true, null),
                        new CatalogService.ColumnDef("bi", IntegralType.BIGINT, true, null),
                        new CatalogService.ColumnDef("f", FractionalType.FLOAT, true, null),
                        new CatalogService.ColumnDef("d", FractionalType.DOUBLE, true, null),
                        new CatalogService.ColumnDef("dec", new DecimalType(10, 2), true, null),
                        new CatalogService.ColumnDef("dt", new DateType(), true, null),
                        new CatalogService.ColumnDef("ts", new TimestampType(), true, null),
                        new CatalogService.ColumnDef("s", new StringType(), true, null)),
                null, "duckdb", null, Map.of(), null);
    }

    private void registerBigTable() throws Exception {
        List<List<Object>> rows = new ArrayList<>();
        for (int i = 1; i <= 25; i++) rows.add(List.of(i));
        executor.registerTable("big", List.of(new DuckDbExecutor.ColDef("id", "INT")), rows);
        catalog.registerTable("default", "big", "TABLE",
                List.of(new CatalogService.ColumnDef("id", IntegralType.INT, false, null)),
                null, "duckdb", null, Map.of(), null);
    }

    @Test
    void wireTypesMetadataChannelsAndNullBitmap() throws Exception {
        TOperationHandle op = client.exec("SELECT b, ti, si, i, bi, f, d, dec, dt, ts, s FROM types_t");
        List<TColumnDesc> cols = client.metadata(op);
        assertEquals(List.of(TTypeId.BOOLEAN_TYPE, TTypeId.TINYINT_TYPE, TTypeId.SMALLINT_TYPE,
                        TTypeId.INT_TYPE, TTypeId.BIGINT_TYPE, TTypeId.FLOAT_TYPE, TTypeId.DOUBLE_TYPE,
                        TTypeId.DECIMAL_TYPE, TTypeId.DATE_TYPE, TTypeId.TIMESTAMP_TYPE,
                        TTypeId.VARCHAR_TYPE),
                cols.stream().map(ThriftWireTypeAndPaginationTest::typeOf).toList());
        Map<String, org.apache.hive.service.rpc.thrift.TTypeQualifierValue> decQuals =
                cols.get(7).getTypeDesc().getTypes().get(0).getPrimitiveEntry()
                        .getTypeQualifiers().getQualifiers();
        assertEquals("10", decQuals.get("precision").getStringValue());
        assertEquals("2", decQuals.get("scale").getStringValue());

        TFetchResultsResp page = client.fetch(op, TFetchOrientation.FETCH_FIRST, 100);
        List<TColumn> fetched = page.getResults().getColumns();
        assertEquals(11, fetched.size());
        // each column uses the channel its metadata declares
        assertTrue(fetched.get(0).isSetBoolVal());
        assertTrue(fetched.get(1).isSetByteVal());
        assertTrue(fetched.get(2).isSetI16Val());
        assertTrue(fetched.get(3).isSetI32Val());
        assertTrue(fetched.get(4).isSetI64Val());
        assertTrue(fetched.get(5).isSetDoubleVal());
        assertTrue(fetched.get(6).isSetDoubleVal());
        assertTrue(fetched.get(7).isSetStringVal()); // DECIMAL stays string like Hive
        assertTrue(fetched.get(8).isSetStringVal()); // DATE
        assertTrue(fetched.get(9).isSetStringVal()); // TIMESTAMP
        assertTrue(fetched.get(10).isSetStringVal());

        // row 0 carries the values
        assertTrue(fetched.get(0).getBoolVal().getValues().get(0));
        assertEquals((byte) 1, fetched.get(1).getByteVal().getValues().get(0).byteValue());
        assertEquals((short) 2, fetched.get(2).getI16Val().getValues().get(0).shortValue());
        assertEquals(3, fetched.get(3).getI32Val().getValues().get(0).intValue());
        assertEquals(4L, fetched.get(4).getI64Val().getValues().get(0));
        assertEquals(5.5d, fetched.get(5).getDoubleVal().getValues().get(0));
        assertEquals(6.25d, fetched.get(6).getDoubleVal().getValues().get(0));
        assertEquals("12.34", fetched.get(7).getStringVal().getValues().get(0));
        assertEquals("2024-01-02", fetched.get(8).getStringVal().getValues().get(0));
        assertTrue(fetched.get(9).getStringVal().getValues().get(0).contains("2024-01-02 03:04:05"));
        assertEquals("hello", fetched.get(10).getStringVal().getValues().get(0));

        // row 1 is all NULL: every column's null bit is set
        for (TColumn c : fetched) {
            assertTrue(isNullAt(c, 1), "row 1 must be NULL in every column");
        }
        assertEquals(2, rowCount(fetched.get(0)));
    }

    @Test
    void emptyResultKeepsMetadataOverTheWire() throws Exception {
        TOperationHandle op = client.exec("SELECT b, dec, ts FROM types_t WHERE b = false");
        List<TColumnDesc> cols = client.metadata(op);
        assertEquals(List.of(TTypeId.BOOLEAN_TYPE, TTypeId.DECIMAL_TYPE, TTypeId.TIMESTAMP_TYPE),
                cols.stream().map(ThriftWireTypeAndPaginationTest::typeOf).toList());
        TFetchResultsResp page = client.fetch(op, TFetchOrientation.FETCH_FIRST, 100);
        for (TColumn c : page.getResults().getColumns()) {
            assertEquals(0, rowCount(c), "an empty result must still carry typed empty columns");
        }
        assertFalse(page.isHasMoreRows());
    }

    @Test
    void paginationHasNoDuplicatesOrGaps() throws Exception {
        TOperationHandle op = client.exec("SELECT id FROM big ORDER BY id");

        List<Integer> seen = new ArrayList<>();
        TFetchResultsResp page = client.fetch(op, TFetchOrientation.FETCH_FIRST, 10);
        assertEquals(0L, page.getResults().getStartRowOffset());
        assertEquals(10, collect(page, seen));
        assertTrue(page.isHasMoreRows());

        page = client.fetch(op, TFetchOrientation.FETCH_NEXT, 10);
        assertEquals(10L, page.getResults().getStartRowOffset(), "the cursor advances across pages");
        assertEquals(10, collect(page, seen));
        assertTrue(page.isHasMoreRows());

        page = client.fetch(op, TFetchOrientation.FETCH_NEXT, 10);
        assertEquals(20L, page.getResults().getStartRowOffset());
        assertEquals(5, collect(page, seen));
        assertFalse(page.isHasMoreRows(), "the final page must report no more rows");

        // draining an exhausted cursor yields an empty page, not a repeat
        page = client.fetch(op, TFetchOrientation.FETCH_NEXT, 10);
        assertEquals(25L, page.getResults().getStartRowOffset());
        assertEquals(0, collect(page, seen));
        assertFalse(page.isHasMoreRows());

        assertEquals(25, seen.size(), "pagination must not duplicate or drop rows");
        for (int i = 0; i < 25; i++) {
            assertEquals(i + 1, seen.get(i).intValue(), "rows must arrive in order without gaps");
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static int collect(TFetchResultsResp page, List<Integer> into) {
        List<TColumn> cols = page.getResults().getColumns();
        if (cols.isEmpty()) return 0;
        TColumn c = cols.get(0);
        int n = rowCount(c);
        for (int r = 0; r < n; r++) {
            assertFalse(isNullAt(c, r), "id must never be NULL");
            into.add(c.getI32Val().getValues().get(r));
        }
        return n;
    }

    private static int rowCount(TColumn c) {
        if (c.isSetBoolVal()) return c.getBoolVal().getValuesSize();
        if (c.isSetByteVal()) return c.getByteVal().getValuesSize();
        if (c.isSetI16Val()) return c.getI16Val().getValuesSize();
        if (c.isSetI32Val()) return c.getI32Val().getValuesSize();
        if (c.isSetI64Val()) return c.getI64Val().getValuesSize();
        if (c.isSetDoubleVal()) return c.getDoubleVal().getValuesSize();
        if (c.isSetStringVal()) return c.getStringVal().getValuesSize();
        return 0;
    }

    private static boolean isNullAt(TColumn c, int r) {
        if (c.isSetBoolVal()) return nullBit(c.getBoolVal().getNulls(), r);
        if (c.isSetByteVal()) return nullBit(c.getByteVal().getNulls(), r);
        if (c.isSetI16Val()) return nullBit(c.getI16Val().getNulls(), r);
        if (c.isSetI32Val()) return nullBit(c.getI32Val().getNulls(), r);
        if (c.isSetI64Val()) return nullBit(c.getI64Val().getNulls(), r);
        if (c.isSetDoubleVal()) return nullBit(c.getDoubleVal().getNulls(), r);
        if (c.isSetStringVal()) return nullBit(c.getStringVal().getNulls(), r);
        return false;
    }

    private static boolean nullBit(byte[] nulls, int r) {
        return nulls != null && nulls.length > r / 8 && (nulls[r / 8] & (1 << (r % 8))) != 0;
    }

    private static TTypeId typeOf(TColumnDesc col) {
        return col.getTypeDesc().getTypes().get(0).getPrimitiveEntry().getType();
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Real TCLIService client over a live TCP socket. */
    private static final class WireClient implements AutoCloseable {
        private final TTransport transport;
        private final TCLIService.Client client;
        private final TSessionHandle session;

        private WireClient(TTransport transport, TCLIService.Client client, TSessionHandle session) {
            this.transport = transport;
            this.client = client;
            this.session = session;
        }

        static WireClient open(int port) throws Exception {
            TTransport transport = new TSocket("localhost", port);
            transport.open();
            TCLIService.Client client = new TCLIService.Client(
                    new TBinaryProtocol(transport), new TBinaryProtocol(transport));
            TOpenSessionResp open = client.OpenSession(
                    new TOpenSessionReq(TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11));
            if (open.getStatus().getStatusCode() != TStatusCode.SUCCESS_STATUS) {
                transport.close();
                throw new IllegalStateException("OpenSession failed: " + open.getStatus());
            }
            return new WireClient(transport, client, open.getSessionHandle());
        }

        TOperationHandle exec(String sql) throws Exception {
            TExecuteStatementResp resp = client.ExecuteStatement(new TExecuteStatementReq(session, sql));
            assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode(),
                    () -> "execute failed: " + resp.getStatus().getErrorMessage());
            return resp.getOperationHandle();
        }

        List<TColumnDesc> metadata(TOperationHandle op) throws Exception {
            TGetResultSetMetadataResp resp = client.GetResultSetMetadata(new TGetResultSetMetadataReq(op));
            assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode(),
                    () -> "metadata failed: " + resp.getStatus().getErrorMessage());
            return resp.getSchema().getColumns();
        }

        TFetchResultsResp fetch(TOperationHandle op, TFetchOrientation orientation, long maxRows)
                throws Exception {
            TFetchResultsResp resp = client.FetchResults(new TFetchResultsReq(op, orientation, maxRows));
            assertEquals(TStatusCode.SUCCESS_STATUS, resp.getStatus().getStatusCode(),
                    () -> "fetch failed: " + resp.getStatus().getErrorMessage());
            return resp;
        }

        @Override
        public void close() throws Exception {
            client.CloseSession(new TCloseSessionReq(session));
            transport.close();
        }
    }
}
