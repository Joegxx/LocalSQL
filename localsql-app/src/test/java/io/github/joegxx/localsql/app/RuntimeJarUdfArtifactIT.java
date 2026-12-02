package io.github.joegxx.localsql.app;

import org.apache.hive.service.rpc.thrift.TCLIService;
import org.apache.hive.service.rpc.thrift.TCloseOperationReq;
import org.apache.hive.service.rpc.thrift.TColumn;
import org.apache.hive.service.rpc.thrift.TExecuteStatementReq;
import org.apache.hive.service.rpc.thrift.TExecuteStatementResp;
import org.apache.hive.service.rpc.thrift.TFetchOrientation;
import org.apache.hive.service.rpc.thrift.TFetchResultsReq;
import org.apache.hive.service.rpc.thrift.TFetchResultsResp;
import org.apache.hive.service.rpc.thrift.TOpenSessionReq;
import org.apache.hive.service.rpc.thrift.TOpenSessionResp;
import org.apache.hive.service.rpc.thrift.TOperationHandle;
import org.apache.hive.service.rpc.thrift.TProtocolVersion;
import org.apache.hive.service.rpc.thrift.TSessionHandle;
import org.apache.hive.service.rpc.thrift.TStatusCode;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransport;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * F3 artifact verification. The packaged runtime.jar — the real fat jar,
 * launched as a REAL SUBPROCESS — must serve UDF and plain queries through
 * --udf-config with an EXTERNAL fixture UDF jar. The server side never sees
 * the Maven test classpath: everything it loads comes from runtime.jar plus
 * the fixture jar built here. Runs under maven-failsafe (integration-test
 * phase) so target/runtime.jar exists when it executes.
 */
class RuntimeJarUdfArtifactIT {

    /**
     * Module opens the production JVM needs for Hive UDF internals — the
     * same set the project's surefire configuration applies in-process.
     */
    private static final String[] JVM_ADD_OPENS = {
            "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
            "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
            "--add-opens=java.base/java.io=ALL-UNNAMED",
            "--add-opens=java.base/java.net=ALL-UNNAMED",
            "--add-opens=java.base/java.nio=ALL-UNNAMED",
            "--add-opens=java.base/java.util=ALL-UNNAMED",
            "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
            "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
            "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
            "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
            "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
            "--add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED",
    };

    @Test
    void packagedJarServesUdfQueriesWithExternalFixtureJar() throws Exception {
        Path jar = Path.of("target", "runtime.jar");
        assumeTrue(Files.exists(jar), "target/runtime.jar is not packaged; this IT runs under mvn verify");

        Path work = Files.createTempDirectory("localsql-f3");
        Path fixture = buildFixtureJar(jar, work);
        Path yaml = Files.writeString(work.resolve("udfs.yaml"), """
                timeoutMillis: 15000
                udfs:
                  - name: u_up
                    class: localudf.UpUdf
                    jar: %s
                    kind: GENERIC
                    args: [STRING]
                    returns: STRING
                  - name: u_star
                    class: localudf.StarUdf
                    jar: %s
                    kind: SCALAR
                    args: [STRING]
                    returns: STRING
                  - name: u_split
                    class: localudf.SplitUdtf
                    jar: %s
                    kind: TABLE
                    args: [STRING, STRING]
                """.formatted(fixture, fixture, fixture));

        int port = freePort();
        Process server = launch(jar, work, String.valueOf(port), "--udf-config", yaml.toString());
        try {
            try (ThriftClient client = awaitReady(server, port, work)) {
                // plain query is unaffected by UDF registration
                assertEquals(List.of(
                                List.of("alice"), List.of("bob"), List.of("carol")),
                        client.query("SELECT name FROM users ORDER BY name"),
                        "plain SELECT must not be affected by registered UDFs");

                // GENERIC Hive UDF in the projection
                assertEquals(List.of(
                                List.of("1", "ALICE!"), List.of("2", "BOB!"), List.of("3", "CAROL!")),
                        client.query("SELECT id, u_up(name) AS up FROM users ORDER BY id"),
                        "GENERIC UDF from the external fixture jar must run");

                // simple UDF (org.apache.hadoop.hive.ql.exec.UDF)
                assertEquals(List.of(
                                List.of("***"), List.of("***"), List.of("***")),
                        client.query("SELECT u_star(name) FROM users ORDER BY id"),
                        "simple UDF from the external fixture jar must run");

                // UDTF through LATERAL VIEW: 'alice' -> [al, ce], 'bob' -> [bob],
                // 'carol' -> [carol] (no 'i') when splitting on 'i'
                assertEquals(List.of(
                                List.of("1", "al"), List.of("1", "ce"),
                                List.of("2", "bob"),
                                List.of("3", "carol")),
                        client.query("SELECT id, tok FROM users LATERAL VIEW u_split(name, 'i') v AS tok "
                                + "ORDER BY id, tok"),
                        "UDTF LATERAL VIEW from the external fixture jar must expand rows");

                // an unregistered function is rejected with its name, not swallowed
                IllegalStateException e = assertThrows(IllegalStateException.class,
                        () -> client.query("SELECT u_absent(name) FROM users"));
                assertTrue(e.getMessage().contains("u_absent"),
                        "unknown function error must name the function, got: " + e.getMessage());
            }
        } finally {
            stop(server);
        }
    }

