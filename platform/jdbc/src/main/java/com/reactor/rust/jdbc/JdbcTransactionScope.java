package com.reactor.rust.jdbc;

import java.sql.SQLException;
import java.util.Objects;

/**
 * Strictly scoped transaction propagation used by compile-time generated {@link JdbcRepository}
 * implementations and {@link Transactional} wrappers.
 *
 * <p>Never leaks a connection across threads or past a {@code try/finally} boundary.</p>
 */
public final class JdbcTransactionScope {
    private static final ThreadLocal<ActiveTx> ACTIVE = new ThreadLocal<>();

    private record ActiveTx(JdbcSession session, boolean readOnly) {}

    @FunctionalInterface
    public interface SessionWork<T> {
        T run(JdbcSession session) throws SQLException;
    }

    @FunctionalInterface
    public interface TxSupplier<T> {
        T get() throws Exception;
    }

    private JdbcTransactionScope() {}

    /** Returns the active transaction session on this thread, or null if none is active. */
    public static JdbcSession currentSession() {
        ActiveTx active = ACTIVE.get();
        return active == null ? null : active.session();
    }

    /** Executes {@code work} within a transaction, joining an enclosing scope if compatible. */
    public static <T> T execute(JdbcTransactions transactions, JdbcTransactions.Options options, TxSupplier<T> work) {
        Objects.requireNonNull(transactions, "transactions");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(work, "work");
        ActiveTx existing = ACTIVE.get();
        if (existing != null) {
            if (existing.readOnly() && !options.readOnly()) {
                throw new IllegalStateException("Cannot run a read-write @Transactional inside a read-only transaction");
            }
            try {
                return work.get();
            } catch (RuntimeException ex) {
                throw ex;
            } catch (SQLException ex) {
                throw new JdbcRepositoryException("Transaction work failed", ex);
            } catch (Exception ex) {
                throw new JdbcRepositoryException("Transaction work failed", ex);
            }
        }
        try {
            return transactions.execute(options, session -> {
                ACTIVE.set(new ActiveTx(session, options.readOnly()));
                try {
                    return work.get();
                } finally {
                    ACTIVE.remove();
                }
            });
        } catch (RuntimeException ex) {
            throw ex;
        } catch (SQLException ex) {
            throw new JdbcRepositoryException("JDBC transaction failed", ex);
        } catch (Exception ex) {
            throw new JdbcRepositoryException("JDBC transaction failed", ex);
        }
    }

    /** Executes repository SQL using an active {@code @Transactional} session or a standalone single transaction. */
    public static <T> T withSession(
            JdbcTransactions transactions,
            boolean readOnly,
            int timeoutSeconds,
            SessionWork<T> work) {
        ActiveTx active = ACTIVE.get();
        if (active != null) {
            if (active.readOnly() && !readOnly) {
                throw new IllegalStateException("Cannot execute @Modifying query inside a read-only transaction");
            }
            try {
                return work.run(active.session());
            } catch (SQLException ex) {
                throw new JdbcRepositoryException("Repository query failed", ex);
            }
        }
        JdbcTransactions.Options opts = readOnly
                ? JdbcTransactions.Options.read(timeoutSeconds)
                : JdbcTransactions.Options.write(timeoutSeconds);
        try {
            return transactions.execute(opts, work::run);
        } catch (SQLException ex) {
            throw new JdbcRepositoryException("Repository query failed", ex);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new JdbcRepositoryException("Repository query failed", ex);
        }
    }
}
