package com.reactor.rust.jdbc;

import java.sql.SQLException;
import java.util.Objects;

/**
 * Strictly scoped transaction propagation used by compile-time generated {@link JdbcRepository}
 * implementations and {@link Transactional} wrappers.
 *
 * <p>Never leaks a connection across threads or past a {@code try/finally} boundary.
 * Provides both callback APIs ({@link #execute}, {@link #withSession}) and zero-lambda
 * {@link TxHandle} entry points ({@link #enter}, {@link #enterSession}) for generated code.</p>
 */
public final class JdbcTransactionScope {
    private static final ThreadLocal<ActiveTx> ACTIVE = new ThreadLocal<>();
    private static final JdbcTransactions.Options DEFAULT_READ_15 = JdbcTransactions.Options.read(15);
    private static final JdbcTransactions.Options DEFAULT_WRITE_15 = JdbcTransactions.Options.write(15);

    private record ActiveTx(JdbcSession session, boolean readOnly) {}

    @FunctionalInterface
    public interface SessionWork<T> {
        T run(JdbcSession session) throws SQLException;
    }

    @FunctionalInterface
    public interface TxSupplier<T> {
        T get() throws Exception;
    }

    /** Zero-lambda scoped transaction handle (borrowed from enclosing scope or owned standalone). */
    public static final class TxHandle {
        private final JdbcSession session;
        private final JdbcTransactions.ManagedTx owned;
        private final boolean pushedScope;

        private TxHandle(JdbcSession session, JdbcTransactions.ManagedTx owned, boolean pushedScope) {
            this.session = session;
            this.owned = owned;
            this.pushedScope = pushedScope;
        }

        public JdbcSession session() { return session; }

        public void commit() throws SQLException {
            if (owned != null) owned.commit();
        }

        public RuntimeException fail(Throwable error) {
            if (owned != null) owned.recordFailure(error);
            if (error instanceof RuntimeException re) return re;
            if (error instanceof Error err) throw err;
            return new JdbcRepositoryException("Repository query failed", error);
        }

        public void close() {
            if (pushedScope) ACTIVE.remove();
            if (owned != null) {
                try {
                    owned.finish();
                } catch (RuntimeException re) {
                    throw re;
                } catch (Exception ex) {
                    throw new JdbcRepositoryException("JDBC transaction cleanup failed", ex);
                }
            }
        }
    }

    private JdbcTransactionScope() {}

    /** Returns the active transaction session on this thread, or null if none is active. */
    public static JdbcSession currentSession() {
        ActiveTx active = ACTIVE.get();
        return active == null ? null : active.session();
    }

    /** Zero-lambda entry point for compile-time {@code @Transactional} wrappers. */
    public static TxHandle enter(JdbcTransactions transactions, JdbcTransactions.Options options) {
        Objects.requireNonNull(transactions, "transactions");
        Objects.requireNonNull(options, "options");
        ActiveTx existing = ACTIVE.get();
        if (existing != null) {
            if (existing.readOnly() && !options.readOnly()) {
                throw new IllegalStateException("Cannot run a read-write @Transactional inside a read-only transaction");
            }
            return new TxHandle(existing.session(), null, false);
        }
        try {
            JdbcTransactions.ManagedTx owned = transactions.openManaged(options);
            ACTIVE.set(new ActiveTx(owned.session(), options.readOnly()));
            return new TxHandle(owned.session(), owned, true);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JdbcRepositoryException("JDBC transaction failed", ex);
        }
    }

    /** Zero-lambda entry point for compile-time {@code @JdbcRepository} methods. */
    public static TxHandle enterSession(JdbcTransactions transactions, boolean readOnly, int timeoutSeconds) {
        ActiveTx existing = ACTIVE.get();
        if (existing != null) {
            if (existing.readOnly() && !readOnly) {
                throw new IllegalStateException("Cannot execute @Modifying query inside a read-only transaction");
            }
            return new TxHandle(existing.session(), null, false);
        }
        JdbcTransactions.Options opts;
        if (timeoutSeconds == 15) {
            opts = readOnly ? DEFAULT_READ_15 : DEFAULT_WRITE_15;
        } else {
            opts = readOnly ? JdbcTransactions.Options.read(timeoutSeconds) : JdbcTransactions.Options.write(timeoutSeconds);
        }
        try {
            JdbcTransactions.ManagedTx owned = transactions.openManaged(opts);
            return new TxHandle(owned.session(), owned, false);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JdbcRepositoryException("Repository query failed", ex);
        }
    }

    /** Executes {@code work} within a transaction, joining an enclosing scope if compatible. */
    public static <T> T execute(JdbcTransactions transactions, JdbcTransactions.Options options, TxSupplier<T> work) {
        Objects.requireNonNull(work, "work");
        TxHandle tx = enter(transactions, options);
        try {
            T result = work.get();
            tx.commit();
            return result;
        } catch (Throwable ex) {
            throw tx.fail(ex);
        } finally {
            tx.close();
        }
    }

    /** Executes repository SQL using an active {@code @Transactional} session or a standalone single transaction. */
    public static <T> T withSession(
            JdbcTransactions transactions,
            boolean readOnly,
            int timeoutSeconds,
            SessionWork<T> work) {
        TxHandle tx = enterSession(transactions, readOnly, timeoutSeconds);
        try {
            T result = work.run(tx.session());
            tx.commit();
            return result;
        } catch (Throwable ex) {
            throw tx.fail(ex);
        } finally {
            tx.close();
        }
    }
}