    @Test
    void packagedJarServesPlainQueriesWithoutUdfConfig() throws Exception {
        Path jar = Path.of("target", "runtime.jar");
        assumeTrue(Files.exists(jar), "target/runtime.jar is not packaged; this IT runs under mvn verify");

        Path work = Files.createTempDirectory("localsql-f3");

        // no --udf-config at all
        int port = freePort();
        Process server = launch(jar, work, String.valueOf(port));
        try {
            try (ThriftClient client = awaitReady(server, port, work)) {
                assertEquals(List.of(
                                List.of("alice", "2"), List.of("bob", "1")),
                        client.query("SELECT u.name, count(*) AS cnt FROM users u JOIN orders o "
                                + "ON u.id = o.user_id GROUP BY u.name ORDER BY cnt DESC, u.name"),
                        "the packaged jar's demo join must work with no UDF config");
            }
        } finally {
            stop(server);
        }

        // empty UDF config: zero registrations must behave like no config
        Path emptyYaml = Files.writeString(work.resolve("empty-udfs.yaml"), "udfs: []\n");
        port = freePort();
        server = launch(jar, work, String.valueOf(port), "--udf-config", emptyYaml.toString());
        try {
            try (ThriftClient client = awaitReady(server, port, work)) {
                assertEquals(List.of(
                                List.of("alice"), List.of("bob"), List.of("carol")),
                        client.query("SELECT name FROM users ORDER BY name"),
                        "an empty UDF config must not affect plain queries");
            }
        } finally {
            stop(server);
        }
    }

    // ------------------------------------------------------------------
    // fixture jar: real Hive UDFs compiled against runtime.jar only
    // ------------------------------------------------------------------

    private static final String UP_UDF = """
            package localudf;
            import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;
            import org.apache.hadoop.hive.ql.udf.generic.GenericUDF.DeferredObject;
            import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;
            import org.apache.hadoop.hive.serde2.objectinspector.primitive.PrimitiveObjectInspectorFactory;
            import org.apache.hadoop.hive.serde2.objectinspector.primitive.StringObjectInspector;
            public class UpUdf extends GenericUDF {
                private StringObjectInspector input;
                @Override public ObjectInspector initialize(ObjectInspector[] arguments) {
                    this.input = (StringObjectInspector) arguments[0];
                    return PrimitiveObjectInspectorFactory.javaStringObjectInspector;
                }
                @Override public Object evaluate(DeferredObject[] arguments) throws org.apache.hadoop.hive.ql.metadata.HiveException {
                    String v = input.getPrimitiveJavaObject(arguments[0].get());
                    return v == null ? null : v.toUpperCase() + "!";
                }
                @Override public String getDisplayString(String[] children) { return "u_up(" + children[0] + ")"; }
            }
            """;

    private static final String STAR_UDF = """
            package localudf;
            import org.apache.hadoop.hive.ql.exec.UDF;
            public class StarUdf extends UDF {
                public String evaluate(String s) { return s == null ? null : "***"; }
            }
            """;

