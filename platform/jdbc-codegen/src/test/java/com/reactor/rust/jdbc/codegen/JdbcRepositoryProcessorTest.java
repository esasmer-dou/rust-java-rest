package com.reactor.rust.jdbc.codegen;

import com.reactor.rust.jdbc.JdbcTransactions;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class JdbcRepositoryProcessorTest {

    @Test
    void namedSqlParserSkipsPostgresCastsAndStringLiterals() {
        var parsed = JdbcRepositoryProcessor.parseNamedSql(
                "SELECT id, created_at::date FROM orders WHERE status = 'a:b' AND customer_id = :cid AND id > :minId");
        assertEquals(
                "SELECT id, created_at::date FROM orders WHERE status = 'a:b' AND customer_id = ? AND id > ?",
                parsed.jdbcSql());
        assertEquals(List.of("cid", "minId"), parsed.paramOrder());
    }

    @Test
    void selectProjectionParserResolvesOrdinalsAliasesAndRejectsStar() {
        Map<String, Integer> proj = JdbcRepositoryProcessor.parseSelectProjection(
                "SELECT o.id, COALESCE(o.customer_code, 'N/A') AS customer_code, o.total_cents FROM orders o WHERE id = :id");
        assertNotNull(proj);
        assertEquals(1, proj.get("id"));
        assertEquals(2, proj.get("customer_code"));
        assertEquals(3, proj.get("total_cents"));

        assertNull(JdbcRepositoryProcessor.parseSelectProjection("SELECT * FROM orders"));
        assertNull(JdbcRepositoryProcessor.parseSelectProjection("SELECT o.* FROM orders o"));
    }

    @Test
    void compilesAndExecutesOrdinalMappersNullableWasNullBatchAndPooledTxAgainstH2(@TempDir Path tmp) throws Exception {
        Path srcDir = tmp.resolve("src");
        Path outDir = tmp.resolve("out");
        Path genDir = tmp.resolve("gen");
        Files.createDirectories(srcDir.resolve("demo"));
        Files.createDirectories(outDir);
        Files.createDirectories(genDir);

        Files.writeString(srcDir.resolve("demo/OrderRow.java"), """
                package demo;
                public record OrderRow(long id, String customerCode, Long totalCents, Boolean rush) {}
                """);

        Files.writeString(srcDir.resolve("demo/OrderRepository.java"), """
                package demo;
                import com.reactor.rust.jdbc.*;
                import java.util.List;
                import java.util.Optional;

                @JdbcRepository
                public interface OrderRepository {
                    @Modifying
                    @Query("INSERT INTO orders(id, customer_code, total_cents, rush) VALUES (:id, :code, :total, :rush)")
                    int insert(@Param("id") long id, @Param("code") String code, @Param("total") Long total, @Param("rush") Boolean rush);

                    @Modifying
                    @Query("INSERT INTO orders(id, customer_code, total_cents, rush) VALUES (:id, :customer_code, :totalCents, :rush)")
                    int insertAll(List<OrderRow> rows);

                    @Query("SELECT id, customer_code, total_cents, rush FROM orders WHERE id = :id")
                    Optional<OrderRow> findById(@Param("id") long id);

                    @Query("SELECT id, customer_code, total_cents, rush FROM orders WHERE customer_code = :code ORDER BY id")
                    List<OrderRow> findByCustomer(@Param("code") String code);

                    @Query("SELECT * FROM orders WHERE customer_code = :code ORDER BY id")
                    List<OrderRow> findByCustomerStar(@Param("code") String code);

                    @Query("SELECT COUNT(*) FROM orders")
                    long countAll();
                }
                """);

        Files.writeString(srcDir.resolve("demo/OrderService.java"), """
                package demo;
                import com.reactor.rust.jdbc.Transactional;

                public class OrderService {
                    private final OrderRepository repo;
                    public OrderService(OrderRepository repo) { this.repo = repo; }

                    @Transactional
                    public void createTwoOrders(long id1, long id2, boolean failSecond) {
                        repo.insert(id1, "C-1", 1000L, Boolean.TRUE);
                        if (failSecond) throw new IllegalStateException("simulated failure");
                        repo.insert(id2, "C-1", null, null);
                    }
                }
                """);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, null)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjects(
                    srcDir.resolve("demo/OrderRow.java"),
                    srcDir.resolve("demo/OrderRepository.java"),
                    srcDir.resolve("demo/OrderService.java"));
            List<String> options = List.of(
                    "-d", outDir.toString(),
                    "-s", genDir.toString(),
                    "-cp", System.getProperty("java.class.path"));
            JavaCompiler.CompilationTask task = compiler.getTask(null, fm, diags, options, null, units);
            task.setProcessors(List.of(new JdbcRepositoryProcessor()));
            boolean success = task.call();
            assertTrue(success, () -> "Compilation failed: " + diags.getDiagnostics());
        }

        // Verify zero-lambda generation, compile-time ordinal getters, single-read wasNull, SELECT * findColumn, and batch
        String generatedRepo = Files.readString(genDir.resolve("demo/OrderRepository_ReactorJdbcImpl.java"));
        String generatedTx = Files.readString(genDir.resolve("demo/OrderService_Transactional.java"));
        assertFalse(generatedRepo.contains("->"), "Generated repository must emit ZERO lambdas (zero $$Lambda classes)");
        assertFalse(generatedTx.contains("->"), "Generated @Transactional wrapper must emit ZERO lambdas");
        assertTrue(generatedRepo.contains("_rs.getLong(1)"), "Expected compile-time ordinal _rs.getLong(1)");
        assertTrue(generatedRepo.contains("_rs.getString(2)"), "Expected compile-time ordinal _rs.getString(2)");
        assertTrue(generatedRepo.contains("_getLong(_rs, 3)"), "Expected single-read wasNull _getLong(_rs, 3)");
        assertTrue(generatedRepo.contains("_getBoolean(_rs, 4)"), "Expected single-read wasNull _getBoolean(_rs, 4)");
        assertTrue(generatedRepo.contains("_rs.findColumn("), "Expected one-time findColumn ordinal binding for SELECT *");
        assertTrue(generatedRepo.contains("_ps.addBatch()"), "Expected direct zero-lambda JDBC batching for List<OrderRow>");
        assertFalse(generatedRepo.contains("getObject("), "Double lookup getObject() must be eliminated");

        // Execute generated zero-reflection repository & transactional wrapper against real H2 DB
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:p4test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_code VARCHAR(64), total_cents BIGINT, rush BOOLEAN)");
        }
        JdbcTransactions tx = JdbcTransactions.pooled(ds, Connection.TRANSACTION_READ_COMMITTED);

        try (URLClassLoader cl = new URLClassLoader(new URL[]{outDir.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> rowCls = cl.loadClass("demo.OrderRow");
            Class<?> repoImplCls = cl.loadClass("demo.OrderRepository_ReactorJdbcImpl");
            Object repo = repoImplCls.getConstructor(JdbcTransactions.class).newInstance(tx);
            Class<?> repoIface = cl.loadClass("demo.OrderRepository");
            Class<?> svcTxCls = cl.loadClass("demo.OrderService_Transactional");
            Object svc = svcTxCls.getConstructor(JdbcTransactions.class, repoIface).newInstance(tx, repo);

            Method createTwo = svcTxCls.getMethod("createTwoOrders", long.class, long.class, boolean.class);
            Method countAll = repoIface.getMethod("countAll");
            Method findById = repoIface.getMethod("findById", long.class);
            Method findByCust = repoIface.getMethod("findByCustomer", String.class);
            Method findByCustStar = repoIface.getMethod("findByCustomerStar", String.class);
            Method insertAll = repoIface.getMethod("insertAll", List.class);

            // 1. Rollback test: exception mid-transaction must roll back first insert
            assertThrows(Exception.class, () -> createTwo.invoke(svc, 1L, 2L, true));
            assertEquals(0L, countAll.invoke(repo));

            // 2. Commit test + nullable boxed wasNull() check (both non-null and null columns)
            createTwo.invoke(svc, 10L, 20L, false);
            assertEquals(2L, countAll.invoke(repo));
            Optional<?> found10 = (Optional<?>) findById.invoke(repo, 10L);
            assertTrue(found10.isPresent());
            assertEquals(1000L, rowCls.getMethod("totalCents").invoke(found10.get()));
            assertEquals(Boolean.TRUE, rowCls.getMethod("rush").invoke(found10.get()));

            Optional<?> found20 = (Optional<?>) findById.invoke(repo, 20L);
            assertTrue(found20.isPresent());
            assertNull(rowCls.getMethod("totalCents").invoke(found20.get()));
            assertNull(rowCls.getMethod("rush").invoke(found20.get()));

            // 3. Explicit projection vs SELECT * queryMapped parity
            assertEquals(2, ((List<?>) findByCust.invoke(repo, "C-1")).size());
            assertEquals(2, ((List<?>) findByCustStar.invoke(repo, "C-1")).size());

            // 4. Batched @Modifying List<OrderRow> (>256 chunk boundary)
            var ctor = rowCls.getConstructor(long.class, String.class, Long.class, Boolean.class);
            List<Object> batch = new ArrayList<>(300);
            for (int i = 0; i < 300; i++) {
                batch.add(ctor.newInstance(1000L + i, "BATCH", (long) (i * 10), i % 2 == 0));
            }
            int inserted = (int) insertAll.invoke(repo, batch);
            assertEquals(300, inserted);
            assertEquals(302L, countAll.invoke(repo));
        }
    }

    @Test
    void rejectsUnknownSqlPlaceholderAtCompileTime(@TempDir Path tmp) throws Exception {
        Path srcDir = tmp.resolve("src");
        Path outDir = tmp.resolve("out");
        Files.createDirectories(srcDir.resolve("bad"));
        Files.createDirectories(outDir);

        Files.writeString(srcDir.resolve("bad/BrokenRepo.java"), """
                package bad;
                import com.reactor.rust.jdbc.*;
                @JdbcRepository
                public interface BrokenRepo {
                    @Query("SELECT COUNT(*) FROM orders WHERE id = :typoParam")
                    long countOne(@Param("id") long id);
                }
                """);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, null)) {
            Iterable<? extends JavaFileObject> units = fm.getJavaFileObjects(srcDir.resolve("bad/BrokenRepo.java"));
            JavaCompiler.CompilationTask task = compiler.getTask(
                    null, fm, diags, List.of("-d", outDir.toString(), "-cp", System.getProperty("java.class.path")),
                    null, units);
            task.setProcessors(List.of(new JdbcRepositoryProcessor()));
            assertFalse(task.call());
            assertTrue(diags.getDiagnostics().stream()
                    .anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR && d.getMessage(null).contains("typoParam")));
        }
    }
}
