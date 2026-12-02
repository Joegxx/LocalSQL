package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.Catalog;
import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import org.apache.hive.service.rpc.thrift.*;
import org.apache.thrift.TException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class LocalSqlThriftService implements TCLIService.Iface {

    private static final Logger LOG = LoggerFactory.getLogger(LocalSqlThriftService.class);

    private final CatalogService catalogService;
    private final SqlPipeline pipeline;
    private final String defaultDatabase;

    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();
    private final Map<String, OperationState> operations = new ConcurrentHashMap<>();

    LocalSqlThriftService(CatalogService catalogService, SqlPipeline pipeline) {
        this(catalogService, pipeline, "default");
    }

    LocalSqlThriftService(CatalogService catalogService, SqlPipeline pipeline, String defaultDatabase) {
        this.catalogService = catalogService;
        this.pipeline = pipeline;
        this.defaultDatabase = defaultDatabase == null || defaultDatabase.isBlank()
                ? "default" : defaultDatabase;
    }

    private static final class SessionState {
        final TSessionHandle handle;
        volatile String currentDatabase;
        final Dialect dialect;
        SessionState(TSessionHandle handle, String initialDatabase, Dialect dialect) {
            this.handle = handle;
            this.currentDatabase = initialDatabase;
            this.dialect = dialect;
        }
    }

    /** All-STRING columns for hand-built metadata results (the legacy shape). */
    private static List<DuckDbExecutor.ColMeta> stringMetas(String... names) {
        return java.util.Arrays.stream(names).map(DuckDbExecutor.ColMeta::string).toList();
    }

    private static final class OperationState {
        final TOperationHandle handle;
        final List<DuckDbExecutor.ColMeta> columns;
        final List<List<Object>> rows;
        /** Owning session (null when the request carried no known session). */
        final String sessionId;
        /** Stable per-operation id reported by GetQueryId. */
        final String queryId = UUID.randomUUID().toString();
        /** Non-null when the statement failed; drives GetOperationStatus ERROR_STATE. */
        final String errorMessage;
        boolean fetched;
        int fetchOffset = 0;
        OperationState(TOperationHandle handle, List<DuckDbExecutor.ColMeta> columns,
                       List<List<Object>> rows, String errorMessage, String sessionId) {
            this.handle = handle;
            this.columns = columns;
            this.rows = rows;
            this.errorMessage = errorMessage;
            this.sessionId = sessionId;
        }
    }

    /**
     * Record a freshly created operation, tagged with its owning live session
     * so CloseSession can cascade-drop its cursors.
     */
    private OperationState recordOperation(TOperationHandle handle,
                                           List<DuckDbExecutor.ColMeta> columns,
                                           List<List<Object>> rows,
                                           String errorMessage,
                                           TSessionHandle session) {
        String sessionId = null;
        if (session != null) {
            String candidate = guid(session);
            sessionId = sessions.containsKey(candidate) ? candidate : null;
        }
        OperationState state = new OperationState(handle, columns, rows, errorMessage, sessionId);
        operations.put(guid(handle), state);
        return state;
    }

    @Override
    public TOpenSessionResp OpenSession(TOpenSessionReq req) {
        TProtocolVersion requested = req.getClient_protocol();
        LOG.info("OpenSession user={} clientProtocol={}", req.getUsername(), requested);
        // Negotiate: echo the client's requested version when valid; our
        // wire format is identical across V1..V11. Some JDBC drivers (Hive 1.2)
        // fail hard if serverProtocolVersion is not set on the response.
        TProtocolVersion negotiated = (requested != null) ? requested
                : TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11;
        TOpenSessionResp resp = new TOpenSessionResp(ok(), negotiated);
        resp.setServerProtocolVersion(negotiated);
        resp.setSessionHandle(newSessionHandle(sessionDatabase(req), sessionDialect(req)));
        resp.setConfiguration(new java.util.HashMap<>());
        return resp;
    }

    /**
     * Initial session database: the connection-level "use:database" entry
     * (sent by HiveServer2 JDBC drivers from the URL's schema parameter)
     * wins, then the server-level default.
     */
    private String sessionDatabase(TOpenSessionReq req) {
        Map<String, String> conf = req.getConfiguration();
        if (conf != null) {
            String fromUrl = conf.get("use:database");
            if (fromUrl != null && !fromUrl.isBlank()) return fromUrl;
        }
        return defaultDatabase;
    }

    /**
     * Connection-time SQL dialect: hive-jdbc delivers URL session vars under
     * several key forms; all accepted forms are listed here. Unknown values
     * warn and fall back to SPARK — never silently misconfigure.
     */
    private Dialect sessionDialect(TOpenSessionReq req) {
        Map<String, String> conf = req.getConfiguration();
        if (conf == null) return Dialect.SPARK;
        for (String key : List.of("sql_dialect", "set:hiveconf:sql_dialect", "set:var:sql_dialect")) {
            String value = conf.get(key);
            if (value == null || value.isBlank()) continue;
            java.util.Optional<Dialect> dialect = Dialect.fromSessionValue(value);
            if (dialect.isPresent()) return dialect.get();
            LOG.warn("Unknown sql_dialect value '{}' (session key '{}'); falling back to spark", value, key);
            return Dialect.SPARK;
        }
        return Dialect.SPARK;
    }

    @Override
    public TCloseSessionResp CloseSession(TCloseSessionReq req) {
        if (!req.isSetSessionHandle()) {
            return new TCloseSessionResp(error("Invalid session handle"));
        }
        String sessionId = guid(req.getSessionHandle());
        if (sessions.remove(sessionId) == null) {
            return new TCloseSessionResp(error("Invalid session handle"));
        }
        // Cascade: drop every operation owned by the closed session so a stale
        // cursor handle can no longer fetch rows after the session is gone.
        operations.values().removeIf(op -> sessionId.equals(op.sessionId));
        return new TCloseSessionResp(ok());
    }

    @Override
    public TGetInfoResp GetInfo(TGetInfoReq req) {
        // DBMS identity follows the session dialect so IDEs recognize the
        // dialect the session actually speaks
        SessionState session = sessions.get(guid(req.getSessionHandle()));
        Dialect dialect = session != null ? session.dialect : Dialect.SPARK;
        boolean starRocks = dialect == Dialect.STARROCKS;
        TGetInfoValue val = new TGetInfoValue();
        switch (req.getInfoType()) {
            case CLI_DBMS_NAME -> val.setStringValue(starRocks ? "StarRocks" : "Apache Hive");
            case CLI_DBMS_VER -> val.setStringValue(starRocks ? "3.5.21" : "2.3.9");
            case CLI_SERVER_NAME -> val.setStringValue(starRocks ? "StarRocks" : "Hive");
            case CLI_MAX_COLUMN_NAME_LEN -> val.setSmallIntValue((short) 128);
            case CLI_MAX_SCHEMA_NAME_LEN -> val.setSmallIntValue((short) 128);
            case CLI_MAX_TABLE_NAME_LEN -> val.setSmallIntValue((short) 128);
            case CLI_IDENTIFIER_QUOTE_CHAR -> val.setStringValue("`");
            case CLI_SEARCH_PATTERN_ESCAPE -> val.setStringValue("\\");
            default -> val.setStringValue("");
        }
        return new TGetInfoResp(ok(), val);
    }

    @Override
    public TExecuteStatementResp ExecuteStatement(TExecuteStatementReq req) {
        String sql = req.getStatement();
        // An unknown or missing session handle is rejected, never silently
        // executed against the default session: that would let a stale handle
        // run statements in someone else's database context.
        if (!req.isSetSessionHandle()) {
            return new TExecuteStatementResp(error("Invalid session handle"));
        }
        String sessionId = guid(req.getSessionHandle());
        SessionState session = sessions.get(sessionId);
        if (session == null) {
            LOG.warn("ExecuteStatement rejected for unknown session handle: {}", sessionId);
            return new TExecuteStatementResp(error("Invalid session handle"));
        }
        String currentDb = session.currentDatabase;
        Dialect dialect = session.dialect;
        LOG.info("ExecuteStatement [session={}, db={}, dialect={}]: {}", sessionId, currentDb, dialect, sql);
        TOperationHandle opHandle = newHandle(TOperationType.EXECUTE_STATEMENT, true);
        try {
            // admin/introspection statements (SHOW/DESCRIBE/USE) that IDEs send;
            // sharing the pipeline lock keeps them from observing a DDL's
            // intermediate in-memory state
            java.util.Optional<AdminStatementHandler.Outcome> admin;
            synchronized (pipeline) {
                admin = AdminStatementHandler.tryHandle(catalogService, sql, currentDb, dialect);
                if (admin.isPresent()) {
                    DuckDbExecutor.QueryResult result = admin.get().result();
                    if (admin.get().newCurrentDatabase() != null && session != null) {
                        session.currentDatabase = admin.get().newCurrentDatabase();
                    }
                    LOG.info("Admin statement handled: {} row(s)", result.rows().size());
                    recordOperation(opHandle, result.colMetas(), result.rows(), null, req.getSessionHandle());
                } else {
                    DuckDbExecutor.QueryResult result = pipeline.execute(sql, currentDb, dialect);
                    recordOperation(opHandle, result.colMetas(), result.rows(), null, req.getSessionHandle());
                }
            }
        } catch (Exception e) {
            LOG.error("Execute failed [session={}]: {}", sessionId, sql, e);
            recordOperation(opHandle, stringMetas("error"), List.of(List.of(e.getMessage())),
                    e.getMessage(), req.getSessionHandle());
            TExecuteStatementResp resp = new TExecuteStatementResp(error(e.getMessage()));
            resp.setOperationHandle(opHandle);
            return resp;
        }
        TExecuteStatementResp resp = new TExecuteStatementResp(ok());
        resp.setOperationHandle(opHandle);
        return resp;
    }

    @Override
    public TGetTypeInfoResp GetTypeInfo(TGetTypeInfoReq req) {
        List<List<Object>> rows = new ArrayList<>();
        Object[][] types = {
                {"BOOLEAN", 0, null, null, null, null, 1, true, 3, null, 0, false},
                {"TINYINT", -6, 3, null, null, 1, 2, false, 3, null, 10, false},
                {"SMALLINT", 5, 5, null, null, 1, 2, false, 3, null, 10, false},
                {"INTEGER", 4, 10, null, null, 1, 2, false, 3, null, 10, false},
                {"BIGINT", -5, 19, null, null, 1, 2, false, 3, null, 10, false},
                {"FLOAT", 6, 7, null, null, 1, 2, false, 3, null, 2, false},
                {"DOUBLE", 8, 15, null, null, 1, 2, false, 3, null, 2, false},
                {"STRING", 12, null, null, null, null, 3, true, 3, null, 0, true},
                {"VARCHAR", 12, null, null, null, null, 3, true, 1, 65535, 0, true},
                {"DATE", 9, 10, null, null, 1, 2, true, 3, null, 0, false},
                {"TIMESTAMP", 11, 29, null, "'", 1, 2, true, 3, null, 0, false},
                {"DECIMAL", 3, 38, 38, null, 1, 2, false, 3, null, 10, true}
        };
        for (Object[] t : types) rows.add(nullableRow(t));
        TOperationHandle h = newHandle(TOperationType.GET_TYPE_INFO, true);
        recordOperation(h, stringMetas("TYPE_NAME", "DATA_TYPE", "PRECISION", "LITERAL_PREFIX", "LITERAL_SUFFIX",
                        "CREATE_PARAMS", "NULLABLE", "CASE_SENSITIVE", "SEARCHABLE", "UNSIGNED_ATTRIBUTE",
                        "FIXED_PREC_SCALE", "AUTO_INCREMENT"),
                rows, null, req.getSessionHandle());
        TGetTypeInfoResp r = new TGetTypeInfoResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetCatalogsResp GetCatalogs(TGetCatalogsReq req) {
        TOperationHandle h = newHandle(TOperationType.GET_CATALOGS, true);
        recordOperation(h, stringMetas("TABLE_CAT"),
                List.of(List.of("spark_catalog")), null, req.getSessionHandle());
        TGetCatalogsResp r = new TGetCatalogsResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetSchemasResp GetSchemas(TGetSchemasReq req) {
        String pattern = req.getSchemaName();
        LOG.info("GetSchemas schemaPattern={}", pattern);
        List<List<Object>> rows = new ArrayList<>();
        // A2: metadata readers share the pipeline monitor so they never observe
        // a DDL's intermediate (uncommitted) in-memory catalog state.
        synchronized (pipeline) {
            for (Catalog.Database db : catalogService.catalog().listDatabases()) {
                if (pattern == null || pattern.isEmpty() || matches(db.name(), pattern)) {
                    rows.add(List.of(db.name(), "spark_catalog"));
                }
            }
        }
        TOperationHandle h = newHandle(TOperationType.GET_SCHEMAS, true);
        recordOperation(h, stringMetas("TABLE_SCHEM", "TABLE_CATALOG"), rows, null, req.getSessionHandle());
        TGetSchemasResp r = new TGetSchemasResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetTablesResp GetTables(TGetTablesReq req) {
        LOG.info("GetTables catalog={} schema={} table={}",
                req.getCatalogName(), req.getSchemaName(), req.getTableName());
        String schema = req.getSchemaName();
        String tablePattern = req.getTableName();
        // The schema may be a JDBC pattern ('ods\_fuaisv', '%') — prefix
        // filtering on it would return nothing, so only prefilter when it is
        // a plain name and fall back to pattern matching otherwise.
        List<List<Object>> rows = new ArrayList<>();
        List<String> typeFilter = req.getTableTypes();
        synchronized (pipeline) {
            for (Catalog.Table t : catalogService.catalog().listTables(filterDatabase(schema))) {
                String dbName = t.database();
                if (schema != null && !schema.isEmpty() && !matches(dbName, schema)) continue;
                if (tablePattern != null && !tablePattern.isEmpty()
                        && !matches(t.tableName(), tablePattern)) continue;
                String tableType = "VIEW".equalsIgnoreCase(t.tableType()) ? "VIEW" : "TABLE";
                if (typeFilter != null && !typeFilter.isEmpty()
                        && typeFilter.stream().noneMatch(type -> type.equalsIgnoreCase(tableType))) continue;
                rows.add(nullableRow("spark_catalog", dbName, t.tableName(), tableType,
                        t.comment(), null, null, null, null, null));
            }
        }
        TOperationHandle h = newHandle(TOperationType.GET_TABLES, true);
        recordOperation(h, stringMetas("TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "TABLE_TYPE", "REMARKS",
                        "TYPE_NAME", "SELF_REFERENCING_COL_NAME", "REF_GENERATION"),
                rows, null, req.getSessionHandle());
        TGetTablesResp r = new TGetTablesResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetTableTypesResp GetTableTypes(TGetTableTypesReq req) {
        TOperationHandle h = newHandle(TOperationType.GET_TABLE_TYPES, true);
        recordOperation(h, stringMetas("TABLE_TYPE"),
                List.of(List.of("TABLE")), null, req.getSessionHandle());
        TGetTableTypesResp r = new TGetTableTypesResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetColumnsResp GetColumns(TGetColumnsReq req) {
        LOG.info("GetColumns catalog={} schema={} table={} column={}",
                req.getCatalogName(), req.getSchemaName(), req.getTableName(), req.getColumnName());
        String schema = req.getSchemaName();
        String tablePattern = req.getTableName();
        String columnPattern = req.getColumnName();
        List<List<Object>> rows = new ArrayList<>();
        int pos = 1;
        synchronized (pipeline) {
            for (Catalog.Table t : catalogService.catalog().listTables(filterDatabase(schema))) {
                String dbName = t.database();
                if (schema != null && !schema.isEmpty() && !matches(dbName, schema)) continue;
                if (tablePattern != null && !tablePattern.isEmpty()
                        && !matches(t.tableName(), tablePattern)) continue;
                for (Catalog.Column c : t.columns()) {
                    if (columnPattern != null && !columnPattern.isEmpty()
                            && !matches(c.name(), columnPattern)) continue;
                    rows.add(nullableRow("spark_catalog", dbName, t.tableName(), c.name(),
                            toSqlType(c.type()), typeName(c.type()), columnSize(c.type()), null,
                            decimalDigits(c.type()), null,
                            java.sql.DatabaseMetaData.columnNullable, c.comment(),
                            null, null, null, null, (long) pos, "YES", null, null, null, null, 0));
                    pos++;
                }
                pos = 1;
            }
        }
        TOperationHandle h = newHandle(TOperationType.GET_COLUMNS, true);
        recordOperation(h, stringMetas("TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE",
                        "TYPE_NAME", "COLUMN_SIZE", "BUFFER_LENGTH", "DECIMAL_DIGITS", "NUM_PREC_RADIX",
                        "NULLABLE", "REMARKS", "COLUMN_DEF", "SQL_DATA_TYPE", "SQL_DATETIME_SUB",
                        "CHAR_OCTET_LENGTH", "ORDINAL_POSITION", "IS_NULLABLE", "SCOPE_CATALOG",
                        "SCOPE_SCHEMA", "SCOPE_TABLE", "SOURCE_DATA_TYPE"),
                rows, null, req.getSessionHandle());
        TGetColumnsResp r = new TGetColumnsResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    /** Prefilter database only when the schema is a plain name, not a pattern. */
    private static String filterDatabase(String schema) {
        if (schema == null || schema.isEmpty()) return null;
        for (int i = 0; i < schema.length(); i++) {
            char c = schema.charAt(i);
            if (c == '%' || c == '_' || c == '\\') return null;
        }
        return schema.toLowerCase();
    }

    private static String typeName(io.github.joegxx.localsql.ir.type.DataType t) {
        if (t instanceof io.github.joegxx.localsql.ir.type.DecimalType d) {
            return "DECIMAL(" + d.precision() + "," + d.scale() + ")";
        }
        return t == null ? "STRING" : t.typeName();
    }

    @Override
    public TGetFunctionsResp GetFunctions(TGetFunctionsReq req) {
        TOperationHandle h = newHandle(TOperationType.GET_FUNCTIONS, true);
        recordOperation(h, stringMetas("FUNCTION_CAT", "FUNCTION_SCHEM", "FUNCTION_NAME", "REMARKS", "FUNCTION_TYPE", "SPECIFIC_NAME"),
                List.of(), null, req.getSessionHandle());
        TGetFunctionsResp r = new TGetFunctionsResp(ok());
        r.setOperationHandle(h);
        return r;
    }

    @Override
    public TGetPrimaryKeysResp GetPrimaryKeys(TGetPrimaryKeysReq req) {
        return new TGetPrimaryKeysResp(error("Not supported"));
    }

    @Override
    public TGetCrossReferenceResp GetCrossReference(TGetCrossReferenceReq req) {
        return new TGetCrossReferenceResp(error("Not supported"));
    }

    @Override
    public TGetOperationStatusResp GetOperationStatus(TGetOperationStatusReq req) {
        OperationState op = req.isSetOperationHandle()
                ? operations.get(guid(req.getOperationHandle())) : null;
        if (op == null) {
            return new TGetOperationStatusResp(error("Invalid operation handle"));
        }
        // Execution is synchronous: once ExecuteStatement returned the
        // operation is finished — or failed, in which case the client must see
        // ERROR_STATE with the message instead of a blanket FINISHED.
        TGetOperationStatusResp resp = new TGetOperationStatusResp(ok());
        if (op.errorMessage != null) {
            resp.setOperationState(TOperationState.ERROR_STATE);
            resp.setErrorMessage(op.errorMessage);
        } else {
            resp.setOperationState(TOperationState.FINISHED_STATE);
        }
        return resp;
    }

    @Override
    public TCancelOperationResp CancelOperation(TCancelOperationReq req) {
        if (!req.isSetOperationHandle()
                || !operations.containsKey(guid(req.getOperationHandle()))) {
            return new TCancelOperationResp(error("Invalid operation handle"));
        }
        // Statements run synchronously on the shared pipeline, so by the time
        // a cancel arrives there is nothing left to interrupt. Reporting
        // success would falsely claim the work was cancelled.
        return new TCancelOperationResp(error(
                "CancelOperation is not supported: statements execute synchronously"));
    }

    @Override
    public TCloseOperationResp CloseOperation(TCloseOperationReq req) {
        OperationState op = req.isSetOperationHandle()
                ? operations.remove(guid(req.getOperationHandle())) : null;
        if (op == null) {
            return new TCloseOperationResp(error("Invalid operation handle"));
        }
        return new TCloseOperationResp(ok());
    }

    @Override
    public TGetResultSetMetadataResp GetResultSetMetadata(TGetResultSetMetadataReq req) {
        OperationState op = req.isSetOperationHandle()
                ? operations.get(guid(req.getOperationHandle())) : null;
        if (op == null) {
            return new TGetResultSetMetadataResp(error("Invalid operation handle"));
        }
        TGetResultSetMetadataResp resp = new TGetResultSetMetadataResp(ok());
        TTableSchema schema = new TTableSchema();
        for (int i = 0; i < op.columns.size(); i++) {
            schema.addToColumns(new TColumnDesc(op.columns.get(i).name(),
                    typeDesc(op.columns.get(i)), i));
        }
        resp.setSchema(schema);
        return resp;
    }

    @Override
    public TFetchResultsResp FetchResults(TFetchResultsReq req) {
        OperationState op = operations.get(guid(req.getOperationHandle()));
        if (op == null) {
            return new TFetchResultsResp(error("Invalid operation handle"));
        }
        if (req.getFetchType() == 1
                && op.handle.getOperationType() == TOperationType.EXECUTE_STATEMENT) {
            TRowSet rs = new TRowSet(0, new ArrayList<>());
            rs.setColumns(new ArrayList<>());
            TFetchResultsResp resp = new TFetchResultsResp(ok());
            resp.setResults(rs);
            return resp;
        }
        // Standard HiveServer2 cursor semantics: FETCH_FIRST resets to the
        // beginning, FETCH_NEXT advances. Clients (IDEA/DBeaver Hive drivers)
        // loop on FETCH_NEXT until an empty batch; without a server-side
        // offset every fetch returned the same head rows and the client
        // appended duplicates. Other orientations (absolute/relative) would
        // silently behave like NEXT, so they are rejected explicitly.
        if (req.isSetOrientation() && req.getOrientation() != TFetchOrientation.FETCH_FIRST
                && req.getOrientation() != TFetchOrientation.FETCH_NEXT) {
            return new TFetchResultsResp(error(
                    "Unsupported fetch orientation: " + req.getOrientation()));
        }
        if (req.getOrientation() == TFetchOrientation.FETCH_FIRST) {
            op.fetchOffset = 0;
        }
        long maxRows = req.getMaxRows() > 0 ? req.getMaxRows() : 1000;
        List<List<Object>> all = op.rows;
        int from = Math.min(op.fetchOffset, all.size());
        int to = (int) Math.min(from + maxRows, all.size());
        List<List<Object>> batch = all.subList(from, to);
        op.fetchOffset = to;
        TRowSet rowSet = toRowSet(op.columns, batch);
        rowSet.setStartRowOffset(from);
        TFetchResultsResp resp = new TFetchResultsResp(ok());
        resp.setResults(rowSet);
        resp.setHasMoreRows(to < all.size());
        return resp;
    }

    @Override
    public TGetDelegationTokenResp GetDelegationToken(TGetDelegationTokenReq req) {
        return new TGetDelegationTokenResp(error("Not supported"));
    }

    @Override
    public TCancelDelegationTokenResp CancelDelegationToken(TCancelDelegationTokenReq req) {
        return new TCancelDelegationTokenResp(ok());
    }

    @Override
    public TRenewDelegationTokenResp RenewDelegationToken(TRenewDelegationTokenReq req) {
        return new TRenewDelegationTokenResp(ok());
    }

    @Override
    public TGetQueryIdResp GetQueryId(TGetQueryIdReq req) {
        OperationState op = req.getOperationHandle() == null
                ? null : operations.get(guid(req.getOperationHandle()));
        // Stable per operation: the same handle always reports the same id.
        return new TGetQueryIdResp(op != null ? op.queryId : "");
    }

    @Override
    public TSetClientInfoResp SetClientInfo(TSetClientInfoReq req) {
        return new TSetClientInfoResp(ok());
    }

    /**
     * Columnar serialization with the channel matching each column's
     * metadata type (HiveServer2 clients pick the union branch from the
     * reported type; a mismatch silently reads NULL). TIMESTAMP, DATE,
     * DECIMAL and complex types stay in the string channel like Hive does.
     */
    private TRowSet toRowSet(List<DuckDbExecutor.ColMeta> columns, List<List<Object>> rows) {
        TRowSet rowSet = new TRowSet(0, new ArrayList<>());
        List<TColumn> tcols = new ArrayList<>();
        int rowCount = rows.size();
        for (int c = 0; c < columns.size(); c++) {
            byte[] nulls = new byte[(rowCount + 7) / 8];
            TColumn col = new TColumn();
            switch (columns.get(c).sqlType()) {
                case Types.BOOLEAN -> {
                    List<Boolean> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add(false);
                        } else {
                            values.add(((Boolean) v) || "true".equalsIgnoreCase(String.valueOf(v)));
                        }
                    }
                    TBoolColumn bc = new TBoolColumn();
                    bc.setValues(values);
                    bc.setNulls(ByteBuffer.wrap(nulls));
                    col.setBoolVal(bc);
                }
                case Types.TINYINT -> {
                    List<Byte> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add((byte) 0);
                        } else {
                            values.add(((Number) v).byteValue());
                        }
                    }
                    TByteColumn byc = new TByteColumn();
                    byc.setValues(values);
                    byc.setNulls(ByteBuffer.wrap(nulls));
                    col.setByteVal(byc);
                }
                case Types.SMALLINT -> {
                    List<Short> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add((short) 0);
                        } else {
                            values.add(((Number) v).shortValue());
                        }
                    }
                    TI16Column ic = new TI16Column();
                    ic.setValues(values);
                    ic.setNulls(ByteBuffer.wrap(nulls));
                    col.setI16Val(ic);
                }
                case Types.INTEGER -> {
                    List<Integer> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add(0);
                        } else {
                            values.add(((Number) v).intValue());
                        }
                    }
                    TI32Column ic = new TI32Column();
                    ic.setValues(values);
                    ic.setNulls(ByteBuffer.wrap(nulls));
                    col.setI32Val(ic);
                }
                case Types.BIGINT -> {
                    List<Long> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add(0L);
                        } else {
                            values.add(((Number) v).longValue());
                        }
                    }
                    TI64Column ic = new TI64Column();
                    ic.setValues(values);
                    ic.setNulls(ByteBuffer.wrap(nulls));
                    col.setI64Val(ic);
                }
                case Types.FLOAT, Types.DOUBLE, Types.REAL -> {
                    List<Double> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add(0d);
                        } else {
                            values.add(((Number) v).doubleValue());
                        }
                    }
                    TDoubleColumn dc = new TDoubleColumn();
                    dc.setValues(values);
                    dc.setNulls(ByteBuffer.wrap(nulls));
                    col.setDoubleVal(dc);
                }
                default -> {
                    List<String> values = new ArrayList<>(rowCount);
                    for (int r = 0; r < rowCount; r++) {
                        Object v = cell(rows, r, c);
                        if (v == null) {
                            nulls[r / 8] |= (byte) (1 << (r % 8));
                            values.add("");
                        } else {
                            values.add(String.valueOf(v));
                        }
                    }
                    TStringColumn sc = new TStringColumn();
                    sc.setValues(values);
                    sc.setNulls(ByteBuffer.wrap(nulls));
                    col.setStringVal(sc);
                }
            }
            tcols.add(col);
        }
        rowSet.setColumns(tcols);
        return rowSet;
    }

    private static Object cell(List<List<Object>> rows, int r, int c) {
        return rows.get(r).size() > c ? rows.get(r).get(c) : null;
    }

    /**
     * JDBC sqlType -> HiveServer2 TTypeId. DECIMAL carries precision/scale
     * qualifiers; types with no HiveServer2 equivalent fall back to STRING
     * (the value stays in the string channel, so both ends stay consistent).
     */
    private TTypeDesc typeDesc(DuckDbExecutor.ColMeta col) {
        TTypeId typeId = switch (col.sqlType()) {
            case Types.BOOLEAN -> TTypeId.BOOLEAN_TYPE;
            case Types.TINYINT -> TTypeId.TINYINT_TYPE;
            case Types.SMALLINT -> TTypeId.SMALLINT_TYPE;
            case Types.INTEGER -> TTypeId.INT_TYPE;
            case Types.BIGINT -> TTypeId.BIGINT_TYPE;
            case Types.FLOAT, Types.REAL -> TTypeId.FLOAT_TYPE;
            case Types.DOUBLE -> TTypeId.DOUBLE_TYPE;
            case Types.NUMERIC, Types.DECIMAL -> TTypeId.DECIMAL_TYPE;
            case Types.DATE -> TTypeId.DATE_TYPE;
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> TTypeId.TIMESTAMP_TYPE;
            case Types.VARCHAR -> TTypeId.VARCHAR_TYPE;
            case Types.CHAR -> TTypeId.CHAR_TYPE;
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> TTypeId.BINARY_TYPE;
            default -> TTypeId.STRING_TYPE;
        };
        TPrimitiveTypeEntry prim = new TPrimitiveTypeEntry(typeId);
        if (typeId == TTypeId.DECIMAL_TYPE) {
            Map<String, TTypeQualifierValue> quals = new java.util.HashMap<>();
            quals.put("precision", tLiteral(String.valueOf(Math.max(col.precision(), 1))));
            quals.put("scale", tLiteral(String.valueOf(Math.max(col.scale(), 0))));
            TTypeQualifiers qualifiers = new TTypeQualifiers();
            qualifiers.setQualifiers(quals);
            prim.setTypeQualifiers(qualifiers);
        }
        TTypeEntry entry = new TTypeEntry();
        entry.setPrimitiveEntry(prim);
        TTypeDesc td = new TTypeDesc();
        td.addToTypes(entry);
        return td;
    }

    private static TTypeQualifierValue tLiteral(String value) {
        TTypeQualifierValue q = new TTypeQualifierValue();
        q.setStringValue(value);
        return q;
    }

    private TTypeDesc stringType() {
        TPrimitiveTypeEntry prim = new TPrimitiveTypeEntry(TTypeId.STRING_TYPE);
        TTypeEntry entry = new TTypeEntry();
        entry.setPrimitiveEntry(prim);
        TTypeDesc td = new TTypeDesc();
        td.addToTypes(entry);
        return td;
    }

    /** IR DataType -> JDBC sqlType reported as GetColumns DATA_TYPE. */
    private static int toSqlType(io.github.joegxx.localsql.ir.type.DataType t) {
        if (t instanceof io.github.joegxx.localsql.ir.type.BooleanType) return Types.BOOLEAN;
        if (t instanceof io.github.joegxx.localsql.ir.type.IntegralType i) {
            return switch (i.bits()) {
                case 8 -> Types.TINYINT;
                case 16 -> Types.SMALLINT;
                case 32 -> Types.INTEGER;
                default -> Types.BIGINT;
            };
        }
        if (t instanceof io.github.joegxx.localsql.ir.type.FractionalType f) {
            return f.bits() == 32 ? Types.FLOAT : Types.DOUBLE;
        }
        if (t instanceof io.github.joegxx.localsql.ir.type.DecimalType) return Types.DECIMAL;
        if (t instanceof io.github.joegxx.localsql.ir.type.DateType) return Types.DATE;
        if (t instanceof io.github.joegxx.localsql.ir.type.TimestampType) return Types.TIMESTAMP;
        if (t instanceof io.github.joegxx.localsql.ir.type.BinaryType) return Types.VARBINARY;
        // strings, arrays, maps, structs and unknown kinds report VARCHAR
        return Types.VARCHAR;
    }

    /** COLUMN_SIZE for GetColumns: precision for numerics, MAX for strings. */
    private static int columnSize(io.github.joegxx.localsql.ir.type.DataType t) {
        if (t instanceof io.github.joegxx.localsql.ir.type.DecimalType d) return d.precision();
        if (t instanceof io.github.joegxx.localsql.ir.type.IntegralType i) {
            return switch (i.bits()) {
                case 8 -> 3;
                case 16 -> 5;
                case 32 -> 10;
                case 64 -> 19;
                default -> 38;
            };
        }
        if (t instanceof io.github.joegxx.localsql.ir.type.FractionalType f) {
            return f.bits() == 32 ? 7 : 15;
        }
        return Integer.MAX_VALUE;
    }

    /** DECIMAL_DIGITS for GetColumns; null for types without a scale. */
    private static Integer decimalDigits(io.github.joegxx.localsql.ir.type.DataType t) {
        return t instanceof io.github.joegxx.localsql.ir.type.DecimalType d ? d.scale() : null;
    }

    private boolean matches(String value, String pattern) {
        return SqlPatterns.matches(value, pattern);
    }

    private static List<Object> nullableRow(Object... values) {
        List<Object> list = new ArrayList<>(values.length);
        for (Object v : values) list.add(v);
        return list;
    }

    private TSessionHandle newSessionHandle(String initialDatabase, Dialect dialect) {
        THandleIdentifier id = newHandleId();
        TSessionHandle h = new TSessionHandle(id);
        sessions.put(key(id.getGuid()), new SessionState(h, initialDatabase, dialect));
        return h;
    }

    private TOperationHandle newHandle(TOperationType type, boolean hasResultSet) {
        THandleIdentifier id = newHandleId();
        TOperationHandle h = new TOperationHandle(id, type, hasResultSet);
        return h;
    }

    private THandleIdentifier newHandleId() {
        UUID uuid = UUID.randomUUID();
        ByteBuffer guid = ByteBuffer.wrap(toBytes(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits()));
        ByteBuffer secret = ByteBuffer.wrap(toBytes(uuid.hashCode(), System.nanoTime()));
        return new THandleIdentifier(guid, secret);
    }

    private byte[] toBytes(long a, long b) {
        ByteBuffer buf = ByteBuffer.allocate(16);
        buf.putLong(a).putLong(b);
        return buf.array();
    }

    private String key(byte[] bytes) { return java.util.HexFormat.of().formatHex(bytes); }
    private String guid(TSessionHandle h) { return key(h.getSessionId().getGuid()); }
    private String guid(TOperationHandle h) { return key(h.getOperationId().getGuid()); }
    private static TStatus ok() { return new TStatus(TStatusCode.SUCCESS_STATUS); }
    private static TStatus error(String msg) {
        TStatus s = new TStatus(TStatusCode.ERROR_STATUS);
        s.setErrorMessage(msg);
        return s;
    }
}