    private static final String SPLIT_UDTF = """
            package localudf;
            import org.apache.hadoop.hive.ql.metadata.HiveException;
            import org.apache.hadoop.hive.ql.udf.generic.GenericUDF;
            import org.apache.hadoop.hive.ql.udf.generic.GenericUDTF;
            import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspector;
            import org.apache.hadoop.hive.serde2.objectinspector.ObjectInspectorFactory;
            import org.apache.hadoop.hive.serde2.objectinspector.StructObjectInspector;
            import org.apache.hadoop.hive.serde2.objectinspector.primitive.PrimitiveObjectInspectorFactory;
            import org.apache.hadoop.hive.serde2.objectinspector.primitive.StringObjectInspector;
            import java.util.List;
            public class SplitUdtf extends GenericUDTF {
                private StringObjectInspector value;
                private StringObjectInspector delim;
                @Override public StructObjectInspector initialize(ObjectInspector[] args) {
                    this.value = (StringObjectInspector) args[0];
                    this.delim = (StringObjectInspector) args[1];
                    return ObjectInspectorFactory.getStandardStructObjectInspector(
                            List.of("token"),
                            List.of(PrimitiveObjectInspectorFactory.javaStringObjectInspector));
                }
                @Override public void process(Object[] args) throws HiveException {
                    String v = value.getPrimitiveJavaObject(((GenericUDF.DeferredObject) args[0]).get());
                    String d = delim.getPrimitiveJavaObject(((GenericUDF.DeferredObject) args[1]).get());
                    if (v == null || d == null || d.isEmpty()) return;
                    for (String token : v.split(java.util.regex.Pattern.quote(d))) forward(token);
                }
                @Override public void close() {}
            }
            """;

    /**
     * Compile the fixture Hive UDFs with the PACKAGED jar as the only
     * classpath (so the fixture provably links against what ships), then
     * pack the classes into a small external jar — the stand-in for a user
     * UDF jar living outside the runtime.
     */
    private static Path buildFixtureJar(Path runtimeJar, Path work) throws Exception {
        Path src = Files.createDirectory(work.resolve("src"));
        Files.writeString(src.resolve("UpUdf.java"), UP_UDF);
        Files.writeString(src.resolve("StarUdf.java"), STAR_UDF);
        Files.writeString(src.resolve("SplitUdtf.java"), SPLIT_UDTF);
        Path out = Files.createDirectory(work.resolve("classes"));

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assumeTrue(compiler != null, "fixture compilation needs a JDK (javac not available)");
        int rc = compiler.run(null, System.err, System.err,
                "-classpath", runtimeJar.toString(),
                "-d", out.toString(),
                src.resolve("UpUdf.java").toString(),
                src.resolve("StarUdf.java").toString(),
                src.resolve("SplitUdtf.java").toString());
        assertEquals(0, rc, "fixture UDF compilation against runtime.jar failed");

        Path fixture = work.resolve("fixture-udfs.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fixture));
             Stream<Path> classes = Files.walk(out)) {
            for (Path classFile : classes.filter(p -> p.toString().endsWith(".class")).toList()) {
                String entry = out.relativize(classFile).toString().replace('\\', '/');
                jos.putNextEntry(new JarEntry(entry));
                try (InputStream in = Files.newInputStream(classFile)) {
                    in.transferTo(jos);
                }
                jos.closeEntry();
            }
        }
        return fixture;
    }

    // ------------------------------------------------------------------
    // subprocess + Thrift client plumbing
    // ------------------------------------------------------------------

