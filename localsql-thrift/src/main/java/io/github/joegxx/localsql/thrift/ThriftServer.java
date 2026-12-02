package io.github.joegxx.localsql.thrift;

import io.github.joegxx.localsql.catalog.CatalogService;
import io.github.joegxx.localsql.duckdb.DuckDbExecutor;
import org.apache.hive.service.rpc.thrift.TCLIService;
import org.apache.hive.service.rpc.thrift.TColumn;
import org.apache.hive.service.rpc.thrift.TFetchResultsResp;
import org.apache.hive.service.rpc.thrift.TOperationHandle;
import org.apache.hive.service.rpc.thrift.TExecuteStatementReq;
import org.apache.hive.service.rpc.thrift.TExecuteStatementResp;
import org.apache.hive.service.rpc.thrift.TOpenSessionReq;
import org.apache.hive.service.rpc.thrift.TOpenSessionResp;
import org.apache.hive.service.rpc.thrift.TFetchResultsReq;
import org.apache.hive.service.rpc.thrift.TFetchOrientation;
import org.apache.hive.service.rpc.thrift.TProtocolVersion;
import org.apache.thrift.server.TServer;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TTransportException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.List;

public final class ThriftServer {

    private static final Logger LOG = LoggerFactory.getLogger(ThriftServer.class);

    private final CatalogService catalogService;
    private final SqlPipeline pipeline;
    private final String defaultDatabase;
    private volatile String sessionDatabase;
    private TServer server;
    private LocalSqlThriftService service;

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor) {
        this(catalogService, executor, "default", null,
                (io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator) null,
                io.github.joegxx.localsql.rewrite.CustomFunctionRules.empty());
    }

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor, String defaultDatabase) {
        this(catalogService, executor, defaultDatabase, null,
                (io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator) null,
                io.github.joegxx.localsql.rewrite.CustomFunctionRules.empty());
    }

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor, String defaultDatabase,
                        UdfSupport udfSupport) {
        this(catalogService, executor, defaultDatabase, udfSupport,
                (io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator) null,
                io.github.joegxx.localsql.rewrite.CustomFunctionRules.empty());
    }

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor, String defaultDatabase,
                        UdfSupport udfSupport, io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator generator) {
        this(catalogService, executor, defaultDatabase, udfSupport, generator,
                io.github.joegxx.localsql.rewrite.CustomFunctionRules.empty());
    }

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor, String defaultDatabase,
                        UdfSupport udfSupport,
                        io.github.joegxx.localsql.rewrite.CustomFunctionRules customFunctionRules) {
        this(catalogService, executor, defaultDatabase, udfSupport,
                (io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator) null, customFunctionRules);
    }

    public ThriftServer(CatalogService catalogService, DuckDbExecutor executor, String defaultDatabase,
                        UdfSupport udfSupport, io.github.joegxx.localsql.duckdb.DuckDbSqlGenerator generator,
                        io.github.joegxx.localsql.rewrite.CustomFunctionRules customFunctionRules) {
        this.catalogService = catalogService;
        this.pipeline = new SqlPipeline(catalogService, executor, udfSupport, generator, customFunctionRules);
        this.defaultDatabase = defaultDatabase == null || defaultDatabase.isBlank()
                ? "default" : defaultDatabase;
    }

    public String defaultDatabase() {
        return defaultDatabase;
    }

    /**
     * Bind and start serving. The bind happens on the calling thread so a
     * port conflict is reported to the caller instead of terminating the
     * host JVM; returning normally means the socket is listening and the
     * server is accepting connections (no readiness sleep needed by clients).
     */
    public void start(int port) throws TTransportException {
        if (server != null) {
            throw new IllegalStateException("ThriftServer is already started");
        }
        service = new LocalSqlThriftService(catalogService, pipeline, defaultDatabase);
        TCLIService.Processor<LocalSqlThriftService> processor = new TCLIService.Processor<>(service);
        TServerSocket transport = new TServerSocket(port);
        TThreadPoolServer.Args args = new TThreadPoolServer.Args(transport)
                .processor(processor)
                .transportFactory(new HiveServerTTransportFactory())
                .minWorkerThreads(5)
                .maxWorkerThreads(50);
        server = new TThreadPoolServer(args);
        LOG.info("HiveServer2 Thrift server listening on port {} (jdbc:hive2://localhost:{})", port, port);
        Thread serverThread = new Thread(server::serve, "localsql-thrift-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    public void stop() {
        if (server != null) {
            server.stop();
            LOG.info("ThriftServer stopped");
        }
    }

    public DuckDbExecutor.QueryResult executeSparkSql(String sql) throws SQLException {
        LOG.info("Executing Spark SQL: {}", sql);
        // admin readers share the pipeline lock so introspection never observes
        // a DDL's intermediate in-memory state
        synchronized (pipeline) {
            var admin = AdminStatementHandler.tryHandle(catalogService, sql, currentDatabase());
            if (admin.isPresent()) {
                sessionDatabase = admin.get().newCurrentDatabase() != null
                        ? admin.get().newCurrentDatabase() : sessionDatabase;
                return admin.get().result();
            }
            return pipeline.execute(sql, currentDatabase());
        }
    }

    private String currentDatabase() {
        String db = sessionDatabase != null ? sessionDatabase : defaultDatabase;
        return db == null ? "default" : db;
    }
}
