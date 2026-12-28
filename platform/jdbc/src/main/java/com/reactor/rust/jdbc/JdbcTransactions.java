package com.reactor.rust.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/** Explicit local transactions; no ThreadLocal, proxy, implicit nesting or retries. */
public final class JdbcTransactions {
    private static final java.util.concurrent.Executor DIRECT_EXECUTOR = new DirectExecutor();
    private final DataSource dataSource;
    private final Runnable beforeBorrow;
    private final int defaultIsolation;
    private final boolean assumePoolDefaults;

    public JdbcTransactions(DataSource dataSource) { this(dataSource, null, 0, false); }

    /** Optional repository preparation runs on explicit execution, never during construction. */
    public JdbcTransactions(DataSource dataSource, Runnable beforeBorrow) {
        this(dataSource, beforeBorrow, 0, false);
    }

    /**
     * Optional pool baseline isolation (e.g. {@link Connection#TRANSACTION_READ_COMMITTED}) avoids a
     * per-transaction {@code getTransactionIsolation()} round-trip when {@link Options#isolation()} matches.
     */
    public JdbcTransactions(DataSource dataSource, Runnable beforeBorrow, int defaultIsolation) {
        this(dataSource, beforeBorrow, defaultIsolation, false);
    }

    /**
     * Full constructor allowing trusted connection pools that guarantee idle connections arrive with
     * {@code autoCommit=true}, {@code readOnly=false}, and {@code defaultIsolation} to skip redundant
     * per-transaction {@code getAutoCommit()}/{@code isReadOnly()}/{@code getTransactionIsolation()} checks.
     */
    public JdbcTransactions(
            DataSource dataSource,
            Runnable beforeBorrow,
            int defaultIsolation,
            boolean assumePoolDefaults) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.beforeBorrow = beforeBorrow;
        if (defaultIsolation != 0 && !isSupportedIsolation(defaultIsolation)) {
            throw new IllegalArgumentException("Unsupported default transaction isolation");
        }
        if (assumePoolDefaults && defaultIsolation == 0) {
            throw new IllegalArgumentException("assumePoolDefaults requires an explicit defaultIsolation");
        }
        this.defaultIsolation = defaultIsolation;
        this.assumePoolDefaults = assumePoolDefaults;
    }

    public static JdbcTransactions withDefaultIsolation(DataSource dataSource, int defaultIsolation) {
        return new JdbcTransactions(dataSource, null, defaultIsolation, false);
    }

    /**
     * Fast-path factory for connection pools (e.g. HikariCP / Agroal) that reset returned connections
     * to {@code autoCommit=true}, {@code readOnly=false}, and {@code defaultIsolation}.
     */
    public static JdbcTransactions pooled(DataSource dataSource, int defaultIsolation) {
        return new JdbcTransactions(dataSource, null, defaultIsolation, true);
    }

    public <T> T execute(Options options, Work<T> work) throws Exception {
        Objects.requireNonNull(options);
        Objects.requireNonNull(work);
        ManagedTx tx = openManaged(options);
        try {
            T result = work.run(tx.session());
            tx.commit();
            return result;
        } catch (Throwable error) {
            tx.recordFailure(error);
            throw error;
        } finally {
            tx.finish();
        }
    }

    /** Zero-lambda scoped transaction handle used by compile-time generated repositories and @Transactional wrappers. */
    ManagedTx openManaged(Options options) throws Exception {
        Objects.requireNonNull(options);
        if (beforeBorrow != null) beforeBorrow.run();
        Connection connection = dataSource.getConnection();
        boolean autoCommit = true;
        boolean readOnly = false;
        int isolation = options.isolation();
        boolean appliedReadOnly = false;
        boolean appliedIsolation = false;
        boolean transactionStarted = false;
        try {
            autoCommit = assumePoolDefaults || connection.getAutoCommit();
            if (!autoCommit) throw new SQLException("Expected an idle auto-commit connection; pass the existing JdbcSession to nested work");
            readOnly = !assumePoolDefaults && connection.isReadOnly();
            boolean changedReadOnly = options.readOnly() != readOnly;
            isolation = (defaultIsolation != 0 && options.isolation() == defaultIsolation)
                    ? defaultIsolation
                    : connection.getTransactionIsolation();
            boolean changedIsolation = options.isolation() != isolation;
            if (changedReadOnly) {
                connection.setReadOnly(options.readOnly());
                appliedReadOnly = true;
            }
            if (changedIsolation) {
                connection.setTransactionIsolation(options.isolation());
                appliedIsolation = true;
            }
            connection.setAutoCommit(false);
            transactionStarted = true;
            JdbcSession session = new JdbcSession(connection, options.queryTimeoutSeconds());
            return new ManagedTx(connection, session, autoCommit, readOnly, isolation, appliedReadOnly, appliedIsolation);
        } catch (Throwable setupError) {
            try {
                if (transactionStarted) connection.setAutoCommit(autoCommit);
                if (appliedIsolation) connection.setTransactionIsolation(isolation);
                if (appliedReadOnly) connection.setReadOnly(readOnly);
            } catch (Throwable reset) {
                setupError.addSuppressed(reset);
            }
            try { connection.close(); } catch (Throwable close) { setupError.addSuppressed(close); }
            throw setupError;
        }
    }

    static final class ManagedTx {
        private final Connection connection;
        private final JdbcSession session;
        private final boolean autoCommit;
        private final boolean readOnly;
        private final int isolation;
        private final boolean appliedReadOnly;
        private final boolean appliedIsolation;
        private boolean committed;
        private boolean rollbackFailed;
        private Throwable failure;

        ManagedTx(
                Connection connection,
                JdbcSession session,
                boolean autoCommit,
                boolean readOnly,
                int isolation,
                boolean appliedReadOnly,
                boolean appliedIsolation) {
            this.connection = connection;
            this.session = session;
            this.autoCommit = autoCommit;
            this.readOnly = readOnly;
            this.isolation = isolation;
            this.appliedReadOnly = appliedReadOnly;
            this.appliedIsolation = appliedIsolation;
        }

        JdbcSession session() { return session; }

        void commit() throws SQLException {
            connection.commit();
            committed = true;
        }

        void recordFailure(Throwable error) {
            this.failure = error;
            if (!committed) {
                try { connection.rollback(); }
                catch (Throwable rollback) {
                    error.addSuppressed(rollback);
                    rollbackFailed = true;
                }
            }
        }

        void finish() throws Exception {
            session.invalidate();
            Throwable resetFailure = null;
            // Never set autoCommit=true after a failed rollback: that could commit partial work.
            if (rollbackFailed) {
                try { connection.abort(DIRECT_EXECUTOR); }
                catch (Throwable abort) {
                    if (failure != null) failure.addSuppressed(abort);
                    else resetFailure = abort;
                }
            } else {
                try {
                    connection.setAutoCommit(autoCommit);
                    if (appliedIsolation) connection.setTransactionIsolation(isolation);
                    if (appliedReadOnly) connection.setReadOnly(readOnly);
                } catch (Throwable reset) {
                    try { connection.abort(DIRECT_EXECUTOR); }
                    catch (Throwable abort) { reset.addSuppressed(abort); }
                    if (failure != null) failure.addSuppressed(reset);
                    else resetFailure = reset;
                }
            }
            try {
                connection.close();
            } catch (Throwable closeErr) {
                if (failure != null) failure.addSuppressed(closeErr);
                else if (resetFailure != null) resetFailure.addSuppressed(closeErr);
                else resetFailure = closeErr;
            }
            if (resetFailure != null) {
                if (resetFailure instanceof Exception ex) throw ex;
                if (resetFailure instanceof Error err) throw err;
                throw new RuntimeException(resetFailure);
            }
        }
    }

    private static boolean isSupportedIsolation(int isolation) {
        return isolation == Connection.TRANSACTION_READ_COMMITTED
                || isolation == Connection.TRANSACTION_REPEATABLE_READ
                || isolation == Connection.TRANSACTION_SERIALIZABLE;
    }

    public record Options(boolean readOnly, int isolation, int queryTimeoutSeconds) {
        public Options {
            if (queryTimeoutSeconds < 1) throw new IllegalArgumentException("queryTimeoutSeconds must be positive");
            if (!isSupportedIsolation(isolation))
                throw new IllegalArgumentException("Unsupported transaction isolation");
        }
        public static Options write(int timeoutSeconds) {
            return new Options(false, Connection.TRANSACTION_READ_COMMITTED, timeoutSeconds);
        }
        public static Options read(int timeoutSeconds) {
            return new Options(true, Connection.TRANSACTION_READ_COMMITTED, timeoutSeconds);
        }
    }
    @FunctionalInterface public interface Work<T> { T run(JdbcSession session) throws Exception; }

    private static final class DirectExecutor implements java.util.concurrent.Executor {
        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