    private static Process launch(Path jar, Path work, String... args) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.addAll(List.of(JVM_ADD_OPENS));
        cmd.add("-jar");
        cmd.add(jar.toString());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(work.resolve("server.log").toFile());
        return pb.start();
    }

    private static ThriftClient awaitReady(Process server, int port, Path work) throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        Exception last = null;
        while (System.currentTimeMillis() < deadline) {
            if (!server.isAlive()) {
                fail("runtime.jar subprocess died during startup; log:\n" + serverLog(work));
            }
            try {
                return ThriftClient.open(port);
            } catch (Exception e) {
                last = e;
                Thread.sleep(500);
            }
        }
        throw new IllegalStateException("runtime.jar did not become ready on port " + port
                + " (" + last + "); log:\n" + serverLog(work));
    }

    private static String serverLog(Path work) {
        try {
            return Files.readString(work.resolve("server.log"));
        } catch (Exception e) {
            return "<log unavailable: " + e + ">";
        }
    }

    private static void stop(Process server) {
        server.destroy();
        try {
            if (!server.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                server.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            server.destroyForcibly();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Minimal HiveServer2 Thrift client: OpenSession / ExecuteStatement / FetchResults. */
    private static final class ThriftClient implements AutoCloseable {
        private final TTransport transport;
        private final TCLIService.Client client;
        private final TSessionHandle session;

        private ThriftClient(TTransport transport, TCLIService.Client client, TSessionHandle session) {
            this.transport = transport;
            this.client = client;
            this.session = session;
        }

        static ThriftClient open(int port) throws Exception {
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
            return new ThriftClient(transport, client, open.getSessionHandle());
        }

        List<List<String>> query(String sql) throws Exception {
            TExecuteStatementResp exec = client.ExecuteStatement(new TExecuteStatementReq(session, sql));
            if (exec.getStatus().getStatusCode() != TStatusCode.SUCCESS_STATUS) {
                throw new IllegalStateException("ExecuteStatement failed: "
                        + exec.getStatus().getErrorMessage());
            }
            TOperationHandle op = exec.getOperationHandle();
            try {
                TFetchResultsResp res = client.FetchResults(
                        new TFetchResultsReq(op, TFetchOrientation.FETCH_FIRST, 100_000));
                if (res.getStatus().getStatusCode() != TStatusCode.SUCCESS_STATUS) {
                    throw new IllegalStateException("FetchResults failed: "
                            + res.getStatus().getErrorMessage());
                }
                List<TColumn> cols = res.getResults().getColumns();
                List<List<String>> rows = new ArrayList<>();
                if (cols == null || cols.isEmpty()) return rows;
                int n = valueCount(cols.get(0));
                for (int r = 0; r < n; r++) {
                    List<String> row = new ArrayList<>(cols.size());
                    for (TColumn c : cols) row.add(cellValue(c, r));
                    rows.add(row);
                }
                return rows;
            } finally {
                client.CloseOperation(new TCloseOperationReq(op));
            }
        }

        private static int valueCount(TColumn c) {
            if (c.isSetStringVal()) return c.getStringVal().getValuesSize();
            if (c.isSetI64Val()) return c.getI64Val().getValuesSize();
            if (c.isSetI32Val()) return c.getI32Val().getValuesSize();
            if (c.isSetDoubleVal()) return c.getDoubleVal().getValuesSize();
            if (c.isSetBoolVal()) return c.getBoolVal().getValuesSize();
            if (c.isSetByteVal()) return c.getByteVal().getValuesSize();
            if (c.isSetI16Val()) return c.getI16Val().getValuesSize();
            return 0;
        }

        private static String cellValue(TColumn c, int r) {
            if (c.isSetStringVal()) {
                return nullBit(c.getStringVal().getNulls(), r) ? null : c.getStringVal().getValues().get(r);
            }
            if (c.isSetI64Val()) {
                return nullBit(c.getI64Val().getNulls(), r) ? null : String.valueOf(c.getI64Val().getValues().get(r));
            }
            if (c.isSetI32Val()) {
                return nullBit(c.getI32Val().getNulls(), r) ? null : String.valueOf(c.getI32Val().getValues().get(r));
            }
            if (c.isSetDoubleVal()) {
                return nullBit(c.getDoubleVal().getNulls(), r) ? null : String.valueOf(c.getDoubleVal().getValues().get(r));
            }
            if (c.isSetBoolVal()) {
                return nullBit(c.getBoolVal().getNulls(), r) ? null : String.valueOf(c.getBoolVal().getValues().get(r));
            }
            if (c.isSetByteVal()) {
                return nullBit(c.getByteVal().getNulls(), r) ? null : String.valueOf(c.getByteVal().getValues().get(r));
            }
            if (c.isSetI16Val()) {
                return nullBit(c.getI16Val().getNulls(), r) ? null : String.valueOf(c.getI16Val().getValues().get(r));
            }
            return null;
        }

        private static boolean nullBit(byte[] nulls, int r) {
            return nulls != null && nulls.length > r / 8 && (nulls[r / 8] & (1 << (r % 8))) != 0;
        }

        @Override
        public void close() throws Exception {
            client.CloseSession(new org.apache.hive.service.rpc.thrift.TCloseSessionReq(session));
            transport.close();
        }
    }
}
