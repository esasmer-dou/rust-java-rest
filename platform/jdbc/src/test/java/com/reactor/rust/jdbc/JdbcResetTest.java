package com.reactor.rust.jdbc;

import org.junit.jupiter.api.Test;
import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class JdbcResetTest {
    @Test void preparationIsDeferredAndFailureDoesNotBorrowOrRunBusinessWork() {
        var events = new ArrayList<String>();
        DataSource source = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DataSource.class},
                (p,m,a) -> { events.add("borrow"); throw new AssertionError("Must not borrow after failed preparation"); });
        var transactions = new JdbcTransactions(source, () -> {
            events.add("prepare");
            throw new IllegalStateException("schema unavailable");
        });
        assertTrue(events.isEmpty(), "Construction must not perform I/O");
        assertThrows(IllegalStateException.class, () -> transactions.execute(JdbcTransactions.Options.write(1), s -> {
            events.add("business");
            return 1;
        }));
        assertEquals(List.of("prepare"), events);
    }

    // Reflection is limited to this test double; the production transaction path uses JDBC directly.
    private JdbcTransactions transactions(List<String> events, boolean failRollback, boolean failReset) {
        return transactions(events, failRollback, failReset, 0);
    }

    private JdbcTransactions transactions(List<String> events, boolean failRollback, boolean failReset, int defaultIsolation) {
        Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (p,m,a) -> {
            String name = m.getName();
            if (name.equals("getAutoCommit")) return true;
            if (name.equals("isReadOnly")) return false;
            if (name.equals("getTransactionIsolation")) {
                events.add("getTransactionIsolation");
                return Connection.TRANSACTION_READ_COMMITTED;
            }
            events.add(name + (a == null ? "" : ":" + a[0]));
            if (name.equals("rollback") && failRollback) throw new SQLException("rollback");
            if (name.equals("setAutoCommit") && Boolean.TRUE.equals(a[0]) && failReset) throw new SQLException("reset");
            return null;
        });
        DataSource source = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DataSource.class},
                (p,m,a) -> m.getName().equals("getConnection") ? connection : null);
        return defaultIsolation == 0 ? new JdbcTransactions(source) : JdbcTransactions.withDefaultIsolation(source, defaultIsolation);
    }

    @Test void successSkipsUnchangedIsolationAndRestoresChangedReadOnly() throws Exception {
        var events = new ArrayList<String>();
        transactions(events, false, false).execute(JdbcTransactions.Options.read(1), session -> 1);
        assertEquals(List.of("getTransactionIsolation", "setReadOnly:true", "setAutoCommit:false", "commit",
                "setAutoCommit:true", "setReadOnly:false", "close"), events);
    }

    @Test void writeSkipsUnchangedReadOnlyAndIsolation() throws Exception {
        var events = new ArrayList<String>();
        transactions(events, false, false).execute(JdbcTransactions.Options.write(1), session -> 1);
        assertEquals(List.of("getTransactionIsolation", "setAutoCommit:false", "commit",
                "setAutoCommit:true", "close"), events);
    }

    @Test void changedIsolationIsAppliedAndRestored() throws Exception {
        var events = new ArrayList<String>();
        var repeatableRead = new JdbcTransactions.Options(false, Connection.TRANSACTION_REPEATABLE_READ, 1);
        transactions(events, false, false).execute(repeatableRead, session -> 1);
        assertEquals(List.of("getTransactionIsolation", "setTransactionIsolation:4", "setAutoCommit:false", "commit",
                "setAutoCommit:true", "setTransactionIsolation:2", "close"), events);
    }

    @Test void defaultIsolationSkipsProbeWhenMatching() throws Exception {
        var events = new ArrayList<String>();
        transactions(events, false, false, Connection.TRANSACTION_READ_COMMITTED)
                .execute(JdbcTransactions.Options.write(1), session -> 1);
        assertEquals(List.of("setAutoCommit:false", "commit", "setAutoCommit:true", "close"), events);
    }
    @Test void failedRollbackNeverAccidentallyCommitsAndAbortsConnection() {
        var events = new ArrayList<String>();
        var error = assertThrows(IllegalStateException.class, () -> transactions(events,true,false)
                .execute(JdbcTransactions.Options.write(1), session -> { throw new IllegalStateException("business"); }));
        assertEquals(1,error.getSuppressed().length);
        assertFalse(events.contains("setAutoCommit:true"));
        assertFalse(events.contains("commit"));
        assertTrue(events.stream().anyMatch(e -> e.startsWith("abort:")));
        assertEquals("close",events.getLast());
    }
    @Test void resetFailureIsVisibleAndConnectionIsAborted() {
        var events = new ArrayList<String>();
        assertThrows(SQLException.class, () -> transactions(events,false,true)
                .execute(JdbcTransactions.Options.write(1), session -> 1));
        assertTrue(events.stream().anyMatch(e -> e.startsWith("abort:")));
        assertEquals("close",events.getLast());
    }

    @Test void updateBatchChunksLargeListsAndQueryOneSetsMaxRows() throws Exception {
        var batchSizes = new ArrayList<Integer>();
        var pending = new AtomicInteger();
        var maxRows = new AtomicInteger(-1);
        var prepareCount = new AtomicInteger();
        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "next" -> false;
                    case "close" -> null;
                    default -> null;
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "setMaxRows" -> { maxRows.set((Integer) a[0]); yield null; }
                    case "addBatch" -> { pending.incrementAndGet(); yield null; }
                    case "executeBatch" -> {
                        int n = pending.getAndSet(0);
                        batchSizes.add(n);
                        int[] counts = new int[n];
                        Arrays.fill(counts, 1);
                        if (n > 0) counts[0] = Statement.SUCCESS_NO_INFO;
                        yield counts;
                    }
                    case "executeQuery" -> emptyRs;
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> true;
                    case "isReadOnly" -> false;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    case "prepareStatement" -> { prepareCount.incrementAndGet(); yield ps; }
                    default -> null;
                });
        DataSource ds = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DataSource.class},
                (p, m, a) -> m.getName().equals("getConnection") ? conn : null);
        var tx = JdbcTransactions.withDefaultIsolation(ds, Connection.TRANSACTION_READ_COMMITTED);

        var items = new ArrayList<Integer>(300);
        for (int i = 0; i < 300; i++) items.add(i);
        int updated = tx.execute(JdbcTransactions.Options.write(2), s -> {
            assertEquals(0, s.updateBatch("DELETE FROM t WHERE id=?", List.of(), (st, v) -> {}));
            assertEquals(-1, s.queryOne("SELECT id FROM t WHERE id=?", JdbcSession.Binder.NONE, r -> r.getInt(1), -1));
            return s.updateBatch("DELETE FROM t WHERE id=?", items, (st, v) -> st.setInt(1, v));
        });
        assertEquals(300, updated);
        assertEquals(List.of(256, 44), batchSizes);
        assertEquals(1, maxRows.get());
        assertEquals(2, prepareCount.get());
    }

    @Test void outboxDrainCoalescesMultipleAcksIntoSingleBatchedTransaction() throws Exception {
        var commits = new AtomicInteger();
        var batchCalls = new AtomicInteger();
        var batchEntries = new AtomicInteger();
        var rowIndex = new AtomicInteger(-1);
        var rows = List.of(
                new Object[]{"p1", 10L},
                new Object[]{"p2", 20L},
                new Object[]{"p3", 30L},
                new Object[]{"p4", 40L});
        ResultSet rs = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "next" -> rowIndex.incrementAndGet() < rows.size();
                    case "getString" -> (String) rows.get(rowIndex.get())[0];
                    case "getLong" -> (Long) rows.get(rowIndex.get())[1];
                    default -> null;
                });
        var pending = new AtomicInteger();
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "executeQuery" -> rs;
                    case "addBatch" -> { pending.incrementAndGet(); batchEntries.incrementAndGet(); yield null; }
                    case "executeBatch" -> {
                        batchCalls.incrementAndGet();
                        int n = pending.getAndSet(0);
                        int[] counts = new int[n];
                        Arrays.fill(counts, 1);
                        yield counts;
                    }
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> true;
                    case "isReadOnly" -> false;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    case "prepareStatement" -> ps;
                    case "commit" -> { commits.incrementAndGet(); yield null; }
                    default -> null;
                });
        DataSource ds = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{DataSource.class},
                (p, m, a) -> m.getName().equals("getConnection") ? conn : null);
        var tx = JdbcTransactions.withDefaultIsolation(ds, Connection.TRANSACTION_READ_COMMITTED);
        var outbox = new PostgresRefreshOutbox(tx, Set.of("p1", "p2", "p3", "p4"), 2);

        int acked = outbox.drain(8, projection -> true);
        assertEquals(4, acked);
        assertEquals(2, commits.get(), "1 read tx + 1 coalesced batch ACK tx");
        assertEquals(1, batchCalls.get());
        assertEquals(4, batchEntries.get());
    }
}
